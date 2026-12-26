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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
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
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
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
private val PEAK_AMBER = Color(0xFFF59E0B)
private val CALM_SLATE = Color(0xFF475569)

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

private data class SectionSummary(
    val section: PreviewSection,
    val prettyName: String,
    val noteCount: Int,
    val nps: Double,
)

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

private fun computeDensityBins(track: PreviewTrack?, durationMs: Long): List<Float> {
    val serverBins = track?.densityBins.orEmpty()
    if (serverBins.isNotEmpty()) return serverBins
    val notes = track?.notes.orEmpty()
    val totalMs = max(1000L, durationMs).toDouble()
    val numBins = 80
    if (notes.isEmpty()) return emptyList()
    val counts = FloatArray(numBins)
    var maxCount = 0f
    for (n in notes) {
        val idx = ((n.ms.toDouble() / totalMs) * numBins).toInt().coerceIn(0, numBins - 1)
        counts[idx] += 1f
        if (counts[idx] > maxCount) maxCount = counts[idx]
    }
    return if (maxCount <= 0f) emptyList() else counts.map { (it / maxCount).coerceIn(0f, 1f) }
}

private fun findNearestBarNum(bars: List<PreviewBar>, targetMs: Long): Int {
    if (bars.isEmpty()) return 1
    var best = bars.first()
    var bestDist = Long.MAX_VALUE
    for (b in bars) {
        if (targetMs in b.ms..b.endMs) return b.bar
        val d = abs(b.ms - targetMs)
        if (d < bestDist) {
            bestDist = d
            best = b
        }
    }
    return best.bar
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
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val usePinnedStage = screenHeightDp >= 720

    var activeBase by remember(base) { mutableStateOf(base) }
    var fallbackNotice by remember { mutableStateOf<String?>(null) }

    // Live chart (Take A) and optional Draft chart (Take B) for instant A/B compare
    var liveChart by remember { mutableStateOf<PreviewChart?>(null) }
    var liveReport by remember { mutableStateOf<SongReport?>(null) }
    var draftTake by remember { mutableStateOf<TakeInfo?>(null) }
    var draftChart by remember { mutableStateOf<PreviewChart?>(null) }
    var draftReport by remember { mutableStateOf<SongReport?>(null) }
    var viewingDraft by remember { mutableStateOf(false) }

    // 3-mode visual A/B comparison: "ghost" | "split" | "solo"
    var abViewMode by remember { mutableStateOf("ghost") }
    var compactHighwayUserToggle by remember { mutableStateOf<Boolean?>(null) }
    var showMapGuide by remember { mutableStateOf(false) }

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
    var auditionStem by remember(song.folder) { mutableStateOf("mix") }
    var auditionLoadedStem by remember(song.folder) { mutableStateOf("mix") }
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

    // Redo Section state
    var inpaintStartBar by remember { mutableIntStateOf(1) }
    var inpaintEndBar by remember { mutableIntStateOf(4) }
    var inpaintAllDiffs by remember { mutableStateOf(false) }
    var redoControls by remember { mutableStateOf(ChartStyleControls()) }
    var lastRedoWasFull by remember { mutableStateOf(false) }

    // Manual Quick-Edit & Tap-to-Guide state
    var redoSubTab by remember { mutableStateOf("quick") } // "ai" | "quick" | "tap"
    var tapMode5Lane by remember { mutableStateOf(false) }
    var recordingTaps by remember { mutableStateOf(false) }
    var recordedTapsMs by remember { mutableStateOf<List<Long>>(emptyList()) }
    var recordedLaneTaps by remember { mutableStateOf<List<Pair<Long, Int>>>(emptyList()) }
    var snapToAudio by remember { mutableStateOf(true) }
    var tapHopoMode by remember { mutableStateOf(true) }
    var quickEditBusy by remember { mutableStateOf(false) }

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
            jobMsg = "Loading ${cleanTakeLabel(info.label)} for A/B compare..."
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
            if (!usePinnedStage) scrollState.animateScrollTo(0)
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
                val mediaItem = MediaItem.fromUri(api.stemAudioUrl(targetBase, song.folder, auditionStem, reloadNonce))
                player.setMediaItem(mediaItem)
                player.prepare()
                player.playbackParameters = PlaybackParameters(playbackSpeed)
                auditionLoadedStem = auditionStem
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

    // Switch audition stem seamlessly while keeping current playhead
    LaunchedEffect(auditionStem, activeBase) {
        if (loading || auditionStem == auditionLoadedStem) return@LaunchedEffect
        val resumePos = player.currentPosition.coerceAtLeast(0L)
        val wasPlaying = player.isPlaying
        val mediaItem = MediaItem.fromUri(api.stemAudioUrl(activeBase, song.folder, auditionStem, reloadNonce))
        player.setMediaItem(mediaItem)
        player.prepare()
        player.seekTo(resumePos)
        player.playbackParameters = PlaybackParameters(playbackSpeed)
        if (wasPlaying) player.play()
        auditionLoadedStem = auditionStem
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

    val hasDraftCompare = draftTake != null && draftChart != null
    val showingDraft = viewingDraft && hasDraftCompare
    val displayedChart = if (showingDraft) draftChart else liveChart
    val displayedReport = if (showingDraft) (draftReport ?: liveReport) else liveReport
    val referenceChart = if (hasDraftCompare) {
        if (showingDraft) liveChart else draftChart
    } else null

    val liveTrack = liveChart?.parts?.get(selectedPart)?.get(selectedDiff)
    val draftTrack = draftChart?.parts?.get(selectedPart)?.get(selectedDiff)
    val activeTrack = displayedChart?.parts?.get(selectedPart)?.get(selectedDiff)
    val referenceTrack = referenceChart?.parts?.get(selectedPart)?.get(selectedDiff)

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
        studioTab == "redo" -> selectedBarStart?.ms
        hasDraftCompare && draftTake?.regionMs != null -> draftTake!!.regionMs!!.first
        loopEnabled && loopEndMs > loopStartMs -> loopStartMs
        else -> null
    }
    val highlightEndMs = when {
        studioTab == "redo" -> selectedBarEnd?.endMs
        hasDraftCompare && draftTake?.regionMs != null -> draftTake!!.regionMs!!.second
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

    val sectionSummaries = remember(jumpSections, activeTrack) {
        val notes = activeTrack?.notes.orEmpty()
        jumpSections.map { sec ->
            val (cnt, nps) = computeSectionStats(sec, notes)
            SectionSummary(
                section = sec,
                prettyName = formatSectionTitle(sec.name),
                noteCount = cnt,
                nps = nps,
            )
        }
    }

    fun selectSectionForRedo(sec: PreviewSection, enableLoop: Boolean = false) {
        inpaintStartBar = sec.startBar.coerceIn(1, maxBarNum)
        inpaintEndBar = sec.endBar.coerceIn(inpaintStartBar, maxBarNum)
        loopStartMs = max(0L, sec.ms)
        loopEndMs = sec.endMs
        if (enableLoop) loopEnabled = true
    }

    fun updateRangeBars(newStart: Int, newEnd: Int) {
        val cs = newStart.coerceIn(1, maxBarNum)
        val ce = newEnd.coerceIn(cs, maxBarNum)
        inpaintStartBar = cs
        inpaintEndBar = ce
        val sb = barsList.firstOrNull { it.bar == cs }
        val eb = barsList.firstOrNull { it.bar == ce }
        if (sb != null && eb != null) {
            loopStartMs = sb.ms
            loopEndMs = eb.endMs
        }
    }

    fun triggerRedoSectionDraft(customControls: ChartStyleControls = redoControls) {
        val sBar = barsList.firstOrNull { it.bar == inpaintStartBar } ?: return
        val eBar = barsList.firstOrNull { it.bar == inpaintEndBar } ?: return
        val secName = jumpSections.firstOrNull { it.startBar == inpaintStartBar && it.endBar == inpaintEndBar }?.let { formatSectionTitle(it.name) }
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
                            jobMsg = "Draft ready — compare Ghost / Split above!"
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
                            if (!usePinnedStage) scrollState.animateScrollTo(0)
                            jobMsg = "Compare A (Before) vs B (New) above! (Update $pcLabel to v2.7.0 for Discard/Undo)"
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
                            jobMsg = "Full draft ready — compare Ghost / Split above!"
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
                            if (!usePinnedStage) scrollState.animateScrollTo(0)
                            jobMsg = "Compare A (Before) vs B (New) above! (Update $pcLabel to v2.7.0 for Discard/Undo)"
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

    val effectiveDensityBins = remember(activeTrack, durationMs) {
        computeDensityBins(activeTrack, durationMs)
    }
    val referenceDensityBins = remember(referenceTrack, durationMs, hasDraftCompare) {
        if (hasDraftCompare) computeDensityBins(referenceTrack, durationMs) else emptyList()
    }

    // Highway height adapts cleanly so pinned top stage always leaves roomy editing controls below
    val isCompactHighway = compactHighwayUserToggle ?: (hasDraftCompare || studioTab == "redo")
    val highwayHeightDp = when {
        hasDraftCompare && abViewMode == "split" -> if (compactHighwayUserToggle == false) 220.dp else 174.dp
        compactHighwayUserToggle == false -> 235.dp
        compactHighwayUserToggle == true -> 158.dp
        isCompactHighway -> 170.dp
        else -> 212.dp
    }

    @Composable
    fun TopStageContent() {
        // Header
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            if (coverBitmap != null) {
                Image(
                    bitmap = coverBitmap!!.asImageBitmap(),
                    contentDescription = "Album art",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)),
                )
            } else {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(Brush.linearGradient(listOf(ChColors.Purple, ChColors.Cyan)))
                ) {
                    Icon(Icons.Rounded.MusicNote, contentDescription = null, tint = Color.White, modifier = Modifier.size(21.dp))
                }
            }
            Column(Modifier.weight(1f)) {
                Text(song.name, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(song.artist, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                Icon(Icons.Rounded.Close, contentDescription = "Close", tint = ChColors.Text, modifier = Modifier.size(19.dp))
            }
        }

        fallbackNotice?.let { notice ->
            Surface(
                color = Color(0xFF2B2212),
                shape = RoundedCornerShape(9.dp),
                border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.55f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(notice, color = Color(0xFFFCD34D), fontSize = 10.5.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
            }
        }

        if (!serverSupportsDrafts && fallbackNotice == null && !loading) {
            Surface(
                color = Color(0xFF2B2212),
                shape = RoundedCornerShape(9.dp),
                border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.55f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "$pcLabel server is on v2.5 — local A/B works; update $pcLabel to v2.7.0 for safe Drafts & Undo.",
                    color = Color(0xFFFCD34D),
                    fontSize = 10.5.sp,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
    }

    @Composable
    fun LoadedStageControls() {
        // Single-line horizontal Health Stats Strip (never steals 2 rows!)
        val rep = displayedReport
        val bpmShow = if ((rep?.bpmMedian ?: 0.0) > 0) rep!!.bpmMedian else (displayedChart?.bpmMedian ?: 0.0)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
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
                        shape = RoundedCornerShape(9.dp),
                        border = BorderStroke(1.dp, if (sel) Color(0xFF0EA5E9) else Color(0xFF2B3245)),
                        onClick = { selectedPart = part },
                        modifier = Modifier.weight(1f).height(32.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(label, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = if (sel) Color(0xFF04141F) else Color.White)
                        }
                    }
                }
            }
        }

        // Compact Difficulty picker with notes · NPS
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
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
                    shape = RoundedCornerShape(9.dp),
                    border = BorderStroke(1.dp, if (sel) col else Color(0xFF2B3245)),
                    onClick = { selectedDiff = dk },
                    modifier = Modifier.weight(1f).height(46.dp),
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
                    ) {
                        Text(label, fontSize = 11.5.sp, lineHeight = 13.sp, fontWeight = FontWeight.Bold, color = if (sel) col else Color.White, maxLines = 1)
                        val sub = if (dNps != null && dNps > 0.0) "$trackCount · ${"%.1f".format(dNps)}/s" else "$trackCount"
                        Text(sub, fontSize = 9.5.sp, lineHeight = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
            }
        }

        // Upgraded 3-Mode Visual A/B Compare Card (Ghost Overlay | Split A|B | Solo)
        val curDraft = draftTake
        if (curDraft != null && draftChart != null) {
            val isLocalCompare = curDraft.id == LOCAL_AFTER_TAKE_ID
            val cleanLabel = cleanTakeLabel(curDraft.label)
            Surface(
                color = Color(0xFF181326),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, INPAINT_PURPLE.copy(alpha = 0.72f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(horizontal = 9.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    // Row 1: Focus A/B toggle on left + 3-mode view switch on right
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Compact A vs B focus switcher
                        Row(
                            Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(Color(0xFF231C36)).padding(2.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Surface(
                                color = if (!viewingDraft) ChColors.Green else Color.Transparent,
                                shape = RoundedCornerShape(6.dp),
                                onClick = { viewingDraft = false },
                                modifier = Modifier.weight(0.85f).height(28.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        if (isLocalCompare) "A: Prev" else "A: Live",
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = if (!viewingDraft) Color(0xFF071A0E) else Color(0xFFCBD5E1),
                                        maxLines = 1,
                                    )
                                }
                            }
                            Surface(
                                color = if (viewingDraft) INPAINT_PURPLE else Color.Transparent,
                                shape = RoundedCornerShape(6.dp),
                                onClick = { viewingDraft = true },
                                modifier = Modifier.weight(1.15f).height(28.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
                                    Text(
                                        "B: $cleanLabel",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (viewingDraft) Color.White else Color(0xFFCBD5E1),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }

                        // 3-way view mode pill: Ghost | Split | Solo
                        Row(
                            Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xFF0F131D)).padding(2.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            listOf("ghost" to "Ghost", "split" to "Split", "solo" to "Solo").forEach { (id, lbl) ->
                                val activeMode = abViewMode == id
                                Surface(
                                    color = if (activeMode) ChColors.Cyan else Color.Transparent,
                                    shape = RoundedCornerShape(6.dp),
                                    onClick = { abViewMode = id },
                                    modifier = Modifier.height(28.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 7.dp)) {
                                        Text(
                                            lbl,
                                            fontSize = 9.5.sp,
                                            fontWeight = if (activeMode) FontWeight.ExtraBold else FontWeight.SemiBold,
                                            color = if (activeMode) Color(0xFF04141F) else Color(0xFF94A3B8),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Row 2: Diff stats + visual legend
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        curDraft.diffVsActive?.let { d ->
                            Text(
                                (if (isLocalCompare) "vs Prev: " else "Diff: ") + d.formatCompact(),
                                fontSize = 10.5.sp,
                                color = Color(0xFFD8B4FE),
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (abViewMode == "ghost") {
                            Text(
                                "● Solid = ${if (showingDraft) "B (New)" else "A (Live)"}   ◌ Ghost = ${if (showingDraft) "A (Old)" else "B (Draft)"}   ◯ Purple = Changed",
                                fontSize = 9.sp,
                                color = Color(0xFF94A3B8),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else if (abViewMode == "split") {
                            Text(
                                "Synced side-by-side · Purple rim on B marks added/changed notes",
                                fontSize = 9.sp,
                                color = Color(0xFF94A3B8),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    // Row 3: Compact action buttons
                    if (isLocalCompare) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                enabled = !jobRunning,
                                onClick = {
                                    if (lastRedoWasFull) triggerFullRerollDraft()
                                    else triggerRedoSectionDraft()
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.weight(1f).height(34.dp),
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
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.weight(1.2f).height(34.dp),
                            ) {
                                Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Done", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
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
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                modifier = Modifier.weight(0.95f).height(34.dp),
                            ) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = Color(0xFFFCA5A5), modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(3.dp))
                                Text("Drop", fontSize = 10.5.sp, color = Color(0xFFFCA5A5), maxLines = 1)
                            }
                            OutlinedButton(
                                enabled = !jobRunning,
                                onClick = {
                                    if (lastRedoWasFull) triggerFullRerollDraft()
                                    else triggerRedoSectionDraft()
                                },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                modifier = Modifier.weight(0.95f).height(34.dp),
                            ) {
                                Icon(Icons.Rounded.Casino, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(3.dp))
                                Text("Retry", fontSize = 10.5.sp, maxLines = 1)
                            }
                            Button(
                                enabled = !jobRunning,
                                onClick = { applyTakeAndBgSync(curDraft.id) },
                                colors = ButtonDefaults.buttonColors(containerColor = ChColors.Green, contentColor = ChColors.GreenDark),
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                modifier = Modifier.weight(1.18f).height(34.dp),
                            ) {
                                Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(3.dp))
                                Text("Keep & Sync", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }

        // 2D Scrolling Note Highway (supports Ghost Overlay, Side-by-Side Split A|B, and Solo)
        Box(
            Modifier
                .fillMaxWidth()
                .height(highwayHeightDp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF0B0E14))
        ) {
            if (hasDraftCompare && abViewMode == "split") {
                val isLocal = draftTake?.id == LOCAL_AFTER_TAKE_ID
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    Box(Modifier.weight(1f).fillMaxHeight().background(Color(0xFF0D1119))) {
                        NoteHighwayCanvas(
                            track = liveTrack,
                            bars = liveChart?.bars.orEmpty(),
                            sections = liveChart?.sections.orEmpty(),
                            isDrums = selectedPart == "drums",
                            playheadMs = playheadMs,
                            highlightStartMs = highlightStartMs,
                            highlightEndMs = highlightEndMs,
                            compactPane = true,
                            modifier = Modifier.fillMaxSize(),
                        )
                        Surface(
                            color = ChColors.Green.copy(alpha = 0.90f),
                            shape = RoundedCornerShape(5.dp),
                            modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                        ) {
                            Text(
                                if (isLocal) "A · PREV" else "A · LIVE",
                                fontSize = 8.5.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFF071A0E),
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    Box(Modifier.width(1.dp).fillMaxHeight().background(INPAINT_PURPLE.copy(alpha = 0.65f)))
                    Box(Modifier.weight(1f).fillMaxHeight().background(Color(0xFF100E1B))) {
                        NoteHighwayCanvas(
                            track = draftTrack,
                            bars = draftChart?.bars.orEmpty(),
                            sections = draftChart?.sections.orEmpty(),
                            isDrums = selectedPart == "drums",
                            playheadMs = playheadMs,
                            highlightStartMs = highlightStartMs,
                            highlightEndMs = highlightEndMs,
                            highlightDiffVs = liveTrack,
                            compactPane = true,
                            modifier = Modifier.fillMaxSize(),
                        )
                        Surface(
                            color = INPAINT_PURPLE.copy(alpha = 0.92f),
                            shape = RoundedCornerShape(5.dp),
                            modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                        ) {
                            Text(
                                if (isLocal) "B · NEW" else "B · DRAFT",
                                fontSize = 8.5.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            } else {
                NoteHighwayCanvas(
                    track = activeTrack,
                    bars = barsList,
                    sections = displayedChart?.sections.orEmpty(),
                    isDrums = selectedPart == "drums",
                    playheadMs = playheadMs,
                    highlightStartMs = highlightStartMs,
                    highlightEndMs = highlightEndMs,
                    referenceTrack = if (hasDraftCompare && abViewMode == "ghost") referenceTrack else null,
                    enableGhostDiff = hasDraftCompare && abViewMode == "ghost",
                    modifier = Modifier.fillMaxSize(),
                )

                // Corner indicator when comparing A/B takes in Ghost / Solo mode
                val cornerTake = draftTake
                if (cornerTake != null && draftChart != null) {
                    val isLocal = cornerTake.id == LOCAL_AFTER_TAKE_ID
                    val badgeText = when {
                        abViewMode == "ghost" && showingDraft -> "B + GHOST A"
                        abViewMode == "ghost" -> "A + GHOST B"
                        showingDraft && isLocal -> "NEW B"
                        showingDraft -> "DRAFT B"
                        isLocal -> "BEFORE A"
                        else -> "LIVE A"
                    }
                    Surface(
                        color = (if (showingDraft) INPAINT_PURPLE else Color(0xFF22C55E)).copy(alpha = 0.9f),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.align(Alignment.TopEnd).padding(7.dp),
                    ) {
                        Text(
                            badgeText,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = if (showingDraft) Color.White else Color(0xFF071A0E),
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }
            }

            // Expand / compact highway height toggle (centered in Split mode so neither pane is covered)
            Surface(
                color = Color(0xCC0F172A),
                border = BorderStroke(1.dp, Color(0x44FFFFFF)),
                shape = RoundedCornerShape(8.dp),
                onClick = { compactHighwayUserToggle = !isCompactHighway },
                modifier = Modifier
                    .align(if (hasDraftCompare && abViewMode == "split") Alignment.TopCenter else Alignment.TopStart)
                    .padding(horizontal = 6.dp, vertical = 6.dp),
            ) {
                Icon(
                    imageVector = if (isCompactHighway) Icons.Rounded.UnfoldMore else Icons.Rounded.UnfoldLess,
                    contentDescription = if (isCompactHighway) "Expand Highway" else "Compact Highway",
                    tint = Color(0xFFCBD5E1),
                    modifier = Modifier.padding(4.dp).size(15.dp),
                )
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
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp, start = 36.dp, end = 36.dp),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            activePhrase.words.take(10).forEach { w ->
                                val sung = now >= w.ms
                                Text(
                                    w.text,
                                    fontSize = 11.sp,
                                    fontWeight = if (sung) FontWeight.Bold else FontWeight.Normal,
                                    color = if (sung) Color(0xFF38BDF8) else Color(0xFFCBD5E1),
                                )
                            }
                        }
                    }
                }
            }
        }

        // Unified Transport Bar + Loop + Segmented Speed Control
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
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
            Text(
                "${fmtTime(playheadMs.longValue)} / ${fmtTime(durationMs)}",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = ChColors.Text,
                modifier = Modifier.weight(1f).padding(start = 3.dp),
                maxLines = 1,
                softWrap = false,
            )
            Surface(
                color = if (loopEnabled) ChColors.Purple else ChColors.SurfaceHigh,
                shape = RoundedCornerShape(9.dp),
                border = BorderStroke(1.dp, if (loopEnabled) ChColors.PurpleBright else ChColors.Border),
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
                    Icon(Icons.Rounded.Repeat, contentDescription = "Loop", tint = Color.White, modifier = Modifier.size(14.dp))
                    Text("Loop", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, softWrap = false)
                }
            }
            Row(
                Modifier.height(36.dp).clip(RoundedCornerShape(9.dp)).background(Color(0xFF151A26)).padding(2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf(0.5f to ".5×", 0.75f to ".75×", 1f to "1×").forEach { (sp, lbl) ->
                    val sel = abs(playbackSpeed - sp) < 0.01f
                    Surface(
                        color = if (sel) Color(0xFF38BDF8) else Color.Transparent,
                        shape = RoundedCornerShape(7.dp),
                        onClick = {
                            playbackSpeed = sp
                            player.playbackParameters = PlaybackParameters(sp)
                        },
                        modifier = Modifier.fillMaxHeight(),
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 7.dp)) {
                            Text(
                                lbl,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (sel) Color(0xFF04141F) else Color(0xFFCBD5E1),
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }

        // Explained & Interactive Note-Density Song Map Card
        SongDensityMapCard(
            densityBins = effectiveDensityBins,
            referenceDensityBins = referenceDensityBins,
            maxBinNps = activeTrack?.maxBinNps ?: 0.0,
            notes = activeTrack?.notes.orEmpty(),
            bars = barsList,
            sections = jumpSections,
            durationMs = max(1000L, durationMs),
            playheadMs = playheadMs,
            highlightStartMs = highlightStartMs,
            highlightEndMs = highlightEndMs,
            editableRange = studioTab == "redo",
            showGuide = showMapGuide,
            onToggleGuide = { showMapGuide = !showMapGuide },
            onSeek = { targetMs ->
                playheadMs.longValue = targetMs
                player.seekTo(targetMs)
            },
            onSectionTap = { sec ->
                playheadMs.longValue = sec.ms
                player.seekTo(sec.ms)
                selectSectionForRedo(sec, enableLoop = (studioTab == "redo"))
            },
            onRangeBarsChanged = { newStart, newEnd ->
                updateRangeBars(newStart, newEnd)
            },
        )

        // Active job progress banner (pinned above tabs so always visible!)
        if (jobMsg != null || jobRunning) {
            Surface(
                color = if (jobError) Color(0xFF2B1418) else Color(0xFF142029),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, if (jobError) Color(0xFFEF4444).copy(alpha = 0.6f) else Color(0xFF38BDF8).copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (jobRunning) {
                        LinearProgressIndicator(progress = { (jobPct.coerceIn(0, 100)) / 100f }, modifier = Modifier.fillMaxWidth().height(5.dp))
                    }
                    Text(jobMsg ?: "Working...", fontSize = 11.sp, color = if (jobError) Color(0xFFFCA5A5) else Color(0xFFBAE6FD), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        // 3 Focused Bottom Studio Tabs with Material Vector Icons
        Surface(
            color = ChColors.Surface,
            shape = RoundedCornerShape(13.dp),
            border = BorderStroke(1.dp, ChColors.Border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(Modifier.fillMaxWidth().padding(3.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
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
                        modifier = Modifier.weight(1f).height(36.dp),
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
    }

    @Composable
    fun BottomStudioTabContent() {
        when (studioTab) {
            "listen" -> {
                Surface(color = Color(0xFF181C26), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        SectionHeaderRow(icon = Icons.Rounded.GraphicEq, title = "Audition Stem (Solo Listen)", accent = ChColors.Green)
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(
                                "mix" to "Full Mix",
                                "lead_guitar" to "Lead Gtr",
                                "guitar" to "Guitar",
                                "keys" to "Keys/Synth",
                                "vocals" to "Vocals",
                                "drums" to "Drums",
                                "bass" to "Bass",
                            ).forEach { (sid, label) ->
                                val sel = auditionStem == sid
                                FilterChip(
                                    selected = sel,
                                    onClick = { auditionStem = sid },
                                    label = { Text(label, fontSize = 11.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium) },
                                )
                            }
                        }
                        if (auditionStem != "mix") {
                            Text(
                                "Soloing '$auditionStem' — first load runs 6-stem separation once & caches it for instant switches.",
                                fontSize = 10.sp,
                                color = Color(0xFF94A3B8),
                            )
                        }
                        HorizontalDivider(color = Color(0xFF262D40))
                        SectionHeaderRow(icon = Icons.Rounded.Headphones, title = "Jump to Section", accent = ChColors.Cyan)
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val now = playheadMs.longValue
                            sectionSummaries.forEach { ss ->
                                val sec = ss.section
                                val active = now >= sec.ms && now < sec.endMs
                                SectionPreviewCard(
                                    summary = ss,
                                    selected = active,
                                    accent = ChColors.Cyan,
                                    onClick = {
                                        playheadMs.longValue = sec.ms
                                        player.seekTo(sec.ms)
                                        selectSectionForRedo(sec, enableLoop = false)
                                    },
                                )
                            }
                        }
                        if (sectionSummaries.isNotEmpty()) {
                            val currentSec = sectionSummaries.firstOrNull { playheadMs.longValue in it.section.ms until it.section.endMs }
                                ?: sectionSummaries.firstOrNull { it.section.startBar == inpaintStartBar && it.section.endBar == inpaintEndBar }
                                ?: sectionSummaries.first()
                            Surface(
                                color = ChColors.Purple.copy(alpha = 0.18f),
                                border = BorderStroke(1.dp, ChColors.PurpleBright.copy(alpha = 0.55f)),
                                shape = RoundedCornerShape(10.dp),
                                onClick = {
                                    selectSectionForRedo(currentSec.section, enableLoop = true)
                                    playheadMs.longValue = max(0L, currentSec.section.ms - 600L)
                                    player.seekTo(playheadMs.longValue)
                                    studioTab = "redo"
                                },
                                modifier = Modifier.fillMaxWidth().height(40.dp),
                            ) {
                                Row(
                                    Modifier.fillMaxSize().padding(horizontal = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                        Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = ChColors.PurpleBright, modifier = Modifier.size(16.dp))
                                        Text(
                                            "Redo ${currentSec.prettyName} (Bars ${currentSec.section.startBar}–${currentSec.section.endBar})",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null, tint = ChColors.PurpleBright, modifier = Modifier.size(16.dp))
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
                    Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionHeaderRow(icon = Icons.Rounded.AutoAwesome, title = "Pick Section to Remake", accent = ChColors.PurpleBright)

                        // Visual Horizontal Section Cards (shows name, bars, timestamp, notes & NPS!)
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            sectionSummaries.forEach { ss ->
                                val sec = ss.section
                                val sel = inpaintStartBar == sec.startBar && inpaintEndBar == sec.endBar
                                SectionPreviewCard(
                                    summary = ss,
                                    selected = sel,
                                    accent = INPAINT_PURPLE,
                                    onClick = {
                                        selectSectionForRedo(sec, enableLoop = true)
                                        playheadMs.longValue = max(0L, sec.ms - 800L)
                                        player.seekTo(playheadMs.longValue)
                                    },
                                )
                            }
                        }

                        // Quick-Grab Pills from current playhead
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            QuickRangePill(
                                icon = Icons.Rounded.MyLocation,
                                label = "Here (4 Bars)",
                                onClick = {
                                    val sb = findNearestBarNum(barsList, playheadMs.longValue)
                                    updateRangeBars(sb, min(maxBarNum, sb + 3))
                                    loopEnabled = true
                                },
                            )
                            QuickRangePill(
                                icon = Icons.Rounded.MyLocation,
                                label = "Here (8 Bars)",
                                onClick = {
                                    val sb = findNearestBarNum(barsList, playheadMs.longValue)
                                    updateRangeBars(sb, min(maxBarNum, sb + 7))
                                    loopEnabled = true
                                },
                            )
                            QuickRangePill(
                                icon = Icons.Rounded.CenterFocusStrong,
                                label = "Current Sec",
                                onClick = {
                                    val sec = jumpSections.firstOrNull { playheadMs.longValue in it.ms until it.endMs }
                                        ?: jumpSections.firstOrNull()
                                    if (sec != null) {
                                        selectSectionForRedo(sec, enableLoop = true)
                                    }
                                },
                            )
                        }

                        // Always-visible 36dp side-by-side Start/End bar steppers
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            BarRangeStepperTile(
                                title = "Start Bar",
                                barNum = inpaintStartBar,
                                timeText = fmtTime(selectedBarStart?.ms ?: 0L),
                                canDec = inpaintStartBar > 1,
                                canInc = inpaintStartBar < maxBarNum,
                                onDec = { updateRangeBars(inpaintStartBar - 1, inpaintEndBar) },
                                onInc = {
                                    val ns = min(maxBarNum, inpaintStartBar + 1)
                                    updateRangeBars(ns, max(ns, inpaintEndBar))
                                },
                                modifier = Modifier.weight(1f),
                            )
                            BarRangeStepperTile(
                                title = "End Bar",
                                barNum = inpaintEndBar,
                                timeText = fmtTime(selectedBarEnd?.endMs ?: 0L),
                                canDec = inpaintEndBar > inpaintStartBar,
                                canInc = inpaintEndBar < maxBarNum,
                                onDec = { updateRangeBars(inpaintStartBar, inpaintEndBar - 1) },
                                onInc = { updateRangeBars(inpaintStartBar, inpaintEndBar + 1) },
                                modifier = Modifier.weight(1f),
                            )
                        }

                        // Clean 3-mode sub-tab switcher inside Redo so it's never cluttered
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xFF0E121B)).padding(3.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            listOf(
                                "ai" to "AI Redo",
                                "quick" to "Quick Edit",
                                "tap" to "Tap & Notes",
                            ).forEach { (id, lbl) ->
                                val sel = redoSubTab == id
                                Surface(
                                    color = if (sel) ChColors.Purple else Color.Transparent,
                                    shape = RoundedCornerShape(8.dp),
                                    onClick = { redoSubTab = id },
                                    modifier = Modifier.weight(1f).height(34.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            lbl,
                                            fontSize = 11.5.sp,
                                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                                            color = if (sel) Color.White else ChColors.Muted,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }

                        // Shared helper for instant zero-AI edits saved as Draft B
                        val secStartMs = selectedBarStart?.ms ?: 0L
                        val secEndMs = selectedBarEnd?.endMs ?: max(secStartMs + 2000L, durationMs)
                        val activeBaseTakeId = if (viewingDraft && draftTake != null) draftTake!!.id else "live"
                        val secNoteCount = activeTrack?.notes?.count { it.ms in secStartMs..secEndMs } ?: 0
                        fun runInstantEdit(
                            action: String,
                            deltaMs: Int = 0,
                            taps: List<Long> = emptyList(),
                            laneTaps: List<Pair<Long, Int>> = emptyList(),
                            noteMs: Long = playheadMs.longValue,
                            noteAction: String = "",
                            fret: Int? = null,
                        ) {
                            if (quickEditBusy || jobRunning) return
                            quickEditBusy = true
                            jobError = false
                            jobMsg = "Saving edit as Draft B..."
                            scope.launch {
                                try {
                                    val tk = api.editSection(
                                        base = activeBase,
                                        folder = song.folder,
                                        action = action,
                                        part = selectedPart,
                                        difficulty = selectedDiff,
                                        startMs = secStartMs,
                                        endMs = secEndMs,
                                        regionBars = listOf(inpaintStartBar, inpaintEndBar),
                                        baseTake = activeBaseTakeId,
                                        deltaMs = deltaMs,
                                        tapTimestampsMs = taps,
                                        laneTaps = laneTaps,
                                        snapToAudio = snapToAudio,
                                        hopoMode = tapHopoMode,
                                        noteMs = noteMs,
                                        noteAction = noteAction,
                                        fret = fret,
                                    )
                                    if (tk != null) {
                                        refreshTakes(activeBase)
                                        loadDraftTake(activeBase, tk)
                                        viewingDraft = true
                                        jobMsg = "Draft B saved (${tk.label}) — preview above, then tap Keep & Sync."
                                        if (action == "stamp_taps") {
                                            recordingTaps = false
                                            recordedTapsMs = emptyList()
                                        } else if (action == "stamp_5lane") {
                                            recordingTaps = false
                                            recordedLaneTaps = emptyList()
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    jobError = true
                                    jobMsg = e.message ?: "Edit failed"
                                } finally {
                                    quickEditBusy = false
                                }
                            }
                        }

                        if (redoSubTab == "ai") {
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
                                text = "Draft Section (Bars $inpaintStartBar–$inpaintEndBar)",
                                colors = listOf(Color(0xFF8B5CF6), Color(0xFF6366F1)),
                                contentColor = Color.White,
                                enabled = !jobRunning && barsList.isNotEmpty() && selectedPart in listOf("guitar", "bass", "drums"),
                                height = 48.dp,
                                onClick = { triggerRedoSectionDraft() },
                            )
                            Text(
                                if (serverSupportsDrafts) {
                                    "Saves as a safe Draft B first — compare with Ghost or Split before tapping Keep & Sync."
                                } else {
                                    "$pcLabel is on v2.5 (writes live immediately). You'll still get instant A/B compare right after it finishes!"
                                },
                                fontSize = 10.sp,
                                color = if (serverSupportsDrafts) Color(0xFF94A3B8) else Color(0xFFFCD34D),
                            )
                        } else if (redoSubTab == "quick") {
                            Text(
                                "Instant fixes for Bars $inpaintStartBar–$inpaintEndBar ($secNoteCount notes) — zero AI wait, always saved safely as Draft B.",
                                fontSize = 11.sp,
                                color = Color(0xFF94A3B8),
                            )
                            Surface(
                                color = ChColors.SurfaceHigh,
                                border = BorderStroke(1.dp, ChColors.PurpleBright.copy(alpha = 0.5f)),
                                shape = RoundedCornerShape(10.dp),
                                onClick = { runInstantEdit("viterbi_smooth") },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                                    Text("Pitch-Smooth (AI)", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = ChColors.PurpleBright)
                                    Text("Re-frets Bars $inpaintStartBar–$inpaintEndBar via Basic Pitch + Viterbi to match melody & cut wild jumps.", fontSize = 10.5.sp, color = Color(0xFFCBD5E1))
                                }
                            }
                            Surface(
                                color = ChColors.SurfaceHigh,
                                border = BorderStroke(1.dp, ChColors.Green.copy(alpha = 0.45f)),
                                shape = RoundedCornerShape(10.dp),
                                onClick = { runInstantEdit("hopo_run") },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                                    Text("Make HOPO Run", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = ChColors.Green)
                                    Text("Keeps note 1 strummed and turns the rest into smooth white-core hammer-ons.", fontSize = 10.5.sp, color = Color(0xFFCBD5E1))
                                }
                            }
                            Surface(
                                color = ChColors.SurfaceHigh,
                                border = BorderStroke(1.dp, ChColors.Cyan.copy(alpha = 0.40f)),
                                shape = RoundedCornerShape(10.dp),
                                onClick = { runInstantEdit("flatten_chords") },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                                    Text("Remove Chords (Singles Only)", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = ChColors.Cyan)
                                    Text("Turns every chord in Bars $inpaintStartBar–$inpaintEndBar into a single lead note.", fontSize = 10.5.sp, color = Color(0xFFCBD5E1))
                                }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    enabled = !quickEditBusy && !jobRunning,
                                    onClick = { runInstantEdit("nudge_ms", deltaMs = -25) },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Earlier -25ms", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                }
                                OutlinedButton(
                                    enabled = !quickEditBusy && !jobRunning,
                                    onClick = { runInstantEdit("nudge_ms", deltaMs = 25) },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Later +25ms", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                }
                            }
                        } else {
                            // Tap-to-Guide Rhythm Stamp Recorder (1-Btn Rhythm | 5-Lane Multi-Touch)
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FilterChip(
                                    selected = !tapMode5Lane,
                                    onClick = { tapMode5Lane = false; recordingTaps = false },
                                    label = { Text("1-Btn Rhythm", fontSize = 10.5.sp, fontWeight = FontWeight.Bold) },
                                )
                                FilterChip(
                                    selected = tapMode5Lane,
                                    onClick = { tapMode5Lane = true; recordingTaps = false },
                                    label = { Text("5-Lane Record", fontSize = 10.5.sp, fontWeight = FontWeight.Bold) },
                                )
                                if (tapMode5Lane) {
                                    FilterChip(
                                        selected = snapToAudio,
                                        onClick = { snapToAudio = !snapToAudio },
                                        label = { Text("Snap Audio", fontSize = 10.sp) },
                                    )
                                }
                            }
                            Text(
                                if (tapMode5Lane) "1) Tap Record · 2) Play the 5 fret pads (chords work!) · 3) Stamp as Draft B."
                                else "1) Tap Record Taps · 2) Tap the glowing pad to the beat · 3) Tap Stamp Rhythm to save as Draft B.",
                                fontSize = 11.sp,
                                color = Color(0xFF94A3B8),
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Button(
                                    onClick = {
                                        if (recordingTaps) {
                                            recordingTaps = false
                                            player.pause()
                                        } else {
                                            recordedTapsMs = emptyList()
                                            recordedLaneTaps = emptyList()
                                            recordingTaps = true
                                            loopEnabled = true
                                            loopStartMs = secStartMs
                                            loopEndMs = secEndMs
                                            playheadMs.longValue = secStartMs
                                            player.seekTo(secStartMs)
                                            player.play()
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (recordingTaps) ChColors.Red else ChColors.Cyan,
                                        contentColor = if (recordingTaps) Color.White else Color(0xFF04141F),
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f).height(40.dp),
                                ) {
                                    Text(if (recordingTaps) "Stop Recording" else "Record Taps", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                                }
                                FilterChip(
                                    selected = tapHopoMode,
                                    onClick = { tapHopoMode = !tapHopoMode },
                                    label = { Text("HOPO", fontSize = 10.5.sp) },
                                )
                                if (recordedTapsMs.isNotEmpty() || recordedLaneTaps.isNotEmpty()) {
                                    TextButton(onClick = { recordedTapsMs = emptyList(); recordedLaneTaps = emptyList() }) {
                                        Text("Clear", fontSize = 11.sp, color = ChColors.Muted)
                                    }
                                }
                            }
                            if (tapMode5Lane) {
                                val laneColors = listOf(Color(0xFF22C55E), Color(0xFFEF4444), Color(0xFFFACC15), Color(0xFF3B82F6), Color(0xFFF97316))
                                val laneLetters = listOf("G", "R", "Y", "B", "O")
                                val activePadLanes = remember { mutableStateListOf(false, false, false, false, false) }
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(68.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0xFF0B1120))
                                        .pointerInput(recordingTaps, secStartMs) {
                                            awaitPointerEventScope {
                                                while (true) {
                                                    val ev = awaitPointerEvent()
                                                    val w = size.width.toFloat().coerceAtLeast(1f)
                                                    val nowPressed = BooleanArray(5)
                                                    for (chg in ev.changes) {
                                                        if (chg.pressed) {
                                                            val lane = ((chg.position.x / w) * 5f).toInt().coerceIn(0, 4)
                                                            nowPressed[lane] = true
                                                            if (!chg.previousPressed) {
                                                                val nowMs = player.currentPosition.coerceAtLeast(secStartMs)
                                                                recordedLaneTaps = recordedLaneTaps + (nowMs to lane)
                                                            }
                                                        }
                                                    }
                                                    for (l in 0..4) activePadLanes[l] = nowPressed[l]
                                                }
                                            }
                                        },
                                ) {
                                    Row(Modifier.fillMaxSize().padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        for (l in 0..4) {
                                            val isDown = activePadLanes[l]
                                            val col = laneColors[l]
                                            Box(
                                                contentAlignment = Alignment.Center,
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .fillMaxHeight()
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(col.copy(alpha = if (isDown) 0.78f else if (recordingTaps) 0.34f else 0.18f)),
                                            ) {
                                                Text(laneLetters[l], fontSize = 15.sp, fontWeight = FontWeight.Black, color = Color.White)
                                            }
                                        }
                                    }
                                }
                                Text(
                                    if (recordingTaps) "Recording 5 lanes — ${recordedLaneTaps.size} tap(s)"
                                    else if (recordedLaneTaps.isNotEmpty()) "${recordedLaneTaps.size} 5-lane tap(s) ready — stamp below"
                                    else "Tap Record above, then tap or chord on G/R/Y/B/O",
                                    fontSize = 10.5.sp,
                                    color = if (recordingTaps) ChColors.Cyan else Color(0xFF94A3B8),
                                )
                                if (recordedLaneTaps.isNotEmpty()) {
                                    HeroGradientButton(
                                        icon = Icons.Rounded.CheckCircle,
                                        text = "Stamp ${recordedLaneTaps.size} 5-Lane Taps as Draft B",
                                        colors = listOf(Color(0xFF06B6D4), Color(0xFF3B82F6)),
                                        contentColor = Color.White,
                                        enabled = !quickEditBusy && !jobRunning,
                                        height = 44.dp,
                                        onClick = { runInstantEdit("stamp_5lane", laneTaps = recordedLaneTaps) },
                                    )
                                }
                            } else {
                                Surface(
                                    color = if (recordingTaps) ChColors.Cyan.copy(alpha = 0.24f) else ChColors.SurfaceHigh,
                                    border = BorderStroke(1.dp, if (recordingTaps) ChColors.Cyan else ChColors.Border),
                                    shape = RoundedCornerShape(14.dp),
                                    onClick = {
                                        val nowMs = player.currentPosition.coerceAtLeast(secStartMs)
                                        recordedTapsMs = recordedTapsMs + nowMs
                                    },
                                    modifier = Modifier.fillMaxWidth().height(64.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            if (recordingTaps) "TAP HERE TO THE BEAT  (${recordedTapsMs.size} taps)"
                                            else if (recordedTapsMs.isNotEmpty()) "${recordedTapsMs.size} taps ready — tap Stamp below"
                                            else "Tap Record Taps above, then tap here",
                                            fontSize = 12.5.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = if (recordingTaps) Color.White else ChColors.Cyan,
                                        )
                                    }
                                }
                                if (recordedTapsMs.isNotEmpty()) {
                                    HeroGradientButton(
                                        icon = Icons.Rounded.CheckCircle,
                                        text = "Stamp ${recordedTapsMs.size} Taps as Draft B",
                                        colors = listOf(Color(0xFF06B6D4), Color(0xFF3B82F6)),
                                        contentColor = Color.White,
                                        enabled = !quickEditBusy && !jobRunning,
                                        height = 44.dp,
                                        onClick = { runInstantEdit("stamp_taps", taps = recordedTapsMs) },
                                    )
                                }
                            }

                            HorizontalDivider(color = Color(0xFF262D40))

                            // Live Note-at-Playhead Inspector & Editor
                            val nearNote = activeTrack?.notes?.minByOrNull { abs(it.ms - playheadMs.longValue) }
                                ?.takeIf { abs(it.ms - playheadMs.longValue) <= 130L }
                            val laneNames = listOf("Green", "Red", "Yellow", "Blue", "Orange")
                            val nearSummary = if (nearNote != null) {
                                val fretsTxt = (0..4).filter { (nearNote.mask and (1 shl it)) != 0 }.joinToString("+") { laneNames[it] }
                                val typeTxt = when {
                                    (nearNote.flags and 2) != 0 -> "Tap"
                                    (nearNote.flags and 1) != 0 -> "HOPO"
                                    else -> "Strum"
                                }
                                "Selected: $fretsTxt · $typeTxt @ ${fmtTime(nearNote.ms)}"
                            } else {
                                "No note within 0.13s of ${fmtTime(playheadMs.longValue)} — scrub onto a note or tap + Add Note."
                            }
                            SectionHeaderRow(icon = Icons.Rounded.Edit, title = "Note at Playhead", accent = ChColors.Amber)
                            Text(nearSummary, fontSize = 11.sp, color = if (nearNote != null) Color(0xFFFDE68A) else Color(0xFF94A3B8))
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                val laneSpecs = listOf(
                                    0 to ("G" to Color(0xFF22C55E)),
                                    1 to ("R" to Color(0xFFEF4444)),
                                    2 to ("Y" to Color(0xFFEAB308)),
                                    3 to ("B" to Color(0xFF3B82F6)),
                                    4 to ("O" to Color(0xFFF97316)),
                                )
                                laneSpecs.forEach { (fret, spec) ->
                                    Surface(
                                        color = spec.second.copy(alpha = if (nearNote != null) 0.28f else 0.10f),
                                        border = BorderStroke(1.dp, spec.second.copy(alpha = if (nearNote != null) 0.8f else 0.3f)),
                                        shape = RoundedCornerShape(8.dp),
                                        onClick = { if (nearNote != null) runInstantEdit("edit_note", noteAction = "move_fret", fret = fret) },
                                        modifier = Modifier.weight(1f).height(34.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(spec.first, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
                                        }
                                    }
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                FilterChip(
                                    selected = false,
                                    enabled = !quickEditBusy && !jobRunning && nearNote != null,
                                    onClick = { runInstantEdit("edit_note", noteAction = "toggle_hopo") },
                                    label = { Text("HOPO", fontSize = 10.5.sp) },
                                )
                                FilterChip(
                                    selected = false,
                                    enabled = !quickEditBusy && !jobRunning && nearNote != null,
                                    onClick = { runInstantEdit("edit_note", noteAction = "toggle_tap") },
                                    label = { Text("Tap", fontSize = 10.5.sp) },
                                )
                                FilterChip(
                                    selected = false,
                                    enabled = !quickEditBusy && !jobRunning,
                                    onClick = { runInstantEdit("edit_note", noteAction = "add", fret = 0) },
                                    label = { Text("+ Add Note", fontSize = 10.5.sp) },
                                )
                                FilterChip(
                                    selected = false,
                                    enabled = !quickEditBusy && !jobRunning && nearNote != null,
                                    onClick = { runInstantEdit("edit_note", noteAction = "delete") },
                                    label = { Text("Delete", fontSize = 10.5.sp, color = Color(0xFFFCA5A5)) },
                                )
                            }
                        }
                    }
                }
            }

            "song" -> {
                Surface(color = Color(0xFF181C26), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionHeaderRow(icon = Icons.Rounded.History, title = "Take History & Undo", accent = ChColors.Cyan)
                        if (takes.isEmpty()) {
                            Text("Original chart is automatically saved before any edit.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            takes.take(10).forEach { tk ->
                                val isLoadedDraft = draftTake?.id == tk.id
                                val prettyLabel = cleanTakeLabel(tk.label)
                                Surface(
                                    color = when {
                                        tk.isActive -> Color(0xFF14241C)
                                        isLoadedDraft -> Color(0xFF23183D)
                                        else -> Color(0xFF10141D)
                                    },
                                    shape = RoundedCornerShape(11.dp),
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
                                                if (!usePinnedStage) scope.launch { scrollState.animateScrollTo(0) }
                                            } else {
                                                scope.launch { loadDraftTake(activeBase, tk) }
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                        verticalArrangement = Arrangement.spacedBy(7.dp),
                                    ) {
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            if (tk.isActive) {
                                                Surface(color = ChColors.Green.copy(alpha = 0.22f), shape = RoundedCornerShape(4.dp)) {
                                                    Text("A · LIVE", fontSize = 8.5.sp, fontWeight = FontWeight.ExtraBold, color = ChColors.Green, modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp))
                                                }
                                            } else if (isLoadedDraft) {
                                                Surface(color = ChColors.Purple.copy(alpha = 0.35f), shape = RoundedCornerShape(4.dp)) {
                                                    Text("B · COMPARE", fontSize = 8.5.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp))
                                                }
                                            }
                                            Text(
                                                prettyLabel,
                                                fontSize = 12.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = if (tk.isActive) Color(0xFF86EFAC) else Color.White,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                        Text(
                                            "${tk.noteCount} notes · ${"%.1f".format(tk.avgNps)} NPS" + (tk.seed?.let { " · Seed #$it" } ?: ""),
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                        )
                                        if (!tk.isActive) {
                                            Row(
                                                Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Surface(
                                                    color = if (isLoadedDraft) ChColors.Purple else ChColors.Purple.copy(alpha = 0.24f),
                                                    shape = RoundedCornerShape(8.dp),
                                                    onClick = { if (!jobRunning) scope.launch { loadDraftTake(activeBase, tk) } },
                                                    modifier = Modifier.weight(1.1f).height(36.dp),
                                                ) {
                                                    Row(
                                                        horizontalArrangement = Arrangement.Center,
                                                        verticalAlignment = Alignment.CenterVertically,
                                                    ) {
                                                        Icon(Icons.Rounded.SwapHoriz, contentDescription = "Compare", tint = Color.White, modifier = Modifier.size(15.dp))
                                                        Spacer(Modifier.width(4.dp))
                                                        Text("Compare A/B", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1)
                                                    }
                                                }
                                                Surface(
                                                    color = ChColors.Green.copy(alpha = 0.16f),
                                                    border = BorderStroke(1.dp, ChColors.Green.copy(alpha = 0.50f)),
                                                    shape = RoundedCornerShape(8.dp),
                                                    enabled = !jobRunning,
                                                    onClick = { applyTakeAndBgSync(tk.id) },
                                                    modifier = Modifier.weight(0.9f).height(36.dp),
                                                ) {
                                                    Row(
                                                        horizontalArrangement = Arrangement.Center,
                                                        verticalAlignment = Alignment.CenterVertically,
                                                    ) {
                                                        Icon(Icons.Rounded.Check, contentDescription = "Use", tint = ChColors.Green, modifier = Modifier.size(15.dp))
                                                        Spacer(Modifier.width(4.dp))
                                                        Text("Use Live", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ChColors.Green, maxLines = 1)
                                                    }
                                                }
                                                Spacer(Modifier.width(2.dp))
                                                Surface(
                                                    color = ChColors.Surface,
                                                    border = BorderStroke(1.dp, ChColors.Red.copy(alpha = 0.35f)),
                                                    shape = RoundedCornerShape(8.dp),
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
                                                    modifier = Modifier.size(36.dp),
                                                ) {
                                                    Box(contentAlignment = Alignment.Center) {
                                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete", tint = Color(0xFFFCA5A5), modifier = Modifier.size(17.dp))
                                                    }
                                                }
                                            }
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
            if (usePinnedStage) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    TopStageContent()
                    if (loading && liveChart == null) {
                        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = Color(0xFF7C5CFF))
                        }
                    } else if (loadError != null && liveChart == null) {
                        Surface(color = Color(0xFF2B1418), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                            Text("Preview error: $loadError", color = Color(0xFFFCA5A5), modifier = Modifier.padding(14.dp), fontSize = 13.sp)
                        }
                    } else {
                        LoadedStageControls()
                        Column(
                            Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(scrollState),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            BottomStudioTabContent()
                            Spacer(Modifier.height(10.dp))
                        }
                    }
                }
            } else {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TopStageContent()
                    if (loading && liveChart == null) {
                        Box(Modifier.fillMaxWidth().height(260.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = Color(0xFF7C5CFF))
                        }
                    } else if (loadError != null && liveChart == null) {
                        Surface(color = Color(0xFF2B1418), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                            Text("Preview error: $loadError", color = Color(0xFFFCA5A5), modifier = Modifier.padding(14.dp), fontSize = 13.sp)
                        }
                    } else {
                        LoadedStageControls()
                        BottomStudioTabContent()
                    }
                    Spacer(Modifier.height(10.dp))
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
            initialTakeId = if (viewingDraft && draftTake != null) draftTake!!.id else "live",
            onTunedTakeCreated = { newTakeId ->
                scope.launch {
                    try {
                        refreshTakes(activeBase)
                        val info = takes.firstOrNull { it.id == newTakeId }
                        if (info != null) {
                            loadDraftTake(activeBase, info)
                            viewingDraft = true
                            jobMsg = "Loaded tuned run (${info.label}) as Draft B for A/B compare!"
                        }
                    } catch (_: Exception) {
                    }
                }
            },
            onDismiss = { playGameOpen = false },
        )
    }
}

@Composable
private fun SectionPreviewCard(
    summary: SectionSummary,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    val sec = summary.section
    Surface(
        color = if (selected) accent.copy(alpha = 0.24f) else Color(0xFF10141E),
        border = BorderStroke(1.dp, if (selected) accent else Color(0xFF2B3245)),
        shape = RoundedCornerShape(11.dp),
        onClick = onClick,
        modifier = Modifier.widthIn(min = 122.dp),
    ) {
        Column(
            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                summary.prettyName,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = if (selected) Color.White else Color(0xFFE2E8F0),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "Bars ${sec.startBar}–${sec.endBar} · ${fmtTime(sec.ms)}",
                fontSize = 9.5.sp,
                color = Color(0xFF94A3B8),
                maxLines = 1,
            )
            Text(
                "${summary.noteCount} notes · ${"%.1f".format(summary.nps)}/s",
                fontSize = 9.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (selected) ChColors.Cyan else Color(0xFFA78BFA),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun QuickRangePill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Surface(
        color = Color(0xFF10141E),
        border = BorderStroke(1.dp, Color(0xFF2B3245)),
        shape = RoundedCornerShape(8.dp),
        onClick = onClick,
        modifier = Modifier.height(32.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(icon, contentDescription = null, tint = ChColors.Cyan, modifier = Modifier.size(13.dp))
            Text(label, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFE2E8F0), maxLines = 1)
        }
    }
}

@Composable
private fun BarRangeStepperTile(
    title: String,
    barNum: Int,
    timeText: String,
    canDec: Boolean,
    canInc: Boolean,
    onDec: () -> Unit,
    onInc: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(0xFF10141E),
        border = BorderStroke(1.dp, Color(0xFF283044)),
        shape = RoundedCornerShape(10.dp),
        modifier = modifier,
    ) {
        Column(
            Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "$title · $timeText",
                fontSize = 9.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFF94A3B8),
                maxLines = 1,
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    color = if (canDec) ChColors.SurfacePress else Color(0xFF151923),
                    shape = RoundedCornerShape(8.dp),
                    enabled = canDec,
                    onClick = onDec,
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Remove, contentDescription = "Decrease $title", tint = if (canDec) Color.White else ChColors.Dim, modifier = Modifier.size(18.dp))
                    }
                }
                Text(
                    "Bar $barNum",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                    maxLines = 1,
                )
                Surface(
                    color = if (canInc) ChColors.SurfacePress else Color(0xFF151923),
                    shape = RoundedCornerShape(8.dp),
                    enabled = canInc,
                    onClick = onInc,
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Add, contentDescription = "Increase $title", tint = if (canInc) Color.White else ChColors.Dim, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun SongDensityMapCard(
    densityBins: List<Float>,
    referenceDensityBins: List<Float>,
    maxBinNps: Double,
    notes: List<PreviewNote>,
    bars: List<PreviewBar>,
    sections: List<PreviewSection>,
    durationMs: Long,
    playheadMs: State<Long>,
    highlightStartMs: Long?,
    highlightEndMs: Long?,
    editableRange: Boolean,
    showGuide: Boolean,
    onToggleGuide: () -> Unit,
    onSeek: (Long) -> Unit,
    onSectionTap: (PreviewSection) -> Unit,
    onRangeBarsChanged: (Int, Int) -> Unit,
) {
    val now = playheadMs.value
    val activeSecName = remember(sections, now / 250L) {
        val raw = sections.firstOrNull { now >= it.ms && now < it.endMs }?.name
            ?: sections.firstOrNull()?.name
            ?: ""
        if (raw.isBlank()) "Song" else formatSectionTitle(raw)
    }
    val activeBarNum = remember(bars, now / 200L) {
        findNearestBarNum(bars, now)
    }
    val localNps = remember(densityBins, maxBinNps, notes, durationMs, now / 250L) {
        livePlayheadNps(densityBins, maxBinNps, notes, durationMs, now)
    }

    val currentHighlightStart by rememberUpdatedState(highlightStartMs)
    val currentHighlightEnd by rememberUpdatedState(highlightEndMs)
    val currentBars by rememberUpdatedState(bars)
    val currentSections by rememberUpdatedState(sections)
    val currentEditable by rememberUpdatedState(editableRange)
    val currentOnSeek by rememberUpdatedState(onSeek)
    val currentOnSectionTap by rememberUpdatedState(onSectionTap)
    val currentOnRangeChanged by rememberUpdatedState(onRangeBarsChanged)

    val density = LocalDensity.current
    val ribbonHeightPx = with(density) { 17.dp.toPx() }
    val handleGrabPx = with(density) { 24.dp.toPx() }
    val sectionLabelPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(230, 226, 232, 240)
            textSize = with(density) { 8.5.sp.toPx() }
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
    }

    val total = max(1000L, durationMs).toFloat()
    var widthPx by remember { mutableFloatStateOf(1f) }
    var dragTarget by remember { mutableStateOf("seek") } // "seek" | "start" | "end"

    Surface(
        color = Color(0xFF131824),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, ChColors.BorderSoft),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Header row with title, ? info toggle, and live readout
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(Icons.Rounded.Equalizer, contentDescription = null, tint = ChColors.Cyan, modifier = Modifier.size(14.dp))
                    Text(
                        "NOTE DENSITY MAP",
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.7.sp,
                        color = ChColors.Muted,
                    )
                    Surface(
                        color = if (showGuide) ChColors.Cyan.copy(alpha = 0.22f) else Color(0xFF1D2434),
                        shape = RoundedCornerShape(999.dp),
                        onClick = onToggleGuide,
                    ) {
                        Row(
                            Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.HelpOutline, contentDescription = "Explain Density Map", tint = ChColors.Cyan, modifier = Modifier.size(11.dp))
                            Text(if (showGuide) "Hide" else "Info", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = ChColors.Cyan)
                        }
                    }
                }
                Text(
                    "$activeSecName · Bar $activeBarNum · ${"%.1f".format(localNps)}/s",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = ChColors.Cyan,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (showGuide) {
                Surface(
                    color = Color(0xFF0D1320),
                    border = BorderStroke(1.dp, ChColors.Cyan.copy(alpha = 0.35f)),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Shows chart note speed (notes/sec) across the song — not raw audio volume. Taller amber/cyan bars = faster riffs & solos. Tap section blocks on top to jump, drag to scrub, or drag purple handles in Redo to resize bars.",
                        fontSize = 9.5.sp,
                        lineHeight = 13.sp,
                        color = Color(0xFFCBD5E1),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                    )
                }
            }

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(Color(0xFF0D111A))
                    .pointerInput(total) {
                        detectTapGestures { offset ->
                            val frac = (offset.x / max(1f, widthPx)).coerceIn(0f, 1f)
                            val targetMs = (frac * total).toLong()
                            if (offset.y <= ribbonHeightPx + 4f) {
                                val sec = currentSections.firstOrNull { targetMs >= it.ms && targetMs < it.endMs }
                                if (sec != null) {
                                    currentOnSectionTap(sec)
                                    return@detectTapGestures
                                }
                            }
                            currentOnSeek(targetMs)
                        }
                    }
                    .pointerInput(total) {
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                val hs = currentHighlightStart
                                val he = currentHighlightEnd
                                if (currentEditable && hs != null && he != null && he > hs) {
                                    val sx = (hs.toFloat() / total).coerceIn(0f, 1f) * max(1f, widthPx)
                                    val ex = (he.toFloat() / total).coerceIn(0f, 1f) * max(1f, widthPx)
                                    val dStart = abs(offset.x - sx)
                                    val dEnd = abs(offset.x - ex)
                                    dragTarget = when {
                                        dStart <= handleGrabPx && dStart <= dEnd -> "start"
                                        dEnd <= handleGrabPx -> "end"
                                        else -> "seek"
                                    }
                                } else {
                                    dragTarget = "seek"
                                }
                            },
                            onDragEnd = { dragTarget = "seek" },
                            onDragCancel = { dragTarget = "seek" },
                        ) { change, _ ->
                            change.consume()
                            val frac = (change.position.x / max(1f, widthPx)).coerceIn(0f, 1f)
                            val targetMs = (frac * total).toLong()
                            when (dragTarget) {
                                "start" -> {
                                    val barsNow = currentBars
                                    if (barsNow.isNotEmpty()) {
                                        val newStart = findNearestBarNum(barsNow, targetMs)
                                        val curEndBar = currentHighlightEnd?.let { findNearestBarNum(barsNow, it - 10L) } ?: newStart
                                        currentOnRangeChanged(min(newStart, curEndBar), max(newStart, curEndBar))
                                    }
                                }
                                "end" -> {
                                    val barsNow = currentBars
                                    if (barsNow.isNotEmpty()) {
                                        val newEnd = findNearestBarNum(barsNow, targetMs)
                                        val curStartBar = currentHighlightStart?.let { findNearestBarNum(barsNow, it + 10L) } ?: newEnd
                                        currentOnRangeChanged(min(curStartBar, newEnd), max(curStartBar, newEnd))
                                    }
                                }
                                else -> currentOnSeek(targetMs)
                            }
                        }
                    }
            ) {
                widthPx = size.width
                val w = size.width
                val h = size.height
                val barsTop = ribbonHeightPx + 2f
                val barsBottom = h - 5f
                val barsAreaH = max(8f, barsBottom - barsTop)
                val nowFrac = (playheadMs.value.toFloat() / total).coerceIn(0f, 1f)

                // Top named section ribbon
                drawRect(color = Color(0xFF171E2E), topLeft = Offset.Zero, size = Size(w, ribbonHeightPx))
                for (i in sections.indices) {
                    val sec = sections[i]
                    val sx = (sec.ms.toFloat() / total).coerceIn(0f, 1f) * w
                    val ex = (sec.endMs.toFloat() / total).coerceIn(0f, 1f) * w
                    val bw = max(1f, ex - sx)
                    drawRect(
                        color = if (i % 2 == 0) Color(0xFF1D263B) else Color(0xFF161D2E),
                        topLeft = Offset(sx, 0f),
                        size = Size(bw, ribbonHeightPx),
                    )
                    if (i > 0) {
                        drawLine(color = Color(0x6694A3B8), start = Offset(sx, 0f), end = Offset(sx, ribbonHeightPx), strokeWidth = 1.2f)
                    }
                    if (bw >= 34f) {
                        val pretty = formatSectionTitle(sec.name)
                        var lbl = pretty
                        while (lbl.length > 2 && sectionLabelPaint.measureText(lbl) > bw - 8f) {
                            lbl = lbl.dropLast(1)
                        }
                        if (sectionLabelPaint.measureText(lbl) <= bw - 4f) {
                            drawContext.canvas.nativeCanvas.drawText(
                                lbl,
                                sx + 4f,
                                ribbonHeightPx - 4.5f,
                                sectionLabelPaint,
                            )
                        }
                    }
                }
                drawLine(color = Color(0xFF28324A), start = Offset(0f, ribbonHeightPx), end = Offset(w, ribbonHeightPx), strokeWidth = 1f)

                // Active redo / loop highlight band
                val hasHighlight = highlightStartMs != null && highlightEndMs != null && highlightEndMs > highlightStartMs
                val hsX = if (hasHighlight) (highlightStartMs.toFloat() / total).coerceIn(0f, 1f) * w else 0f
                val heX = if (hasHighlight) (highlightEndMs.toFloat() / total).coerceIn(0f, 1f) * w else 0f
                if (hasHighlight) {
                    drawRect(
                        color = INPAINT_PURPLE.copy(alpha = 0.28f),
                        topLeft = Offset(hsX, ribbonHeightPx),
                        size = Size(max(3f, heX - hsX), h - ribbonHeightPx),
                    )
                }

                // Density bars (preserve true intensity color across the whole song!)
                if (densityBins.isNotEmpty()) {
                    val stepW = w / densityBins.size.toFloat()
                    val barW = max(1.5f, stepW - 1.5f)
                    for (i in densityBins.indices) {
                        val cxBin = i * stepW + stepW * 0.5f
                        val inRange = hasHighlight && cxBin in hsX..heX
                        val v = densityBins[i].coerceIn(0.05f, 1f)
                        val barH = max(3f, v * barsAreaH)
                        val baseCol = when {
                            v >= 0.70f -> PEAK_AMBER
                            v >= 0.35f -> STAR_POWER_CYAN
                            else -> CALM_SLATE
                        }
                        drawRoundRect(
                            color = baseCol.copy(alpha = if (inRange) 0.96f else 0.78f),
                            topLeft = Offset(i * stepW, barsBottom - barH),
                            size = Size(barW, barH),
                            cornerRadius = CornerRadius(2f, 2f),
                        )
                    }
                } else {
                    drawLine(color = Color(0xFF334155), start = Offset(0f, barsTop + barsAreaH / 2f), end = Offset(w, barsTop + barsAreaH / 2f), strokeWidth = 3f)
                }

                // Optional A-vs-B reference density tick caps
                if (referenceDensityBins.isNotEmpty()) {
                    val stepW = w / referenceDensityBins.size.toFloat()
                    val capW = max(2f, stepW - 1f)
                    for (i in referenceDensityBins.indices) {
                        val rv = referenceDensityBins[i].coerceIn(0.05f, 1f)
                        val ry = barsBottom - max(3f, rv * barsAreaH)
                        drawLine(
                            color = Color.White.copy(alpha = 0.72f),
                            start = Offset(i * stepW, ry),
                            end = Offset(i * stepW + capW, ry),
                            strokeWidth = 2.4f,
                        )
                    }
                }

                // Sleek green playback progress bar along bottom edge
                drawLine(color = Color(0xFF1F2937), start = Offset(0f, h - 2f), end = Offset(w, h - 2f), strokeWidth = 4f)
                drawLine(color = ChColors.Green, start = Offset(0f, h - 2f), end = Offset(w * nowFrac, h - 2f), strokeWidth = 4f)

                // Highlight borders + draggable purple grab handles in Redo mode
                if (hasHighlight) {
                    drawLine(color = INPAINT_PURPLE, start = Offset(hsX, ribbonHeightPx), end = Offset(hsX, h), strokeWidth = 2.5f)
                    drawLine(color = INPAINT_PURPLE, start = Offset(heX, ribbonHeightPx), end = Offset(heX, h), strokeWidth = 2.5f)
                    if (editableRange) {
                        val handleW = 10f
                        val handleH = 22f
                        val handleY = barsTop + (barsAreaH - handleH) * 0.5f
                        listOf(hsX, heX).forEach { hx ->
                            val cxH = hx.coerceIn(handleW * 0.5f, w - handleW * 0.5f)
                            drawRoundRect(
                                color = INPAINT_PURPLE,
                                topLeft = Offset(cxH - handleW * 0.5f, handleY),
                                size = Size(handleW, handleH),
                                cornerRadius = CornerRadius(4f, 4f),
                            )
                            drawLine(Color.White.copy(alpha = 0.85f), Offset(cxH - 1.5f, handleY + 6f), Offset(cxH - 1.5f, handleY + handleH - 6f), strokeWidth = 1.4f)
                            drawLine(Color.White.copy(alpha = 0.85f), Offset(cxH + 1.5f, handleY + 6f), Offset(cxH + 1.5f, handleY + handleH - 6f), strokeWidth = 1.4f)
                        }
                    }
                }

                // Crisp white playhead needle
                val px = nowFrac * w
                drawLine(color = Color.White, start = Offset(px, 0f), end = Offset(px, h), strokeWidth = 2.8f)
                drawCircle(color = Color.White, radius = 4.5f, center = Offset(px, 5f))
            }

            // 1-line color legend + interaction hint
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    LegendDot("Calm", CALM_SLATE)
                    LegendDot("Active", STAR_POWER_CYAN)
                    LegendDot("Peak", PEAK_AMBER)
                    if (highlightStartMs != null && highlightEndMs != null && highlightEndMs > highlightStartMs) {
                        LegendDot("Range", INPAINT_PURPLE)
                    }
                }
                Text(
                    if (editableRange) "Drag purple handles" else "Tap/drag to scrub",
                    fontSize = 8.5.sp,
                    color = ChColors.Dim,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun LegendDot(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(color))
        Text(label, fontSize = 8.5.sp, color = Color(0xFF94A3B8), maxLines = 1)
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
    referenceTrack: PreviewTrack? = null,
    enableGhostDiff: Boolean = false,
    highlightDiffVs: PreviewTrack? = null,
    compactPane: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val laneCount = if (isDrums) 4 else 5
    val ghostDash = remember { PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f) }
    val chordDash = remember { PathEffect.dashPathEffect(floatArrayOf(9f, 7f), 0f) }
    val barTextPaint = remember(compactPane) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(150, 148, 163, 184)
            textSize = if (compactPane) 18f else 22f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
    }
    val secTextPaint = remember(compactPane) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(240, 224, 231, 255)
            textSize = if (compactPane) 19f else 24f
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

        val topHalf = if (compactPane) w * 0.23f else w * 0.16f
        val botHalf = if (compactPane) w * 0.47f else w * 0.44f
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
            drawPath(p, color = INPAINT_PURPLE.copy(alpha = 0.25f))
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
                strokeWidth = if (i == 0 || i == laneCount) 2.4f else 1.1f,
            )
        }

        // Scrolling bar gridlines + crisp left-rail bar numbers
        for (bar in bars) {
            if (bar.ms < now - PAST_TAIL_MS) continue
            if (bar.ms > now + LOOKAHEAD_MS) break
            val y = yForMs(bar.ms)
            val hw = halfWAtY(y)
            drawLine(color = Color(0x5594A3B8), start = Offset(cx - hw, y), end = Offset(cx + hw, y), strokeWidth = 1.4f)
            if (y > topY + 24f && y < strikeY + 10f) {
                val tx = if (compactPane) 6f else (cx - hw - 52f).coerceAtLeast(6f)
                drawContext.canvas.nativeCanvas.drawText("#${bar.bar}", tx, y + 6f, barTextPaint)
            }
        }

        // Section boundary marker lines (pill labels drawn after notes so notes never cover them)
        for (sec in sections) {
            if (sec.ms < now - PAST_TAIL_MS || sec.ms > now + LOOKAHEAD_MS) continue
            val y = yForMs(sec.ms)
            val hw = halfWAtY(y)
            drawLine(color = INPAINT_PURPLE, start = Offset(cx - hw - 8f, y), end = Offset(cx + hw + 8f, y), strokeWidth = 2.8f)
        }

        // Strikeline receptor line
        val strikeHw = halfWAtY(strikeY)
        drawLine(color = Color(0xFF64748B), start = Offset(cx - strikeHw, strikeY), end = Offset(cx + strikeHw, strikeY), strokeWidth = 2.8f)

        val hitGlowMask = IntArray(laneCount)
        val maxNotesEnd = now + LOOKAHEAD_MS
        val diffRef = when {
            enableGhostDiff && referenceTrack != null && !isDrums -> referenceTrack
            highlightDiffVs != null && !isDrums -> highlightDiffVs
            else -> null
        }

        val abDiff = if (diffRef != null && track != null) {
            classifyVisibleAbNotes(
                primaryNotes = track.notes,
                referenceNotes = diffRef.notes,
                windowStartMs = now - PAST_TAIL_MS,
                windowEndMs = maxNotesEnd,
            )
        } else null

        // PASS 1: Ghost Notes & Ghost Chord Bars (drawn behind solid active notes)
        if (enableGhostDiff && abDiff != null && !isDrums) {
            for (g in abDiff.ghostNotes) {
                val pastAlpha = if (g.ms < now && g.durMs <= 60L) {
                    (1f - ((now - g.ms).toFloat() / PAST_TAIL_MS.toFloat())).coerceIn(0f, 1f)
                } else 1f
                if (pastAlpha <= 0.02f) continue

                val yHead = yForMs(g.ms)
                val headHw = halfWAtY(yHead)
                val scale = (0.45f + 0.55f * ((yHead - topY) / deckH)).coerceIn(0.42f, 1.12f)
                val ghostFrets = (0 until 5).filter { (g.ghostFretsMask and (1 shl it)) != 0 }
                val refFrets = (0 until 5).filter { (g.fullReferenceMask and (1 shl it)) != 0 }
                val isGhostHopo = (g.flags and FLAG_HOPO) != 0

                // Faint ghost sustain ribbon
                if (g.durMs > 60L) {
                    val tailMs = min(g.ms + g.durMs, maxNotesEnd)
                    val clampedHeadMs = if (g.ms < now && g.ms + g.durMs > now) now else g.ms
                    if (tailMs > clampedHeadMs) {
                        val ySStart = yForMs(clampedHeadMs)
                        val ySEnd = yForMs(tailMs)
                        for (f in ghostFrets) {
                            val x1 = laneX(f, ySStart)
                            val x2 = laneX(f, ySEnd)
                            val w1 = (halfWAtY(ySStart) * 2f / laneCount) * 0.12f
                            val w2 = (halfWAtY(ySEnd) * 2f / laneCount) * 0.12f
                            val sp = Path().apply {
                                moveTo(x1 - w1, ySStart); lineTo(x1 + w1, ySStart)
                                lineTo(x2 + w2, ySEnd); lineTo(x2 - w2, ySEnd); close()
                            }
                            drawPath(sp, color = FRET_COLORS[f].copy(alpha = 0.20f * pastAlpha))
                        }
                    }
                }

                // Dashed ghost chord connector bar across full reference chord span
                if (refFrets.size >= 2) {
                    val xLeft = laneX(refFrets.first(), yHead)
                    val xRight = laneX(refFrets.last(), yHead)
                    drawLine(
                        color = Color(0xFF94A3B8).copy(alpha = 0.52f * pastAlpha),
                        start = Offset(xLeft, yHead),
                        end = Offset(xRight, yHead),
                        strokeWidth = 4.5f * scale,
                        pathEffect = chordDash,
                    )
                }

                // Hollow dashed ghost gems
                for (f in ghostFrets) {
                    val lx = laneX(f, yHead)
                    val col = FRET_COLORS[f]
                    val rx = (headHw * 2f / laneCount) * 0.37f
                    val ry = (if (compactPane) 10.2f else 12.2f) * scale
                    drawOval(
                        color = col.copy(alpha = 0.16f * pastAlpha),
                        topLeft = Offset(lx - rx, yHead - ry),
                        size = Size(rx * 2f, ry * 2f),
                    )
                    drawOval(
                        color = col.copy(alpha = 0.78f * pastAlpha),
                        topLeft = Offset(lx - rx, yHead - ry),
                        size = Size(rx * 2f, ry * 2f),
                        style = Stroke(width = 2.4f, pathEffect = ghostDash),
                    )
                    if (isGhostHopo) {
                        drawOval(
                            color = Color.White.copy(alpha = 0.48f * pastAlpha),
                            topLeft = Offset(lx - rx * 0.38f, yHead - ry * 0.38f),
                            size = Size(rx * 0.76f, ry * 0.76f),
                        )
                    }
                }
            }
        }

        // PASS 2: Solid active notes
        if (track != null && track.notes.isNotEmpty()) {
            val useList = abDiff?.primaryNotes ?: run {
                val startIdx = lowerBoundPreviewNotes(track.notes, now - PAST_TAIL_MS)
                val out = ArrayList<PreviewNote>()
                for (idx in startIdx until track.notes.size) {
                    val n = track.notes[idx]
                    if (n.ms > maxNotesEnd) break
                    out.add(n)
                }
                out
            }
            for (idx in useList.indices) {
                val n = useList[idx]
                val diffStatus = abDiff?.primaryStatuses?.getOrNull(idx)
                val isChanged = diffStatus is PrimaryNoteDiffStatus.ADDED || diffStatus is PrimaryNoteDiffStatus.MODIFIED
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
                            strokeWidth = (if (compactPane) 4.5f else 6f) * scale,
                        )
                    }

                    for (f in activeFrets) {
                        if (inHitWindow) hitGlowMask[f] = 1
                        val lx = laneX(f, yHead)
                        val col = (if (isSp) STAR_POWER_CYAN else FRET_COLORS[f]).copy(alpha = pastAlpha)
                        val rx = (headHw * 2f / laneCount) * 0.37f
                        val ry = (if (compactPane) 10.2f else 12.2f) * scale
                        if (isSp) {
                            drawOval(color = STAR_POWER_CYAN.copy(alpha = 0.34f * pastAlpha), topLeft = Offset(lx - rx * 1.25f, yHead - ry * 1.35f), size = Size(rx * 2.5f, ry * 2.7f))
                        }
                        if (isChanged) {
                            // Crisp neon purple halo marks added/modified gems in A/B compare!
                            drawOval(
                                color = INPAINT_PURPLE.copy(alpha = 0.88f * pastAlpha),
                                topLeft = Offset(lx - rx * 1.20f, yHead - ry * 1.24f),
                                size = Size(rx * 2.40f, ry * 2.48f),
                                style = Stroke(width = if (compactPane) 2.2f else 2.8f),
                            )
                        }
                        // Dark beveled rim shadow
                        drawOval(color = Color.Black.copy(alpha = 0.65f * pastAlpha), topLeft = Offset(lx - rx - 1f, yHead - ry + 2.2f * scale), size = Size(rx * 2f + 2f, ry * 2f))
                        // Main gem body
                        drawOval(color = col, topLeft = Offset(lx - rx, yHead - ry), size = Size(rx * 2f, ry * 2f))
                        if (isHopo) {
                            drawOval(color = Color.White.copy(alpha = pastAlpha), topLeft = Offset(lx - rx * 0.56f, yHead - ry * 0.56f), size = Size(rx * 1.12f, ry * 1.12f))
                        } else if (isTap) {
                            drawOval(color = Color(0xFF0B0E14).copy(alpha = pastAlpha), topLeft = Offset(lx - rx * 0.58f, yHead - ry * 0.58f), size = Size(rx * 1.16f, ry * 1.16f))
                            drawOval(color = STAR_POWER_CYAN.copy(alpha = pastAlpha), topLeft = Offset(lx - rx * 0.72f, yHead - ry * 0.72f), size = Size(rx * 1.44f, ry * 1.44f), style = Stroke(width = 2.2f))
                        } else {
                            drawOval(color = Color.White.copy(alpha = 0.38f * pastAlpha), topLeft = Offset(lx - rx * 0.68f, yHead - ry * 0.68f), size = Size(rx * 1.36f, ry * 1.36f), style = Stroke(width = 1.8f))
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
            val ry = if (compactPane) 9.5f else 11.5f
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
                style = Stroke(width = if (lit) 3.4f else 2.2f),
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

        // PASS 3: Floating section boundary pill labels (left rail, above notes so never clipped!)
        if (!compactPane) {
            for (sec in sections) {
                if (sec.ms < now - PAST_TAIL_MS || sec.ms > now + LOOKAHEAD_MS) continue
                val y = yForMs(sec.ms)
                val hw = halfWAtY(y)
                if (y > topY + 28f && y < strikeY - 8f) {
                    val label = formatSectionTitle(sec.name).take(14)
                    val tw = secTextPaint.measureText(label)
                    val px = (cx - hw - tw - 16f).coerceAtLeast(10f)
                    drawRoundRect(
                        color = Color(0xE64C1D95),
                        topLeft = Offset(px - 6f, y - 22f),
                        size = Size(tw + 12f, 24f),
                        cornerRadius = CornerRadius(6f, 6f),
                    )
                    drawContext.canvas.nativeCanvas.drawText(label, px, y - 4f, secTextPaint)
                }
            }
        }
    }
}
