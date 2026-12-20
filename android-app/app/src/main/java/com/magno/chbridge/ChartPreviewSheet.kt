package com.magno.chbridge

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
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
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private val FRET_COLORS = listOf(
    Color(0xFF22C55E), // 0: Green
    Color(0xFFEF4444), // 1: Red
    Color(0xFFEAB308), // 2: Yellow
    Color(0xFF3B82F6), // 3: Blue
    Color(0xFFF97316), // 4: Orange
)
private val DRUM_LANE_COLORS = listOf(
    Color(0xFFEF4444), // Red snare/tom
    Color(0xFFEAB308), // Yellow hi-hat/tom
    Color(0xFF3B82F6), // Blue ride/tom
    Color(0xFF22C55E), // Green crash/floor tom
)
private val STAR_POWER_CYAN = Color(0xFF38BDF8)
private val KICK_GOLD = Color(0xFFF59E0B)
private val INPAINT_PURPLE = Color(0xFF7C5CFF)

private const val FLAG_HOPO = 1
private const val FLAG_TAP = 2
private const val FLAG_STAR_POWER = 4
private const val FLAG_CYMBAL_YELLOW = 8
private const val FLAG_CYMBAL_BLUE = 16
private const val FLAG_CYMBAL_GREEN = 32
private const val DRUM_DOUBLE_KICK_BIT = 32

private const val LOOKAHEAD_MS = 1800L
private const val PAST_TAIL_MS = 170L

private fun fmtTime(ms: Long): String {
    val sec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    return "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"
}

private const val LOCAL_AFTER_TAKE_ID = "__local_after__"

