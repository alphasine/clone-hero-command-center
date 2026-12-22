package com.magno.chbridge

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMerge
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private val CUT_MARKER_AMBER = Color(0xFFF59E0B)
private val TRACK_BAND_EVEN = Color(0xFF151C2B)
private val TRACK_BAND_ODD = Color(0xFF1B2336)

@Composable
fun RecordingSplitterDialog(
    api: SunoApi,
    base: String,
    session: RecordingSessionInfo,
    initialArtist: String,
    controls: ChartStyleControls,
    onDismiss: () -> Unit,
    onBatchStarted: (String, Int) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    var segments by remember(session.sessionId) { mutableStateOf(session.initialSegments) }
    var artist by remember(session.sessionId) { mutableStateOf(initialArtist) }
    var submitting by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var zoomFactor by remember { mutableIntStateOf(1) } // 1 | 2 | 4 | 8
    var splitterControls by remember(session.sessionId) { mutableStateOf(controls) }

    // Manual time edit modal state: (segIdx, isStart, currentText)
    var editTimeTarget by remember { mutableStateOf<Triple<Int, Boolean, String>?>(null) }
    var editTimeError by remember { mutableStateOf<String?>(null) }

    var isPlaying by remember { mutableStateOf(false) }
    var durationMs by remember(session.sessionId) { mutableLongStateOf(max(1000L, session.durationMs)) }
    val playheadMs = remember(session.sessionId) { mutableLongStateOf(0L) }

    val player = remember {
        BridgeAuth.buildExoPlayer(context).apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                player.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(session.sessionId) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && player.duration > 0) {
                    durationMs = player.duration
                }
                if (state == Player.STATE_ENDED) {
                    isPlaying = false
                }
            }
        }
        player.addListener(listener)
        val item = MediaItem.fromUri(api.sessionAudioUrl(base, session.sessionId))
        player.setMediaItem(item)
        player.prepare()
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(isPlaying) {
        while (isPlaying) {
            withFrameNanos {
                playheadMs.longValue = player.currentPosition.coerceAtLeast(0L)
            }
        }
    }

    val selectedCount = segments.count { it.include }

    Dialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF0B0E14))
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                // Header
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GlowingIconTile(Icons.Rounded.ContentCut, ChColors.Amber, size = 40.dp, iconSize = 21.dp)
                    Column(Modifier.weight(1f)) {
                        Text(
                            session.title,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${fmtRecordingTimePrecise(durationMs)} · ${segments.size} track(s)",
                            fontSize = 11.sp,
                            color = ChColors.Muted,
                        )
                    }
                    IconButton(
                        onClick = { if (!submitting) onDismiss() },
                        modifier = Modifier.size(38.dp).clip(CircleShape).background(ChColors.SurfaceHigh),
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = ChColors.Text, modifier = Modifier.size(19.dp))
                    }
                }

                // Zoomable Symmetric Energy Waveform & Draggable Cut Timeline Card
                RecordingWaveformTimeline(
                    api = api,
                    base = base,
                    sessionId = session.sessionId,
                    energyBins = session.energyBins,
                    initialRichBins = session.waveformBins,
                    segments = segments,
                    durationMs = durationMs,
                    playheadMs = playheadMs,
                    zoomFactor = zoomFactor,
                    onZoomChange = { zoomFactor = it },
                    onSeek = { targetMs ->
                        playheadMs.longValue = targetMs
                        player.seekTo(targetMs)
                    },
                    onMoveBoundary = { bIdx, newMs ->
                        segments = moveSegmentBoundary(segments, bIdx, newMs)
                    },
                )

                // Transport + -5s/+5s + Cut Controls Row
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        onClick = {
                            if (player.isPlaying) {
                                player.pause()
                            } else {
                                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
                                player.play()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = ChColors.Green, contentColor = ChColors.GreenDark),
                        shape = RoundedCornerShape(11.dp),
                        modifier = Modifier.size(40.dp),
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            modifier = Modifier.size(23.dp),
                        )
                    }
                    SmallNudgePill("-5s") {
                        val t = (playheadMs.longValue - 5000L).coerceAtLeast(0L)
                        playheadMs.longValue = t
                        player.seekTo(t)
                    }
                    SmallNudgePill("+5s") {
                        val t = (playheadMs.longValue + 5000L).coerceAtMost(durationMs)
                        playheadMs.longValue = t
                        player.seekTo(t)
                    }
                    Text(
                        fmtRecordingTimePrecise(playheadMs.longValue),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = ChColors.Cyan,
                        modifier = Modifier.weight(1f).padding(start = 2.dp),
                        maxLines = 1,
                    )
                    Surface(
                        color = CUT_MARKER_AMBER.copy(alpha = 0.22f),
                        border = BorderStroke(1.dp, CUT_MARKER_AMBER.copy(alpha = 0.65f)),
                        shape = RoundedCornerShape(10.dp),
                        onClick = {
                            segments = splitSegmentsAtMs(segments, playheadMs.longValue, durationMs)
                        },
                        modifier = Modifier.height(36.dp),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Rounded.ContentCut, contentDescription = "Split Here", tint = CUT_MARKER_AMBER, modifier = Modifier.size(14.dp))
                            Text("Split Here", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1)
                        }
                    }
                    Surface(
                        color = ChColors.SurfaceHigh,
                        border = BorderStroke(1.dp, ChColors.Border),
                        shape = RoundedCornerShape(10.dp),
                        onClick = { segments = session.initialSegments },
                        modifier = Modifier.height(36.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
                            Text("Auto", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, color = ChColors.Cyan, maxLines = 1)
                        }
                    }
                }

                // Scrollable Segment Cards with 0.5s / 1s / @ Playhead / Manual Type Controls
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(scrollState),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = artist,
                        onValueChange = { artist = it },
                        label = { Text("Shared Artist (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TargetSoundSelector(
                        selectedTarget = splitterControls.target,
                        onSelect = { tgt -> splitterControls = splitterControls.copy(target = tgt) },
                        title = "Chart Target Sound (for all tracks)",
                    )
                    segments.forEachIndexed { idx, seg ->
                        val segDur = seg.endMs - seg.startMs
                        Surface(
                            color = if (seg.include) ChColors.Surface else Color(0xFF10131C),
                            border = BorderStroke(1.dp, if (seg.include) ChColors.Border else ChColors.BorderSoft),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Checkbox(
                                        checked = seg.include,
                                        onCheckedChange = { chk ->
                                            segments = segments.mapIndexed { i, it -> if (i == idx) it.copy(include = chk) else it }
                                        },
                                        modifier = Modifier.size(28.dp),
                                    )
                                    Text(
                                        buildString {
                                            append("Track ${idx + 1} · ${fmtRecordingTime(segDur)}")
                                            if (seg.coverIndex >= 0) append(" · Art")
                                        },
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (seg.include) ChColors.Cyan else ChColors.Dim,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                    )
                                    Surface(
                                        color = ChColors.SurfaceHigh,
                                        shape = RoundedCornerShape(8.dp),
                                        onClick = {
                                            playheadMs.longValue = seg.startMs
                                            player.seekTo(seg.startMs)
                                            if (!player.isPlaying) player.play()
                                        },
                                        modifier = Modifier.height(32.dp),
                                    ) {
                                        Row(
                                            Modifier.padding(horizontal = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                                        ) {
                                            Icon(Icons.Rounded.PlayArrow, contentDescription = "Listen", tint = ChColors.Green, modifier = Modifier.size(15.dp))
                                            Text("Hear", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                        }
                                    }
                                    if (idx < segments.size - 1) {
                                        Surface(
                                            color = ChColors.SurfaceHigh,
                                            border = BorderStroke(1.dp, ChColors.BorderSoft),
                                            shape = RoundedCornerShape(8.dp),
                                            onClick = { segments = mergeSegmentsAtBoundary(segments, idx) },
                                            modifier = Modifier.height(32.dp),
                                        ) {
                                            Row(
                                                Modifier.padding(horizontal = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                            ) {
                                                Icon(Icons.AutoMirrored.Rounded.CallMerge, contentDescription = "Merge", tint = CUT_MARKER_AMBER, modifier = Modifier.size(14.dp))
                                                Text("Merge", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, color = CUT_MARKER_AMBER)
                                            }
                                        }
                                    }
                                }

                                OutlinedTextField(
                                    value = seg.title,
                                    onValueChange = { txt ->
                                        segments = segments.mapIndexed { i, it -> if (i == idx) it.copy(title = txt) else it }
                                    },
                                    label = { Text("Track ${idx + 1} Title") },
                                    singleLine = true,
                                    enabled = seg.include,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                if (seg.artist.isNotBlank()) {
                                    OutlinedTextField(
                                        value = seg.artist,
                                        onValueChange = { txt ->
                                            segments = segments.mapIndexed { i, it -> if (i == idx) it.copy(artist = txt) else it }
                                        },
                                        label = { Text("Artist (OCR)") },
                                        singleLine = true,
                                        enabled = seg.include,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }

                                // Precision Start & End rows (-1s, -0.5s, tap to type M:SS.d, +0.5s, +1s, @ Playhead)
                                PrecisionCutRow(
                                    label = "Start",
                                    timeMs = seg.startMs,
                                    onNudge = { d -> segments = setSegmentStartMs(segments, idx, seg.startMs + d) },
                                    onSetHere = { segments = setSegmentStartMs(segments, idx, playheadMs.longValue) },
                                    onEditTap = {
                                        editTimeError = null
                                        editTimeTarget = Triple(idx, true, fmtRecordingTimePrecise(seg.startMs))
                                    },
                                )
                                PrecisionCutRow(
                                    label = "End",
                                    timeMs = seg.endMs,
                                    onNudge = { d -> segments = setSegmentEndMs(segments, idx, seg.endMs + d, durationMs) },
                                    onSetHere = { segments = setSegmentEndMs(segments, idx, playheadMs.longValue, durationMs) },
                                    onEditTap = {
                                        editTimeError = null
                                        editTimeTarget = Triple(idx, false, fmtRecordingTimePrecise(seg.endMs))
                                    },
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }

                errorMsg?.let { err ->
                    Text(err, fontSize = 12.sp, color = Color(0xFFFCA5A5))
                }

                HeroGradientButton(
                    icon = if (submitting) Icons.Rounded.HourglassTop else Icons.Rounded.GraphicEq,
                    text = if (submitting) "Slicing & Queuing..." else "Chart $selectedCount Selected Track(s)",
                    colors = listOf(Color(0xFF8B5CF6), Color(0xFF6366F1)),
                    contentColor = Color.White,
                    enabled = !submitting && selectedCount > 0,
                    onClick = {
                        submitting = true
                        errorMsg = null
                        player.pause()
                        scope.launch {
                            try {
                                val (jid, count) = api.chartSessionSegments(
                                    base = base,
                                    sessionId = session.sessionId,
                                    segments = segments,
                                    artist = artist,
                                    controls = splitterControls,
                                )
                                onBatchStarted(jid, count)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                errorMsg = e.message ?: "Failed to queue sliced tracks"
                            } finally {
                                submitting = false
                            }
                        }
                    },
                )
            }
        }
    }

    // Manual Timestamp Input Dialog (M:SS.d or seconds)
    editTimeTarget?.let { (segIdx, isStart, txtVal) ->
        AlertDialog(
            onDismissRequest = { editTimeTarget = null },
            title = { Text("Set ${if (isStart) "Start" else "End"} Time (Track ${segIdx + 1})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter M:SS or M:SS.5 (e.g. 3:18.5)", fontSize = 12.sp, color = ChColors.Muted)
                    OutlinedTextField(
                        value = txtVal,
                        onValueChange = {
                            editTimeError = null
                            editTimeTarget = Triple(segIdx, isStart, it)
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    editTimeError?.let { Text(it, fontSize = 11.sp, color = ChColors.Red) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val parsed = parseRecordingTimeMs(txtVal)
                    if (parsed == null) {
                        editTimeError = "Use M:SS or M:SS.d format"
                        return@TextButton
                    }
                    segments = if (isStart) {
                        setSegmentStartMs(segments, segIdx, parsed)
                    } else {
                        setSegmentEndMs(segments, segIdx, parsed, durationMs)
                    }
                    editTimeTarget = null
                }) { Text("Apply", color = ChColors.Green, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { editTimeTarget = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun SmallNudgePill(label: String, onClick: () -> Unit) {
    Surface(
        color = ChColors.SurfaceHigh,
        border = BorderStroke(1.dp, ChColors.BorderSoft),
        shape = RoundedCornerShape(8.dp),
        onClick = onClick,
        modifier = Modifier.height(34.dp),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 7.dp)) {
            Text(label, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = ChColors.Text, maxLines = 1)
        }
    }
}

@Composable
private fun PrecisionCutRow(
    label: String,
    timeMs: Long,
    onNudge: (Long) -> Unit,
    onSetHere: () -> Unit,
    onEditTap: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(label, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = ChColors.Muted, modifier = Modifier.width(34.dp))
        Surface(
            color = Color(0xFF0E131D),
            border = BorderStroke(1.dp, ChColors.Cyan.copy(alpha = 0.45f)),
            shape = RoundedCornerShape(7.dp),
            onClick = onEditTap,
            modifier = Modifier.height(32.dp),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text(fmtRecordingTimePrecise(timeMs), fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = ChColors.Cyan, maxLines = 1)
            }
        }
        Spacer(Modifier.weight(1f))
        SmallNudgePill("-1s") { onNudge(-1000L) }
        SmallNudgePill("-.5") { onNudge(-500L) }
        SmallNudgePill("+.5") { onNudge(500L) }
        SmallNudgePill("+1s") { onNudge(1000L) }
        Surface(
            color = CUT_MARKER_AMBER.copy(alpha = 0.16f),
            border = BorderStroke(1.dp, CUT_MARKER_AMBER.copy(alpha = 0.55f)),
            shape = RoundedCornerShape(7.dp),
            onClick = onSetHere,
            modifier = Modifier.size(32.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.MyLocation, contentDescription = "Set $label at Playhead", tint = CUT_MARKER_AMBER, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun RecordingWaveformTimeline(
    api: SunoApi,
    base: String,
    sessionId: String,
    energyBins: List<Float>,
    initialRichBins: List<WaveformBin>,
    segments: List<RecordingSegment>,
    durationMs: Long,
    playheadMs: State<Long>,
    zoomFactor: Int,
    onZoomChange: (Int) -> Unit,
    onSeek: (Long) -> Unit,
    onMoveBoundary: (Int, Long) -> Unit,
) {
    val total = max(1000L, durationMs)
    val winSpanMs = max(5_000L, total / max(1, zoomFactor))
    val now = playheadMs.value.coerceIn(0L, total)
    val winStartMs = if (zoomFactor <= 1) 0L else (now - winSpanMs / 2L).coerceIn(0L, max(0L, total - winSpanMs))
    val winEndMs = min(total, winStartMs + winSpanMs)
    val visibleSpan = max(1000L, winEndMs - winStartMs).toFloat()

    var windowBins by remember(sessionId) { mutableStateOf(initialRichBins) }
    var windowBinsStartMs by remember(sessionId) { mutableLongStateOf(0L) }
    var windowBinsEndMs by remember(sessionId) { mutableLongStateOf(total) }

    // Fetch high-res RGB Peak+RMS bins from server whenever zoom or pan window changes
    val bucketKey = winStartMs / 1000L
    LaunchedEffect(sessionId, zoomFactor, bucketKey, total) {
        if (zoomFactor <= 1 && initialRichBins.isNotEmpty()) {
            windowBins = initialRichBins
            windowBinsStartMs = 0L
            windowBinsEndMs = total
            return@LaunchedEffect
        }
        delay(90)
        val fetched = runCatching {
            api.fetchSessionWaveform(base, sessionId, winStartMs, winEndMs, bins = 240)
        }.getOrNull().orEmpty()
        if (fetched.isNotEmpty()) {
            windowBins = fetched
            windowBinsStartMs = winStartMs
            windowBinsEndMs = winEndMs
        }
    }

    var widthPx by remember { mutableFloatStateOf(1f) }
    var dragBoundaryIdx by remember { mutableIntStateOf(-1) }
    val density = LocalDensity.current
    val grabThresholdPx = with(density) { 22.dp.toPx() }

    val currentSegments by rememberUpdatedState(segments)
    val currentWinStart by rememberUpdatedState(winStartMs)
    val currentVisibleSpan by rememberUpdatedState(visibleSpan)
    val currentOnSeek by rememberUpdatedState(onSeek)
    val currentOnMove by rememberUpdatedState(onMoveBoundary)

    Surface(
        color = Color(0xFF131824),
        border = BorderStroke(1.dp, ChColors.BorderSoft),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("WAVEFORM (${fmtRecordingTimePrecise(winStartMs)}–${fmtRecordingTimePrecise(winEndMs)})", fontSize = 9.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.5.sp, color = ChColors.Muted)
                Row(
                    Modifier.clip(RoundedCornerShape(7.dp)).background(Color(0xFF0C1018)).padding(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    listOf(1, 2, 4, 8).forEach { z ->
                        val sel = zoomFactor == z
                        Surface(
                            color = if (sel) ChColors.Cyan else Color.Transparent,
                            shape = RoundedCornerShape(5.dp),
                            onClick = { onZoomChange(z) },
                        ) {
                            Text(
                                "${z}×",
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (sel) Color(0xFF04141F) else ChColors.Muted,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(96.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0B0F17))
                    .pointerInput(total, zoomFactor) {
                        detectTapGestures { offset ->
                            val frac = (offset.x / max(1f, widthPx)).coerceIn(0f, 1f)
                            val targetMs = currentWinStart + (frac * currentVisibleSpan).toLong()
                            currentOnSeek(targetMs.coerceIn(0L, total))
                        }
                    }
                    .pointerInput(total, zoomFactor) {
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                val segs = currentSegments
                                var bestIdx = -1
                                var bestDist = Float.MAX_VALUE
                                for (i in 0 until segs.size - 1) {
                                    val ems = segs[i].endMs
                                    if (ems < currentWinStart || ems > currentWinStart + currentVisibleSpan.toLong()) continue
                                    val bx = ((ems - currentWinStart).toFloat() / currentVisibleSpan) * max(1f, widthPx)
                                    val d = abs(offset.x - bx)
                                    if (d <= grabThresholdPx && d < bestDist) {
                                        bestDist = d
                                        bestIdx = i
                                    }
                                }
                                dragBoundaryIdx = bestIdx
                            },
                            onDragEnd = { dragBoundaryIdx = -1 },
                            onDragCancel = { dragBoundaryIdx = -1 },
                        ) { change, _ ->
                            change.consume()
                            val frac = (change.position.x / max(1f, widthPx)).coerceIn(0f, 1f)
                            val targetMs = (currentWinStart + (frac * currentVisibleSpan).toLong()).coerceIn(0L, total)
                            if (dragBoundaryIdx >= 0) {
                                currentOnMove(dragBoundaryIdx, targetMs)
                            } else {
                                currentOnSeek(targetMs)
                            }
                        }
                    }
            ) {
                widthPx = size.width
                val w = size.width
                val h = size.height
                val midY = h * 0.5f
                val maxHalfH = h * 0.44f

                // Track bands inside visible window
                for (i in segments.indices) {
                    val seg = segments[i]
                    if (seg.endMs < winStartMs || seg.startMs > winEndMs) continue
                    val sx = (((max(seg.startMs, winStartMs) - winStartMs).toFloat() / currentVisibleSpan) * w).coerceIn(0f, w)
                    val ex = (((min(seg.endMs, winEndMs) - winStartMs).toFloat() / currentVisibleSpan) * w).coerceIn(0f, w)
                    val bandCol = when {
                        !seg.include -> Color(0xFF090B10)
                        i % 2 == 0 -> TRACK_BAND_EVEN
                        else -> TRACK_BAND_ODD
                    }
                    drawRect(color = bandCol, topLeft = Offset(sx, 0f), size = Size(max(2f, ex - sx), h))
                }

                // Center axis line
                drawLine(color = Color(0x3394A3B8), start = Offset(0f, midY), end = Offset(w, midY), strokeWidth = 1f)

                // 3-Band RGB Peak + RMS dual-layer mirrored waveform
                val activeRich = windowBins
                if (activeRich.isNotEmpty()) {
                    val spanSrc = max(1000L, windowBinsEndMs - windowBinsStartMs).toDouble()
                    val nBins = activeRich.size
                    val bStart = (((winStartMs - windowBinsStartMs).toDouble() / spanSrc) * nBins).toInt().coerceIn(0, nBins - 1)
                    val bEnd = (((winEndMs - windowBinsStartMs).toDouble() / spanSrc) * nBins).toInt().coerceIn(bStart + 1, nBins)
                    val visCount = max(1, bEnd - bStart)
                    val stepW = w / visCount.toFloat()
                    val barW = max(1.4f, stepW - 0.6f)
                    for (j in 0 until visCount) {
                        val bIdx = (bStart + j).coerceIn(0, nBins - 1)
                        val wb = activeRich[bIdx]
                        val pk = wb.peak.coerceIn(0.03f, 1f)
                        val rm = wb.rms.coerceIn(0.02f, pk)
                        val halfPeak = max(2.2f, pk * maxHalfH)
                        val halfRms = max(1.5f, rm * maxHalfH)

                        // Blend 3 frequency bands: Low (Amber/Red), Mid (Emerald), High (Electric Blue)
                        val l = wb.low.coerceIn(0f, 1f)
                        val m = wb.mid.coerceIn(0f, 1f)
                        val hi = wb.high.coerceIn(0f, 1f)
                        val sum = (l + m + hi).coerceAtLeast(0.01f)
                        val r = ((l * 1.0f + m * 0.18f + hi * 0.30f) / sum).coerceIn(0.15f, 1f)
                        val g = ((l * 0.37f + m * 0.92f + hi * 0.66f) / sum).coerceIn(0.15f, 1f)
                        val b = ((l * 0.22f + m * 0.62f + hi * 1.0f) / sum).coerceIn(0.15f, 1f)
                        val binMs = windowBinsStartMs + ((bIdx + 0.5) / nBins.toDouble() * spanSrc).toLong()
                        val playedBoost = if (binMs <= now) 1.0f else 0.78f
                        val bandColor = Color(r, g, b, 1f)

                        // Outer Peak transient envelope
                        drawRoundRect(
                            color = bandColor.copy(alpha = 0.34f * playedBoost),
                            topLeft = Offset(j * stepW, midY - halfPeak),
                            size = Size(barW, halfPeak * 2f),
                            cornerRadius = CornerRadius(1.2f, 1.2f),
                        )
                        // Inner RMS sustained body
                        drawRoundRect(
                            color = bandColor.copy(alpha = 0.94f * playedBoost),
                            topLeft = Offset(j * stepW, midY - halfRms),
                            size = Size(barW, halfRms * 2f),
                            cornerRadius = CornerRadius(1.2f, 1.2f),
                        )
                    }
                } else if (energyBins.isNotEmpty()) {
                    val nBins = energyBins.size
                    val bStart = ((winStartMs.toDouble() / total.toDouble()) * nBins).toInt().coerceIn(0, nBins - 1)
                    val bEnd = ((winEndMs.toDouble() / total.toDouble()) * nBins).toInt().coerceIn(bStart + 1, nBins)
                    val visCount = max(1, bEnd - bStart)
                    val stepW = w / visCount.toFloat()
                    val barW = max(1.4f, stepW - 0.8f)
                    for (j in 0 until visCount) {
                        val bIdx = (bStart + j).coerceIn(0, nBins - 1)
                        val v = energyBins[bIdx].coerceIn(0.02f, 1f)
                        val halfBar = max(2f, v * maxHalfH)
                        val binMs = ((bIdx + 0.5) / nBins.toDouble() * total.toDouble()).toLong()
                        val col = when {
                            binMs <= now -> ChColors.Green.copy(alpha = 0.88f)
                            v >= 0.72f -> Color(0xFF38BDF8)
                            else -> Color(0xFF60A5FA).copy(alpha = 0.65f)
                        }
                        drawRoundRect(
                            color = col,
                            topLeft = Offset(j * stepW, midY - halfBar),
                            size = Size(barW, halfBar * 2f),
                            cornerRadius = CornerRadius(1.5f, 1.5f),
                        )
                    }
                }

                // Draggable amber cut markers
                for (i in 0 until segments.size - 1) {
                    val ems = segments[i].endMs
                    if (ems < winStartMs || ems > winEndMs) continue
                    val bx = ((ems - winStartMs).toFloat() / currentVisibleSpan) * w
                    drawLine(color = CUT_MARKER_AMBER, start = Offset(bx, 0f), end = Offset(bx, h), strokeWidth = 3f)
                    drawCircle(color = CUT_MARKER_AMBER, radius = 9f, center = Offset(bx, 11f))
                    drawCircle(color = Color(0xFF0B0E14), radius = 3.5f, center = Offset(bx, 11f))
                }

                // Playhead needle
                if (now in winStartMs..winEndMs) {
                    val px = ((now - winStartMs).toFloat() / currentVisibleSpan) * w
                    drawLine(color = Color.White, start = Offset(px, 0f), end = Offset(px, h), strokeWidth = 2.6f)
                    drawCircle(color = Color.White, radius = 5f, center = Offset(px, h - 6f))
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("●", fontSize = 9.sp, color = Color(0xFFFF5E3A))
                Text("Bass/Kick", fontSize = 9.sp, color = ChColors.Muted)
                Text("●", fontSize = 9.sp, color = Color(0xFF2CE59B))
                Text("Guitar/Vocal", fontSize = 9.sp, color = ChColors.Muted)
                Text("●", fontSize = 9.sp, color = Color(0xFF4EA8FF))
                Text("Hats/Lead", fontSize = 9.sp, color = ChColors.Muted)
                Spacer(Modifier.weight(1f))
                Text("Peak+RMS", fontSize = 9.sp, color = ChColors.Dim)
            }
        }
    }
}
