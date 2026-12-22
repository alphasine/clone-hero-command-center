package com.magno.chbridge

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ActivityLogEvent(
    val time: String,
    val message: String,
    val pct: Int = 0,
)

data class ActivityHistoryRow(
    val time: String,
    val kind: String,
    val title: String,
    val summary: String,
    val ok: Boolean,
)

data class ActivitySnapshot(
    val active: Boolean = false,
    val kind: String = "Chart",
    val title: String = "",
    val sourceDetail: String = "",
    val optimizedDetail: String = "",
    val targetPc: String = "",
    val stage: String = "idle",
    val statusText: String = "",
    val uploadText: String = "",
    val pct: Int = 0,
    val elapsedSec: Int = 0,
    val etaSec: Int? = null,
    val isError: Boolean = false,
    val batchItems: List<BatchItemProgress> = emptyList(),
    val events: List<ActivityLogEvent> = emptyList(),
)

object ActivityMonitor {
    var current by mutableStateOf(ActivitySnapshot())
        private set
    var history by mutableStateOf<List<ActivityHistoryRow>>(emptyList())
        private set

    private fun nowStr(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    fun start(
        kind: String,
        title: String,
        targetPc: String,
        sourceDetail: String = "",
    ) {
        current = ActivitySnapshot(
            active = true,
            kind = kind,
            title = title,
            sourceDetail = sourceDetail,
            targetPc = targetPc,
            stage = "prepare",
            statusText = "Preparing...",
            pct = 2,
            events = listOf(ActivityLogEvent(nowStr(), "Started $kind on $targetPc", 2)),
        )
    }

    fun logEvent(msg: String, pct: Int = current.pct, stage: String = current.stage) {
        val prev = current
        val nextEvents = if (prev.events.lastOrNull()?.message == msg) {
            prev.events
        } else {
            (prev.events + ActivityLogEvent(nowStr(), msg, pct)).takeLast(30)
        }
        current = prev.copy(
            stage = stage,
            statusText = msg,
            pct = pct,
            events = nextEvents,
        )
    }

    fun updateOptimization(sourceDetail: String, optimizedDetail: String) {
        current = current.copy(
            sourceDetail = sourceDetail.ifBlank { current.sourceDetail },
            optimizedDetail = optimizedDetail,
        )
        if (optimizedDetail.isNotBlank()) {
            logEvent("Audio stripped: $optimizedDetail", pct = current.pct.coerceAtLeast(6), stage = "prepare")
        }
    }

    fun updateUploadProgress(bytesWritten: Long, totalBytes: Long, mbPerSec: Double) {
        val txt = if (totalBytes > 0L) {
            "${formatBytesShort(bytesWritten)} / ${formatBytesShort(totalBytes)} · ${"%.1f".format(mbPerSec)} MB/s"
        } else {
            "${formatBytesShort(bytesWritten)} · ${"%.1f".format(mbPerSec)} MB/s"
        }
        val upPct = if (totalBytes > 0L) ((bytesWritten * 18L) / totalBytes).toInt().coerceIn(5, 22) else 12
        current = current.copy(
            stage = "upload",
            uploadText = txt,
            pct = maxOf(current.pct, upPct),
            statusText = "Uploading to ${current.targetPc} ($txt)",
        )
    }

    fun updateFromServerJob(js: JobState) {
        val prev = current
        val inferredStage = when {
            js.status == "done" -> "done"
            js.status == "error" -> "error"
            js.message.contains("stem", ignoreCase = true) || js.message.contains("demucs", ignoreCase = true) -> "stems"
            js.message.contains("chart", ignoreCase = true) || js.message.contains("fretformer", ignoreCase = true) -> "chart"
            js.message.contains("sync", ignoreCase = true) -> "sync"
            js.pct >= 45 -> "chart"
            else -> "stems"
        }
        val serverEvs = js.events.map { ActivityLogEvent(it.time, it.message, it.pct) }
        val mergedEvents = if (serverEvs.isNotEmpty()) {
            val localPrefix = prev.events.filter { ev -> serverEvs.none { it.message == ev.message } }.take(6)
            (localPrefix + serverEvs).takeLast(30)
        } else if (js.message.isNotBlank() && prev.events.lastOrNull()?.message != js.message) {
            (prev.events + ActivityLogEvent(nowStr(), js.message, js.pct)).takeLast(30)
        } else prev.events

        current = prev.copy(
            stage = inferredStage,
            statusText = js.message,
            pct = js.pct,
            elapsedSec = js.elapsedSec,
            etaSec = js.etaSec,
            batchItems = if (js.batchItems.isNotEmpty()) js.batchItems else prev.batchItems,
            events = mergedEvents,
        )
    }

    fun finish(ok: Boolean, summary: String) {
        val snap = current
        current = snap.copy(
            active = false,
            stage = if (ok) "done" else "error",
            pct = if (ok) 100 else snap.pct,
            etaSec = 0,
            isError = !ok,
            statusText = summary,
            events = (snap.events + ActivityLogEvent(nowStr(), summary, if (ok) 100 else snap.pct)).takeLast(30),
        )
        history = (listOf(ActivityHistoryRow(nowStr(), snap.kind, snap.title, summary, ok)) + history).take(8)
    }
}

fun formatBytesShort(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> "${"%.2f".format(gb)} GB"
        mb >= 1.0 -> "${"%.1f".format(mb)} MB"
        else -> "${"%.0f".format(kb)} KB"
    }
}