private fun computeLocalTakeDiff(
    before: PreviewChart,
    after: PreviewChart,
    part: String,
    diff: String,
    regionMs: Pair<Long, Long>?,
    durationMs: Long,
): TakeDiff {
    fun stats(chart: PreviewChart): IntArray {
        val notes = chart.parts[part]?.get(diff)?.notes.orEmpty()
        var count = 0
        var chords = 0
        var hopos = 0
        var taps = 0
        val lo = regionMs?.first ?: Long.MIN_VALUE
        val hi = regionMs?.second ?: Long.MAX_VALUE
        for (n in notes) {
            if (n.ms < lo || n.ms > hi) continue
            count += 1
            if (Integer.bitCount(n.mask and 0x1F) >= 2) chords += 1
            if ((n.flags and FLAG_HOPO) != 0) hopos += 1
            if ((n.flags and FLAG_TAP) != 0) taps += 1
        }
        return intArrayOf(count, chords, hopos, taps)
    }
    val b = stats(before)
    val a = stats(after)
    val spanSec = if (regionMs != null && regionMs.second > regionMs.first) {
        (regionMs.second - regionMs.first).toDouble() / 1000.0
    } else {
        max(1000L, durationMs).toDouble() / 1000.0
    }
    val dNotes = a[0] - b[0]
    val dNps = dNotes.toDouble() / max(0.5, spanSec)
    return TakeDiff(
        deltaNotes = dNotes,
        deltaNps = dNps,
        deltaChords = a[1] - b[1],
        deltaHopos = a[2] - b[2],
        deltaTaps = a[3] - b[3],
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChartPreviewDialog(
    api: SunoApi,
    base: String,
    song: SunoSongRow,
    modelsStatus: ModelsStatus,
    onDismiss: () -> Unit,
    onSongUpdated: () -> Unit,
    pcLabel: String = "PC",
    fallbackBase: String = "",
    fallbackLabel: String = "",
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var activeBase by remember(base) { mutableStateOf(base) }
    var fallbackNotice by remember { mutableStateOf<String?>(null) }

    // Live chart (Take A) and optional Draft chart (Take B) for instant A/B compare
    var liveChart by remember { mutableStateOf<PreviewChart?>(null) }
    var liveReport by remember { mutableStateOf<SongReport?>(null) }
    var draftTake by remember { mutableStateOf<TakeInfo?>(null) }
    var draftChart by remember { mutableStateOf<PreviewChart?>(null) }
    var draftReport by remember { mutableStateOf<SongReport?>(null) }
    var viewingDraft by remember { mutableStateOf(false) }

    var activeTakeId by remember { mutableStateOf("") }
    var takes by remember { mutableStateOf<List<TakeInfo>>(emptyList()) }
    var serverSupportsDrafts by remember { mutableStateOf(true) }
    val scrollState = rememberScrollState()
    var coverBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var reloadNonce by remember { mutableIntStateOf(0) }

    var selectedPart by remember { mutableStateOf("guitar") }
    var selectedDiff by remember { mutableStateOf("expert") }
    var playbackSpeed by remember { mutableFloatStateOf(1f) }
    var isPlaying by remember { mutableStateOf(false) }
    var durationMs by remember { mutableLongStateOf(max(1000L, song.lengthMs)) }
    val playheadMs = remember { mutableLongStateOf(0L) }

    // Loop range state
    var loopEnabled by remember { mutableStateOf(false) }
    var loopStartMs by remember { mutableLongStateOf(0L) }
    var loopEndMs by remember { mutableLongStateOf(0L) }

    // 3 clean bottom studio tabs: "listen" | "redo" | "song"
    var studioTab by remember { mutableStateOf("listen") }
    var sectionFineTuneOpen by remember { mutableStateOf(false) }

    // Redo Section state
    var inpaintStartBar by remember { mutableIntStateOf(1) }
    var inpaintEndBar by remember { mutableIntStateOf(4) }
    var inpaintAllDiffs by remember { mutableStateOf(false) }
    var redoControls by remember { mutableStateOf(ChartStyleControls()) }
    var lastRedoWasFull by remember { mutableStateOf(false) }

    // Full Song Re-roll state
    var rerollControls by remember { mutableStateOf(ChartStyleControls()) }

    // Job & background sync state
    var jobRunning by remember { mutableStateOf(false) }
    var jobPct by remember { mutableIntStateOf(0) }
    var jobMsg by remember { mutableStateOf<String?>(null) }
    var jobError by remember { mutableStateOf(false) }
    var bgSyncBadge by remember { mutableStateOf<String?>(null) }
    var playGameOpen by remember { mutableStateOf(false) }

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

    DisposableEffect(Unit) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && player.duration > 0) {
                    durationMs = player.duration
                }
                if (state == Player.STATE_ENDED) {
                    if (loopEnabled && loopEndMs > loopStartMs) {
                        player.seekTo(loopStartMs)
                        player.play()
                    } else {
                        isPlaying = false
                    }
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    suspend fun refreshTakes(targetBase: String) {
        val res = api.listTakes(targetBase, song.folder)
        serverSupportsDrafts = res.supported
        if (res.supported) {
            activeTakeId = res.activeTakeId
            takes = res.takes
        }
    }

    suspend fun loadDraftTake(targetBase: String, info: TakeInfo) {
        try {
            jobError = false
            jobMsg = "Loading ${info.label} for A/B compare..."
            val (dc, dr) = supervisorScope {
                val cDef = async { api.getChart(targetBase, song.folder, takeId = info.id) }
                val rDef = async { runCatching { api.getReport(targetBase, song.folder, takeId = info.id) }.getOrNull() }
                cDef.await() to rDef.await()
            }
            draftTake = info
            draftChart = dc
            draftReport = dr
            viewingDraft = true
            jobMsg = null
            info.regionMs?.let { (rs, re) ->
                if (re > rs) {
                    loopStartMs = max(0L, rs - 900L)
                    loopEndMs = re
                    loopEnabled = true
                    playheadMs.longValue = loopStartMs
                    player.seekTo(loopStartMs)
                }
            }
            scrollState.animateScrollTo(0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            jobError = true
            jobMsg = "Could not load take: ${e.message ?: "error"}"
        }
    }

    LaunchedEffect(song.folder, reloadNonce) {
        loading = true
        loadError = null
        fallbackNotice = null
        try {
            var targetBase = activeBase
            val loadedChart: PreviewChart = try {
                supervisorScope { api.getChart(targetBase, song.folder) }
            } catch (e: CancellationException) {
                throw e
            } catch (firstErr: Exception) {
                val msg = firstErr.message ?: ""
                val canFallback = msg.contains("HTTP 404") &&
                    fallbackBase.isNotBlank() &&
                    !fallbackBase.contains("<YOUR_") &&
                    fallbackBase != targetBase
                if (canFallback) {
                    val fbChart = supervisorScope { api.getChart(fallbackBase, song.folder) }
                    targetBase = fallbackBase
                    activeBase = fallbackBase
                    fallbackNotice = "Previewing via $fallbackLabel ($pcLabel server needs update)"
                    fbChart
                } else {
                    throw firstErr
                }
            }

            val (r, img, tkRes) = supervisorScope {
                val rDef = async { runCatching { api.getReport(targetBase, song.folder) }.getOrNull() }
                val imgDef = async { runCatching { api.fetchCoverBitmap(targetBase, song.folder) }.getOrNull() }
                val tkDef = async { runCatching { api.listTakes(targetBase, song.folder) }.getOrNull() }
                Triple(rDef.await(), imgDef.await(), tkDef.await())
            }
            liveChart = loadedChart
            liveReport = r
            coverBitmap = img
            tkRes?.let { res ->
                serverSupportsDrafts = res.supported
                if (res.supported) {
                    activeTakeId = res.activeTakeId
                    takes = res.takes
                }
            }
            if (loadedChart.durationMs > 0) durationMs = loadedChart.durationMs
            if (selectedPart !in loadedChart.availableParts || selectedPart == "vocals") {
                selectedPart = loadedChart.availableParts.firstOrNull { it != "vocals" } ?: "guitar"
            }
            val availDiffs = loadedChart.parts[selectedPart]?.keys ?: emptySet()
            if (selectedDiff !in availDiffs) {
                selectedDiff = listOf("expert", "hard", "medium", "easy").firstOrNull { it in availDiffs } ?: "expert"
            }
            r?.chartMetaControls?.let { rerollControls = it.copy(randomSeed = true, fixedSeed = "") }
            if (reloadNonce == 0) {
                val maxBar = loadedChart.bars.lastOrNull()?.bar ?: 4
                val firstSec = loadedChart.sections.firstOrNull()
                if (firstSec != null) {
                    inpaintStartBar = firstSec.startBar.coerceIn(1, maxBar)
                    inpaintEndBar = firstSec.endBar.coerceIn(inpaintStartBar, maxBar)
                } else {
                    inpaintStartBar = 1
                    inpaintEndBar = min(4, maxBar)
                }
            }
            if (reloadNonce == 0) {
                val mediaItem = MediaItem.fromUri(api.audioUrl(targetBase, song.folder, reloadNonce))
                player.setMediaItem(mediaItem)
                player.prepare()
                player.playbackParameters = PlaybackParameters(playbackSpeed)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "Could not load preview"
            loadError = if (msg.contains("HTTP 404")) {
                "Preview endpoints not found on $pcLabel (HTTP 404). Update this PC's Suno2CH server, or switch 'Convert on' to Desktop."
            } else {
                msg
            }
        } finally {
            loading = false
        }
    }

    // Smooth 60/120fps playhead sync + automatic section looping
    LaunchedEffect(isPlaying, loopEnabled, loopStartMs, loopEndMs) {
        while (isPlaying) {
            withFrameNanos {
                val pos = player.currentPosition.coerceAtLeast(0L)
                if (loopEnabled && loopEndMs > loopStartMs + 250L && pos >= loopEndMs) {
                    player.seekTo(loopStartMs)
                    playheadMs.longValue = loopStartMs
                } else {
                    playheadMs.longValue = pos
                }
            }
        }
    }

    val showingDraft = viewingDraft && draftChart != null
    val displayedChart = if (showingDraft) draftChart else liveChart
    val displayedReport = if (showingDraft) (draftReport ?: liveReport) else liveReport

    val activeTrack = displayedChart?.parts?.get(selectedPart)?.get(selectedDiff)
    val activeDiffReport: DiffReport? = when (selectedPart) {
        "bass" -> displayedReport?.bassDiffs?.get(selectedDiff)
        "drums" -> displayedReport?.drumDiffs?.get(selectedDiff)
        else -> displayedReport?.guitarDiffs?.get(selectedDiff)
    }

    val barsList = displayedChart?.bars.orEmpty()
    val maxBarNum = barsList.lastOrNull()?.bar ?: 1
    val selectedBarStart = barsList.firstOrNull { it.bar == inpaintStartBar }
    val selectedBarEnd = barsList.firstOrNull { it.bar == inpaintEndBar }

    val highlightStartMs = when {
        showingDraft && draftTake?.regionMs != null -> draftTake!!.regionMs!!.first
        studioTab == "redo" -> selectedBarStart?.ms
        loopEnabled && loopEndMs > loopStartMs -> loopStartMs
        else -> null
    }
    val highlightEndMs = when {
        showingDraft && draftTake?.regionMs != null -> draftTake!!.regionMs!!.second
        studioTab == "redo" -> selectedBarEnd?.endMs
        loopEnabled && loopEndMs > loopStartMs -> loopEndMs
        else -> null
    }

    val currentSongNps = liveReport?.guitarDiffs?.get("expert")?.avgNps

    val jumpSections = remember(displayedChart, barsList) {
        val named = displayedChart?.sections.orEmpty()
        if (named.isNotEmpty()) named
        else barsList.chunked(8).map { chunk ->
            val first = chunk.first()
            val last = chunk.last()
            PreviewSection("Bars ${first.bar}–${last.bar}", first.tick, first.ms, last.endTick, last.endMs, first.bar, last.bar)
        }
    }

    fun selectSectionForRedo(sec: PreviewSection, enableLoop: Boolean = false) {
        inpaintStartBar = sec.startBar.coerceIn(1, maxBarNum)
        inpaintEndBar = sec.endBar.coerceIn(inpaintStartBar, maxBarNum)
        loopStartMs = max(0L, sec.ms)
        loopEndMs = sec.endMs
        if (enableLoop) loopEnabled = true
    }

    fun triggerRedoSectionDraft(customControls: ChartStyleControls = redoControls) {
        val sBar = barsList.firstOrNull { it.bar == inpaintStartBar } ?: return
        val eBar = barsList.firstOrNull { it.bar == inpaintEndBar } ?: return
        val secName = jumpSections.firstOrNull { it.startBar == inpaintStartBar && it.endBar == inpaintEndBar }?.name
            ?: "Bars $inpaintStartBar–$inpaintEndBar"
        val recLabel = CHART_RECIPES.firstOrNull { it.id == customControls.recipeId }?.shortLabel ?: ""
        val niceLabel = if (recLabel.isNotBlank()) "$secName · $recLabel" else secName

        val beforeChart = liveChart
        val beforeReport = liveReport
        val regionBarsSnap = inpaintStartBar to inpaintEndBar
        val regionMsSnap = sBar.ms to eBar.endMs
        val partSnap = selectedPart
        val diffSnap = selectedDiff

        lastRedoWasFull = false
        jobRunning = true
        jobError = false
        jobPct = 5
        jobMsg = "Drafting $niceLabel..."
        scope.launch {
            try {
                val jid = api.inpaintSection(
                    base = activeBase,
                    folder = song.folder,
                    part = partSnap,
                    difficulty = if (inpaintAllDiffs) "all" else diffSnap,
                    startTick = sBar.tick,
                    endTick = eBar.endTick,
                    chords = customControls.chords,
                    hopos = customControls.hopos,
                    taps = customControls.taps,
                    movement = customControls.movement,
                    guidanceScale = customControls.guidanceScale,
                    tries = if (customControls.recipeId in listOf("hopo_solo", "tap_shred", "shred")) 3 else 2,
                    draft = true,
                    label = niceLabel,
                    recipe = customControls.recipeId,
                    regionBars = regionBarsSnap,
                    regionMs = regionMsSnap,
                )
                var pollErrors = 0
                while (true) {
                    delay(1500)
                    val js = try {
                        api.job(activeBase, jid).also { pollErrors = 0 }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (pollErr: Exception) {
                        pollErrors += 1
                        if (pollErrors >= 4) throw pollErr
                        jobMsg = "Finishing draft... (reconnecting $pollErrors/4)"
                        continue
                    }
                    val rawMsg = js.message
                    if (js.status == "running" && rawMsg.contains("done (", ignoreCase = true)) {
                        jobPct = max(js.pct, 92)
                        jobMsg = "Saving draft & verifying chart..."
                    } else {
                        jobPct = js.pct
                        jobMsg = rawMsg
                    }
                    if (js.status == "done") {
                        jobPct = 100
                        jobError = false
                        val tk = js.draftTake
                        if (tk != null) {
                            loadDraftTake(activeBase, tk)
                            jobMsg = "Draft ready — toggle A ↔ B above to compare!"
                        } else if (beforeChart != null) {
                            val (newChart, newReport) = supervisorScope {
                                val cDef = async { api.getChart(activeBase, song.folder) }
                                val rDef = async { runCatching { api.getReport(activeBase, song.folder) }.getOrNull() }
                                cDef.await() to rDef.await()
                            }
                            liveChart = beforeChart
                            liveReport = beforeReport
                            val localDiff = computeLocalTakeDiff(beforeChart, newChart, partSnap, diffSnap, regionMsSnap, durationMs)
                            val newNoteCount = newChart.parts[partSnap]?.get(diffSnap)?.notes?.size ?: 0
                            val newAvgNps = newReport?.guitarDiffs?.get(diffSnap)?.avgNps ?: 0.0
                            draftChart = newChart
                            draftReport = newReport
                            draftTake = TakeInfo(
                                id = LOCAL_AFTER_TAKE_ID,
                                label = niceLabel,
                                kind = "local_after",
                                isActive = false,
                                part = partSnap,
                                difficulty = diffSnap,
                                recipe = customControls.recipeId,
                                seed = null,
                                regionBars = regionBarsSnap,
                                regionMs = regionMsSnap,
                                noteCount = newNoteCount,
                                avgNps = newAvgNps,
                                diffVsActive = localDiff,
                            )
                            viewingDraft = true
                            loopStartMs = max(0L, regionMsSnap.first - 900L)
                            loopEndMs = regionMsSnap.second
                            loopEnabled = true
                            playheadMs.longValue = loopStartMs
                            player.seekTo(loopStartMs)
                            scrollState.animateScrollTo(0)
                            jobMsg = "Compare A (Before) ↔ B (New) above! (Update $pcLabel to v2.7.0 for Discard/Undo)"
                            onSongUpdated()
                        } else {
                            reloadNonce += 1
                        }
                        refreshTakes(activeBase)
                        break
                    }
                    if (js.status == "error") {
                        jobError = true
                        break
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                jobError = true
                jobMsg = e.message ?: "Section redo failed"
            } finally {
                jobRunning = false
            }
        }
    }

    fun triggerFullRerollDraft(customControls: ChartStyleControls = rerollControls) {
        val recLabel = CHART_RECIPES.firstOrNull { it.id == customControls.recipeId }?.shortLabel ?: "Custom"
        val beforeChart = liveChart
        val beforeReport = liveReport
        val partSnap = selectedPart
        val diffSnap = selectedDiff
        lastRedoWasFull = true
        jobRunning = true
        jobError = false
        jobPct = 5
        jobMsg = "Drafting full song ($recLabel)..."
        scope.launch {
            try {
                val jid = api.rerollSong(
                    base = activeBase,
                    folder = song.folder,
                    controls = customControls.copy(randomSeed = true),
                    draft = true,
                    label = "Full · $recLabel",
                    recipe = customControls.recipeId,
                )
                var pollErrors = 0
                while (true) {
                    delay(1500)
                    val js = try {
                        api.job(activeBase, jid).also { pollErrors = 0 }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (pollErr: Exception) {
                        pollErrors += 1
                        if (pollErrors >= 4) throw pollErr
                        jobMsg = "Finishing draft... (reconnecting $pollErrors/4)"
                        continue
                    }
                    val rawMsg = js.message
                    if (js.status == "running" && rawMsg.contains("done (", ignoreCase = true)) {
                        jobPct = max(js.pct, 92)
                        jobMsg = "Saving draft & verifying chart..."
                    } else {
                        jobPct = js.pct
                        jobMsg = rawMsg
                    }
                    if (js.status == "done") {
                        jobPct = 100
                        jobError = false
                        val tk = js.draftTake
                        if (tk != null) {
                            loadDraftTake(activeBase, tk)
                            jobMsg = "Full draft ready — toggle A ↔ B above to compare!"
                        } else if (beforeChart != null) {
                            val (newChart, newReport) = supervisorScope {
                                val cDef = async { api.getChart(activeBase, song.folder) }
                                val rDef = async { runCatching { api.getReport(activeBase, song.folder) }.getOrNull() }
                                cDef.await() to rDef.await()
                            }
                            liveChart = beforeChart
                            liveReport = beforeReport
                            val localDiff = computeLocalTakeDiff(beforeChart, newChart, partSnap, diffSnap, null, durationMs)
                            val newNoteCount = newChart.parts[partSnap]?.get(diffSnap)?.notes?.size ?: 0
                            val newAvgNps = newReport?.guitarDiffs?.get(diffSnap)?.avgNps ?: 0.0
                            draftChart = newChart
                            draftReport = newReport
                            draftTake = TakeInfo(
                                id = LOCAL_AFTER_TAKE_ID,
                                label = "Full · $recLabel",
                                kind = "local_after",
                                isActive = false,
                                part = partSnap,
                                difficulty = diffSnap,
                                recipe = customControls.recipeId,
                                seed = null,
                                regionBars = null,
                                regionMs = null,
                                noteCount = newNoteCount,
                                avgNps = newAvgNps,
                                diffVsActive = localDiff,
                            )
                            viewingDraft = true
                            scrollState.animateScrollTo(0)
                            jobMsg = "Compare A (Before) ↔ B (New) above! (Update $pcLabel to v2.7.0 for Discard/Undo)"
                            onSongUpdated()
                        } else {
                            reloadNonce += 1
                        }
                        refreshTakes(activeBase)
                        break
                    }
                    if (js.status == "error") {
                        jobError = true
                        break
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                jobError = true
                jobMsg = e.message ?: "Full re-roll failed"
            } finally {
                jobRunning = false
            }
        }
    }

    fun applyTakeAndBgSync(takeId: String) {
        scope.launch {
            jobRunning = true
            jobError = false
            jobMsg = "Applying take..."
            val (ok, syncJid) = runCatching { api.applyTake(activeBase, song.folder, takeId, sync = true) }
                .getOrElse { false to null }
            jobRunning = false
            if (!ok) {
                jobError = true
                jobMsg = "Could not apply take"
                return@launch
            }
            viewingDraft = false
            draftTake = null
            draftChart = null
            draftReport = null
            jobMsg = "Applied! Live chart updated."
            reloadNonce += 1
            onSongUpdated()
            if (syncJid != null) {
                bgSyncBadge = "Syncing…"
                launch {
                    repeat(60) {
                        delay(1500)
                        val sjs = runCatching { api.job(activeBase, syncJid) }.getOrNull() ?: return@launch
                        if (sjs.status == "done") {
                            bgSyncBadge = when {
                                sjs.partial || sjs.syncState == "partial" -> "Sync partial"
                                sjs.syncState == "skipped" -> "Local only"
                                else -> "Synced ✓"
                            }
                            delay(4000)
                            bgSyncBadge = null
                            return@launch
                        }
                        if (sjs.status == "error") {
                            bgSyncBadge = "Sync err"
                            return@launch
                        }
                    }
                }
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
                .background(Color(0xFF0F1117))
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Header
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (coverBitmap != null) {
                        Image(
                            bitmap = coverBitmap!!.asImageBitmap(),
                            contentDescription = "Album art",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)),
                        )
                    } else {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Brush.linearGradient(listOf(ChColors.Purple, ChColors.Cyan)))
                        ) {
                            Icon(Icons.Rounded.MusicNote, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        Text(song.name, fontSize = 17.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(song.artist, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            bgSyncBadge?.let { sb ->
                                val badgeCol = when {
                                    sb.contains("err") -> Color(0xFFEF4444)
                                    sb.contains("partial") || sb.contains("Local") -> Color(0xFFF59E0B)
                                    else -> Color(0xFF22C55E)
                                }
                                HealthBadge(sb, badgeCol)
                            }
                        }
                    }
                    Surface(
                        color = ChColors.Green,
                        shape = RoundedCornerShape(999.dp),
                        enabled = displayedChart != null,
                        onClick = {
                            player.pause()
                            playGameOpen = true
                        },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Rounded.SportsEsports, contentDescription = "Play Tap Mode", tint = ChColors.GreenDark, modifier = Modifier.size(16.dp))
                            Text("Play", fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = ChColors.GreenDark)
                        }
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(38.dp).clip(CircleShape).background(ChColors.SurfaceHigh),
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = ChColors.Text, modifier = Modifier.size(20.dp))
                    }
                }

                fallbackNotice?.let { notice ->
                    Surface(
                        color = Color(0xFF2B2212),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.55f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(notice, color = Color(0xFFFCD34D), fontSize = 11.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp))
                    }
                }

                if (!serverSupportsDrafts && fallbackNotice == null && !loading) {
                    Surface(
                        color = Color(0xFF2B2212),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.55f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "$pcLabel server is on v2.5 — local A/B Compare works, but update $pcLabel to v2.7.0 for safe Drafts, Discard & Undo.",
                            color = Color(0xFFFCD34D),
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }

                if (loading && liveChart == null) {
                    Box(Modifier.fillMaxWidth().height(260.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Color(0xFF7C5CFF))
                    }
                } else if (loadError != null && liveChart == null) {
                    Surface(color = Color(0xFF2B1418), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Text("Preview error: $loadError", color = Color(0xFFFCA5A5), modifier = Modifier.padding(14.dp), fontSize = 13.sp)
                    }
                } else {
                    // Non-clipping FlowRow Health Badges
                    val rep = displayedReport
                    val bpmShow = if ((rep?.bpmMedian ?: 0.0) > 0) rep!!.bpmMedian else (displayedChart?.bpmMedian ?: 0.0)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        HealthBadge("${"%.0f".format(bpmShow)} BPM", Color(0xFF38BDF8))
                        if (selectedPart != "drums") {
                            val openCount = activeDiffReport?.openNotes ?: 0
                            HealthBadge(
                                if (openCount == 0) "✓ 0 Open" else "✗ $openCount Open",
                                if (openCount == 0) Color(0xFF22C55E) else Color(0xFFEF4444),
                            )
                        }
                        activeDiffReport?.let { dr ->
                            HealthBadge("★ ${dr.starPowerPhrases} SP", Color(0xFFF59E0B))
                            HealthBadge("${"%.1f".format(dr.avgNps)} NPS (pk ${"%.0f".format(dr.peakNps)})", Color(0xFFA78BFA))
                            HealthBadge("${dr.noteEvents} notes", Color(0xFF94A3B8))
                        }
                        if (rep != null && rep.stemDeltaSec > 0.0) {
                            HealthBadge("Δ ${"%.2f".format(rep.stemDeltaSec)}s", if (rep.stemDeltaSec <= 0.5) Color(0xFF22C55E) else Color(0xFFEF4444))
                        }
                        if (rep != null && !rep.ok) {
                            HealthBadge("⚠ ${rep.errors.size} issue(s)", Color(0xFFEF4444))
                        }
                    }

                    // Instrument switcher (when multi-instrument)
                    val playableParts = displayedChart?.availableParts?.filter { it in listOf("guitar", "bass", "drums") }.orEmpty()
                    if (playableParts.size > 1) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            playableParts.forEach { part ->
                                val sel = selectedPart == part
                                val label = when (part) {
                                    "bass" -> "Bass"
                                    "drums" -> "Pro Drums"
                                    else -> "Guitar"
                                }
                                Surface(
                                    color = if (sel) Color(0xFF0EA5E9) else Color(0xFF181C26),
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, if (sel) Color(0xFF0EA5E9) else Color(0xFF2B3245)),
                                    onClick = { selectedPart = part },
                                    modifier = Modifier.weight(1f).height(34.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (sel) Color(0xFF04141F) else Color.White)
                                    }
                                }
                            }
                        }
                    }

                    // Difficulty picker with notes · NPS
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("easy" to "Easy", "medium" to "Med", "hard" to "Hard", "expert" to "Exp").forEach { (dk, label) ->
                            val trackCount = displayedChart?.parts?.get(selectedPart)?.get(dk)?.notes?.size ?: 0
                            val dNps = when (selectedPart) {
                                "bass" -> displayedReport?.bassDiffs?.get(dk)?.avgNps
                                "drums" -> displayedReport?.drumDiffs?.get(dk)?.avgNps
                                else -> displayedReport?.guitarDiffs?.get(dk)?.avgNps
                            }
                            val sel = selectedDiff == dk
                            val col = when (dk) {
                                "easy" -> Color(0xFF22C55E)
                                "medium" -> Color(0xFFEAB308)
                                "hard" -> Color(0xFFF97316)
                                else -> Color(0xFFEF4444)
                            }
                            Surface(
                                color = if (sel) col.copy(alpha = 0.24f) else Color(0xFF181C26),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, if (sel) col else Color(0xFF2B3245)),
                                onClick = { selectedDiff = dk },
                                modifier = Modifier.weight(1f).height(44.dp),
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                    Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (sel) col else Color.White)
                                    val sub = if (dNps != null && dNps > 0.0) "$trackCount · ${"%.1f".format(dNps)}/s" else "$trackCount"
                                    Text(sub, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                            }
                        }
                    }

                    // Live A/B Compare Bar (visible whenever a Draft Take B is loaded!)
                    val curDraft = draftTake
                    if (curDraft != null && draftChart != null) {
                        val isLocalCompare = curDraft.id == LOCAL_AFTER_TAKE_ID
                        Surface(
                            color = Color(0xFF1B152C),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, INPAINT_PURPLE.copy(alpha = 0.7f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Surface(
                                        color = if (!viewingDraft) Color(0xFF22C55E) else Color(0xFF26203A),
                                        shape = RoundedCornerShape(8.dp),
                                        onClick = { viewingDraft = false },
                                        modifier = Modifier.weight(1f).height(34.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(
                                                if (isLocalCompare) "A: Before (Prev)" else "A: Live Chart",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = if (!viewingDraft) Color(0xFF071A0E) else Color.White,
                                            )
                                        }
                                    }
                                    Surface(
                                        color = if (viewingDraft) INPAINT_PURPLE else Color(0xFF26203A),
                                        shape = RoundedCornerShape(8.dp),
                                        onClick = { viewingDraft = true },
                                        modifier = Modifier.weight(1f).height(34.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(
                                                if (isLocalCompare) "B: New · ${curDraft.label}" else "B: ${curDraft.label}",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = Color.White,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.padding(horizontal = 6.dp),
                                            )
                                        }
                                    }
                                }
                                curDraft.diffVsActive?.let { d ->
                                    Text(
                                        (if (isLocalCompare) "Change vs Before: " else "Draft B diff: ") + d.formatCompact(),
                                        fontSize = 11.sp,
                                        color = Color(0xFFC4B5FD),
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                if (isLocalCompare) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OutlinedButton(
                                            enabled = !jobRunning,
                                            onClick = {
                                                if (lastRedoWasFull) triggerFullRerollDraft()
                                                else triggerRedoSectionDraft()
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            modifier = Modifier.weight(1f).height(36.dp),
                                        ) {
                                            Icon(Icons.Rounded.Casino, contentDescription = null, modifier = Modifier.size(14.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("Retry", fontSize = 11.sp)
                                        }
                                        Button(
                                            enabled = !jobRunning,
                                            onClick = {
                                                liveChart = draftChart
                                                liveReport = draftReport ?: liveReport
                                                draftTake = null
                                                draftChart = null
                                                draftReport = null
                                                viewingDraft = false
                                                loopEnabled = false
                                            },
                                            colors = ButtonDefaults.buttonColors(containerColor = ChColors.Green, contentColor = ChColors.GreenDark),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            modifier = Modifier.weight(1.2f).height(36.dp),
                                        ) {
                                            Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(15.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("Done", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                    Text(
                                        "$pcLabel is on v2.5 (saved live). Update $pcLabel to v2.7.0 for safe Discard & Take History.",
                                        fontSize = 10.sp,
                                        color = Color(0xFFFCD34D),
                                    )
                                } else {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OutlinedButton(
                                            enabled = !jobRunning,
                                            onClick = {
                                                scope.launch {
                                                    api.deleteTake(activeBase, song.folder, curDraft.id)
                                                    draftTake = null
                                                    draftChart = null
                                                    draftReport = null
                                                    viewingDraft = false
                                                    loopEnabled = false
                                                    refreshTakes(activeBase)
                                                }
                                            },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                                            modifier = Modifier.weight(0.95f).height(36.dp),
                                        ) {
                                            Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = Color(0xFFFCA5A5), modifier = Modifier.size(14.dp))
                                            Spacer(Modifier.width(3.dp))
                                            Text("Drop", fontSize = 11.sp, color = Color(0xFFFCA5A5))
                                        }
                                        OutlinedButton(
                                            enabled = !jobRunning,
                                            onClick = {
                                                if (lastRedoWasFull) triggerFullRerollDraft()
                                                else triggerRedoSectionDraft()
                                            },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                                            modifier = Modifier.weight(0.95f).height(36.dp),
                                        ) {
                                            Icon(Icons.Rounded.Casino, contentDescription = null, modifier = Modifier.size(14.dp))
                                            Spacer(Modifier.width(3.dp))
                                            Text("Retry", fontSize = 11.sp)
                                        }
                                        Button(
                                            enabled = !jobRunning,
                                            onClick = { applyTakeAndBgSync(curDraft.id) },
                                            colors = ButtonDefaults.buttonColors(containerColor = ChColors.Green, contentColor = ChColors.GreenDark),
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                                            modifier = Modifier.weight(1.1f).height(36.dp),
                                        ) {
                                            Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(15.dp))
                                            Spacer(Modifier.width(3.dp))
                                            Text("Keep & Sync", fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 2D Scrolling Note Highway (Visual-only Preview — synced to ExoPlayer clock)
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(255.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xFF0B0E14))
                    ) {
                        NoteHighwayCanvas(
                            track = activeTrack,
                            bars = barsList,
                            sections = displayedChart?.sections.orEmpty(),
                            isDrums = selectedPart == "drums",
                            playheadMs = playheadMs,
                            highlightStartMs = highlightStartMs,
                            highlightEndMs = highlightEndMs,
                            modifier = Modifier.fillMaxSize(),
                        )

                        // Corner indicator when comparing A/B takes
                        val cornerTake = draftTake
                        if (cornerTake != null && draftChart != null) {
                            val isLocal = cornerTake.id == LOCAL_AFTER_TAKE_ID
                            val badgeText = when {
                                showingDraft && isLocal -> "NEW B"
                                showingDraft -> "DRAFT B"
                                isLocal -> "BEFORE A"
                                else -> null
                            }
                            if (badgeText != null) {
                                Surface(
                                    color = (if (showingDraft) INPAINT_PURPLE else Color(0xFF22C55E)).copy(alpha = 0.9f),
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                                ) {
                                    Text(
                                        badgeText,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (showingDraft) Color.White else Color(0xFF071A0E),
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }

                        // Karaoke lyric overlay when vocals are present
                        val phrases = displayedChart?.lyricPhrases.orEmpty()
                        if (phrases.isNotEmpty()) {
                            val now = playheadMs.longValue
                            val activePhrase = phrases.firstOrNull { now >= it.ms - 400 && now <= it.endMs + 400 }
                            if (activePhrase != null) {
                                Surface(
                                    color = Color(0xCC0B0E14),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp, start = 12.dp, end = 12.dp),
                                ) {
                                    Row(
                                        Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        activePhrase.words.take(10).forEach { w ->
                                            val sung = now >= w.ms
                                            Text(
                                                w.text,
                                                fontSize = 12.sp,
                                                fontWeight = if (sung) FontWeight.Bold else FontWeight.Normal,
                                                color = if (sung) Color(0xFF38BDF8) else Color(0xFFCBD5E1),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Transport controls + Loop + Speed toggle
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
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
                            shape = RoundedCornerShape(12.dp),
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
                            "${fmtTime(playheadMs.longValue)}/${fmtTime(durationMs)}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ChColors.Text,
                            modifier = Modifier.weight(1f).padding(start = 4.dp),
                            maxLines = 1,
                            softWrap = false,
                        )
                        Surface(
                            color = if (loopEnabled) ChColors.Purple else ChColors.SurfaceHigh,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, if (loopEnabled) ChColors.Purple else ChColors.Border),
                            onClick = {
                                if (!loopEnabled && loopEndMs <= loopStartMs) {
                                    val sb = selectedBarStart ?: barsList.firstOrNull()
                                    val eb = selectedBarEnd ?: barsList.getOrNull(min(3, max(0, barsList.size - 1)))
                                    if (sb != null && eb != null) {
                                        loopStartMs = sb.ms
                                        loopEndMs = eb.endMs
                                    }
                                }
                                loopEnabled = !loopEnabled
                            },
                            modifier = Modifier.height(36.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Rounded.Repeat, contentDescription = "Loop", tint = Color.White, modifier = Modifier.size(15.dp))
                                Text("Loop", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, softWrap = false)
                            }
                        }
                        listOf(0.5f to ".5×", 0.75f to ".75×", 1f to "1×").forEach { (sp, lbl) ->
                            val sel = abs(playbackSpeed - sp) < 0.01f
                            Surface(
                                color = if (sel) Color(0xFF38BDF8) else Color(0xFF181C26),
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(1.dp, if (sel) Color(0xFF38BDF8) else Color(0xFF2B3245)),
                                onClick = {
                                    playbackSpeed = sp
                                    player.playbackParameters = PlaybackParameters(sp)
                                },
                            ) {
                                Text(lbl, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = if (sel) Color(0xFF04141F) else Color.White, maxLines = 1, softWrap = false, modifier = Modifier.padding(horizontal = 6.dp, vertical = 7.dp))
                            }
                        }
                    }

                    // Interactive Note-Density Sparkline Scrubber (falls back to client-side binning for older backends)
                    val effectiveDensityBins = remember(activeTrack, durationMs) {
                        val serverBins = activeTrack?.densityBins.orEmpty()
                        if (serverBins.isNotEmpty()) {
                            serverBins
                        } else {
                            val notes = activeTrack?.notes.orEmpty()
                            val totalMs = max(1000L, durationMs).toDouble()
                            val numBins = 80
                            if (notes.isEmpty()) {
                                emptyList()
                            } else {
                                val counts = FloatArray(numBins)
                                var maxCount = 0f
                                for (n in notes) {
                                    val idx = ((n.ms.toDouble() / totalMs) * numBins).toInt().coerceIn(0, numBins - 1)
                                    counts[idx] += 1f
                                    if (counts[idx] > maxCount) maxCount = counts[idx]
                                }
                                if (maxCount <= 0f) emptyList() else counts.map { (it / maxCount).coerceIn(0f, 1f) }
                            }
                        }
                    }
                    DensitySparklineScrubber(
                        densityBins = effectiveDensityBins,
                        sections = displayedChart?.sections.orEmpty(),
                        durationMs = max(1000L, durationMs),
                        playheadMs = playheadMs,
                        highlightStartMs = highlightStartMs,
                        highlightEndMs = highlightEndMs,
                        onSeek = { targetMs ->
                            playheadMs.longValue = targetMs
                            player.seekTo(targetMs)
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                    )

                    // Active job progress banner (pinned ABOVE the tabs so it's always visible!)
                    if (jobMsg != null || jobRunning) {
                        Surface(
                            color = if (jobError) Color(0xFF2B1418) else Color(0xFF142029),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, if (jobError) Color(0xFFEF4444).copy(alpha = 0.6f) else Color(0xFF38BDF8).copy(alpha = 0.45f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                if (jobRunning) {
                                    LinearProgressIndicator(progress = { (jobPct.coerceIn(0, 100)) / 100f }, modifier = Modifier.fillMaxWidth().height(6.dp))
                                }
                                Text(jobMsg ?: "Working...", fontSize = 12.sp, color = if (jobError) Color(0xFFFCA5A5) else Color(0xFFBAE6FD))
                            }
                        }
                    }

                    // 3 Focused Bottom Studio Tabs with Material Vector Icons
                    Surface(
                        color = ChColors.Surface,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, ChColors.Border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(Modifier.fillMaxWidth().padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(
                                Triple("listen", "Listen", Icons.Rounded.Headphones),
                                Triple("redo", "Redo", Icons.Rounded.AutoAwesome),
                                Triple("song", if (takes.size > 1) "Takes (${takes.size})" else "Takes", Icons.Rounded.History),
                            ).forEach { (id, label, icon) ->
                                val sel = studioTab == id
                                Surface(
                                    color = if (sel) ChColors.Purple else Color.Transparent,
                                    shape = RoundedCornerShape(10.dp),
                                    onClick = { studioTab = id },
                                    modifier = Modifier.weight(1f).height(38.dp),
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(icon, contentDescription = null, tint = if (sel) Color.White else ChColors.Muted, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text(label, fontSize = 12.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium, color = if (sel) Color.White else ChColors.Muted, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }

                    // Tab Content
                    when (studioTab) {
                        "listen" -> {
                            Surface(color = Color(0xFF181C26), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SectionHeaderRow(icon = Icons.Rounded.Headphones, title = "Sections", accent = ChColors.Cyan)
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        jumpSections.forEach { sec ->
                                            val now = playheadMs.longValue
                                            val active = now >= sec.ms && now < sec.endMs
                                            Surface(
                                                color = if (active) Color(0xFF38BDF8).copy(alpha = 0.22f) else Color(0xFF10141D),
                                                shape = RoundedCornerShape(8.dp),
                                                border = BorderStroke(1.dp, if (active) Color(0xFF38BDF8) else Color(0xFF2B3245)),
                                                onClick = {
                                                    playheadMs.longValue = sec.ms
                                                    player.seekTo(sec.ms)
                                                    selectSectionForRedo(sec, enableLoop = false)
                                                },
                                            ) {
                                                Text(
                                                    "${sec.name} · ${fmtTime(sec.ms)}",
                                                    fontSize = 11.sp,
                                                    color = if (active) Color(0xFF38BDF8) else Color.White,
                                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                                )
                                            }
                                        }
                                    }
                                    displayedReport?.let { rep2 ->
                                        if (rep2.errors.isNotEmpty() || rep2.warnings.isNotEmpty()) {
                                            HorizontalDivider(color = Color(0xFF262D40))
                                            rep2.errors.take(4).forEach { e ->
                                                Text("• $e", fontSize = 11.sp, color = Color(0xFFFCA5A5))
                                            }
                                            rep2.warnings.take(3).forEach { w ->
                                                Text("• $w", fontSize = 11.sp, color = Color(0xFFFCD34D))
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        "redo" -> {
                            Surface(color = Color(0xFF181C26), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    SectionHeaderRow(icon = Icons.Rounded.AutoAwesome, title = "Pick Section", accent = ChColors.PurpleBright)
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        jumpSections.forEach { sec ->
                                            val sel = inpaintStartBar == sec.startBar && inpaintEndBar == sec.endBar
                                            Surface(
                                                color = if (sel) INPAINT_PURPLE.copy(alpha = 0.28f) else Color(0xFF10141D),
                                                shape = RoundedCornerShape(8.dp),
                                                border = BorderStroke(1.dp, if (sel) INPAINT_PURPLE else Color(0xFF2B3245)),
                                                onClick = {
                                                    selectSectionForRedo(sec, enableLoop = true)
                                                    playheadMs.longValue = max(0L, sec.ms - 800L)
                                                    player.seekTo(playheadMs.longValue)
                                                },
                                            ) {
                                                Text(
                                                    "${sec.name} · ${fmtTime(sec.ms)}",
                                                    fontSize = 11.sp,
                                                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                                                    color = if (sel) Color.White else Color(0xFFCBD5E1),
                                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                                )
                                            }
                                        }
                                    }

                                    // Optional fine-tune bar steppers with timestamps
                                    Surface(
                                        color = Color(0xFF10141D),
                                        shape = RoundedCornerShape(8.dp),
                                        onClick = { sectionFineTuneOpen = !sectionFineTuneOpen },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            val sTxt = "Bar $inpaintStartBar (${fmtTime(selectedBarStart?.ms ?: 0L)})"
                                            val eTxt = "Bar $inpaintEndBar (${fmtTime(selectedBarEnd?.endMs ?: 0L)})"
                                            Text("Selected: $sTxt → $eTxt", fontSize = 11.sp, color = Color.White)
                                            Text(if (sectionFineTuneOpen) "▲" else "Adjust ▼", fontSize = 10.sp, color = Color(0xFF38BDF8))
                                        }
                                    }
                                    if (sectionFineTuneOpen) {
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                            Text("Start Bar: $inpaintStartBar (${fmtTime(selectedBarStart?.ms ?: 0L)})", fontSize = 11.sp, color = Color.White)
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                OutlinedButton(onClick = { inpaintStartBar = max(1, inpaintStartBar - 1) }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp), modifier = Modifier.height(28.dp)) { Text("-") }
                                                OutlinedButton(onClick = {
                                                    inpaintStartBar = min(maxBarNum, inpaintStartBar + 1)
                                                    if (inpaintEndBar < inpaintStartBar) inpaintEndBar = inpaintStartBar
                                                }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp), modifier = Modifier.height(28.dp)) { Text("+") }
                                            }
                                        }
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                            Text("End Bar: $inpaintEndBar (${fmtTime(selectedBarEnd?.endMs ?: 0L)})", fontSize = 11.sp, color = Color.White)
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                OutlinedButton(onClick = { inpaintEndBar = max(inpaintStartBar, inpaintEndBar - 1) }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp), modifier = Modifier.height(28.dp)) { Text("-") }
                                                OutlinedButton(onClick = { inpaintEndBar = min(maxBarNum, inpaintEndBar + 1) }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp), modifier = Modifier.height(28.dp)) { Text("+") }
                                            }
                                        }
                                    }

                                    SectionHeaderRow(icon = Icons.Rounded.Tune, title = "Pick Vibe", accent = ChColors.PurpleBright)
                                    ChartStyleControlsEditor(
                                        controls = redoControls,
                                        modelsStatus = modelsStatus,
                                        onChange = { redoControls = it },
                                        onReset = { redoControls = ChartStyleControls() },
                                        showSeedControls = false,
                                        showInstruments = false,
                                        currentSongNps = currentSongNps,
                                        showVibeHeader = false,
                                    )

                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        FilterChip(selected = !inpaintAllDiffs, onClick = { inpaintAllDiffs = false }, label = { Text("Only ${selectedDiff.replaceFirstChar { it.uppercase() }}", fontSize = 11.sp) })
                                        FilterChip(selected = inpaintAllDiffs, onClick = { inpaintAllDiffs = true }, label = { Text("All 4 Difficulties", fontSize = 11.sp) })
                                    }

                                    HeroGradientButton(
                                        icon = Icons.Rounded.AutoAwesome,
                                        text = "Draft Section",
                                        colors = listOf(Color(0xFF8B5CF6), Color(0xFF6366F1)),
                                        contentColor = Color.White,
                                        enabled = !jobRunning && barsList.isNotEmpty() && selectedPart in listOf("guitar", "bass", "drums"),
                                        height = 48.dp,
                                        onClick = { triggerRedoSectionDraft() },
                                    )
                                    Text(
                                        if (serverSupportsDrafts) {
                                            "Saves as a safe Draft B first — your live chart won't change until you tap Keep & Sync."
                                        } else {
                                            "$pcLabel is on v2.5 (writes live immediately). You'll still get instant A (Before) ↔ B (New) compare right after it finishes!"
                                        },
                                        fontSize = 10.sp,
                                        color = if (serverSupportsDrafts) Color(0xFF94A3B8) else Color(0xFFFCD34D),
                                    )
                                }
                            }
                        }

                        "song" -> {
                            Surface(color = Color(0xFF181C26), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("TAKE HISTORY & UNDO", fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, color = Color(0xFF38BDF8))
                                    if (takes.isEmpty()) {
                                        Text("Original chart is automatically saved before any edit.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    } else {
                                        takes.take(10).forEach { tk ->
                                            val isLoadedDraft = draftTake?.id == tk.id
                                            Surface(
                                                color = when {
                                                    tk.isActive -> Color(0xFF14241C)
                                                    isLoadedDraft -> Color(0xFF23183D)
                                                    else -> Color(0xFF10141D)
                                                },
                                                shape = RoundedCornerShape(10.dp),
                                                border = BorderStroke(
                                                    1.dp,
                                                    when {
                                                        tk.isActive -> ChColors.Green.copy(alpha = 0.65f)
                                                        isLoadedDraft -> ChColors.PurpleBright
                                                        else -> Color(0xFF2B3245)
                                                    }
                                                ),
                                                onClick = {
                                                    if (!jobRunning) {
                                                        if (tk.isActive) {
                                                            viewingDraft = false
                                                            scope.launch { scrollState.animateScrollTo(0) }
                                                        } else {
                                                            scope.launch { loadDraftTake(activeBase, tk) }
                                                        }
                                                    }
                                                },
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Row(
                                                    Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                ) {
                                                    Column(Modifier.weight(1f)) {
                                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                                            if (tk.isActive) {
                                                                Surface(color = ChColors.Green.copy(alpha = 0.22f), shape = RoundedCornerShape(4.dp)) {
                                                                    Text("A · LIVE", fontSize = 9.sp, fontWeight = FontWeight.ExtraBold, color = ChColors.Green, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
                                                                }
                                                            } else if (isLoadedDraft) {
                                                                Surface(color = ChColors.Purple.copy(alpha = 0.35f), shape = RoundedCornerShape(4.dp)) {
                                                                    Text("B · COMPARE", fontSize = 9.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
                                                                }
                                                            }
                                                            Text(
                                                                tk.label,
                                                                fontSize = 12.sp,
                                                                fontWeight = FontWeight.Bold,
                                                                color = if (tk.isActive) Color(0xFF86EFAC) else Color.White,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis,
                                                            )
                                                        }
                                                        Text(
                                                            "${tk.noteCount} notes · ${"%.1f".format(tk.avgNps)} NPS" + (tk.seed?.let { " · #$it" } ?: ""),
                                                            fontSize = 10.sp,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        )
                                                    }
                                                    if (!tk.isActive) {
                                                        Surface(
                                                            color = if (isLoadedDraft) ChColors.Purple else ChColors.Purple.copy(alpha = 0.22f),
                                                            shape = RoundedCornerShape(7.dp),
                                                            onClick = { if (!jobRunning) scope.launch { loadDraftTake(activeBase, tk) } },
                                                        ) {
                                                            Row(
                                                                Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
                                                                verticalAlignment = Alignment.CenterVertically,
                                                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                                            ) {
                                                                Icon(Icons.Rounded.SwapHoriz, contentDescription = "Compare", tint = Color.White, modifier = Modifier.size(14.dp))
                                                                Text("A/B", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                                            }
                                                        }
                                                        IconButton(
                                                            enabled = !jobRunning,
                                                            onClick = { applyTakeAndBgSync(tk.id) },
                                                            modifier = Modifier.size(30.dp),
                                                        ) { Icon(Icons.Rounded.CheckCircle, contentDescription = "Use", tint = ChColors.Green, modifier = Modifier.size(18.dp)) }
                                                        IconButton(
                                                            enabled = !jobRunning,
                                                            onClick = {
                                                                scope.launch {
                                                                    api.deleteTake(activeBase, song.folder, tk.id)
                                                                    if (draftTake?.id == tk.id) {
                                                                        draftTake = null; draftChart = null; viewingDraft = false
                                                                    }
                                                                    refreshTakes(activeBase)
                                                                }
                                                            },
                                                            modifier = Modifier.size(30.dp),
                                                        ) { Icon(Icons.Rounded.Close, contentDescription = "Delete", tint = Color(0xFFFCA5A5), modifier = Modifier.size(18.dp)) }
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    HorizontalDivider(color = Color(0xFF262D40))
                                    Text("FULL SONG RE-ROLL (NEW DRAFT)", fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, color = Color(0xFFA78BFA))
                                    ChartStyleControlsEditor(
                                        controls = rerollControls,
                                        modelsStatus = modelsStatus,
                                        onChange = { rerollControls = it },
                                        onReset = { rerollControls = ChartStyleControls() },
                                        showSeedControls = false,
                                        currentSongNps = currentSongNps,
                                    )
                                    HeroGradientButton(
                                        icon = Icons.Rounded.Casino,
                                        text = "Draft Full Song",
                                        colors = listOf(Color(0xFF8B5CF6), Color(0xFF6366F1)),
                                        contentColor = Color.White,
                                        enabled = !jobRunning,
                                        height = 48.dp,
                                        onClick = { triggerFullRerollDraft() },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (playGameOpen) {
        TapPlayDialog(
            api = api,
            base = activeBase,
            song = song,
            initialChart = displayedChart,
            initialDiff = selectedDiff,
            onDismiss = { playGameOpen = false },
        )
    }
}

private fun lowerBoundNotes(notes: List<PreviewNote>, targetMs: Long): Int {
    var lo = 0
    var hi = notes.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (notes[mid].ms + notes[mid].durMs < targetMs) lo = mid + 1 else hi = mid
    }
    return lo
}

@Composable
private fun DensitySparklineScrubber(
    densityBins: List<Float>,
    sections: List<PreviewSection>,
    durationMs: Long,
    playheadMs: State<Long>,
    highlightStartMs: Long?,
    highlightEndMs: Long?,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val total = max(1000L, durationMs).toFloat()
    var widthPx by remember { mutableFloatStateOf(1f) }

    Canvas(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF141822))
            .pointerInput(total) {
                detectTapGestures { offset ->
                    val frac = (offset.x / max(1f, widthPx)).coerceIn(0f, 1f)
                    onSeek((frac * total).toLong())
                }
            }
            .pointerInput(total) {
                detectHorizontalDragGestures { change, _ ->
                    change.consume()
                    val frac = (change.position.x / max(1f, widthPx)).coerceIn(0f, 1f)
                    onSeek((frac * total).toLong())
                }
            }
    ) {
        widthPx = size.width
        val w = size.width
        val h = size.height
        val nowFrac = (playheadMs.value.toFloat() / total).coerceIn(0f, 1f)

        // Active redo / loop highlight band
        if (highlightStartMs != null && highlightEndMs != null && highlightEndMs > highlightStartMs) {
            val sx = (highlightStartMs.toFloat() / total).coerceIn(0f, 1f) * w
            val ex = (highlightEndMs.toFloat() / total).coerceIn(0f, 1f) * w
            drawRect(color = INPAINT_PURPLE.copy(alpha = 0.30f), topLeft = Offset(sx, 0f), size = Size(max(3f, ex - sx), h))
            drawLine(color = INPAINT_PURPLE, start = Offset(sx, 0f), end = Offset(sx, h), strokeWidth = 2f)
            drawLine(color = INPAINT_PURPLE, start = Offset(ex, 0f), end = Offset(ex, h), strokeWidth = 2f)
        }

        // Section divider ticks
        for (sec in sections) {
            val x = (sec.ms.toFloat() / total).coerceIn(0f, 1f) * w
            drawLine(color = Color(0x55FFFFFF), start = Offset(x, 0f), end = Offset(x, 8f), strokeWidth = 1.5f)
        }

        // Density bars
        if (densityBins.isNotEmpty()) {
            val stepW = w / densityBins.size.toFloat()
            val barW = max(1.5f, stepW - 1.5f)
            for (i in densityBins.indices) {
                val frac = i.toFloat() / densityBins.size.toFloat()
                val v = densityBins[i].coerceIn(0.05f, 1f)
                val barH = max(3f, v * (h - 10f))
                val played = frac <= nowFrac
                val col = when {
                    played -> Color(0xFF22C55E).copy(alpha = 0.85f)
                    v > 0.72f -> Color(0xFF38BDF8).copy(alpha = 0.75f)
                    else -> Color(0xFF475569).copy(alpha = 0.65f)
                }
                drawRoundRect(
                    color = col,
                    topLeft = Offset(i * stepW, h - barH - 3f),
                    size = Size(barW, barH),
                    cornerRadius = CornerRadius(2f, 2f),
                )
            }
        } else {
            drawLine(color = Color(0xFF334155), start = Offset(0f, h / 2f), end = Offset(w, h / 2f), strokeWidth = 4f)
            drawLine(color = Color(0xFF22C55E), start = Offset(0f, h / 2f), end = Offset(w * nowFrac, h / 2f), strokeWidth = 4f)
        }

        // Playhead needle
        val px = nowFrac * w
        drawLine(color = Color.White, start = Offset(px, 0f), end = Offset(px, h), strokeWidth = 3f)
        drawCircle(color = Color.White, radius = 5f, center = Offset(px, 6f))
    }
}

@Composable
private fun NoteHighwayCanvas(
    track: PreviewTrack?,
    bars: List<PreviewBar>,
    sections: List<PreviewSection>,
    isDrums: Boolean,
    playheadMs: State<Long>,
    highlightStartMs: Long?,
    highlightEndMs: Long?,
    modifier: Modifier = Modifier,
) {
    val laneCount = if (isDrums) 4 else 5
    val barTextPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(150, 148, 163, 184)
            textSize = 22f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
    }
    val secTextPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(240, 224, 231, 255)
            textSize = 24f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
    }

    Canvas(modifier = modifier) {
        val now = playheadMs.value
        val w = size.width
        val h = size.height
        val topY = h * 0.06f
        val strikeY = h * 0.84f
        val deckH = strikeY - topY

        val topHalf = w * 0.16f
        val botHalf = w * 0.44f
        val cx = w * 0.5f

        fun prog(ms: Long): Float = ((ms - now).toFloat() / LOOKAHEAD_MS.toFloat())
        fun yForMs(ms: Long): Float {
            val p = prog(ms)
            val clamped = p.coerceIn(-0.14f, 1.05f)
            val curved = if (clamped >= 0f) 1f - (1f - clamped) * (1f - clamped) * 0.55f - (1f - clamped) * 0.45f else clamped
            return strikeY - curved * deckH
        }
        fun halfWAtY(y: Float): Float {
            val frac = ((y - topY) / deckH).coerceIn(0f, 1.15f)
            return topHalf + (botHalf - topHalf) * frac
        }
        fun laneX(laneIdx: Int, y: Float): Float {
            val hw = halfWAtY(y)
            val laneW = (hw * 2f) / laneCount
            return cx - hw + laneW * (laneIdx + 0.5f)
        }

        // Trapezoid highway background
        val deckPath = Path().apply {
            moveTo(cx - topHalf, topY)
            lineTo(cx + topHalf, topY)
            lineTo(cx + halfWAtY(h), h)
            lineTo(cx - halfWAtY(h), h)
            close()
        }
        drawPath(deckPath, color = Color(0xFF121722))

        // Solo blue tint bands
        if (track != null) {
            for (solo in track.solos) {
                if (solo.endMs < now - PAST_TAIL_MS || solo.ms > now + LOOKAHEAD_MS) continue
                val y1 = yForMs(min(solo.endMs, now + LOOKAHEAD_MS))
                val y2 = yForMs(max(solo.ms, now - PAST_TAIL_MS))
                val hw1 = halfWAtY(y1)
                val hw2 = halfWAtY(y2)
                val p = Path().apply {
                    moveTo(cx - hw1, y1); lineTo(cx + hw1, y1)
                    lineTo(cx + hw2, y2); lineTo(cx - hw2, y2); close()
                }
                drawPath(p, color = STAR_POWER_CYAN.copy(alpha = 0.14f))
            }
        }

        // Active Inpaint / Loop bar-range purple highlight
        if (highlightStartMs != null && highlightEndMs != null && highlightEndMs > now - PAST_TAIL_MS && highlightStartMs < now + LOOKAHEAD_MS) {
            val y1 = yForMs(min(highlightEndMs, now + LOOKAHEAD_MS))
            val y2 = yForMs(max(highlightStartMs, now - PAST_TAIL_MS))
            val hw1 = halfWAtY(y1)
            val hw2 = halfWAtY(y2)
            val p = Path().apply {
                moveTo(cx - hw1, y1); lineTo(cx + hw1, y1)
                lineTo(cx + hw2, y2); lineTo(cx - hw2, y2); close()
            }
            drawPath(p, color = INPAINT_PURPLE.copy(alpha = 0.28f))
        }

        // Lane dividers
        for (i in 0..laneCount) {
            val f = i.toFloat() / laneCount.toFloat()
            val xTop = cx - topHalf + (topHalf * 2f) * f
            val xBot = cx - halfWAtY(h) + (halfWAtY(h) * 2f) * f
            drawLine(
                color = if (i == 0 || i == laneCount) Color(0xFF475569) else Color(0xFF232B3D),
                start = Offset(xTop, topY),
                end = Offset(xBot, h),
                strokeWidth = if (i == 0 || i == laneCount) 2.6f else 1.2f,
            )
        }

        // Scrolling bar gridlines + crisp left-rail bar numbers
        for (bar in bars) {
            if (bar.ms < now - PAST_TAIL_MS) continue
            if (bar.ms > now + LOOKAHEAD_MS) break
            val y = yForMs(bar.ms)
            val hw = halfWAtY(y)
            drawLine(color = Color(0x5594A3B8), start = Offset(cx - hw, y), end = Offset(cx + hw, y), strokeWidth = 1.6f)
            if (y > topY + 26f && y < strikeY + 12f) {
                val tx = (cx - hw - 52f).coerceAtLeast(6f)
                drawContext.canvas.nativeCanvas.drawText("#${bar.bar}", tx, y + 6f, barTextPaint)
            }
        }

        // Section boundary marker lines + floating pill labels
        for (sec in sections) {
            if (sec.ms < now - PAST_TAIL_MS || sec.ms > now + LOOKAHEAD_MS) continue
            val y = yForMs(sec.ms)
            val hw = halfWAtY(y)
            drawLine(color = INPAINT_PURPLE, start = Offset(cx - hw - 10f, y), end = Offset(cx + hw + 10f, y), strokeWidth = 3f)
            if (y > topY + 28f && y < strikeY) {
                val label = sec.name.take(14)
                val tw = secTextPaint.measureText(label)
                val px = (cx - hw - 6f).coerceAtLeast(8f)
                drawRoundRect(
                    color = Color(0xDD4C1D95),
                    topLeft = Offset(px - 6f, y - 24f),
                    size = Size(tw + 12f, 24f),
                    cornerRadius = CornerRadius(6f, 6f),
                )
                drawContext.canvas.nativeCanvas.drawText(label, px, y - 5f, secTextPaint)
            }
        }

        // Strikeline receptor line (visual-only)
        val strikeHw = halfWAtY(strikeY)
        drawLine(color = Color(0xFF64748B), start = Offset(cx - strikeHw, strikeY), end = Offset(cx + strikeHw, strikeY), strokeWidth = 3f)

        val hitGlowMask = IntArray(laneCount)

        if (track != null && track.notes.isNotEmpty()) {
            val startIdx = lowerBoundNotes(track.notes, now - PAST_TAIL_MS)
            val maxNotesEnd = now + LOOKAHEAD_MS
            for (idx in startIdx until track.notes.size) {
                val n = track.notes[idx]
                if (n.ms > maxNotesEnd) break
                val isSp = (n.flags and FLAG_STAR_POWER) != 0
                val inHitWindow = now in (n.ms - 55L)..(n.ms + max(90L, n.durMs))
                val pastAlpha = if (n.ms < now && n.durMs <= 60L) {
                    (1f - ((now - n.ms).toFloat() / PAST_TAIL_MS.toFloat())).coerceIn(0f, 1f)
                } else 1f
                if (pastAlpha <= 0.02f) continue

                if (isDrums) {
                    val y = yForMs(n.ms)
                    val hw = halfWAtY(y)
                    val scale = (0.45f + 0.55f * ((y - topY) / deckH)).coerceIn(0.45f, 1.12f)
                    if ((n.mask and 1) != 0) {
                        val barColor = if (isSp) STAR_POWER_CYAN else if ((n.mask and DRUM_DOUBLE_KICK_BIT) != 0) Color(0xFFFF6B35) else KICK_GOLD
                        drawRoundRect(
                            color = barColor.copy(alpha = pastAlpha),
                            topLeft = Offset(cx - hw * 0.96f, y - 5.5f * scale),
                            size = Size(hw * 1.92f, 11f * scale),
                            cornerRadius = CornerRadius(4f, 4f),
                        )
                    }
                    for (lane in 0 until 4) {
                        if ((n.mask and (1 shl (lane + 1))) == 0) continue
                        if (inHitWindow) hitGlowMask[lane] = 1
                        val lx = laneX(lane, y)
                        val isCymbal = when (lane) {
                            1 -> (n.flags and FLAG_CYMBAL_YELLOW) != 0
                            2 -> (n.flags and FLAG_CYMBAL_BLUE) != 0
                            3 -> (n.flags and FLAG_CYMBAL_GREEN) != 0
                            else -> false
                        }
                        val col = (if (isSp) STAR_POWER_CYAN else DRUM_LANE_COLORS[lane]).copy(alpha = pastAlpha)
                        val rx = (hw * 2f / laneCount) * 0.36f
                        if (isCymbal) {
                            drawOval(color = Color.Black.copy(alpha = 0.55f * pastAlpha), topLeft = Offset(lx - rx - 1f, y - 9f * scale), size = Size(rx * 2f + 2f, 20f * scale))
                            drawOval(color = col, topLeft = Offset(lx - rx, y - 11f * scale), size = Size(rx * 2f, 20f * scale))
                            drawOval(color = Color.White.copy(alpha = pastAlpha), topLeft = Offset(lx - rx * 0.38f, y - 4f * scale), size = Size(rx * 0.76f, 6f * scale))
                        } else {
                            drawRoundRect(color = Color.Black.copy(alpha = 0.5f * pastAlpha), topLeft = Offset(lx - rx - 1f, y - 6f * scale), size = Size(rx * 2f + 2f, 16f * scale), cornerRadius = CornerRadius(6f, 6f))
                            drawRoundRect(color = col, topLeft = Offset(lx - rx, y - 8f * scale), size = Size(rx * 2f, 15f * scale), cornerRadius = CornerRadius(6f, 6f))
                        }
                    }
                } else {
                    val yHead = yForMs(n.ms)
                    val isHopo = (n.flags and FLAG_HOPO) != 0
                    val isTap = (n.flags and FLAG_TAP) != 0
                    val headHw = halfWAtY(yHead)
                    val scale = (0.45f + 0.55f * ((yHead - topY) / deckH)).coerceIn(0.42f, 1.12f)
                    val activeFrets = (0 until 5).filter { (n.mask and (1 shl it)) != 0 }

                    // Sustain ribbons clipped at strikeline
                    if (n.durMs > 60L) {
                        val tailMs = min(n.ms + n.durMs, maxNotesEnd)
                        val clampedHeadMs = if (n.ms < now && n.ms + n.durMs > now) now else n.ms
                        if (tailMs > clampedHeadMs) {
                            val ySStart = yForMs(clampedHeadMs)
                            val ySEnd = yForMs(tailMs)
                            for (f in activeFrets) {
                                val col = if (isSp) STAR_POWER_CYAN else FRET_COLORS[f]
                                val x1 = laneX(f, ySStart)
                                val x2 = laneX(f, ySEnd)
                                val w1 = (halfWAtY(ySStart) * 2f / laneCount) * 0.14f
                                val w2 = (halfWAtY(ySEnd) * 2f / laneCount) * 0.14f
                                val sp = Path().apply {
                                    moveTo(x1 - w1, ySStart); lineTo(x1 + w1, ySStart)
                                    lineTo(x2 + w2, ySEnd); lineTo(x2 - w2, ySEnd); close()
                                }
                                drawPath(sp, color = col.copy(alpha = 0.72f))
                            }
                        }
                    }

                    // Chord bar
                    if (activeFrets.size >= 2) {
                        val xLeft = laneX(activeFrets.first(), yHead)
                        val xRight = laneX(activeFrets.last(), yHead)
                        drawLine(
                            color = (if (isSp) STAR_POWER_CYAN else Color.White).copy(alpha = 0.58f * pastAlpha),
                            start = Offset(xLeft, yHead),
                            end = Offset(xRight, yHead),
                            strokeWidth = 6f * scale,
                        )
                    }

                    for (f in activeFrets) {
                        if (inHitWindow) hitGlowMask[f] = 1
                        val lx = laneX(f, yHead)
                        val col = (if (isSp) STAR_POWER_CYAN else FRET_COLORS[f]).copy(alpha = pastAlpha)
                        val rx = (headHw * 2f / laneCount) * 0.37f
                        val ry = 12.5f * scale
                        if (isSp) {
                            drawOval(color = STAR_POWER_CYAN.copy(alpha = 0.34f * pastAlpha), topLeft = Offset(lx - rx * 1.25f, yHead - ry * 1.35f), size = Size(rx * 2.5f, ry * 2.7f))
                        }
                        // Dark beveled rim shadow
                        drawOval(color = Color.Black.copy(alpha = 0.65f * pastAlpha), topLeft = Offset(lx - rx - 1f, yHead - ry + 2.5f * scale), size = Size(rx * 2f + 2f, ry * 2f))
                        // Main gem body
                        drawOval(color = col, topLeft = Offset(lx - rx, yHead - ry), size = Size(rx * 2f, ry * 2f))
                        if (isHopo) {
                            drawOval(color = Color.White.copy(alpha = pastAlpha), topLeft = Offset(lx - rx * 0.56f, yHead - ry * 0.56f), size = Size(rx * 1.12f, ry * 1.12f))
                        } else if (isTap) {
                            drawOval(color = Color(0xFF0B0E14).copy(alpha = pastAlpha), topLeft = Offset(lx - rx * 0.58f, yHead - ry * 0.58f), size = Size(rx * 1.16f, ry * 1.16f))
                            drawOval(color = STAR_POWER_CYAN.copy(alpha = pastAlpha), topLeft = Offset(lx - rx * 0.72f, yHead - ry * 0.72f), size = Size(rx * 1.44f, ry * 1.44f), style = Stroke(width = 2.4f))
                        } else {
                            drawOval(color = Color.White.copy(alpha = 0.38f * pastAlpha), topLeft = Offset(lx - rx * 0.68f, yHead - ry * 0.68f), size = Size(rx * 1.36f, ry * 1.36f), style = Stroke(width = 2f))
                            drawOval(color = Color.White.copy(alpha = 0.55f * pastAlpha), topLeft = Offset(lx - rx * 0.32f, yHead - ry * 0.62f), size = Size(rx * 0.64f, ry * 0.42f))
                        }
                    }
                }
            }
        }

        // Visual-only strikeline receptor rings with subtle hit burst glow
        for (lane in 0 until laneCount) {
            val lx = laneX(lane, strikeY)
            val rx = (strikeHw * 2f / laneCount) * 0.39f
            val ry = 12f
            val col = if (isDrums) DRUM_LANE_COLORS[lane] else FRET_COLORS[lane]
            val lit = hitGlowMask[lane] == 1
            if (lit) {
                drawOval(color = col.copy(alpha = 0.35f), topLeft = Offset(lx - rx * 1.35f, strikeY - ry * 1.55f), size = Size(rx * 2.7f, ry * 3.1f))
            }
            drawOval(
                color = if (lit) col.copy(alpha = 0.70f) else Color(0xFF1E293B).copy(alpha = 0.75f),
                topLeft = Offset(lx - rx, strikeY - ry),
                size = Size(rx * 2f, ry * 2f),
            )
            drawOval(
                color = if (lit) Color.White else col.copy(alpha = 0.88f),
                topLeft = Offset(lx - rx, strikeY - ry),
                size = Size(rx * 2f, ry * 2f),
                style = Stroke(width = if (lit) 3.6f else 2.4f),
            )
        }

        // Horizon fade gradient at top
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(Color(0xFF0B0E14), Color.Transparent),
                startY = 0f,
                endY = h * 0.22f,
            ),
            size = Size(w, h * 0.22f),
        )
    }
}
