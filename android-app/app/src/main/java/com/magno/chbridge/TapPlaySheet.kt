package com.magno.chbridge

import android.content.Context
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private val TAP_FRET_COLORS = listOf(
    Color(0xFF22E568), // 0: Neon Green
    Color(0xFFFF3B5C), // 1: Neon Crimson
    Color(0xFFFFD426), // 2: Neon Gold
    Color(0xFF2BA8FF), // 3: Neon Sky Blue
    Color(0xFFFF8A24), // 4: Neon Orange
)

private val TAP_FRET_DEEP = listOf(
    Color(0xFF0A4723),
    Color(0xFF520D1B),
    Color(0xFF524006),
    Color(0xFF0B355C),
    Color(0xFF592905),
)

private const val PERFECT_MS = 65L
private const val GREAT_MS = 125L
private const val GOOD_MS = 185L
private const val MISS_AFTER_MS = 205L
private const val FLAG_STAR_POWER = 4
private const val FLAG_HOPO = 1
private const val FLAG_TAP = 2

private data class ScrollPreset(val id: String, val label: String, val lookaheadMs: Long)

private val SCROLL_PRESETS = listOf(
    ScrollPreset("chill", "Chill", 1950L),
    ScrollPreset("normal", "Normal", 1500L),
    ScrollPreset("fast", "Fast", 1150L),
    ScrollPreset("turbo", "Turbo", 880L),
)

private data class HitBurst(
    val lane: Int,
    val createdMs: Long,
    val color: Color,
    val intense: Boolean,
)

private data class SparkParticle(
    val lane: Int,
    val createdMs: Long,
    val angleRad: Float,
    val speedPx: Float,
    val radiusPx: Float,
    val color: Color,
)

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

    val isFullCombo: Boolean
        get() = totalNotes > 0 && miss == 0 && (perfect + great + good) >= totalNotes
}

