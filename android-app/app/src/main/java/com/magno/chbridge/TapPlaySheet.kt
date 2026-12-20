package com.magno.chbridge

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.supervisorScope
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private val TAP_FRET_COLORS = listOf(
    Color(0xFF22C55E), // 0: Green
    Color(0xFFEF4444), // 1: Red
    Color(0xFFEAB308), // 2: Yellow
    Color(0xFF3B82F6), // 3: Blue
    Color(0xFFF97316), // 4: Orange
)

private const val TAP_LOOKAHEAD_MS = 1650L
private const val PERFECT_MS = 65L
private const val GREAT_MS = 125L
private const val GOOD_MS = 180L
private const val MISS_AFTER_MS = 200L

private data class HitBurst(val lane: Int, val createdMs: Long, val color: Color)

private data class TapGameResult(
    val score: Long,
    val maxCombo: Int,
    val perfect: Int,
    val great: Int,
    val good: Int,
    val miss: Int,
    val totalNotes: Int,
) {
    val accuracy: Double
        get() {
            if (totalNotes <= 0) return 100.0
            val weighted = perfect * 1.0 + great * 0.75 + good * 0.45
            return (weighted / totalNotes.toDouble()) * 100.0
        }

    val grade: String
        get() = when {
            accuracy >= 98.0 && miss == 0 -> "S+"
            accuracy >= 93.0 -> "S"
            accuracy >= 85.0 -> "A"
            accuracy >= 75.0 -> "B"
            accuracy >= 60.0 -> "C"
            else -> "D"
        }
}

