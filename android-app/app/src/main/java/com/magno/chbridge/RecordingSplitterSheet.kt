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
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max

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
                verticalArrangement = Arrangement.spacedBy(10.dp),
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
                            "${fmtRecordingTime(durationMs)} · ${segments.size} track(s) detected",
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

                // Energy Waveform & Draggable Cut Timeline Card
                RecordingWaveformTimeline(
                    energyBins = session.energyBins,
                    segments = segments,
                    durationMs = durationMs,
                    playheadMs = playheadMs,
                    onSeek = { targetMs ->
                        playheadMs.longValue = targetMs
                        player.seekTo(targetMs)
                    },
                    onMoveBoundary = { bIdx, newMs ->
                        segments = moveSegmentBoundary(segments, bIdx, newMs)
                    },
                )

                // Transport + Cut Controls Row
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                        modifier = Modifier.size(42.dp),
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            modifier = Modifier.size(24.dp),
                        )
                    }
                    Text(
                        "${fmtRecordingTime(playheadMs.longValue)} / ${fmtRecordingTime(durationMs)}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = ChColors.Text,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                    )
                    Surface(
                        color = CUT_MARKER_AMBER.copy(alpha = 0.22f),
                        border = BorderStroke(1.dp, CUT_MARKER_AMBER.copy(alpha = 0.65f)),
                        shape = RoundedCornerShape(10.dp),
                        onClick = {
                            segments = splitSegmentsAtMs(segments, playheadMs.longValue, durationMs)
                        },
                        modifier = Modifier.height(38.dp),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Rounded.ContentCut, contentDescription = "Split Here", tint = CUT_MARKER_AMBER, modifier = Modifier.size(15.dp))
                            Text("Split Here", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1)
                        }
                    }
                    Surface(
                        color = ChColors.SurfaceHigh,
                        border = BorderStroke(1.dp, ChColors.Border),
                        shape = RoundedCornerShape(10.dp),
                        onClick = { segments = session.initialSegments },
                        modifier = Modifier.height(38.dp),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Rounded.AutoFixHigh, contentDescription = "Auto Cuts", tint = ChColors.Cyan, modifier = Modifier.size(14.dp))
                            Text("Auto", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ChColors.Cyan, maxLines = 1)
                        }
                    }
                }

                // Shared Artist field
                OutlinedTextField(
                    value = artist,
                    onValueChange = { artist = it },
                    label = { Text("Shared Artist (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                // Scrollable Segment Cards
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(scrollState),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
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
                                        "${fmtRecordingTime(seg.startMs)} → ${fmtRecordingTime(seg.endMs)} (${fmtRecordingTime(segDur)})",
                                        fontSize = 11.5.sp,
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
                                    controls = controls,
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
}

@Composable
private fun RecordingWaveformTimeline(
    energyBins: List<Float>,
    segments: List<RecordingSegment>,
    durationMs: Long,
    playheadMs: State<Long>,
    onSeek: (Long) -> Unit,
    onMoveBoundary: (Int, Long) -> Unit,
) {
    val total = max(1000L, durationMs).toFloat()
    var widthPx by remember { mutableFloatStateOf(1f) }
    var dragBoundaryIdx by remember { mutableIntStateOf(-1) }
    val density = LocalDensity.current
    val grabThresholdPx = with(density) { 22.dp.toPx() }

    val currentSegments by rememberUpdatedState(segments)
    val currentOnSeek by rememberUpdatedState(onSeek)
    val currentOnMove by rememberUpdatedState(onMoveBoundary)

    Surface(
        color = Color(0xFF131824),
        border = BorderStroke(1.dp, ChColors.BorderSoft),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("AUDIO TIMELINE · DRAG AMBER CUTS", fontSize = 9.5.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.7.sp, color = ChColors.Muted)
                Text("${segments.count { it.include }} active", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = CUT_MARKER_AMBER)
            }
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(92.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0C1018))
                    .pointerInput(total) {
                        detectTapGestures { offset ->
                            val frac = (offset.x / max(1f, widthPx)).coerceIn(0f, 1f)
                            currentOnSeek((frac * total).toLong())
                        }
                    }
                    .pointerInput(total) {
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                val segs = currentSegments
                                var bestIdx = -1
                                var bestDist = Float.MAX_VALUE
                                for (i in 0 until segs.size - 1) {
                                    val bx = (segs[i].endMs.toFloat() / total).coerceIn(0f, 1f) * max(1f, widthPx)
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
                            val targetMs = (frac * total).toLong()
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
                val nowFrac = (playheadMs.value.toFloat() / total).coerceIn(0f, 1f)

                // Track bands
                for (i in segments.indices) {
                    val seg = segments[i]
                    val sx = (seg.startMs.toFloat() / total).coerceIn(0f, 1f) * w
                    val ex = (seg.endMs.toFloat() / total).coerceIn(0f, 1f) * w
                    val bandCol = when {
                        !seg.include -> Color(0xFF0A0C12)
                        i % 2 == 0 -> TRACK_BAND_EVEN
                        else -> TRACK_BAND_ODD
                    }
                    drawRect(color = bandCol, topLeft = Offset(sx, 0f), size = Size(max(2f, ex - sx), h))
                }

                // Energy waveform bars
                if (energyBins.isNotEmpty()) {
                    val stepW = w / energyBins.size.toFloat()
                    val barW = max(1.5f, stepW - 1.2f)
                    for (i in energyBins.indices) {
                        val v = energyBins[i].coerceIn(0.04f, 1f)
                        val barH = max(3f, v * (h - 22f))
                        val frac = i.toFloat() / energyBins.size.toFloat()
                        val col = if (frac <= nowFrac) ChColors.Green.copy(alpha = 0.85f) else ChColors.Cyan.copy(alpha = 0.72f)
                        drawRoundRect(
                            color = col,
                            topLeft = Offset(i * stepW, h - barH - 6f),
                            size = Size(barW, barH),
                            cornerRadius = CornerRadius(2f, 2f),
                        )
                    }
                }

                // Draggable amber cut markers
                for (i in 0 until segments.size - 1) {
                    val bx = (segments[i].endMs.toFloat() / total).coerceIn(0f, 1f) * w
                    drawLine(color = CUT_MARKER_AMBER, start = Offset(bx, 0f), end = Offset(bx, h), strokeWidth = 3f)
                    drawCircle(color = CUT_MARKER_AMBER, radius = 9f, center = Offset(bx, 11f))
                    drawCircle(color = Color(0xFF0B0E14), radius = 3.5f, center = Offset(bx, 11f))
                }

                // Playhead needle
                val px = nowFrac * w
                drawLine(color = Color.White, start = Offset(px, 0f), end = Offset(px, h), strokeWidth = 2.6f)
                drawCircle(color = Color.White, radius = 5f, center = Offset(px, h - 6f))
            }
            Text(
                "Tap waveform to seek · Tap Split Here to add a track cut · Drag amber handles to adjust",
                fontSize = 9.sp,
                color = ChColors.Dim,
            )
        }
    }
}