private fun fmtSecShort(sec: Int): String {
    val s = sec.coerceAtLeast(0)
    return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}

@Composable
fun GodEyeActivityDialog(onDismiss: () -> Unit) {
    val snap = ActivityMonitor.current
    val hist = ActivityMonitor.history
    val scroll = rememberScrollState()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF0A0D14))
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GlowingIconTile(
                        icon = Icons.Rounded.Visibility,
                        accent = if (snap.active) ChColors.Cyan else ChColors.PurpleBright,
                        size = 40.dp,
                        iconSize = 21.dp,
                    )
                    Column(Modifier.weight(1f)) {
                        Text("God-Eye Activity", fontSize = 17.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
                        Text(
                            if (snap.active) "${snap.kind} · ${snap.targetPc}" else "Pipeline telemetry & recent runs",
                            fontSize = 11.sp,
                            color = ChColors.Muted,
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(38.dp).clip(CircleShape).background(ChColors.SurfaceHigh),
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = ChColors.Text, modifier = Modifier.size(19.dp))
                    }
                }

                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (snap.title.isNotBlank() || snap.active) {
                        Surface(
                            color = ChColors.Surface,
                            border = BorderStroke(1.dp, if (snap.isError) ChColors.Red.copy(alpha = 0.6f) else ChColors.Cyan.copy(alpha = 0.45f)),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text(snap.title.ifBlank { snap.kind }, fontSize = 15.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    StatusDotPill(
                                        text = if (snap.active) "${snap.pct}%" else if (snap.isError) "Error" else "Done",
                                        accent = if (snap.isError) ChColors.Red else if (snap.active) ChColors.Cyan else ChColors.Green,
                                    )
                                }

                                if (snap.sourceDetail.isNotBlank()) {
                                    TelemetryLine("Original", snap.sourceDetail, ChColors.Muted)
                                }
                                if (snap.optimizedDetail.isNotBlank()) {
                                    TelemetryLine("Phone Strip", snap.optimizedDetail, ChColors.Green)
                                }
                                if (snap.targetPc.isNotBlank()) {
                                    TelemetryLine("Target PC", snap.targetPc, ChColors.PurpleBright)
                                }
                                if (snap.uploadText.isNotBlank()) {
                                    TelemetryLine("Transfer", snap.uploadText, ChColors.Cyan)
                                }

                                LinearProgressIndicator(
                                    progress = { (snap.pct.coerceIn(0, 100)) / 100f },
                                    modifier = Modifier.fillMaxWidth().height(7.dp),
                                )

                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(
                                        if (snap.elapsedSec > 0) "Elapsed ${fmtSecShort(snap.elapsedSec)}" else "Active",
                                        fontSize = 11.sp,
                                        color = ChColors.Muted,
                                    )
                                    val etaTxt = when {
                                        !snap.active && !snap.isError -> "Complete"
                                        snap.etaSec != null && snap.etaSec > 0 -> "Est. ~${fmtSecShort(snap.etaSec)} left"
                                        else -> "Estimating..."
                                    }
                                    Text(etaTxt, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ChColors.Cyan)
                                }

                                // 5-stage stepper pills
                                val stages = listOf("prepare" to "Strip", "upload" to "Send", "stems" to "Stems", "chart" to "Chart", "sync" to "Sync")
                                val curIdx = when (snap.stage) {
                                    "prepare" -> 0
                                    "upload" -> 1
                                    "stems" -> 2
                                    "chart" -> 3
                                    "sync" -> 4
                                    "done" -> 5
                                    else -> 0
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    stages.forEachIndexed { idx, (_, lbl) ->
                                        val done = curIdx > idx
                                        val active = curIdx == idx && snap.active
                                        val col = when {
                                            done -> ChColors.Green
                                            active -> ChColors.Cyan
                                            else -> ChColors.Dim
                                        }
                                        Surface(
                                            color = col.copy(alpha = if (done || active) 0.18f else 0.08f),
                                            border = BorderStroke(1.dp, col.copy(alpha = if (active) 0.8f else 0.35f)),
                                            shape = RoundedCornerShape(7.dp),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(
                                                if (done) "✓ $lbl" else lbl,
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = col,
                                                maxLines = 1,
                                                modifier = Modifier.padding(vertical = 4.dp, horizontal = 4.dp),
                                            )
                                        }
                                    }
                                }

                                if (snap.statusText.isNotBlank()) {
                                    Text(snap.statusText, fontSize = 12.sp, color = if (snap.isError) Color(0xFFFCA5A5) else Color(0xFFBAE6FD))
                                }

                                if (snap.batchItems.isNotEmpty()) {
                                    HorizontalDivider(color = ChColors.BorderSoft)
                                    snap.batchItems.forEach { bi ->
                                        val bCol = when (bi.status) {
                                            "done" -> ChColors.Green
                                            "error" -> ChColors.Red
                                            "running" -> ChColors.Cyan
                                            else -> ChColors.Muted
                                        }
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text("• ${bi.title}", fontSize = 11.sp, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                            Text(bi.message.ifBlank { bi.status }, fontSize = 10.sp, color = bCol, maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Surface(
                            color = ChColors.Surface,
                            border = BorderStroke(1.dp, ChColors.BorderSoft),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "No active chart or sync right now. Start a Single, Batch, or Split Set job to watch live pipeline stages, byte savings, and ETAs here.",
                                fontSize = 12.sp,
                                color = ChColors.Muted,
                                modifier = Modifier.padding(14.dp),
                            )
                        }
                    }

                    if (snap.events.isNotEmpty()) {
                        Surface(
                            color = Color(0xFF0E131D),
                            border = BorderStroke(1.dp, ChColors.BorderSoft),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                SectionHeaderRow(icon = Icons.Rounded.Terminal, title = "Live Event Log", accent = ChColors.Cyan)
                                snap.events.asReversed().take(12).forEach { ev ->
                                    Text(
                                        "${ev.time}  ${ev.message}",
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = Color(0xFFCBD5E1),
                                    )
                                }
                            }
                        }
                    }

                    if (hist.isNotEmpty()) {
                        Surface(
                            color = ChColors.Surface,
                            border = BorderStroke(1.dp, ChColors.BorderSoft),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                SectionHeaderRow(icon = Icons.Rounded.History, title = "Recent Runs", accent = ChColors.PurpleBright)
                                hist.forEach { row ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text("${row.kind}: ${row.title}", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(row.summary, fontSize = 10.5.sp, color = if (row.ok) ChColors.Muted else Color(0xFFFCA5A5), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        Text(row.time, fontSize = 10.sp, color = ChColors.Dim)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TelemetryLine(label: String, value: String, valueColor: Color) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = ChColors.Dim, modifier = Modifier.width(74.dp))
        Text(value, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = valueColor, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    }
}