@Composable
fun TapPlayDialog(
    api: SunoApi,
    base: String,
    song: SunoSongRow,
    initialChart: PreviewChart? = null,
    initialDiff: String = "medium",
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current

    var chart by remember { mutableStateOf(initialChart) }
    var loading by remember { mutableStateOf(initialChart == null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var selectedDiff by remember { mutableStateOf(initialDiff) }
    var speed by remember { mutableFloatStateOf(1f) }

    var started by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    var countdown by remember { mutableIntStateOf(0) }
    var durationMs by remember { mutableLongStateOf(max(1000L, song.lengthMs)) }
    val playheadMs = remember { mutableLongStateOf(0L) }

    // Live gameplay state
    var score by remember { mutableLongStateOf(0L) }
    var combo by remember { mutableIntStateOf(0) }
    var maxCombo by remember { mutableIntStateOf(0) }
    var perfectCount by remember { mutableIntStateOf(0) }
    var greatCount by remember { mutableIntStateOf(0) }
    var goodCount by remember { mutableIntStateOf(0) }
    var missCount by remember { mutableIntStateOf(0) }
    var starEnergy by remember { mutableFloatStateOf(0f) } // 0..1
    var feverActive by remember { mutableStateOf(false) }
    var feverEndMs by remember { mutableLongStateOf(0L) }
    var lastJudgeText by remember { mutableStateOf("") }
    var lastJudgeColor by remember { mutableStateOf(ChColors.Cyan) }
    var lastJudgeTime by remember { mutableLongStateOf(0L) }

    val pressedLanes = remember { mutableStateListOf(false, false, false, false, false) }
    val hitNoteIndices = remember { mutableStateMapOf<Int, Boolean>() }
    val missedNoteIndices = remember { mutableStateMapOf<Int, Boolean>() }
    val bursts = remember { mutableStateListOf<HitBurst>() }

    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }

    DisposableEffect(Unit) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && player.duration > 0) {
                    durationMs = player.duration
                }
                if (state == Player.STATE_ENDED && started && !finished) {
                    finished = true
                    paused = false
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(song.folder, base) {
        if (chart == null) {
            loading = true
            loadError = null
            try {
                val loaded = supervisorScope { api.getChart(base, song.folder) }
                chart = loaded
                if (loaded.durationMs > 0) durationMs = loaded.durationMs
                val avail = loaded.parts["guitar"]?.keys ?: emptySet()
                if (selectedDiff !in avail) {
                    selectedDiff = listOf("medium", "easy", "hard", "expert").firstOrNull { it in avail } ?: "expert"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loadError = e.message ?: "Could not load chart"
            } finally {
                loading = false
            }
        }
        val mediaItem = MediaItem.fromUri(api.audioUrl(base, song.folder, 0))
        player.setMediaItem(mediaItem)
        player.prepare()
        player.playbackParameters = PlaybackParameters(speed)
    }

    val activeTrack = remember(chart, selectedDiff) {
        chart?.parts?.get("guitar")?.get(selectedDiff)
            ?: chart?.parts?.values?.firstOrNull()?.get(selectedDiff)
            ?: chart?.parts?.values?.firstOrNull()?.values?.firstOrNull()
    }
    val notes = activeTrack?.notes.orEmpty()

    fun resetGameState() {
        score = 0L
        combo = 0
        maxCombo = 0
        perfectCount = 0
        greatCount = 0
        goodCount = 0
        missCount = 0
        starEnergy = 0f
        feverActive = false
        feverEndMs = 0L
        lastJudgeText = ""
        hitNoteIndices.clear()
        missedNoteIndices.clear()
        bursts.clear()
        playheadMs.longValue = 0L
    }

    fun startSong() {
        resetGameState()
        finished = false
        paused = false
        started = true
        countdown = 3
    }

    LaunchedEffect(countdown, started) {
        if (started && countdown > 0) {
            delay(650L)
            countdown -= 1
            if (countdown == 0) {
                player.seekTo(0L)
                player.playbackParameters = PlaybackParameters(speed)
                player.play()
            }
        }
    }

    val multiplier = remember(combo, feverActive) {
        val baseMul = when {
            combo >= 30 -> 4
            combo >= 20 -> 3
            combo >= 10 -> 2
            else -> 1
        }
        if (feverActive) baseMul * 2 else baseMul
    }

    fun registerJudge(text: String, color: Color, pts: Int, nowMs: Long) {
        lastJudgeText = text
        lastJudgeColor = color
        lastJudgeTime = nowMs
        if (pts > 0) {
            combo += 1
            if (combo > maxCombo) maxCombo = combo
            score += (pts * multiplier).toLong()
            if (!feverActive) {
                starEnergy = (starEnergy + 0.045f).coerceAtMost(1f)
            }
        } else {
            combo = 0
        }
    }

    fun onLaneTap(lane: Int) {
        if (!started || paused || finished || countdown > 0) return
        val now = playheadMs.longValue
        var bestIdx = -1
        var bestDelta = Long.MAX_VALUE
        for (i in notes.indices) {
            if (hitNoteIndices[i] == true || missedNoteIndices[i] == true) continue
            val n = notes[i]
            val dt = n.ms - now
            if (dt > GOOD_MS) break
            if (dt < -GOOD_MS) continue
            val bit = 1 shl lane
            if ((n.mask and bit) == 0) continue
            val ad = abs(dt)
            if (ad < bestDelta) {
                bestDelta = ad
                bestIdx = i
            }
        }
        if (bestIdx >= 0) {
            hitNoteIndices[bestIdx] = true
            bursts.add(HitBurst(lane, now, TAP_FRET_COLORS[lane]))
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            when {
                bestDelta <= PERFECT_MS -> {
                    perfectCount += 1
                    registerJudge("PERFECT", ChColors.Cyan, 300, now)
                }
                bestDelta <= GREAT_MS -> {
                    greatCount += 1
                    registerJudge("GREAT", ChColors.Green, 200, now)
                }
                else -> {
                    goodCount += 1
                    registerJudge("GOOD", ChColors.Amber, 100, now)
                }
            }
        }
    }

    fun activateFever() {
        if (!feverActive && starEnergy >= 0.5f && started && !paused && !finished) {
            feverActive = true
            feverEndMs = playheadMs.longValue + (starEnergy * 10000f).toLong()
            starEnergy = 0f
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    // Smooth 60/120fps clock + miss detector + sustain tick + fever timer
    LaunchedEffect(started, paused, finished, countdown) {
        var lastSustainTick = 0L
        while (started && !paused && !finished && countdown == 0) {
            withFrameNanos {
                val now = player.currentPosition.coerceAtLeast(0L)
                playheadMs.longValue = now

                if (feverActive && now >= feverEndMs) {
                    feverActive = false
                }

                // Mark missed notes past hit window
                for (i in notes.indices) {
                    val n = notes[i]
                    if (n.ms > now) break
                    if (hitNoteIndices[i] == true || missedNoteIndices[i] == true) continue
                    if (now - n.ms > MISS_AFTER_MS) {
                        missedNoteIndices[i] = true
                        missCount += 1
                        registerJudge("MISS", ChColors.Red, 0, now)
                    }
                }

                // Gentle sustain hold points
                if (now - lastSustainTick >= 100L) {
                    lastSustainTick = now
                    var holdingAny = false
                    for (lane in 0..4) {
                        if (pressedLanes[lane]) { holdingAny = true; break }
                    }
                    if (holdingAny) {
                        for (i in notes.indices) {
                            if (hitNoteIndices[i] != true) continue
                            val n = notes[i]
                            if (n.durMs > 180L && now >= n.ms && now <= n.ms + n.durMs) {
                                val laneMatch = (0..4).any { l -> pressedLanes[l] && (n.mask and (1 shl l)) != 0 }
                                if (laneMatch) {
                                    score += (15 * multiplier).toLong()
                                    break
                                }
                            }
                        }
                    }
                }

                // Clean old bursts
                bursts.removeAll { now - it.createdMs > 320L }
            }
        }
    }

    val result = remember(finished, score, maxCombo, perfectCount, greatCount, goodCount, missCount, notes.size) {
        TapGameResult(score, maxCombo, perfectCount, greatCount, goodCount, missCount, notes.size)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        if (feverActive) listOf(Color(0xFF0A1B2E), Color(0xFF060910))
                        else listOf(Color(0xFF0B0F1A), Color(0xFF05070C))
                    )
                )
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            if (loading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(color = ChColors.Green)
                        Text("Loading chart...", color = ChColors.Muted, fontSize = 13.sp)
                    }
                }
            } else if (loadError != null) {
                Column(
                    Modifier.fillMaxSize().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = ChColors.Red, modifier = Modifier.size(40.dp))
                    Spacer(Modifier.height(10.dp))
                    Text(loadError.orEmpty(), color = Color.White, fontSize = 14.sp)
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onDismiss) { Text("Close") }
                }
            } else if (!started) {
                // Pre-game sleek Arcade Start Screen
                Column(
                    Modifier.fillMaxSize().padding(20.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        StatusDotPill("TAP MODE", ChColors.Green)
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.size(40.dp).clip(CircleShape).background(ChColors.SurfaceHigh),
                        ) { Icon(Icons.Rounded.Close, contentDescription = "Close", tint = ChColors.Text) }
                    }

                    Column(
                        Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        SongCoverThumbnail(api = api, base = base, song = song, size = 128.dp, cornerRadius = 24.dp)
                        Text(song.name, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, maxLines = 2)
                        Text(song.artist, fontSize = 14.sp, color = ChColors.Muted)

                        // Difficulty selector
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("easy" to "Easy", "medium" to "Med", "hard" to "Hard", "expert" to "Exp").forEach { (dk, lbl) ->
                                val sel = selectedDiff == dk
                                val cnt = chart?.parts?.get("guitar")?.get(dk)?.notes?.size ?: 0
                                val col = when (dk) {
                                    "easy" -> ChColors.Green
                                    "medium" -> Color(0xFFEAB308)
                                    "hard" -> Color(0xFFF97316)
                                    else -> ChColors.Red
                                }
                                Surface(
                                    color = if (sel) col.copy(alpha = 0.25f) else ChColors.Surface,
                                    border = BorderStroke(1.dp, if (sel) col else ChColors.Border),
                                    shape = RoundedCornerShape(12.dp),
                                    onClick = { selectedDiff = dk },
                                    modifier = Modifier.weight(1f).height(52.dp),
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                        Text(lbl, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (sel) col else ChColors.Text)
                                        Text("$cnt", fontSize = 10.sp, color = ChColors.Muted)
                                    }
                                }
                            }
                        }

                        // Speed selector
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(0.75f to "0.75× Practice", 1f to "1× Normal").forEach { (sp, lbl) ->
                                val sel = abs(speed - sp) < 0.01f
                                FilterChip(
                                    selected = sel,
                                    onClick = { speed = sp },
                                    label = { Text(lbl, fontSize = 12.sp, fontWeight = FontWeight.SemiBold) },
                                )
                            }
                        }

                        Text(
                            "Tap the 5 glowing lanes as gems hit the line.\nUse multiple fingers for chords!",
                            fontSize = 12.sp,
                            color = ChColors.Muted,
                        )
                    }

                    HeroGradientButton(
                        icon = Icons.Rounded.PlayArrow,
                        text = "PLAY",
                        colors = listOf(Color(0xFF22C55E), Color(0xFF06B6D4)),
                        contentColor = ChColors.GreenDark,
                        height = 60.dp,
                        onClick = { startSong() },
                    )
                }
            } else if (finished) {
                // Arcade Results Screen
                Column(
                    Modifier.fillMaxSize().padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp).clip(CircleShape).background(ChColors.SurfaceHigh)) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = ChColors.Text)
                        }
                    }

                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val gradeColor = when (result.grade) {
                            "S+", "S" -> Color(0xFFFACC15)
                            "A" -> ChColors.Green
                            "B" -> ChColors.Cyan
                            else -> ChColors.Muted
                        }
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(96.dp)
                                .clip(CircleShape)
                                .background(gradeColor.copy(alpha = 0.16f)),
                        ) {
                            Text(result.grade, fontSize = 44.sp, fontWeight = FontWeight.Black, color = gradeColor)
                        }
                        Text(song.name, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${"%,d".format(result.score)} pts", fontSize = 28.sp, fontWeight = FontWeight.Black, color = ChColors.Cyan)
                        Text("${"%.1f".format(result.accuracy)}% Accuracy  ·  Max Combo ${result.maxCombo}", fontSize = 13.sp, color = ChColors.Muted)

                        Surface(
                            color = ChColors.Surface,
                            border = BorderStroke(1.dp, ChColors.Border),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                                StatCol("PERFECT", result.perfect, ChColors.Cyan)
                                StatCol("GREAT", result.great, ChColors.Green)
                                StatCol("GOOD", result.good, ChColors.Amber)
                                StatCol("MISS", result.miss, ChColors.Red)
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        IconChipButton(
                            icon = Icons.Rounded.Replay,
                            text = "Play Again",
                            containerColor = ChColors.Green,
                            contentColor = ChColors.GreenDark,
                            modifier = Modifier.weight(1f).height(52.dp),
                            onClick = { startSong() },
                        )
                        IconChipButton(
                            icon = Icons.Rounded.Check,
                            text = "Done",
                            containerColor = ChColors.SurfaceHigh,
                            borderColor = ChColors.Border,
                            contentColor = ChColors.Text,
                            modifier = Modifier.weight(0.7f).height(52.dp),
                            onClick = onDismiss,
                        )
                    }
                }
            } else {
                // LIVE FULLSCREEN TAP TAP REVENGE GAMEPLAY
                val progress = (playheadMs.longValue.toFloat() / max(1000L, durationMs).toFloat()).coerceIn(0f, 1f)

                Box(Modifier.fillMaxSize()) {
                    // Full-screen interactive 5-lane highway Canvas
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(started, paused, finished) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val w = size.width.toFloat().coerceAtLeast(1f)
                                        val newPressed = BooleanArray(5)
                                        for (chg in event.changes) {
                                            if (chg.pressed) {
                                                val lane = ((chg.position.x / w) * 5f).toInt().coerceIn(0, 4)
                                                newPressed[lane] = true
                                                if (event.type == PointerEventType.Press && !chg.previousPressed) {
                                                    onLaneTap(lane)
                                                }
                                            }
                                        }
                                        for (l in 0..4) pressedLanes[l] = newPressed[l]
                                    }
                                }
                            }
                    ) {
                        val w = size.width
                        val h = size.height
                        val topY = h * 0.13f
                        val hitY = h * 0.80f
                        val topHalfW = w * 0.24f
                        val botHalfW = w * 0.49f
                        val cx = w * 0.5f
                        val now = playheadMs.longValue

                        fun laneX(frac: Float, yNorm: Float): Float {
                            val half = topHalfW + (botHalfW - topHalfW) * yNorm
                            return (cx - half) + (frac * 2f * half)
                        }

                        // Perspective highway surface
                        val deckPath = Path().apply {
                            moveTo(cx - topHalfW, topY)
                            lineTo(cx + topHalfW, topY)
                            lineTo(cx + botHalfW, h)
                            lineTo(cx - botHalfW, h)
                            close()
                        }
                        drawPath(
                            deckPath,
                            brush = Brush.verticalGradient(
                                if (feverActive) listOf(Color(0xFF0A243C), Color(0xFF103152), Color(0xFF0A1424))
                                else listOf(Color(0xFF0D1322), Color(0xFF131B2E), Color(0xFF0A0E18)),
                                startY = topY,
                                endY = h,
                            )
                        )

                        // Glowing outer rails
                        val railColor = if (feverActive) ChColors.Cyan else Color(0xFF334155)
                        drawLine(railColor, Offset(cx - topHalfW, topY), Offset(cx - botHalfW, h), strokeWidth = if (feverActive) 6f else 3f)
                        drawLine(railColor, Offset(cx + topHalfW, topY), Offset(cx + botHalfW, h), strokeWidth = if (feverActive) 6f else 3f)

                        // Pressed lane glow beams
                        for (l in 0..4) {
                            val lf = l / 5f
                            val rf = (l + 1) / 5f
                            if (pressedLanes[l]) {
                                val lp = Path().apply {
                                    moveTo(laneX(lf, 0.35f), topY + (hitY - topY) * 0.35f)
                                    lineTo(laneX(rf, 0.35f), topY + (hitY - topY) * 0.35f)
                                    lineTo(laneX(rf, 1.0f), hitY)
                                    lineTo(laneX(lf, 1.0f), hitY)
                                    close()
                                }
                                drawPath(lp, TAP_FRET_COLORS[l].copy(alpha = 0.22f))
                            }
                            if (l > 0) {
                                drawLine(
                                    Color.White.copy(alpha = 0.08f),
                                    Offset(laneX(lf, 0f), topY),
                                    Offset(laneX(lf, 1.18f), h),
                                    strokeWidth = 2f,
                                )
                            }
                        }

                        // Hit line & 5 big glowing touch receptors
                        drawLine(Color.White.copy(alpha = 0.25f), Offset(laneX(0f, 1f), hitY), Offset(laneX(1f, 1f), hitY), strokeWidth = 3f)
                        for (l in 0..4) {
                            val lx = laneX((l + 0.5f) / 5f, 1f)
                            val col = TAP_FRET_COLORS[l]
                            val pressed = pressedLanes[l]
                            val rx = (w * 0.075f) * (if (pressed) 1.08f else 1.0f)
                            val ry = rx * 0.42f
                            drawOval(
                                color = if (pressed) col.copy(alpha = 0.55f) else col.copy(alpha = 0.16f),
                                topLeft = Offset(lx - rx, hitY - ry),
                                size = Size(rx * 2f, ry * 2f),
                            )
                            drawOval(
                                color = if (pressed) Color.White else col,
                                topLeft = Offset(lx - rx, hitY - ry),
                                size = Size(rx * 2f, ry * 2f),
                                style = Stroke(width = if (pressed) 6f else 4f),
                            )
                        }

                        // Notes & sustains inside lookahead window
                        for (i in notes.indices) {
                            if (hitNoteIndices[i] == true && notes[i].durMs <= 180L) continue
                            val n = notes[i]
                            val dt = n.ms - now
                            if (dt > TAP_LOOKAHEAD_MS) break
                            if (dt + n.durMs < -MISS_AFTER_MS) continue

                            val tHead = (1f - (dt.toFloat() / TAP_LOOKAHEAD_MS.toFloat()))
                            val yNormHead = tHead * tHead // smooth perspective acceleration!
                            val yHead = topY + (hitY - topY) * yNormHead.coerceIn(0f, 1.25f)
                            val isSp = (n.flags and 4) != 0

                            for (l in 0..4) {
                                if ((n.mask and (1 shl l)) == 0) continue
                                val baseCol = if (isSp || feverActive) ChColors.Cyan else TAP_FRET_COLORS[l]
                                val frac = (l + 0.5f) / 5f

                                // Sustain tail
                                if (n.durMs > 180L) {
                                    val dtTail = (n.ms + n.durMs) - now
                                    val tTail = (1f - (dtTail.toFloat() / TAP_LOOKAHEAD_MS.toFloat())).coerceIn(0f, 1.05f)
                                    val yNormTail = tTail * tTail
                                    val yTail = topY + (hitY - topY) * yNormTail
                                    val yDrawHead = if (hitNoteIndices[i] == true) min(hitY, yHead) else yHead
                                    if (yDrawHead > yTail + 4f) {
                                        drawLine(
                                            color = baseCol.copy(alpha = 0.78f),
                                            start = Offset(laneX(frac, yNormTail), yTail),
                                            end = Offset(laneX(frac, yDrawHead.let { (it - topY) / max(1f, hitY - topY) }), yDrawHead),
                                            strokeWidth = (10f + 12f * yNormHead.coerceIn(0f, 1f)),
                                        )
                                    }
                                }

                                if (hitNoteIndices[i] == true) continue
                                val scale = 0.35f + 0.65f * yNormHead.coerceIn(0f, 1.15f)
                                val gx = laneX(frac, yNormHead.coerceIn(0f, 1.25f))
                                val rx = w * 0.072f * scale
                                val ry = rx * 0.42f
                                val alpha = if (dt < -110L) 0.45f else 1f
                                drawOval(Color.Black.copy(alpha = 0.55f * alpha), Offset(gx - rx * 1.1f, yHead - ry * 1.1f + 3f), Size(rx * 2.2f, ry * 2.2f))
                                drawOval(baseCol.copy(alpha = alpha), Offset(gx - rx, yHead - ry), Size(rx * 2f, ry * 2f))
                                drawOval(Color.White.copy(alpha = 0.75f * alpha), Offset(gx - rx * 0.55f, yHead - ry * 0.58f), Size(rx * 1.1f, ry * 0.7f))
                            }
                        }

                        // Expanding ring hit bursts
                        for (b in bursts) {
                            val age = ((now - b.createdMs).toFloat() / 300f).coerceIn(0f, 1f)
                            val lx = laneX((b.lane + 0.5f) / 5f, 1f)
                            val rad = w * (0.075f + 0.065f * age)
                            drawOval(
                                color = b.color.copy(alpha = (1f - age) * 0.85f),
                                topLeft = Offset(lx - rad, hitY - rad * 0.42f),
                                size = Size(rad * 2f, rad * 0.84f),
                                style = Stroke(width = 7f * (1f - age) + 1f),
                            )
                        }
                    }

                    // Top HUD (Score, Combo, Multiplier, Star Power, Pause)
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LinearProgressIndicator(
                            progress = { progress },
                            color = if (feverActive) ChColors.Cyan else ChColors.Green,
                            trackColor = Color.White.copy(alpha = 0.12f),
                            modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(999.dp)),
                        )
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Column {
                                Text("%,d".format(score), fontSize = 22.sp, fontWeight = FontWeight.Black, color = Color.White)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("${combo}x combo", fontSize = 11.sp, color = ChColors.Muted, fontWeight = FontWeight.SemiBold)
                                    Surface(
                                        color = (if (feverActive) ChColors.Cyan else ChColors.Purple).copy(alpha = 0.28f),
                                        shape = RoundedCornerShape(6.dp),
                                    ) {
                                        Text("${multiplier}×", fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, color = if (feverActive) ChColors.Cyan else ChColors.PurpleBright, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                // Fever / Star Power Trigger Pill
                                val canFever = !feverActive && starEnergy >= 0.5f
                                Surface(
                                    color = when {
                                        feverActive -> ChColors.Cyan
                                        canFever -> ChColors.Amber
                                        else -> ChColors.SurfaceHigh
                                    },
                                    shape = RoundedCornerShape(999.dp),
                                    onClick = { activateFever() },
                                ) {
                                    Row(Modifier.padding(horizontal = 9.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Icon(Icons.Rounded.Bolt, contentDescription = "Fever", tint = if (feverActive || canFever) ChColors.GreenDark else ChColors.Cyan, modifier = Modifier.size(15.dp))
                                        Text(
                                            if (feverActive) "FEVER!" else "${(starEnergy * 100).toInt()}%",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = if (feverActive || canFever) ChColors.GreenDark else ChColors.Cyan,
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        paused = !paused
                                        if (paused) player.pause() else if (countdown == 0) player.play()
                                    },
                                    modifier = Modifier.size(38.dp).clip(CircleShape).background(ChColors.SurfaceHigh),
                                ) {
                                    Icon(if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, contentDescription = "Pause", tint = Color.White)
                                }
                            }
                        }
                    }

                    // Floating Hit Judgement
                    if (lastJudgeText.isNotEmpty() && playheadMs.longValue - lastJudgeTime < 450L) {
                        Box(Modifier.fillMaxSize().padding(top = 240.dp), contentAlignment = Alignment.TopCenter) {
                            Text(
                                text = lastJudgeText,
                                fontSize = 26.sp,
                                fontWeight = FontWeight.Black,
                                color = lastJudgeColor,
                                letterSpacing = 1.5.sp,
                            )
                        }
                    }

                    // 3-2-1 Countdown overlay
                    if (countdown > 0) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = "$countdown",
                                fontSize = 96.sp,
                                fontWeight = FontWeight.Black,
                                color = ChColors.Green,
                            )
                        }
                    }

                    // Pause overlay
                    if (paused) {
                        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.65f)), contentAlignment = Alignment.Center) {
                            Surface(
                                color = ChColors.Surface,
                                border = BorderStroke(1.dp, ChColors.Border),
                                shape = RoundedCornerShape(22.dp),
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp),
                            ) {
                                Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("PAUSED", fontSize = 20.sp, fontWeight = FontWeight.Black, color = Color.White)
                                    Text(song.name, fontSize = 13.sp, color = ChColors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    HeroGradientButton(
                                        icon = Icons.Rounded.PlayArrow,
                                        text = "Resume",
                                        colors = listOf(ChColors.Green, Color(0xFF10B981)),
                                        contentColor = ChColors.GreenDark,
                                        height = 48.dp,
                                        onClick = { paused = false; if (countdown == 0) player.play() },
                                    )
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        IconChipButton(Icons.Rounded.Replay, "Restart", ChColors.SurfaceHigh, ChColors.Text, borderColor = ChColors.Border, modifier = Modifier.weight(1f)) { startSong() }
                                        IconChipButton(Icons.Rounded.Close, "Quit", ChColors.SurfaceHigh, ChColors.Red, borderColor = ChColors.Red.copy(alpha = 0.4f), modifier = Modifier.weight(1f)) { onDismiss() }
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
private fun StatCol(label: String, count: Int, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("$count", fontSize = 20.sp, fontWeight = FontWeight.Black, color = color)
        Text(label, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = ChColors.Muted, letterSpacing = 0.7.sp)
    }
}