private fun tapNoteLowerBound(notes: List<PreviewNote>, minEndMs: Long): Int {
    var lo = 0
    var hi = notes.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (notes[mid].ms + notes[mid].durMs < minEndMs) lo = mid + 1 else hi = mid
    }
    return lo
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
    val prefs = remember { context.getSharedPreferences("tap_mode_prefs", Context.MODE_PRIVATE) }

    var chart by remember { mutableStateOf(initialChart) }
    var loading by remember { mutableStateOf(initialChart == null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var selectedDiff by remember { mutableStateOf(initialDiff) }
    var speed by remember { mutableFloatStateOf(prefs.getFloat("audio_speed", 1f).coerceIn(0.75f, 1f)) }
    var scrollPresetId by remember { mutableStateOf(prefs.getString("scroll_preset", "normal") ?: "normal") }
    var offsetMs by remember { mutableIntStateOf(prefs.getInt("audio_offset_ms", 0).coerceIn(-150, 150)) }

    val activeScroll = remember(scrollPresetId) {
        SCROLL_PRESETS.firstOrNull { it.id == scrollPresetId } ?: SCROLL_PRESETS[1]
    }
    val lookaheadMs = activeScroll.lookaheadMs

    val bestScoreKey = "best_${song.folder}_$selectedDiff"
    val bestGradeKey = "grade_${song.folder}_$selectedDiff"
    var bestScore by remember(bestScoreKey) { mutableLongStateOf(prefs.getLong(bestScoreKey, 0L)) }
    var bestGrade by remember(bestGradeKey) { mutableStateOf(prefs.getString(bestGradeKey, "") ?: "") }
    var isNewBest by remember { mutableStateOf(false) }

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
    var feverDurationMs by remember { mutableLongStateOf(1L) }

    var lastJudgeText by remember { mutableStateOf("") }
    var lastJudgeSub by remember { mutableStateOf("") }
    var lastJudgeColor by remember { mutableStateOf(ChColors.Cyan) }
    var lastJudgeTime by remember { mutableLongStateOf(0L) }
    var lastMissFlashMs by remember { mutableLongStateOf(-10_000L) }
    var lastHitPulseMs by remember { mutableLongStateOf(-10_000L) }
    var activeSectionName by remember { mutableStateOf("") }
    var activeSectionTime by remember { mutableLongStateOf(-10_000L) }

    val pressedLanes = remember { mutableStateListOf(false, false, false, false, false) }
    val laneFlashMs = remember { mutableStateListOf(-10_000L, -10_000L, -10_000L, -10_000L, -10_000L) }
    val activeSustainLanes = remember { mutableStateListOf(false, false, false, false, false) }
    val hitNoteIndices = remember { mutableStateMapOf<Int, Boolean>() }
    val missedNoteIndices = remember { mutableStateMapOf<Int, Boolean>() }
    val bursts = remember { mutableStateListOf<HitBurst>() }
    val sparks = remember { mutableStateListOf<SparkParticle>() }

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
    val bars = chart?.bars.orEmpty()
    val sections = chart?.sections.orEmpty()

    fun savePrefs() {
        prefs.edit()
            .putFloat("audio_speed", speed)
            .putString("scroll_preset", scrollPresetId)
            .putInt("audio_offset_ms", offsetMs)
            .apply()
    }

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
        feverDurationMs = 1L
        lastJudgeText = ""
        lastJudgeSub = ""
        lastMissFlashMs = -10_000L
        lastHitPulseMs = -10_000L
        activeSectionName = ""
        activeSectionTime = -10_000L
        isNewBest = false
        for (l in 0..4) {
            pressedLanes[l] = false
            laneFlashMs[l] = -10_000L
            activeSustainLanes[l] = false
        }
        hitNoteIndices.clear()
        missedNoteIndices.clear()
        bursts.clear()
        sparks.clear()
        playheadMs.longValue = 0L
    }

    fun startSong() {
        savePrefs()
        resetGameState()
        finished = false
        paused = false
        started = true
        countdown = 3
    }

    LaunchedEffect(countdown, started) {
        if (started && countdown > 0) {
            delay(560L)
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

    val liveAccuracy = remember(perfectCount, greatCount, goodCount, missCount) {
        val judged = perfectCount + greatCount + goodCount + missCount
        if (judged <= 0) 100.0
        else ((perfectCount * 1.0 + greatCount * 0.75 + goodCount * 0.45) / judged.toDouble()) * 100.0
    }

    fun emitHitSparks(lane: Int, nowMs: Long, color: Color, count: Int) {
        val basePhase = ((nowMs + lane * 37L) % 360L) * 0.01745f
        for (k in 0 until count) {
            val angle = basePhase + (k.toFloat() / count.toFloat()) * 6.28318f
            val spd = 160f + ((k * 73 + lane * 29) % 140).toFloat()
            val rad = 4.5f + ((k * 17) % 5).toFloat()
            val c = if (k % 3 == 0) Color.White else color
            sparks.add(SparkParticle(lane, nowMs, angle, spd, rad, c))
        }
    }

    fun registerJudge(text: String, sub: String, color: Color, pts: Int, nowMs: Long, isSpBonus: Boolean = false) {
        lastJudgeText = text
        lastJudgeSub = sub
        lastJudgeColor = color
        lastJudgeTime = nowMs
        if (pts > 0) {
            combo += 1
            if (combo > maxCombo) maxCombo = combo
            score += (pts * multiplier).toLong()
            lastHitPulseMs = nowMs
            if (!feverActive) {
                val gain = if (isSpBonus) 0.095f else 0.042f
                starEnergy = (starEnergy + gain).coerceAtMost(1f)
            }
        } else {
            combo = 0
            lastMissFlashMs = nowMs
        }
    }

    fun onLaneTap(lane: Int) {
        if (!started || paused || finished || countdown > 0) return
        val now = playheadMs.longValue
        var bestIdx = -1
        var bestSignedDt = 0L
        var bestAbsDt = Long.MAX_VALUE
        val startIdx = tapNoteLowerBound(notes, now - GOOD_MS)
        val bit = 1 shl lane
        for (i in startIdx until notes.size) {
            val n = notes[i]
            val dt = n.ms - now
            if (dt > GOOD_MS) break
            if (hitNoteIndices[i] == true || missedNoteIndices[i] == true) continue
            if (dt < -GOOD_MS) continue
            if ((n.mask and bit) == 0) continue
            val ad = abs(dt)
            if (ad < bestAbsDt) {
                bestAbsDt = ad
                bestSignedDt = dt
                bestIdx = i
            }
        }
        if (bestIdx >= 0) {
            val note = notes[bestIdx]
            val isSp = (note.flags and FLAG_STAR_POWER) != 0
            val burstCol = if (isSp || feverActive) ChColors.Cyan else TAP_FRET_COLORS[lane]
            hitNoteIndices[bestIdx] = true
            laneFlashMs[lane] = now
            bursts.add(HitBurst(lane, now, burstCol, intense = bestAbsDt <= PERFECT_MS))
            emitHitSparks(lane, now, burstCol, if (bestAbsDt <= PERFECT_MS) 9 else 5)
            view.performHapticFeedback(
                if (bestAbsDt <= PERFECT_MS) HapticFeedbackConstants.CLOCK_TICK
                else HapticFeedbackConstants.KEYBOARD_TAP
            )
            val timingSub = when {
                bestAbsDt <= 32L -> ""
                bestSignedDt > 0L -> "EARLY"
                else -> "LATE"
            }
            when {
                bestAbsDt <= PERFECT_MS -> {
                    perfectCount += 1
                    registerJudge("PERFECT", timingSub, Color(0xFF38F2FF), 300, now, isSp)
                }
                bestAbsDt <= GREAT_MS -> {
                    greatCount += 1
                    registerJudge("GREAT", timingSub, ChColors.Green, 200, now, isSp)
                }
                else -> {
                    goodCount += 1
                    registerJudge("GOOD", timingSub, Color(0xFFFACC15), 100, now, isSp)
                }
            }
        } else {
            // Subtle tactile tap feedback even on empty tap
            laneFlashMs[lane] = now
        }
    }

    fun activateFever() {
        if (!feverActive && starEnergy >= 0.5f && started && !paused && !finished) {
            val dur = (starEnergy * 11000f).toLong().coerceAtLeast(5000L)
            feverActive = true
            feverDurationMs = dur
            feverEndMs = playheadMs.longValue + dur
            starEnergy = 0f
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            for (l in 0..4) {
                emitHitSparks(l, playheadMs.longValue, ChColors.Cyan, 5)
            }
        }
    }

    // Persist personal best on song finish
    val result = remember(finished, score, maxCombo, perfectCount, greatCount, goodCount, missCount, notes.size) {
        TapGameResult(score, maxCombo, perfectCount, greatCount, goodCount, missCount, notes.size)
    }
    LaunchedEffect(finished) {
        if (finished && result.score > bestScore && speed >= 0.99f) {
            isNewBest = true
            bestScore = result.score
            bestGrade = result.grade
            prefs.edit()
                .putLong(bestScoreKey, result.score)
                .putString(bestGradeKey, result.grade)
                .apply()
        }
    }

    // Smooth 60/120fps clock + binary-search miss detector + sustain hold scoring + section banner
    LaunchedEffect(started, paused, finished, countdown, offsetMs) {
        var lastSustainTick = 0L
        var lastSectionIdx = -1
        while (started && !paused && !finished && countdown == 0) {
            withFrameNanos {
                val now = (player.currentPosition + offsetMs).coerceAtLeast(0L)
                playheadMs.longValue = now

                if (feverActive && now >= feverEndMs) {
                    feverActive = false
                }

                // Section banner trigger
                if (sections.isNotEmpty()) {
                    var curSecIdx = -1
                    for (si in sections.indices) {
                        if (sections[si].ms <= now) curSecIdx = si else break
                    }
                    if (curSecIdx >= 0 && curSecIdx != lastSectionIdx) {
                        lastSectionIdx = curSecIdx
                        activeSectionName = sections[curSecIdx].name.uppercase()
                        activeSectionTime = now
                    }
                }

                // Miss detector (binary-search window)
                val missStart = tapNoteLowerBound(notes, now - MISS_AFTER_MS - 300L)
                for (i in missStart until notes.size) {
                    val n = notes[i]
                    if (n.ms > now) break
                    if (hitNoteIndices[i] == true || missedNoteIndices[i] == true) continue
                    if (now - n.ms > MISS_AFTER_MS) {
                        missedNoteIndices[i] = true
                        missCount += 1
                        registerJudge("MISS", "", ChColors.Red, 0, now)
                    }
                }

                // Active sustain hold detection & scoring
                for (l in 0..4) activeSustainLanes[l] = false
                val susStart = tapNoteLowerBound(notes, now - 40L)
                var holdingSustain = false
                for (i in susStart until notes.size) {
                    val n = notes[i]
                    if (n.ms > now) break
                    if (hitNoteIndices[i] != true) continue
                    if (n.durMs > 180L && now >= n.ms && now <= n.ms + n.durMs) {
                        for (l in 0..4) {
                            if (pressedLanes[l] && (n.mask and (1 shl l)) != 0) {
                                activeSustainLanes[l] = true
                                holdingSustain = true
                            }
                        }
                    }
                }
                if (holdingSustain && now - lastSustainTick >= 85L) {
                    lastSustainTick = now
                    score += (18 * multiplier).toLong()
                    if (!feverActive) starEnergy = (starEnergy + 0.008f).coerceAtMost(1f)
                }

                bursts.removeAll { now - it.createdMs > 340L }
                sparks.removeAll { now - it.createdMs > 380L }
            }
        }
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
                        if (feverActive) listOf(Color(0xFF071B30), Color(0xFF0B2542), Color(0xFF050810))
                        else listOf(Color(0xFF0A0D18), Color(0xFF101325), Color(0xFF05070D))
                    )
                )
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            when {
                loading -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(color = ChColors.Green)
                            Text("Loading chart...", color = ChColors.Muted, fontSize = 13.sp)
                        }
                    }
                }

                loadError != null -> {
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
                }

                !started -> {
                    // Polished Pre-Game Arcade Screen
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            StatusDotPill("TAP ARCADE", if (bestGrade.isNotEmpty()) ChColors.Amber else ChColors.Green)
                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier.size(40.dp).clip(CircleShape).background(ChColors.SurfaceHigh),
                            ) { Icon(Icons.Rounded.Close, contentDescription = "Close", tint = ChColors.Text) }
                        }

                        Column(
                            Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SongCoverThumbnail(api = api, base = base, song = song, size = 116.dp, cornerRadius = 24.dp)
                            Text(song.name, fontSize = 23.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, maxLines = 2)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(song.artist, fontSize = 13.sp, color = ChColors.Muted)
                                if (bestScore > 0L) {
                                    Surface(
                                        color = ChColors.Amber.copy(alpha = 0.16f),
                                        shape = RoundedCornerShape(999.dp),
                                        border = BorderStroke(1.dp, ChColors.Amber.copy(alpha = 0.45f)),
                                    ) {
                                        Text(
                                            "BEST $bestGrade · ${"%,d".format(bestScore)}",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = ChColors.Amber,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        )
                                    }
                                }
                            }

                            // Difficulty selector
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("easy" to "Easy", "medium" to "Med", "hard" to "Hard", "expert" to "Exp").forEach { (dk, lbl) ->
                                    val sel = selectedDiff == dk
                                    val cnt = chart?.parts?.get("guitar")?.get(dk)?.notes?.size ?: 0
                                    val col = when (dk) {
                                        "easy" -> ChColors.Green
                                        "medium" -> Color(0xFFFFD426)
                                        "hard" -> Color(0xFFFF8A24)
                                        else -> ChColors.Red
                                    }
                                    Surface(
                                        color = if (sel) col.copy(alpha = 0.24f) else ChColors.Surface,
                                        border = BorderStroke(1.2.dp, if (sel) col else ChColors.Border),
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

                            // Compact Settings Card: Scroll Speed + Practice + Sync Offset
                            Surface(
                                color = ChColors.Surface.copy(alpha = 0.85f),
                                border = BorderStroke(1.dp, ChColors.BorderSoft),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("NOTE SPEED", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = ChColors.Muted, letterSpacing = 0.8.sp)
                                        Text(activeScroll.label, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = ChColors.Cyan)
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        SCROLL_PRESETS.forEach { sp ->
                                            val sel = scrollPresetId == sp.id
                                            Surface(
                                                color = if (sel) ChColors.Cyan.copy(alpha = 0.22f) else ChColors.SurfaceHigh,
                                                border = BorderStroke(1.dp, if (sel) ChColors.Cyan else ChColors.Border),
                                                shape = RoundedCornerShape(10.dp),
                                                onClick = { scrollPresetId = sp.id; savePrefs() },
                                                modifier = Modifier.weight(1f).height(34.dp),
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Text(sp.label, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = if (sel) ChColors.Cyan else ChColors.Text)
                                                }
                                            }
                                        }
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            listOf(0.75f to "0.75×", 1f to "1×").forEach { (sp, lbl) ->
                                                val sel = abs(speed - sp) < 0.01f
                                                Surface(
                                                    color = if (sel) ChColors.Purple.copy(alpha = 0.3f) else ChColors.SurfaceHigh,
                                                    border = BorderStroke(1.dp, if (sel) ChColors.PurpleBright else ChColors.Border),
                                                    shape = RoundedCornerShape(8.dp),
                                                    onClick = { speed = sp; savePrefs() },
                                                ) {
                                                    Text(lbl, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = if (sel) Color.White else ChColors.Muted, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                                                }
                                            }
                                        }
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text("SYNC", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = ChColors.Muted)
                                            Surface(
                                                color = ChColors.SurfaceHigh,
                                                shape = CircleShape,
                                                onClick = { offsetMs = (offsetMs - 10).coerceAtLeast(-150); savePrefs() },
                                                modifier = Modifier.size(28.dp),
                                            ) { Box(contentAlignment = Alignment.Center) { Text("−", color = Color.White, fontWeight = FontWeight.Bold) } }
                                            Text(
                                                "${if (offsetMs > 0) "+" else ""}${offsetMs}ms",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = if (offsetMs == 0) ChColors.Muted else ChColors.Cyan,
                                                modifier = Modifier.widthIn(min = 42.dp),
                                            )
                                            Surface(
                                                color = ChColors.SurfaceHigh,
                                                shape = CircleShape,
                                                onClick = { offsetMs = (offsetMs + 10).coerceAtMost(150); savePrefs() },
                                                modifier = Modifier.size(28.dp),
                                            ) { Box(contentAlignment = Alignment.Center) { Text("+", color = Color.White, fontWeight = FontWeight.Bold) } }
                                        }
                                    }
                                }
                            }
                        }

                        HeroGradientButton(
                            icon = Icons.Rounded.PlayArrow,
                            text = "PLAY",
                            colors = listOf(Color(0xFF22E568), Color(0xFF06B6D4)),
                            contentColor = ChColors.GreenDark,
                            height = 60.dp,
                            onClick = { startSong() },
                        )
                    }
                }

                finished -> {
                    // Arcade Results Screen
                    Column(
                        Modifier.fillMaxSize().padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            if (result.isFullCombo) {
                                StatusDotPill("FULL COMBO", ChColors.Cyan)
                            } else if (isNewBest) {
                                StatusDotPill("NEW BEST!", ChColors.Amber)
                            } else {
                                Spacer(Modifier.width(1.dp))
                            }
                            IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp).clip(CircleShape).background(ChColors.SurfaceHigh)) {
                                Icon(Icons.Rounded.Close, contentDescription = "Close", tint = ChColors.Text)
                            }
                        }

                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            val gradeColor = when (result.grade) {
                                "S+", "S" -> Color(0xFFFFD426)
                                "A" -> ChColors.Green
                                "B" -> ChColors.Cyan
                                else -> ChColors.Muted
                            }
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(106.dp)
                                    .clip(CircleShape)
                                    .background(
                                        Brush.radialGradient(
                                            listOf(gradeColor.copy(alpha = 0.28f), gradeColor.copy(alpha = 0.06f))
                                        )
                                    ),
                            ) {
                                Text(result.grade, fontSize = 48.sp, fontWeight = FontWeight.Black, color = gradeColor)
                            }
                            Text(song.name, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${"%,d".format(result.score)} pts", fontSize = 30.sp, fontWeight = FontWeight.Black, color = ChColors.Cyan)
                            Text("${"%.1f".format(result.accuracy)}% Accuracy  ·  Max Combo ${result.maxCombo}", fontSize = 13.sp, color = ChColors.Muted)

                            Surface(
                                color = ChColors.Surface,
                                border = BorderStroke(1.dp, ChColors.Border),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                                    StatCol("PERFECT", result.perfect, Color(0xFF38F2FF))
                                    StatCol("GREAT", result.great, ChColors.Green)
                                    StatCol("GOOD", result.good, Color(0xFFFACC15))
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
                }

                else -> {
                    // ================================================================
                    // LIVE MODERN TAP TAP REVENGE GAMEPLAY
                    // ================================================================
                    val nowLive = playheadMs.longValue
                    val progress = (nowLive.toFloat() / max(1000L, durationMs).toFloat()).coerceIn(0f, 1f)
                    val feverFrac = if (feverActive) {
                        ((feverEndMs - nowLive).toFloat() / max(1L, feverDurationMs).toFloat()).coerceIn(0f, 1f)
                    } else starEnergy

                    Box(Modifier.fillMaxSize()) {
                        // Full-screen interactive 3D neon highway Canvas
                        Canvas(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(started, paused, finished, lookaheadMs) {
                                    awaitPointerEventScope {
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val w = size.width.toFloat().coerceAtLeast(1f)
                                            val newPressed = BooleanArray(5)
                                            for (chg in event.changes) {
                                                if (chg.pressed) {
                                                    val lane = ((chg.position.x / w) * 5f).toInt().coerceIn(0, 4)
                                                    newPressed[lane] = true
                                                    if (!chg.previousPressed) {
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
                            val topY = h * 0.145f
                            val hitY = h * 0.785f
                            val topHalfW = w * 0.165f
                            val botHalfW = w * 0.485f
                            val cx = w * 0.5f
                            val now = playheadMs.longValue
                            val deckH = hitY - topY

                            fun laneX(frac: Float, yNorm: Float): Float {
                                val half = topHalfW + (botHalfW - topHalfW) * yNorm
                                return (cx - half) + (frac * 2f * half)
                            }
                            fun yForNorm(yNorm: Float): Float = topY + deckH * yNorm
                            fun normForMs(ms: Long): Float {
                                val t = 1f - ((ms - now).toFloat() / lookaheadMs.toFloat())
                                return t * t // quadratic perspective rush
                            }

                            // Beat pulse glow from active bar grid
                            var beatPulse = 0f
                            for (b in bars) {
                                val diff = abs(now - b.ms)
                                if (diff < 180L) {
                                    beatPulse = max(beatPulse, 1f - (diff / 180f))
                                    break
                                }
                            }
                            val hitPulseAge = now - lastHitPulseMs
                            val hitPulse = if (hitPulseAge in 0L..180L) 1f - (hitPulseAge / 180f) else 0f

                            // Atmospheric horizon halo (full-screen, zero hard seam)
                            drawRect(
                                brush = Brush.radialGradient(
                                    colors = listOf(
                                        (if (feverActive) ChColors.Cyan else ChColors.PurpleBright).copy(alpha = 0.14f + 0.08f * beatPulse),
                                        Color.Transparent,
                                    ),
                                    center = Offset(cx, topY + deckH * 0.14f),
                                    radius = w * 0.85f,
                                ),
                                topLeft = Offset.Zero,
                                size = Size(w, h),
                            )

                            // Perspective deck surface
                            val deckPath = Path().apply {
                                moveTo(cx - topHalfW, topY)
                                lineTo(cx + topHalfW, topY)
                                lineTo(laneX(1f, 1.32f), h)
                                lineTo(laneX(0f, 1.32f), h)
                                close()
                            }
                            drawPath(
                                deckPath,
                                brush = Brush.verticalGradient(
                                    if (feverActive) listOf(Color(0xFF0A243E), Color(0xFF0E355A), Color(0xFF071321))
                                    else listOf(Color(0xFF0D1120), Color(0xFF141B30), Color(0xFF080B14)),
                                    startY = topY,
                                    endY = h,
                                )
                            )

                            // Subtle scrolling beat/bar lines
                            for (bar in bars) {
                                val dt = bar.ms - now
                                if (dt > lookaheadMs) break
                                if (dt < -180L) continue
                                val yn = normForMs(bar.ms).coerceIn(0f, 1.25f)
                                val y = yForNorm(yn)
                                drawLine(
                                    color = (if (feverActive) ChColors.Cyan else Color.White).copy(alpha = 0.08f + 0.08f * yn),
                                    start = Offset(laneX(0f, yn), y),
                                    end = Offset(laneX(1f, yn), y),
                                    strokeWidth = 2f + 1.5f * yn,
                                )
                            }

                            // Glowing outer neon rails (pulse on beat & fever)
                            val railColor = if (feverActive) ChColors.Cyan else Color(0xFF6366F1)
                            val railAlpha = if (feverActive) 0.85f else (0.38f + 0.25f * beatPulse + 0.22f * hitPulse)
                            val railGlowW = if (feverActive) 16f else (10f + 6f * hitPulse)
                            drawLine(railColor.copy(alpha = railAlpha * 0.35f), Offset(cx - topHalfW, topY), Offset(laneX(0f, 1.32f), h), strokeWidth = railGlowW)
                            drawLine(railColor.copy(alpha = railAlpha * 0.35f), Offset(cx + topHalfW, topY), Offset(laneX(1f, 1.32f), h), strokeWidth = railGlowW)
                            drawLine(railColor.copy(alpha = railAlpha), Offset(cx - topHalfW, topY), Offset(laneX(0f, 1.32f), h), strokeWidth = if (feverActive) 5f else 3f)
                            drawLine(railColor.copy(alpha = railAlpha), Offset(cx + topHalfW, topY), Offset(laneX(1f, 1.32f), h), strokeWidth = if (feverActive) 5f else 3f)

                            // Lane dividers + subtle laser tap beams + thumb pad zone
                            for (l in 0..4) {
                                val lf = l / 5f
                                val rf = (l + 1) / 5f
                                val col = if (feverActive) ChColors.Cyan else TAP_FRET_COLORS[l]
                                val flashAge = now - laneFlashMs[l]
                                val flashAmt = if (flashAge in 0L..220L) 1f - (flashAge / 220f) else 0f
                                val beamAlpha = max(if (pressedLanes[l]) 0.26f else 0f, flashAmt * 0.34f)
                                if (beamAlpha > 0.01f) {
                                    val lp = Path().apply {
                                        moveTo(laneX(lf, 0.10f), yForNorm(0.10f))
                                        lineTo(laneX(rf, 0.10f), yForNorm(0.10f))
                                        lineTo(laneX(rf, 1.0f), hitY)
                                        lineTo(laneX(lf, 1.0f), hitY)
                                        close()
                                    }
                                    drawPath(
                                        lp,
                                        brush = Brush.verticalGradient(
                                            listOf(Color.Transparent, col.copy(alpha = beamAlpha)),
                                            startY = yForNorm(0.10f),
                                            endY = hitY,
                                        )
                                    )
                                }
                                // Lower thumb pad tint so fingers know exact lane zones
                                val padPath = Path().apply {
                                    moveTo(laneX(lf, 1.0f), hitY)
                                    lineTo(laneX(rf, 1.0f), hitY)
                                    lineTo(laneX(rf, 1.32f), h)
                                    lineTo(laneX(lf, 1.32f), h)
                                    close()
                                }
                                drawPath(
                                    padPath,
                                    color = if (pressedLanes[l]) col.copy(alpha = 0.20f) else TAP_FRET_DEEP[l].copy(alpha = 0.28f),
                                )
                                if (l > 0) {
                                    drawLine(
                                        Color.White.copy(alpha = 0.09f),
                                        Offset(laneX(lf, 0f), topY),
                                        Offset(laneX(lf, 1.32f), h),
                                        strokeWidth = 2f,
                                    )
                                }
                            }

                            // Glowing receptor rail & 3D beveled touch rings
                            drawLine(
                                color = (if (feverActive) ChColors.Cyan else Color.White).copy(alpha = 0.26f + 0.18f * hitPulse),
                                start = Offset(laneX(0f, 1f), hitY),
                                end = Offset(laneX(1f, 1f), hitY),
                                strokeWidth = 3.5f,
                            )
                            for (l in 0..4) {
                                val lx = laneX((l + 0.5f) / 5f, 1f)
                                val col = if (feverActive) ChColors.Cyan else TAP_FRET_COLORS[l]
                                val pressed = pressedLanes[l]
                                val holdingSus = activeSustainLanes[l]
                                val rx = (w * 0.074f) * (if (pressed || holdingSus) 1.08f else 1.0f)
                                val ry = rx * 0.42f

                                if (pressed || holdingSus) {
                                    drawOval(
                                        color = col.copy(alpha = if (holdingSus) 0.50f else 0.30f),
                                        topLeft = Offset(lx - rx * 1.45f, hitY - ry * 1.6f),
                                        size = Size(rx * 2.9f, ry * 3.2f),
                                    )
                                }
                                drawOval(
                                    color = if (pressed) col.copy(alpha = 0.52f) else col.copy(alpha = 0.14f),
                                    topLeft = Offset(lx - rx, hitY - ry),
                                    size = Size(rx * 2f, ry * 2f),
                                )
                                drawOval(
                                    color = if (pressed || holdingSus) Color.White else col.copy(alpha = 0.92f),
                                    topLeft = Offset(lx - rx, hitY - ry),
                                    size = Size(rx * 2f, ry * 2f),
                                    style = Stroke(width = if (pressed) 6f else 4f),
                                )
                                // Inner subtle ring for arcade depth
                                drawOval(
                                    color = col.copy(alpha = if (pressed) 0.85f else 0.35f),
                                    topLeft = Offset(lx - rx * 0.62f, hitY - ry * 0.58f),
                                    size = Size(rx * 1.24f, ry * 1.16f),
                                    style = Stroke(width = 2f),
                                )
                            }

                            // Binary-searched Notes, Chord Bridges & 3D Sustain Ribbons
                            val startIdx = tapNoteLowerBound(notes, now - MISS_AFTER_MS)
                            for (i in startIdx until notes.size) {
                                val n = notes[i]
                                val dt = n.ms - now
                                if (dt > lookaheadMs) break
                                val alreadyHit = hitNoteIndices[i] == true
                                if (alreadyHit && n.durMs <= 180L) continue
                                if (dt + n.durMs < -MISS_AFTER_MS) continue

                                val yNormRaw = normForMs(n.ms)
                                val yNormHead = yNormRaw.coerceIn(0f, 1.26f)
                                val yHead = yForNorm(yNormHead)
                                val isSp = (n.flags and FLAG_STAR_POWER) != 0
                                val isHopo = (n.flags and FLAG_HOPO) != 0
                                val isTap = (n.flags and FLAG_TAP) != 0
                                val alpha = if (!alreadyHit && dt < -115L) 0.42f else 1f
                                val activeFrets = (0..4).filter { (n.mask and (1 shl it)) != 0 }

                                // 3D Perspective Sustain Ribbons
                                if (n.durMs > 180L) {
                                    val dtTail = (n.ms + n.durMs) - now
                                    val tTail = (1f - (dtTail.toFloat() / lookaheadMs.toFloat())).coerceIn(0f, 1.08f)
                                    val yNormTail = tTail * tTail
                                    val yTail = yForNorm(yNormTail)
                                    val clampedHeadNorm = if (alreadyHit && yHead > hitY) 1f else yNormHead
                                    val yDrawHead = yForNorm(clampedHeadNorm)
                                    if (yDrawHead > yTail + 4f) {
                                        for (l in activeFrets) {
                                            val col = if (isSp || feverActive) ChColors.Cyan else TAP_FRET_COLORS[l]
                                            val frac = (l + 0.5f) / 5f
                                            val xTail = laneX(frac, yNormTail)
                                            val xHead = laneX(frac, clampedHeadNorm)
                                            val hwTail = (w * 0.015f) * (0.4f + 0.6f * yNormTail)
                                            val hwHead = (w * 0.015f) * (0.4f + 0.6f * clampedHeadNorm)
                                            val holdingThis = alreadyHit && pressedLanes[l] && now >= n.ms && now <= n.ms + n.durMs
                                            val ribbonPath = Path().apply {
                                                moveTo(xTail - hwTail, yTail)
                                                lineTo(xTail + hwTail, yTail)
                                                lineTo(xHead + hwHead, yDrawHead)
                                                lineTo(xHead - hwHead, yDrawHead)
                                                close()
                                            }
                                            drawPath(ribbonPath, col.copy(alpha = if (holdingThis) 0.92f else 0.58f))
                                            // Bright inner core stripe
                                            drawLine(
                                                Color.White.copy(alpha = if (holdingThis) 0.85f else 0.42f),
                                                Offset(xTail, yTail),
                                                Offset(xHead, yDrawHead),
                                                strokeWidth = max(2f, hwHead * 0.55f),
                                                cap = StrokeCap.Round,
                                            )
                                            if (holdingThis) {
                                                val pulse = 0.85f + 0.25f * sin(now * 0.03f)
                                                drawCircle(Color.White.copy(alpha = 0.9f), radius = 14f * pulse, center = Offset(xHead, hitY))
                                                drawCircle(col.copy(alpha = 0.45f), radius = 26f * pulse, center = Offset(xHead, hitY))
                                            }
                                        }
                                    }
                                }

                                if (alreadyHit) continue

                                // Horizontal Neon Chord Bridge
                                if (activeFrets.size >= 2) {
                                    val xL = laneX((activeFrets.first() + 0.5f) / 5f, yNormHead)
                                    val xR = laneX((activeFrets.last() + 0.5f) / 5f, yNormHead)
                                    drawLine(
                                        color = (if (isSp || feverActive) ChColors.Cyan else Color.White).copy(alpha = 0.65f * alpha),
                                        start = Offset(xL, yHead),
                                        end = Offset(xR, yHead),
                                        strokeWidth = 4f + 5f * yNormHead.coerceIn(0f, 1f),
                                        cap = StrokeCap.Round,
                                    )
                                }

                                // 3D Glassy Arcade Gems
                                val scale = 0.34f + 0.66f * yNormHead.coerceIn(0f, 1.15f)
                                val rx = w * 0.072f * scale
                                val ry = rx * 0.43f
                                for (l in activeFrets) {
                                    val baseCol = if (isSp || feverActive) ChColors.Cyan else TAP_FRET_COLORS[l]
                                    val gx = laneX((l + 0.5f) / 5f, yNormHead)

                                    // Outer neon glow
                                    drawOval(
                                        baseCol.copy(alpha = (if (isSp) 0.42f else 0.22f) * alpha),
                                        Offset(gx - rx * 1.28f, yHead - ry * 1.38f),
                                        Size(rx * 2.56f, ry * 2.76f),
                                    )
                                    // Drop shadow / 3D skirt
                                    drawOval(
                                        Color.Black.copy(alpha = 0.68f * alpha),
                                        Offset(gx - rx * 1.03f, yHead - ry * 0.85f + 4f * scale),
                                        Size(rx * 2.06f, ry * 2.0f),
                                    )
                                    // Main vibrant body
                                    drawOval(
                                        baseCol.copy(alpha = alpha),
                                        Offset(gx - rx, yHead - ry),
                                        Size(rx * 2f, ry * 2f),
                                    )
                                    // Crisp bevel rim
                                    drawOval(
                                        Color.White.copy(alpha = 0.45f * alpha),
                                        Offset(gx - rx * 0.86f, yHead - ry * 0.82f),
                                        Size(rx * 1.72f, ry * 1.64f),
                                        style = Stroke(width = 2.2f * scale),
                                    )
                                    // Inner cap (HOPO bright white, Tap cyan ring, Strum glassy highlight)
                                    when {
                                        isTap -> {
                                            drawOval(Color(0xFF0A0F1A).copy(alpha = alpha), Offset(gx - rx * 0.55f, yHead - ry * 0.56f), Size(rx * 1.1f, ry * 1.12f))
                                            drawOval(ChColors.Cyan.copy(alpha = alpha), Offset(gx - rx * 0.68f, yHead - ry * 0.68f), Size(rx * 1.36f, ry * 1.36f), style = Stroke(width = 2.6f))
                                        }
                                        isHopo -> {
                                            drawOval(Color.White.copy(alpha = 0.94f * alpha), Offset(gx - rx * 0.54f, yHead - ry * 0.56f), Size(rx * 1.08f, ry * 1.12f))
                                        }
                                        else -> {
                                            drawOval(Color.White.copy(alpha = 0.78f * alpha), Offset(gx - rx * 0.48f, yHead - ry * 0.58f), Size(rx * 0.96f, ry * 0.62f))
                                        }
                                    }
                                }
                            }

                            // Expanding hit shockwave rings
                            for (b in bursts) {
                                val age = ((now - b.createdMs).toFloat() / 320f).coerceIn(0f, 1f)
                                val lx = laneX((b.lane + 0.5f) / 5f, 1f)
                                val rad = w * (0.075f + (if (b.intense) 0.095f else 0.068f) * age)
                                drawOval(
                                    color = b.color.copy(alpha = (1f - age) * (if (b.intense) 0.95f else 0.78f)),
                                    topLeft = Offset(lx - rad, hitY - rad * 0.42f),
                                    size = Size(rad * 2f, rad * 0.84f),
                                    style = Stroke(width = (if (b.intense) 9f else 6f) * (1f - age) + 1f),
                                )
                            }

                            // Neon flying spark particles
                            for (sp in sparks) {
                                val age = ((now - sp.createdMs).toFloat() / 360f).coerceIn(0f, 1f)
                                val dist = sp.speedPx * age * (1f - 0.35f * age)
                                val lx = laneX((sp.lane + 0.5f) / 5f, 1f)
                                val px = lx + cos(sp.angleRad) * dist
                                val py = hitY + sin(sp.angleRad) * dist * 0.72f
                                drawCircle(
                                    color = sp.color.copy(alpha = 1f - age),
                                    radius = sp.radiusPx * (1f - age * 0.55f),
                                    center = Offset(px, py),
                                )
                            }

                            // Horizon fade gradient clipped cleanly to deck trapezoid so notes emerge smoothly
                            val fadeEndY = topY + deckH * 0.22f
                            val fadeEndNorm = 0.22f
                            val horizonFadePath = Path().apply {
                                moveTo(cx - topHalfW - 6f, topY - 2f)
                                lineTo(cx + topHalfW + 6f, topY - 2f)
                                lineTo(laneX(1f, fadeEndNorm) + 6f, fadeEndY)
                                lineTo(laneX(0f, fadeEndNorm) - 6f, fadeEndY)
                                close()
                            }
                            drawPath(
                                path = horizonFadePath,
                                brush = Brush.verticalGradient(
                                    listOf(
                                        if (feverActive) Color(0xFF071B30) else Color(0xFF0A0D18),
                                        Color.Transparent,
                                    ),
                                    startY = topY,
                                    endY = fadeEndY,
                                ),
                            )

                            // Subtle red edge vignette flash on MISS
                            val missAge = now - lastMissFlashMs
                            if (missAge in 0L..260L) {
                                val ma = (1f - missAge / 260f) * 0.22f
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        listOf(ChColors.Red.copy(alpha = ma), Color.Transparent, ChColors.Red.copy(alpha = ma)),
                                    ),
                                    size = Size(w, h),
                                )
                            }
                        }

                        // Diegetic Top HUD: Progress w/ section markers, Score, Accuracy, Fever Gauge, Pause
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            // Sleek progress bar
                            Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(999.dp)).background(Color.White.copy(alpha = 0.12f))) {
                                Box(
                                    Modifier
                                        .fillMaxHeight()
                                        .fillMaxWidth(progress)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(
                                            Brush.horizontalGradient(
                                                if (feverActive) listOf(ChColors.Cyan, Color.White)
                                                else listOf(ChColors.Green, ChColors.Cyan)
                                            )
                                        )
                                )
                            }

                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        "%,d".format(score),
                                        fontSize = 24.sp,
                                        fontWeight = FontWeight.Black,
                                        color = Color.White,
                                        letterSpacing = 0.5.sp,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Surface(
                                            color = (if (feverActive) ChColors.Cyan else ChColors.Purple).copy(alpha = 0.28f),
                                            shape = RoundedCornerShape(6.dp),
                                        ) {
                                            Text(
                                                "${multiplier}×",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.ExtraBold,
                                                color = if (feverActive) ChColors.Cyan else ChColors.PurpleBright,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                            )
                                        }
                                        Text(
                                            "${"%.1f".format(liveAccuracy)}%",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = ChColors.Muted,
                                        )
                                    }
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    val canFever = !feverActive && starEnergy >= 0.5f
                                    Surface(
                                        color = when {
                                            feverActive -> ChColors.Cyan
                                            canFever -> ChColors.Amber
                                            else -> ChColors.SurfaceHigh.copy(alpha = 0.9f)
                                        },
                                        border = BorderStroke(
                                            1.dp,
                                            when {
                                                feverActive -> Color.White
                                                canFever -> Color.White.copy(alpha = 0.7f)
                                                else -> ChColors.Border
                                            }
                                        ),
                                        shape = RoundedCornerShape(999.dp),
                                        onClick = { activateFever() },
                                    ) {
                                        Row(
                                            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        ) {
                                            Icon(
                                                Icons.Rounded.Bolt,
                                                contentDescription = "Fever",
                                                tint = if (feverActive || canFever) ChColors.GreenDark else ChColors.Cyan,
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Text(
                                                when {
                                                    feverActive -> "FEVER!"
                                                    canFever -> "TAP!"
                                                    else -> "${(feverFrac * 100).toInt()}%"
                                                },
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
                                        modifier = Modifier.size(38.dp).clip(CircleShape).background(ChColors.SurfaceHigh.copy(alpha = 0.9f)),
                                    ) {
                                        Icon(if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, contentDescription = "Pause", tint = Color.White)
                                    }
                                }
                            }
                        }

                        // Subtle translucent center-highway Combo counter (Beatstar/Tap Tap modern style)
                        if (combo >= 5 && countdown == 0) {
                            Box(
                                Modifier.fillMaxSize().padding(bottom = 170.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(
                                        "$combo",
                                        fontSize = 54.sp,
                                        fontWeight = FontWeight.Black,
                                        color = (if (feverActive) ChColors.Cyan else Color.White).copy(alpha = 0.24f),
                                    )
                                    Text(
                                        "COMBO",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        letterSpacing = 2.sp,
                                        color = (if (feverActive) ChColors.Cyan else ChColors.Muted).copy(alpha = 0.32f),
                                    )
                                }
                            }
                        }

                        // Floating Section Pill (e.g. CHORUS / SOLO)
                        val secAge = nowLive - activeSectionTime
                        if (activeSectionName.isNotEmpty() && secAge in 0L..2100L && countdown == 0) {
                            Box(
                                Modifier.fillMaxWidth().padding(top = 106.dp),
                                contentAlignment = Alignment.TopCenter,
                            ) {
                                Surface(
                                    color = ChColors.Purple.copy(alpha = 0.26f),
                                    border = BorderStroke(1.dp, ChColors.PurpleBright.copy(alpha = 0.55f)),
                                    shape = RoundedCornerShape(999.dp),
                                ) {
                                    Text(
                                        activeSectionName.take(18),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        letterSpacing = 1.2.sp,
                                        color = Color.White,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }

                        // Floating Hit Judgement positioned right above the hit line (eye-line!)
                        if (lastJudgeText.isNotEmpty() && nowLive - lastJudgeTime in 0L..420L) {
                            Box(
                                Modifier.fillMaxSize().padding(bottom = 265.dp),
                                contentAlignment = Alignment.BottomCenter,
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(
                                        text = lastJudgeText,
                                        fontSize = 28.sp,
                                        fontWeight = FontWeight.Black,
                                        color = lastJudgeColor,
                                        letterSpacing = 1.5.sp,
                                    )
                                    if (lastJudgeSub.isNotEmpty()) {
                                        Text(
                                            text = lastJudgeSub,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = Color.White.copy(alpha = 0.72f),
                                            letterSpacing = 1.2.sp,
                                        )
                                    }
                                }
                            }
                        }

                        // 3-2-1 Countdown overlay
                        if (countdown > 0) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    text = "$countdown",
                                    fontSize = 104.sp,
                                    fontWeight = FontWeight.Black,
                                    color = ChColors.Green,
                                )
                            }
                        }

                        // Pause overlay with quick Sync Offset tweak
                        if (paused) {
                            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.68f)), contentAlignment = Alignment.Center) {
                                Surface(
                                    color = ChColors.Surface,
                                    border = BorderStroke(1.dp, ChColors.Border),
                                    shape = RoundedCornerShape(22.dp),
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp),
                                ) {
                                    Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Text("PAUSED", fontSize = 20.sp, fontWeight = FontWeight.Black, color = Color.White)
                                        Text(song.name, fontSize = 13.sp, color = ChColors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)

                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                            Text("AUDIO SYNC", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = ChColors.Muted)
                                            Surface(
                                                color = ChColors.SurfaceHigh,
                                                shape = CircleShape,
                                                onClick = { offsetMs = (offsetMs - 10).coerceAtLeast(-150); savePrefs() },
                                                modifier = Modifier.size(30.dp),
                                            ) { Box(contentAlignment = Alignment.Center) { Text("−", color = Color.White, fontWeight = FontWeight.Bold) } }
                                            Text(
                                                "${if (offsetMs > 0) "+" else ""}${offsetMs}ms",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = ChColors.Cyan,
                                            )
                                            Surface(
                                                color = ChColors.SurfaceHigh,
                                                shape = CircleShape,
                                                onClick = { offsetMs = (offsetMs + 10).coerceAtMost(150); savePrefs() },
                                                modifier = Modifier.size(30.dp),
                                            ) { Box(contentAlignment = Alignment.Center) { Text("+", color = Color.White, fontWeight = FontWeight.Bold) } }
                                        }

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
}

@Composable
private fun StatCol(label: String, count: Int, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("$count", fontSize = 20.sp, fontWeight = FontWeight.Black, color = color)
        Text(label, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = ChColors.Muted, letterSpacing = 0.7.sp)
    }
}
