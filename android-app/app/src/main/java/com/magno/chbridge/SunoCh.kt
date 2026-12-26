package com.magno.chbridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.automirrored.rounded.TrendingUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.buffer
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** A file or link shared into the app via Android's Share sheet. */
data class SharedSuno(val uri: Uri? = null, val text: String? = null, val name: String? = null)

object ShareInbox {
    var pending by mutableStateOf<SharedSuno?>(null)
}

data class SunoSongRow(
    val folder: String,
    val name: String,
    val artist: String,
    val lengthMs: Long,
    val hasCover: Boolean = false,
    val parts: List<String> = listOf("guitar"),
)

data class ChartStyleControls(
    val preset: String = "tight",    // tight | standard | wild (tight = best audio/beat lock)
    val recipeId: String = "classic",
    val nps: Float? = null,          // null = auto, else 1.0..12.0 (step 0.5)
    val chords: Int? = null,         // null = auto (natural Fretformer 3 balance)
    val hopos: Int? = null,
    val taps: Int? = null,
    val movement: Int? = null,
    val guidanceScale: Float? = 2.0f, // calibrated to Fretformer 3 DEFAULT_GUIDANCE_SCALE=2.0
    val forceSolo: Boolean = false,
    val cascadeHopo: Boolean = false,
    val audioEnhance: Boolean = true,
    val randomSeed: Boolean = true,
    val fixedSeed: String = "",
    val parts: Set<String> = setOf("guitar"),
    val target: String = "auto",
) {
    fun summaryLabel(): String {
        val recLabel = CHART_RECIPES.firstOrNull { it.id == recipeId }?.shortLabel
            ?: preset.replaceFirstChar { it.uppercase() }
        val npsLabel = if (nps == null) "Auto Density" else "${formatOneDec(nps)} NPS"
        val partLabel = parts.sortedBy { PART_ORDER.indexOf(it).takeIf { i -> i >= 0 } ?: 99 }
            .joinToString("+") { it.replaceFirstChar { c -> c.uppercase() } }
        val tgtLabel = CHART_TARGET_OPTIONS.firstOrNull { it.id == target }?.label
        val tgtSuffix = if (target != "auto" && tgtLabel != null) " · $tgtLabel" else ""
        return "$recLabel · $npsLabel · $partLabel$tgtSuffix"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("preset", preset)
        put("recipe", recipeId)
        put("nps", if (nps == null) "auto" else formatOneDec(nps))
        put("chords", chords?.toString() ?: "auto")
        put("hopos", hopos?.toString() ?: "auto")
        put("taps", taps?.toString() ?: "auto")
        put("movement", movement?.toString() ?: "auto")
        put("guidance_scale", if (guidanceScale == null) "auto" else formatOneDec(guidanceScale))
        put("force_solo", forceSolo)
        put("cascade_hopo", cascadeHopo)
        put("audio_enhance", audioEnhance)
        put("solos", true)
        put("seed_mode", if (randomSeed || fixedSeed.isBlank()) "random" else "fixed")
        put("seed", if (randomSeed) "" else fixedSeed.trim())
        put("parts", parts.joinToString(","))
        put("target", target)
    }
}

data class ChartTargetOption(
    val id: String,
    val label: String,
    val hint: String,
)

val CHART_TARGET_OPTIONS = listOf(
    ChartTargetOption("auto", "Auto Lead", "Tracks guitar, keys, synth, or vocal lead automatically."),
    ChartTargetOption("lead_guitar", "Lead Gtr", "Cuts low rhythm chugs (>320 Hz) to lock onto guitar leads & solos."),
    ChartTargetOption("guitar", "Guitar", "Charts the isolated Demucs guitar stem cleanly."),
    ChartTargetOption("keys", "Keys/Synth", "Charts piano, synth leads, and melodic pads."),
    ChartTargetOption("vocals", "Vocals", "Charts the vocal melody (great for pop, R&B, or rap hooks)."),
    ChartTargetOption("drums", "Beat/Drums", "Locks onto the drum groove & percussive beats."),
    ChartTargetOption("bass", "Bass", "Charts the bassline groove onto 5-fret guitar."),
    ChartTargetOption("full_mix", "Full Mix", "Charts straight from the unseparated full mix."),
)

data class ChartRecipe(
    val id: String,
    val label: String,
    val shortLabel: String,
    val tagline: String,
    val applyTo: (ChartStyleControls) -> ChartStyleControls,
)

val CHART_RECIPES = listOf(
    ChartRecipe(
        id = "classic",
        label = "Classic GH",
        shortLabel = "Classic GH",
        tagline = "Recommended default: pure, tight Fretformer 3 strums, chords & natural HOPOs.",
        applyTo = { c ->
            c.copy(recipeId = "classic", preset = "tight", chords = null, hopos = null, taps = null, movement = null, guidanceScale = 2.0f, forceSolo = false, cascadeHopo = false)
        },
    ),
    ChartRecipe(
        id = "hybrid_flow",
        label = "Hybrid Flow",
        shortLabel = "Hybrid",
        tagline = "Tight beat lock with balanced chords and lightly boosted melodic runs.",
        applyTo = { c ->
            c.copy(
                recipeId = "hybrid_flow",
                preset = "tight",
                chords = null,
                hopos = 3,
                taps = 1,
                movement = 2,
                guidanceScale = 2.0f,
                forceSolo = false,
                cascadeHopo = false,
            )
        },
    ),
    ChartRecipe(
        id = "rainfall",
        label = "Rainfall HOPO",
        shortLabel = "Rainfall",
        tagline = "Opt-in solo style: diagonal HOPO waterfalls without same-fret double HOPOs.",
        applyTo = { c ->
            c.copy(
                recipeId = "rainfall",
                preset = "tight",
                chords = 0,
                hopos = 5,
                taps = 1,
                movement = 4,
                guidanceScale = 2.0f,
                forceSolo = true,
                cascadeHopo = true,
            )
        },
    ),
    ChartRecipe(
        id = "hopo_solo",
        label = "HOPO Solo",
        shortLabel = "HOPO Solo",
        tagline = "Opt-in solo style: progressive hammer-on runs locked to the melody.",
        applyTo = { c ->
            c.copy(
                recipeId = "hopo_solo",
                preset = "tight",
                chords = 0,
                hopos = 5,
                taps = 2,
                movement = 3,
                guidanceScale = 2.0f,
                forceSolo = true,
                cascadeHopo = true,
            )
        },
    ),
    ChartRecipe(
        id = "tap_shred",
        label = "Tap Shred",
        shortLabel = "Tap Shred",
        tagline = "Opt-in solo style: two-hand tap arpeggios & melodic solos.",
        applyTo = { c ->
            c.copy(
                recipeId = "tap_shred",
                preset = "standard",
                chords = 0,
                hopos = 4,
                taps = 5,
                movement = 3,
                guidanceScale = 2.0f,
                forceSolo = true,
                cascadeHopo = true,
            )
        },
    ),
    ChartRecipe(
        id = "shred",
        label = "Shred",
        shortLabel = "Shred",
        tagline = "Opt-in intense lead: fast hammer-ons, taps & wide solos.",
        applyTo = { c ->
            c.copy(recipeId = "shred", preset = "standard", chords = null, hopos = 4, taps = 3, movement = 3, guidanceScale = 2.0f, forceSolo = true, cascadeHopo = true)
        },
    ),
    ChartRecipe(
        id = "rhythm",
        label = "Heavy",
        shortLabel = "Rhythm",
        tagline = "Punchy power chords locked tightly to rhythm hits.",
        applyTo = { c ->
            c.copy(recipeId = "rhythm", preset = "tight", chords = 5, hopos = 1, taps = 0, movement = 2, guidanceScale = 2.0f, forceSolo = false, cascadeHopo = false)
        },
    ),
    ChartRecipe(
        id = "chill",
        label = "Chill",
        shortLabel = "Chill",
        tagline = "Relaxed, super-accurate sight-read with clean sustains.",
        applyTo = { c ->
            c.copy(recipeId = "chill", preset = "tight", chords = 1, hopos = 2, taps = 0, movement = 1, guidanceScale = 2.0f, forceSolo = false, cascadeHopo = false)
        },
    ),
    ChartRecipe(
        id = "fresh",
        label = "Fresh Take",
        shortLabel = "Fresh Take",
        tagline = "Brand-new riff pattern, same vibe.",
        applyTo = { c ->
            c.copy(recipeId = "fresh", preset = "standard", randomSeed = true, fixedSeed = "")
        },
    ),
)

private val PART_ORDER = listOf("guitar", "bass", "drums", "vocals")

fun formatOneDec(v: Float): String {
    val rounded = (v * 2f).roundToInt() / 2f
    return if (rounded % 1f == 0f) "${rounded.toInt()}" else "$rounded"
}

data class PlayTuneResult(
    val ok: Boolean,
    val takeId: String?,
    val takeLabel: String,
    val summary: String,
    val timingShiftMs: Int,
    val hotspotsFixed: Int,
    val mirBackend: String,
    val jobId: String? = null,
)

data class PlayerProfileInfo(
    val runsCount: Int = 0,
    val takePicksCount: Int = 0,
    val globalTimingBiasMs: Double = 0.0,
    val timingHint: String = "On beat",
    val recommendedRecipeId: String = "classic",
    val recommendedChords: Int? = null,
    val recommendedHopos: Int? = null,
    val recommendedMovement: Int? = null,
    val recommendedNps: Float? = null,
    val basicPitchOnnx: Boolean = false,
) {
    fun applyTo(base: ChartStyleControls): ChartStyleControls {
        val rec = CHART_RECIPES.firstOrNull { it.id == recommendedRecipeId }?.applyTo(base) ?: base
        return rec.copy(
            chords = recommendedChords ?: rec.chords,
            hopos = recommendedHopos ?: rec.hopos,
            movement = recommendedMovement ?: rec.movement,
            nps = recommendedNps ?: rec.nps,
        )
    }
}

data class ModelPartInfo(
    val part: String,
    val packId: String,
    val installed: Boolean,
    val ready: Boolean,
    val sizeMb: Int,
)

data class ModelsStatus(
    val autochartReady: Boolean = false,
    val sharedReady: Boolean = false,
    val parts: Map<String, ModelPartInfo> = emptyMap(),
)

data class TakeDiff(
    val deltaNotes: Int,
    val deltaNps: Double,
    val deltaChords: Int,
    val deltaHopos: Int,
    val deltaTaps: Int,
) {
    fun formatCompact(): String {
        val parts = mutableListOf<String>()
        fun sgn(v: Int): String = if (v > 0) "+$v" else "$v"
        fun sgnD(v: Double): String = if (v > 0.0) "+${"%.1f".format(v)}" else "${"%.1f".format(v)}"
        parts += "${sgn(deltaNotes)} notes"
        if (kotlin.math.abs(deltaNps) >= 0.05) parts += "${sgnD(deltaNps)} NPS"
        if (deltaChords != 0) parts += "${sgn(deltaChords)} chords"
        if (deltaHopos != 0) parts += "${sgn(deltaHopos)} HOPOs"
        if (deltaTaps != 0) parts += "${sgn(deltaTaps)} taps"
        return parts.joinToString(" · ")
    }
}

data class TakeInfo(
    val id: String,
    val label: String,
    val kind: String,
    val isActive: Boolean,
    val part: String,
    val difficulty: String,
    val recipe: String,
    val seed: Long?,
    val regionBars: Pair<Int, Int>?,
    val regionMs: Pair<Long, Long>?,
    val noteCount: Int,
    val avgNps: Double,
    val diffVsActive: TakeDiff?,
)

data class TakesResult(
    val supported: Boolean,
    val activeTakeId: String = "",
    val takes: List<TakeInfo> = emptyList(),
)

data class DeleteResult(
    val ok: Boolean,
    val syncBadge: String = "",
    val peerHandled: Boolean = false,
)

data class JobResultSummary(
    val folderName: String,
    val title: String,
    val artist: String,
    val bpm: Double,
    val durationSec: Double,
    val expertNotes: Int,
    val expertNps: Double,
    val openNotes: Int,
    val starPowerPhrases: Int,
    val validOk: Boolean,
    val usedSeed: Long?,
    val availableParts: List<String>,
)

data class BatchDraftFile(
    val uri: Uri,
    val fileName: String,
    val title: String,
)

data class JobState(
    val status: String,
    val pct: Int,
    val message: String,
    val sync: String,
    val summary: JobResultSummary? = null,
    val draftTakeId: String? = null,
    val draftTake: TakeInfo? = null,
    val syncState: String = "",
    val partial: Boolean = false,
    val batchItems: List<BatchItemProgress> = emptyList(),
    val elapsedSec: Int = 0,
    val etaSec: Int? = null,
    val events: List<ActivityLogEvent> = emptyList(),
)

// Parsed chart models for ChartPreviewDialog
data class PreviewNote(val ms: Long, val durMs: Long, val mask: Int, val flags: Int)
data class PreviewRange(val tick: Long, val endTick: Long, val ms: Long, val endMs: Long)
data class PreviewBar(val bar: Int, val tick: Long, val ms: Long, val endTick: Long, val endMs: Long, val beats: Int)
data class PreviewSection(
    val name: String,
    val tick: Long,
    val ms: Long,
    val endTick: Long,
    val endMs: Long,
    val startBar: Int,
    val endBar: Int,
)
data class LyricWord(val ms: Long, val text: String)
data class LyricPhrase(val ms: Long, val endMs: Long, val words: List<LyricWord>)
data class PreviewTrack(
    val notes: List<PreviewNote>,
    val starPower: List<PreviewRange>,
    val solos: List<PreviewRange>,
    val densityBins: List<Float> = emptyList(),
    val maxBinNps: Double = 0.0,
)
data class PreviewChart(
    val resolution: Int,
    val offsetMs: Int,
    val bpmMedian: Double,
    val durationMs: Long,
    val bars: List<PreviewBar>,
    val sections: List<PreviewSection>,
    val lyricPhrases: List<LyricPhrase>,
    val availableParts: List<String>,
    val parts: Map<String, Map<String, PreviewTrack>>,
)

data class DiffReport(
    val noteEvents: Int,
    val chords: Int,
    val invalidChords: Int,
    val sustains: Int,
    val starPowerPhrases: Int,
    val openNotes: Int,
    val avgNps: Double,
    val peakNps: Double,
    val cymbals: Int = 0,
)

data class SongReport(
    val ok: Boolean,
    val errors: List<String>,
    val warnings: List<String>,
    val bpmMedian: Double,
    val stemDeltaSec: Double,
    val guitarDiffs: Map<String, DiffReport>,
    val bassDiffs: Map<String, DiffReport>,
    val drumDiffs: Map<String, DiffReport>,
    val lyricEvents: Int,
    val availableParts: List<String>,
    val chartMetaPreset: String?,
    val chartMetaSeed: Long?,
    val chartMetaParts: List<String>,
    val chartMetaControls: ChartStyleControls?,
)

fun encodeFolderSegment(folder: String): String =
    URLEncoder.encode(folder, "UTF-8").replace("+", "%20")

class SunoApi {
    private val client = OkHttpClient.Builder()
        .addInterceptor(BridgeAuth.interceptor())
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .build()

    fun sunoBase(bridgeUrl: String): String {
        val b = bridgeUrl.trim().trimEnd('/')
        return if (b.endsWith("/suno")) b else "$b/suno"
    }

    fun audioUrl(base: String, folder: String, nonce: Int = 0): String =
        "$base/api/songs/${encodeFolderSegment(folder)}/audio?v=$nonce"

    fun stemAudioUrl(base: String, folder: String, stemName: String, nonce: Int = 0): String =
        if (stemName == "mix" || stemName.isBlank()) audioUrl(base, folder, nonce)
        else "$base/api/songs/${encodeFolderSegment(folder)}/stem/$stemName?v=$nonce"

    fun sessionAudioUrl(base: String, sessionId: String): String =
        "$base/api/session/$sessionId/audio"

    private fun countingBody(delegate: RequestBody): RequestBody = object : RequestBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength() = delegate.contentLength()
        override fun writeTo(sink: BufferedSink) {
            val total = runCatching { contentLength() }.getOrDefault(-1L)
            val startNs = System.nanoTime()
            var written = 0L
            var lastUiMs = 0L
            val forwarding = object : okio.ForwardingSink(sink) {
                override fun write(source: okio.Buffer, byteCount: Long) {
                    super.write(source, byteCount)
                    written += byteCount
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastUiMs >= 250L || (total > 0L && written >= total)) {
                        lastUiMs = nowMs
                        val sec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                        val mbps = (written / (1024.0 * 1024.0)) / sec
                        ActivityMonitor.updateUploadProgress(written, total, mbps)
                    }
                }
            }
            val buffered = forwarding.buffer()
            delegate.writeTo(buffered)
            buffered.flush()
        }
    }

    private fun uriRequestBody(context: Context, uri: Uri): RequestBody {
        val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
        return object : RequestBody() {
            override fun contentType() = mime.toMediaType()
            override fun contentLength(): Long = try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            } catch (_: Exception) {
                -1L
            }
            override fun writeTo(sink: BufferedSink) {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    sink.writeAll(input.source())
                } ?: throw IllegalStateException("Could not read the selected file")
            }
        }
    }

    suspend fun health(base: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            client.newCall(Request.Builder().url("$base/api/health").build()).execute().use { r ->
                val body = r.body?.string().orEmpty()
                if (!r.isSuccessful) return@withContext false to "HTTP ${r.code}"
                val j = JSONObject(body)
                val dev = if (j.optString("device") == "cuda") "GPU" else "CPU"
                true to "${j.optString("hostname")} · $dev"
            }
        } catch (e: Exception) {
            false to (e.message ?: "unreachable")
        }
    }

    suspend fun getModels(base: String): ModelsStatus = withContext(Dispatchers.IO) {
        try {
            client.newCall(Request.Builder().url("$base/api/models").build()).execute().use { r ->
                if (!r.isSuccessful) return@withContext ModelsStatus()
                val j = JSONObject(r.body?.string().orEmpty())
                val partsObj = j.optJSONObject("parts") ?: JSONObject()
                val map = mutableMapOf<String, ModelPartInfo>()
                for (k in PART_ORDER) {
                    val o = partsObj.optJSONObject(k) ?: continue
                    map[k] = ModelPartInfo(
                        part = k,
                        packId = o.optString("pack_id"),
                        installed = o.optBoolean("installed", false),
                        ready = o.optBoolean("ready", false),
                        sizeMb = o.optInt("size_mb", 0),
                    )
                }
                ModelsStatus(
                    autochartReady = j.optBoolean("autochart_ready", false),
                    sharedReady = j.optBoolean("shared_ready", false),
                    parts = map,
                )
            }
        } catch (e: Exception) {
            ModelsStatus()
        }
    }

    suspend fun installModelPack(base: String, packId: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject().put("pack_id", packId).toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url("$base/api/models/install").post(body).build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                throw IllegalStateException(detail?.ifBlank { null } ?: "Install failed (HTTP ${r.code})")
            }
            JSONObject(txt).getString("job_id")
        }
    }

    suspend fun listSongs(base: String): List<SunoSongRow> = withContext(Dispatchers.IO) {
        try {
            client.newCall(Request.Builder().url("$base/api/songs").build()).execute().use { r ->
                val arr = JSONObject(r.body?.string().orEmpty()).optJSONArray("songs") ?: return@withContext emptyList()
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    val pArr = o.optJSONArray("available_parts")
                    val partsList = if (pArr != null && pArr.length() > 0) {
                        (0 until pArr.length()).map { idx -> pArr.optString(idx) }.filter { it.isNotBlank() }
                    } else listOf("guitar")
                    SunoSongRow(
                        folder = o.optString("folder"),
                        name = o.optString("name"),
                        artist = o.optString("artist"),
                        lengthMs = o.optLong("song_length_ms"),
                        hasCover = o.optBoolean("has_cover", false),
                        parts = partsList,
                    )
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    suspend fun fetchCoverBitmap(base: String, folder: String): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val url = "$base/api/songs/${encodeFolderSegment(folder)}/cover"
            client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) return@withContext null
                val bytes = r.body?.bytes() ?: return@withContext null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (e: Exception) {
            null
        }
    }

    suspend fun getChart(base: String, folder: String, takeId: String? = null): PreviewChart = withContext(Dispatchers.IO) {
        val q = if (!takeId.isNullOrBlank()) "?take=${URLEncoder.encode(takeId, "UTF-8")}" else ""
        val url = "$base/api/songs/${encodeFolderSegment(folder)}/chart$q"
        client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                val msg = detail?.ifBlank { null } ?: "Chart fetch failed"
                throw IllegalStateException("HTTP ${r.code}: $msg")
            }
            parsePreviewChart(JSONObject(txt))
        }
    }

    suspend fun getReport(base: String, folder: String, takeId: String? = null): SongReport = withContext(Dispatchers.IO) {
        val q = if (!takeId.isNullOrBlank()) "?take=${URLEncoder.encode(takeId, "UTF-8")}" else ""
        val url = "$base/api/songs/${encodeFolderSegment(folder)}/report$q"
        client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                val msg = detail?.ifBlank { null } ?: "Report fetch failed"
                throw IllegalStateException("HTTP ${r.code}: $msg")
            }
            parseSongReport(JSONObject(txt))
        }
    }

    suspend fun listTakes(base: String, folder: String): TakesResult = withContext(Dispatchers.IO) {
        val url = "$base/api/songs/${encodeFolderSegment(folder)}/takes"
        try {
            client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                val txt = r.body?.string().orEmpty()
                if (!r.isSuccessful) return@withContext TakesResult(supported = false)
                val j = JSONObject(txt)
                val activeId = j.optString("active_take_id", "")
                val arr = j.optJSONArray("takes") ?: JSONArray()
                val list = (0 until arr.length()).mapNotNull { i ->
                    parseTakeInfo(arr.optJSONObject(i))
                }
                TakesResult(supported = true, activeTakeId = activeId, takes = list)
            }
        } catch (e: Exception) {
            TakesResult(supported = false)
        }
    }

    suspend fun applyTake(base: String, folder: String, takeId: String, sync: Boolean = true): Pair<Boolean, String?> = withContext(Dispatchers.IO) {
        val url = "$base/api/songs/${encodeFolderSegment(folder)}/takes/${encodeFolderSegment(takeId)}/apply"
        val body = JSONObject().put("sync", sync).toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url).post(body).build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) return@withContext false to null
            val j = JSONObject(txt)
            val syncJid = j.optString("sync_job_id", "").ifBlank { null }
            true to syncJid
        }
    }

    suspend fun deleteTake(base: String, folder: String, takeId: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val url = "$base/api/songs/${encodeFolderSegment(folder)}/takes/${encodeFolderSegment(takeId)}"
            client.newCall(Request.Builder().url(url).delete().build()).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            false
        }
    }

    suspend fun deleteSong(
        base: String,
        folder: String,
        propagate: Boolean = true,
        deletePhone: Boolean = true,
    ): DeleteResult = withContext(Dispatchers.IO) {
        try {
            val q = "?propagate=${if (propagate) 1 else 0}&delete_phone=${if (deletePhone) 1 else 0}"
            val url = "$base/api/songs/${encodeFolderSegment(folder)}$q"
            client.newCall(Request.Builder().url(url).delete().build()).execute().use { r ->
                val txt = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    return@withContext DeleteResult(ok = (r.code == 404 && !propagate))
                }
                val j = runCatching { JSONObject(txt) }.getOrNull()
                val syncObj = j?.optJSONObject("sync")
                val badge = syncText(syncObj)
                val peerState = listOf("desktop", "msi").mapNotNull { k ->
                    val v = syncObj?.optString(k, "")?.trim().orEmpty()
                    if (v.isBlank() || v == "local") null else v
                }.firstOrNull().orEmpty()
                val peerHandled = peerState == "deleted" || peerState == "already_absent"
                DeleteResult(ok = true, syncBadge = badge, peerHandled = peerHandled)
            }
        } catch (e: Exception) {
            DeleteResult(ok = false)
        }
    }

    suspend fun submit(
        base: String,
        context: Context,
        fileUri: Uri?,
        fileName: String?,
        sunoUrl: String,
        title: String,
        artist: String,
        controls: ChartStyleControls,
    ): String = withContext(Dispatchers.IO) {
        val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
        var tempPrepared: PreparedMediaUpload? = null
        if (fileUri != null) {
            val origName = fileName ?: "suno_song.mp3"
            val prep = prepareMediaForUpload(context, fileUri, origName, alwaysStripVideo = false)
            tempPrepared = prep
            if (prep.originalBytes > 0L) {
                val origTxt = "$origName (${formatBytesShort(prep.originalBytes)})"
                if (prep.tempFile != null && prep.preparedBytes > 0L && prep.originalBytes > prep.preparedBytes) {
                    val savedPct = (((prep.originalBytes - prep.preparedBytes) * 100L) / prep.originalBytes).toInt()
                    ActivityMonitor.updateOptimization(origTxt, "${prep.fileName} (${formatBytesShort(prep.preparedBytes)} · ${savedPct}% smaller)")
                } else {
                    ActivityMonitor.updateOptimization(origTxt, "")
                }
            }
            val rawBody = prep.tempFile?.asRequestBody(prep.mimeType.toMediaType()) ?: uriRequestBody(context, fileUri)
            mb.addFormDataPart("file", prep.fileName, countingBody(rawBody))
        }
        mb.addFormDataPart("suno_url", sunoUrl.trim())
        mb.addFormDataPart("title", title.trim())
        mb.addFormDataPart("artist", artist.trim())
        mb.addFormDataPart("density", "auto")
        mb.addFormDataPart("preset", controls.preset)
        mb.addFormDataPart("nps", if (controls.nps == null) "auto" else formatOneDec(controls.nps))
        mb.addFormDataPart("chords", controls.chords?.toString() ?: "auto")
        mb.addFormDataPart("hopos", controls.hopos?.toString() ?: "auto")
        mb.addFormDataPart("taps", controls.taps?.toString() ?: "auto")
        mb.addFormDataPart("movement", controls.movement?.toString() ?: "auto")
        mb.addFormDataPart("guidance_scale", if (controls.guidanceScale == null) "auto" else formatOneDec(controls.guidanceScale))
        mb.addFormDataPart("force_solo", if (controls.forceSolo) "true" else "false")
        mb.addFormDataPart("cascade_hopo", if (controls.cascadeHopo) "true" else "false")
        mb.addFormDataPart("audio_enhance", if (controls.audioEnhance) "true" else "false")
        mb.addFormDataPart("solos", "true")
        mb.addFormDataPart("seed_mode", if (controls.randomSeed || controls.fixedSeed.isBlank()) "random" else "fixed")
        mb.addFormDataPart("seed", if (controls.randomSeed) "" else controls.fixedSeed.trim())
        mb.addFormDataPart("parts", controls.parts.joinToString(","))
        mb.addFormDataPart("target", controls.target)

        try {
            client.newCall(Request.Builder().url("$base/api/chart").post(mb.build()).build()).execute().use { r ->
                val txt = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                    throw IllegalStateException(detail?.ifBlank { null } ?: "Upload failed (HTTP ${r.code})")
                }
                JSONObject(txt).getString("job_id")
            }
        } finally {
            tempPrepared?.tempFile?.delete()
        }
    }

    suspend fun submitBatch(
        base: String,
        context: Context,
        files: List<BatchDraftFile>,
        urls: List<String>,
        artist: String,
        controls: ChartStyleControls,
    ): String = withContext(Dispatchers.IO) {
        val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
        val itemsMeta = JSONArray()
        val tempFiles = mutableListOf<java.io.File>()
        for (f in files) {
            val prep = prepareMediaForUpload(context, f.uri, f.fileName, alwaysStripVideo = true)
            prep.tempFile?.let { tempFiles.add(it) }
            val rawBody = prep.tempFile?.asRequestBody(prep.mimeType.toMediaType()) ?: uriRequestBody(context, f.uri)
            mb.addFormDataPart("files", prep.fileName, countingBody(rawBody))
            itemsMeta.put(JSONObject().put("title", f.title.trim()).put("artist", artist.trim()))
        }
        val urlsArr = JSONArray()
        for (u in urls) {
            val clean = u.trim()
            if (clean.isNotBlank()) {
                urlsArr.put(clean)
                itemsMeta.put(JSONObject().put("title", "").put("artist", artist.trim()))
            }
        }
        mb.addFormDataPart("urls_json", urlsArr.toString())
        mb.addFormDataPart("items_json", itemsMeta.toString())
        mb.addFormDataPart("artist", artist.trim())
        mb.addFormDataPart("density", "auto")
        mb.addFormDataPart("preset", controls.preset)
        mb.addFormDataPart("nps", if (controls.nps == null) "auto" else formatOneDec(controls.nps))
        mb.addFormDataPart("chords", controls.chords?.toString() ?: "auto")
        mb.addFormDataPart("hopos", controls.hopos?.toString() ?: "auto")
        mb.addFormDataPart("taps", controls.taps?.toString() ?: "auto")
        mb.addFormDataPart("movement", controls.movement?.toString() ?: "auto")
        mb.addFormDataPart("guidance_scale", if (controls.guidanceScale == null) "auto" else formatOneDec(controls.guidanceScale))
        mb.addFormDataPart("force_solo", if (controls.forceSolo) "true" else "false")
        mb.addFormDataPart("cascade_hopo", if (controls.cascadeHopo) "true" else "false")
        mb.addFormDataPart("audio_enhance", if (controls.audioEnhance) "true" else "false")
        mb.addFormDataPart("solos", "true")
        mb.addFormDataPart("seed_mode", if (controls.randomSeed || controls.fixedSeed.isBlank()) "random" else "fixed")
        mb.addFormDataPart("seed", if (controls.randomSeed) "" else controls.fixedSeed.trim())
        mb.addFormDataPart("parts", controls.parts.joinToString(","))
        mb.addFormDataPart("target", controls.target)

        try {
            client.newCall(Request.Builder().url("$base/api/batch").post(mb.build()).build()).execute().use { r ->
                val txt = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                    throw IllegalStateException(detail?.ifBlank { null } ?: "Batch submit failed (HTTP ${r.code})")
                }
                JSONObject(txt).getString("job_id")
            }
        } finally {
            tempFiles.forEach { it.delete() }
        }
    }

    suspend fun analyzeRecording(
        base: String,
        context: Context,
        fileUri: Uri,
        fileName: String,
        title: String,
    ): RecordingSessionInfo = withContext(Dispatchers.IO) {
        val videoHints = VideoTrackDetector.detectTracks(context, fileUri, fileName)
        val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
        val prep = prepareMediaForUpload(context, fileUri, fileName, alwaysStripVideo = true)
        if (prep.originalBytes > 0L) {
            val origTxt = "$fileName (${formatBytesShort(prep.originalBytes)})"
            if (prep.tempFile != null && prep.preparedBytes > 0L && prep.originalBytes > prep.preparedBytes) {
                val savedPct = (((prep.originalBytes - prep.preparedBytes) * 100L) / prep.originalBytes).toInt()
                ActivityMonitor.updateOptimization(origTxt, "${prep.fileName} (${formatBytesShort(prep.preparedBytes)} · ${savedPct}% smaller)")
            } else {
                ActivityMonitor.updateOptimization(origTxt, "")
            }
        }
        val rawBody = prep.tempFile?.asRequestBody(prep.mimeType.toMediaType()) ?: uriRequestBody(context, fileUri)
        mb.addFormDataPart("file", prep.fileName, countingBody(rawBody))
        mb.addFormDataPart("title", title.trim())
        if (videoHints.isNotEmpty()) {
            val hintsArr = JSONArray()
            var covIdx = 0
            for (h in videoHints) {
                var assignedCov = -1
                val cf = h.coverFile
                if (cf != null && cf.isFile) {
                    assignedCov = covIdx++
                    mb.addFormDataPart("covers", "cover_${assignedCov}.jpg", cf.asRequestBody("image/jpeg".toMediaType()))
                }
                hintsArr.put(
                    JSONObject()
                        .put("start_ms", h.startMs)
                        .put("end_ms", h.endMs)
                        .put("title", h.title)
                        .put("artist", h.artist)
                        .put("cover_index", assignedCov)
                )
            }
            mb.addFormDataPart("hints_json", hintsArr.toString())
        }
        try {
            client.newCall(Request.Builder().url("$base/api/session/analyze").post(mb.build()).build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                throw IllegalStateException(detail?.ifBlank { null } ?: "Analyze failed (HTTP ${r.code})")
            }
            val j = JSONObject(txt)
            val binsArr = j.optJSONArray("energy_bins")
            val bins = if (binsArr != null) (0 until binsArr.length()).map { binsArr.optDouble(it, 0.0).toFloat() } else emptyList()
            val wfBins = parseWaveformBins(j.optJSONArray("waveform_bins"))
            val segArr = j.optJSONArray("segments")
            val serverSegs = if (segArr != null) {
                (0 until segArr.length()).mapNotNull { i ->
                    val o = segArr.optJSONObject(i) ?: return@mapNotNull null
                    RecordingSegment(
                        startMs = o.optLong("start_ms", 0L),
                        endMs = o.optLong("end_ms", 0L),
                        title = o.optString("title", "Track ${i + 1}"),
                        artist = o.optString("artist", ""),
                        coverIndex = o.optInt("cover_index", -1),
                        include = o.optBoolean("include", true),
                    )
                }
            } else emptyList()
            val serverHonoredHints = serverSegs.isNotEmpty() && serverSegs.any { it.artist.isNotBlank() || it.coverIndex >= 0 }
            val segs = if (!serverHonoredHints && videoHints.isNotEmpty()) {
                // Keep the phone's exact OCR titles, artists & clock-based cuts even if the PC server is older
                videoHints.mapIndexed { idx, h ->
                    RecordingSegment(
                        startMs = h.startMs,
                        endMs = h.endMs,
                        title = h.title,
                        artist = h.artist,
                        coverIndex = if (h.coverFile?.isFile == true) idx else -1,
                        include = true,
                    )
                }
            } else {
                serverSegs
            }
                RecordingSessionInfo(
                    sessionId = j.getString("session_id"),
                    title = j.optString("title", "Long Recording"),
                    durationMs = j.optLong("duration_ms", 0L),
                    energyBins = bins,
                    initialSegments = segs,
                    waveformBins = wfBins,
                )
            }
        } finally {
            prep.tempFile?.delete()
            videoHints.forEach { it.coverFile?.delete() }
        }
    }

    private fun parseWaveformBins(arr: JSONArray?): List<WaveformBin> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            WaveformBin(
                rms = o.optDouble("rms", 0.0).toFloat(),
                peak = o.optDouble("peak", 0.0).toFloat(),
                low = o.optDouble("low", 0.4).toFloat(),
                mid = o.optDouble("mid", 0.85).toFloat(),
                high = o.optDouble("high", 0.5).toFloat(),
            )
        }
    }

    suspend fun fetchSessionWaveform(
        base: String,
        sessionId: String,
        startMs: Long,
        endMs: Long,
        bins: Int = 240,
    ): List<WaveformBin> = withContext(Dispatchers.IO) {
        val s = startMs.coerceAtLeast(0L)
        val e = endMs.coerceAtLeast(s + 100L)
        val url = "$base/api/session/$sessionId/waveform?start_ms=$s&end_ms=$e&bins=$bins"
        client.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
            if (!r.isSuccessful) return@withContext emptyList()
            val j = JSONObject(r.body?.string().orEmpty())
            parseWaveformBins(j.optJSONArray("waveform_bins"))
        }
    }

    suspend fun cancelActiveJobs(base: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val body = "{}".toRequestBody("application/json".toMediaType())
            client.newCall(Request.Builder().url("$base/api/jobs/cancel").post(body).build()).execute().use { r ->
                r.isSuccessful
            }
        }.getOrDefault(false)
    }

    suspend fun chartSessionSegments(
        base: String,
        sessionId: String,
        segments: List<RecordingSegment>,
        artist: String,
        controls: ChartStyleControls,
    ): Pair<String, Int> = withContext(Dispatchers.IO) {
        val segArr = JSONArray()
        for (s in segments) {
            segArr.put(
                JSONObject()
                    .put("start_ms", s.startMs)
                    .put("end_ms", s.endMs)
                    .put("title", s.title.trim())
                    .put("artist", s.artist.trim())
                    .put("cover_index", s.coverIndex)
                    .put("include", s.include)
            )
        }
        val payload = JSONObject()
            .put("segments", segArr)
            .put("artist", artist.trim())
            .put("controls", controls.toJson())
        val body = payload.toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url("$base/api/session/$sessionId/chart-segments").post(body).build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                throw IllegalStateException(detail?.ifBlank { null } ?: "Slice failed (HTTP ${r.code})")
            }
            val j = JSONObject(txt)
            j.getString("job_id") to j.optInt("count", segments.count { it.include })
        }
    }

    suspend fun editSection(
        base: String,
        folder: String,
        action: String,
        part: String,
        difficulty: String,
        startMs: Long,
        endMs: Long,
        regionBars: List<Int> = emptyList(),
        baseTake: String = "live",
        deltaMs: Int = 0,
        tapTimestampsMs: List<Long> = emptyList(),
        laneTaps: List<Pair<Long, Int>> = emptyList(),
        snapToAudio: Boolean = true,
        hopoMode: Boolean = true,
        noteMs: Long = startMs,
        noteAction: String = "",
        fret: Int? = null,
        label: String = "",
    ): TakeInfo? = withContext(Dispatchers.IO) {
        val url = "$base/api/songs/${encodeFolderSegment(folder)}/edit-section"
        val payload = JSONObject()
            .put("action", action)
            .put("part", part)
            .put("difficulty", difficulty)
            .put("start_ms", startMs)
            .put("end_ms", endMs)
            .put("base_take", baseTake)
            .put("delta_ms", deltaMs)
            .put("hopo_mode", hopoMode)
            .put("snap_to_audio", snapToAudio)
            .put("note_ms", noteMs)
            .put("note_action", noteAction)
        if (regionBars.isNotEmpty()) {
            payload.put("region_bars", JSONArray(regionBars))
        }
        if (tapTimestampsMs.isNotEmpty()) {
            payload.put("tap_timestamps_ms", JSONArray(tapTimestampsMs))
        }
        if (laneTaps.isNotEmpty()) {
            val arr = JSONArray()
            laneTaps.forEach { (ms, lane) ->
                arr.put(JSONObject().put("ms", ms).put("lane", lane))
            }
            payload.put("lane_taps", arr)
        }
        if (fret != null) payload.put("fret", fret)
        if (label.isNotBlank()) payload.put("label", label)
        val body = payload.toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url).post(body).build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                if (r.code == 404 && (detail.isNullOrBlank() || detail.equals("Not Found", ignoreCase = true))) {
                    throw IllegalStateException("Quick-Edit needs the latest server on this PC — tap Update PCs on the Play tab (or switch to Desktop).")
                }
                throw IllegalStateException(detail?.ifBlank { null } ?: "Edit failed (HTTP ${r.code})")
            }
            parseTakeInfo(JSONObject(txt).optJSONObject("take"))
        }
    }

    suspend fun tuneFromPlay(
        base: String,
        folder: String,
        part: String,
        difficulty: String,
        telemetry: PlaySessionTelemetry,
        baseTake: String = "live",
        mode: String = "auto_tune",
    ): PlayTuneResult = withContext(Dispatchers.IO) {
        val url = "$base/api/songs/${encodeFolderSegment(folder)}/tune-from-play"
        val tapsArr = JSONArray()
        telemetry.taps.forEach { t ->
            tapsArr.put(
                JSONObject()
                    .put("ms", t.ms)
                    .put("lane", t.lane)
                    .put("kind", t.kind.name)
                    .put("note_index", t.noteIndex)
                    .put("signed_dt_ms", t.signedDtMs)
            )
        }
        val payload = JSONObject()
            .put("mode", mode)
            .put("base_take", baseTake)
            .put("part", part)
            .put("difficulty", difficulty)
            .put("taps", tapsArr)
            .put("missed_note_indices", JSONArray(telemetry.missedNoteIndices))
            .put("partial_chord_note_indices", JSONArray(telemetry.partialChordNoteIndices))
        val body = payload.toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url).post(body).build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                if (r.code == 404 && (detail.isNullOrBlank() || detail.equals("Not Found", ignoreCase = true))) {
                    throw IllegalStateException("Auto-Tune needs the latest server on this PC — tap Update PCs on the Play tab.")
                }
                throw IllegalStateException(detail?.ifBlank { null } ?: "Auto-Tune failed (HTTP ${r.code})")
            }
            val j = JSONObject(txt)
            val takeObj = j.optJSONObject("take")
            PlayTuneResult(
                ok = j.optBoolean("ok", true),
                takeId = j.optString("take_id").ifBlank { takeObj?.optString("id") },
                takeLabel = takeObj?.optString("label").orEmpty(),
                summary = j.optString("summary", ""),
                timingShiftMs = j.optInt("timing_shift_ms", 0),
                hotspotsFixed = j.optInt("hotspots_fixed", 0),
                mirBackend = j.optString("mir_backend", ""),
                jobId = j.optString("job_id").ifBlank { null },
            )
        }
    }

    suspend fun getPlayerProfile(base: String): PlayerProfileInfo? = withContext(Dispatchers.IO) {
        val url = "$base/api/player-profile"
        runCatching {
            client.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
                if (!r.isSuccessful) return@use null
                val j = JSONObject(r.body?.string().orEmpty())
                val p = j.optJSONObject("profile") ?: return@use null
                val rc = j.optJSONObject("recommended_controls") ?: JSONObject()
                val mir = j.optJSONObject("mir_capabilities") ?: JSONObject()
                PlayerProfileInfo(
                    runsCount = p.optInt("runs_count", 0),
                    takePicksCount = p.optInt("take_picks_count", 0),
                    globalTimingBiasMs = p.optDouble("global_timing_bias_ms", 0.0),
                    timingHint = rc.optString("timing_hint", "On beat"),
                    recommendedRecipeId = rc.optString("recipe_id", "classic"),
                    recommendedChords = if (rc.has("chords") && !rc.isNull("chords")) rc.optInt("chords") else null,
                    recommendedHopos = if (rc.has("hopos") && !rc.isNull("hopos")) rc.optInt("hopos") else null,
                    recommendedMovement = if (rc.has("movement") && !rc.isNull("movement")) rc.optInt("movement") else null,
                    recommendedNps = if (rc.has("nps") && !rc.isNull("nps")) rc.optDouble("nps").toFloat() else null,
                    basicPitchOnnx = mir.optBoolean("basic_pitch_onnx", false),
                )
            }
        }.getOrNull()
    }

    suspend fun resetPlayerProfile(base: String): PlayerProfileInfo? = withContext(Dispatchers.IO) {
        val url = "$base/api/player-profile"
        runCatching {
            client.newCall(Request.Builder().url(url).delete().build()).execute().use { r ->
                if (!r.isSuccessful) return@use null
                getPlayerProfile(base)
            }
        }.getOrNull()
    }

    suspend fun rerollSong(
        base: String,
        folder: String,
        controls: ChartStyleControls,
        draft: Boolean = true,
        label: String = "",
        recipe: String = "",
    ): String = withContext(Dispatchers.IO) {
        val url = "$base/api/songs/${encodeFolderSegment(folder)}/reroll"
        val payload = controls.toJson()
            .put("sync", true)
            .put("draft", draft)
            .put("label", label)
            .put("recipe", recipe.ifBlank { controls.recipeId })
        val body = payload.toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url).post(body).build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                throw IllegalStateException(detail?.ifBlank { null } ?: "Re-roll failed (HTTP ${r.code})")
            }
            JSONObject(txt).getString("job_id")
        }
    }

    suspend fun inpaintSection(
        base: String,
        folder: String,
        part: String,
        difficulty: String,
        startTick: Long,
        endTick: Long,
        chords: Int?,
        hopos: Int?,
        taps: Int?,
        movement: Int?,
        guidanceScale: Float? = null,
        tries: Int = 2,
        draft: Boolean = true,
        label: String = "",
        recipe: String = "",
        regionBars: Pair<Int, Int>? = null,
        regionMs: Pair<Long, Long>? = null,
    ): String = withContext(Dispatchers.IO) {
        val url = "$base/api/songs/${encodeFolderSegment(folder)}/inpaint"
        val payload = JSONObject().apply {
            put("part", part)
            put("difficulty", difficulty)
            put("start_tick", startTick)
            put("end_tick", endTick)
            put("chords", chords?.toString() ?: "auto")
            put("hopos", hopos?.toString() ?: "auto")
            put("taps", taps?.toString() ?: "auto")
            put("movement", movement?.toString() ?: "auto")
            put("guidance_scale", if (guidanceScale == null) "auto" else formatOneDec(guidanceScale))
            put("tries", tries.coerceIn(1, 4))
            put("seed_mode", "random")
            put("sync", true)
            put("draft", draft)
            put("label", label)
            put("recipe", recipe)
            regionBars?.let { put("region_bars", JSONArray().put(it.first).put(it.second)) }
            regionMs?.let { put("region_ms", JSONArray().put(it.first).put(it.second)) }
        }
        val body = payload.toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url).post(body).build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                throw IllegalStateException(detail?.ifBlank { null } ?: "Inpaint failed (HTTP ${r.code})")
            }
            JSONObject(txt).getString("job_id")
        }
    }

    suspend fun job(base: String, id: String): JobState = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url("$base/api/jobs/$id").build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                throw IllegalStateException(detail?.ifBlank { null } ?: "HTTP ${r.code}")
            }
            val j = JSONObject(txt)
            val statusStr = j.optString("status")
            if (statusStr.isBlank()) {
                throw IllegalStateException("Malformed job status response")
            }
            val resObj = j.optJSONObject("result")
            val summary = if (resObj != null && resObj.has("folder_name")) {
                val valObj = resObj.optJSONObject("validation")
                val stats = valObj?.optJSONObject("stats")
                val exp = stats?.optJSONObject("difficulties")?.optJSONObject("ExpertSingle")
                val availArr = stats?.optJSONArray("available_parts") ?: resObj.optJSONArray("parts")
                val avail = if (availArr != null && availArr.length() > 0) {
                    (0 until availArr.length()).map { availArr.optString(it) }.filter { it.isNotBlank() }
                } else listOf("guitar")
                JobResultSummary(
                    folderName = resObj.optString("folder_name"),
                    title = resObj.optString("title", resObj.optString("folder_name")),
                    artist = resObj.optString("artist", "Suno2CH"),
                    bpm = resObj.optDouble("bpm", stats?.optDouble("bpm_median", 0.0) ?: 0.0),
                    durationSec = resObj.optDouble("duration_sec", 0.0),
                    expertNotes = exp?.optInt("note_events", 0) ?: resObj.optJSONObject("counts")?.optInt("ExpertSingle", 0) ?: 0,
                    expertNps = exp?.optDouble("avg_nps", 0.0) ?: 0.0,
                    openNotes = exp?.optInt("open_notes", 0) ?: 0,
                    starPowerPhrases = exp?.optInt("star_power_phrases", 0) ?: 0,
                    validOk = valObj?.optBoolean("ok", true) ?: true,
                    usedSeed = if (resObj.has("used_seed") && !resObj.isNull("used_seed")) resObj.optLong("used_seed") else null,
                    availableParts = avail,
                )
            } else null
            val draftTakeId = resObj?.optString("take_id", "")?.ifBlank { null }
            val draftTake = parseTakeInfo(resObj?.optJSONObject("take"))
            val batchArr = j.optJSONArray("batch_items")
            val bItems = if (batchArr != null) {
                (0 until batchArr.length()).mapNotNull { bi ->
                    val bo = batchArr.optJSONObject(bi) ?: return@mapNotNull null
                    BatchItemProgress(
                        index = bo.optInt("index", bi),
                        title = bo.optString("title", "Track ${bi + 1}"),
                        status = bo.optString("status", "queued"),
                        pct = bo.optInt("pct", 0),
                        message = bo.optString("message", ""),
                        folderName = bo.optString("folder_name", "").ifBlank { null },
                    )
                }
            } else emptyList()
            val evArr = j.optJSONArray("events")
            val evList = if (evArr != null) {
                (0 until evArr.length()).mapNotNull { ei ->
                    val eo = evArr.optJSONObject(ei) ?: return@mapNotNull null
                    ActivityLogEvent(
                        time = eo.optString("t", ""),
                        message = eo.optString("msg", ""),
                        pct = eo.optInt("pct", 0),
                    )
                }
            } else emptyList()
            val etaVal = if (j.has("eta_sec") && !j.isNull("eta_sec")) j.optInt("eta_sec") else null
            JobState(
                status = j.optString("status"),
                pct = j.optInt("pct"),
                message = j.optString("message"),
                sync = syncText(j.optJSONObject("sync")),
                summary = summary,
                draftTakeId = draftTakeId,
                draftTake = draftTake,
                syncState = j.optString("sync_state", ""),
                partial = j.optBoolean("partial", false),
                batchItems = bItems,
                elapsedSec = j.optInt("elapsed_sec", 0),
                etaSec = etaVal,
                events = evList,
            )
        }
    }

    suspend fun syncAll(base: String, folder: String): String = withContext(Dispatchers.IO) {
        val url = "$base/api/songs/${encodeFolderSegment(folder)}/sync"
        client.newCall(Request.Builder().url(url).post(ByteArray(0).toRequestBody(null)).build()).execute().use { r ->
            val j = JSONObject(r.body?.string().orEmpty())
            syncText(j.optJSONObject("sync")).ifBlank { "Sync failed (HTTP ${r.code})" }
        }
    }
}

private fun parseTakeInfo(o: JSONObject?): TakeInfo? {
    if (o == null || !o.has("id")) return null
    val sum = o.optJSONObject("summary")
    val diffObj = o.optJSONObject("diff_vs_active")
    val diff = if (diffObj != null) {
        TakeDiff(
            deltaNotes = diffObj.optInt("delta_notes", 0),
            deltaNps = diffObj.optDouble("delta_nps", 0.0),
            deltaChords = diffObj.optInt("delta_chords", 0),
            deltaHopos = diffObj.optInt("delta_hopos", 0),
            deltaTaps = diffObj.optInt("delta_taps", 0),
        )
    } else null
    val barsArr = o.optJSONArray("region_bars")
    val regionBars = if (barsArr != null && barsArr.length() == 2) barsArr.optInt(0) to barsArr.optInt(1) else null
    val msArr = o.optJSONArray("region_ms")
    val regionMs = if (msArr != null && msArr.length() == 2) msArr.optLong(0) to msArr.optLong(1) else null
    return TakeInfo(
        id = o.optString("id"),
        label = o.optString("label", o.optString("id")),
        kind = o.optString("kind", "draft"),
        isActive = o.optBoolean("is_active", false),
        part = o.optString("part", "guitar"),
        difficulty = o.optString("difficulty", "expert"),
        recipe = o.optString("recipe", ""),
        seed = if (o.has("seed") && !o.isNull("seed")) o.optLong("seed") else null,
        regionBars = regionBars,
        regionMs = regionMs,
        noteCount = sum?.optInt("note_count", 0) ?: 0,
        avgNps = sum?.optDouble("avg_nps", 0.0) ?: 0.0,
        diffVsActive = diff,
    )
}

private fun parseRanges(arr: JSONArray?): List<PreviewRange> {
    if (arr == null) return emptyList()
    return (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        PreviewRange(o.optLong("tick"), o.optLong("end_tick"), o.optLong("ms"), o.optLong("end_ms"))
    }
}

private fun parsePreviewChart(j: JSONObject): PreviewChart {
    val barsArr = j.optJSONArray("bars")
    val bars = if (barsArr != null) (0 until barsArr.length()).map { i ->
        val o = barsArr.getJSONObject(i)
        PreviewBar(o.optInt("bar"), o.optLong("tick"), o.optLong("ms"), o.optLong("end_tick"), o.optLong("end_ms"), o.optInt("beats", 4))
    } else emptyList()

    val secArr = j.optJSONArray("sections")
    val sections = if (secArr != null) (0 until secArr.length()).map { i ->
        val o = secArr.getJSONObject(i)
        PreviewSection(
            name = o.optString("name"),
            tick = o.optLong("tick"),
            ms = o.optLong("ms"),
            endTick = o.optLong("end_tick"),
            endMs = o.optLong("end_ms"),
            startBar = o.optInt("start_bar", 1),
            endBar = o.optInt("end_bar", 1),
        )
    } else emptyList()

    val lyrArr = j.optJSONArray("lyric_phrases")
    val lyrics = if (lyrArr != null) (0 until lyrArr.length()).map { i ->
        val o = lyrArr.getJSONObject(i)
        val wArr = o.optJSONArray("words")
        val words = if (wArr != null) (0 until wArr.length()).map { wi ->
            val wo = wArr.getJSONObject(wi)
            LyricWord(wo.optLong("ms"), wo.optString("text"))
        } else emptyList()
        LyricPhrase(o.optLong("ms"), o.optLong("end_ms"), words)
    } else emptyList()

    val availArr = j.optJSONArray("available_parts")
    val avail = if (availArr != null && availArr.length() > 0) {
        (0 until availArr.length()).map { availArr.optString(it) }.filter { it.isNotBlank() }
    } else listOf("guitar")

    val partsObj = j.optJSONObject("parts") ?: JSONObject()
    val partsMap = mutableMapOf<String, Map<String, PreviewTrack>>()
    for (partKey in listOf("guitar", "bass", "drums")) {
        val pObj = partsObj.optJSONObject(partKey) ?: continue
        val diffMap = mutableMapOf<String, PreviewTrack>()
        for (diffKey in listOf("easy", "medium", "hard", "expert")) {
            val dObj = pObj.optJSONObject(diffKey) ?: continue
            val nArr = dObj.optJSONArray("notes")
            val notes = if (nArr != null) (0 until nArr.length()).map { ni ->
                val row = nArr.getJSONArray(ni)
                PreviewNote(row.optLong(0), row.optLong(1), row.optInt(2), row.optInt(3))
            } else emptyList()
            val dArr = dObj.optJSONArray("density_bins")
            val dBins = if (dArr != null) (0 until dArr.length()).map { di ->
                dArr.optDouble(di, 0.0).toFloat().coerceIn(0f, 1f)
            } else emptyList()
            diffMap[diffKey] = PreviewTrack(
                notes = notes,
                starPower = parseRanges(dObj.optJSONArray("star_power")),
                solos = parseRanges(dObj.optJSONArray("solos")),
                densityBins = dBins,
                maxBinNps = dObj.optDouble("max_bin_nps", 0.0),
            )
        }
        partsMap[partKey] = diffMap
    }

    return PreviewChart(
        resolution = j.optInt("resolution", 192),
        offsetMs = j.optInt("offset_ms", 0),
        bpmMedian = j.optDouble("bpm_median", 120.0),
        durationMs = j.optLong("duration_ms", 0L),
        bars = bars,
        sections = sections,
        lyricPhrases = lyrics,
        availableParts = avail,
        parts = partsMap,
    )
}

private fun parseDiffMap(obj: JSONObject?, prefixMap: Map<String, String>): Map<String, DiffReport> {
    if (obj == null) return emptyMap()
    val out = mutableMapOf<String, DiffReport>()
    for ((diffKey, secName) in prefixMap) {
        val d = obj.optJSONObject(secName) ?: continue
        out[diffKey] = DiffReport(
            noteEvents = d.optInt("note_events", 0),
            chords = d.optInt("chords", 0),
            invalidChords = d.optInt("invalid_chords", 0),
            sustains = d.optInt("sustains", 0),
            starPowerPhrases = d.optInt("star_power_phrases", 0),
            openNotes = d.optInt("open_notes", 0),
            avgNps = d.optDouble("avg_nps", 0.0),
            peakNps = d.optDouble("peak_nps", 0.0),
            cymbals = d.optInt("cymbals", 0),
        )
    }
    return out
}

private fun parseSongReport(j: JSONObject): SongReport {
    val errArr = j.optJSONArray("errors")
    val errors = if (errArr != null) (0 until errArr.length()).map { errArr.optString(it) } else emptyList()
    val warnArr = j.optJSONArray("warnings")
    val warnings = if (warnArr != null) (0 until warnArr.length()).map { warnArr.optString(it) } else emptyList()
    val stats = j.optJSONObject("stats")
    val audio = stats?.optJSONObject("audio")
    val extra = stats?.optJSONObject("extra_parts")
    val availArr = stats?.optJSONArray("available_parts")
    val avail = if (availArr != null && availArr.length() > 0) {
        (0 until availArr.length()).map { availArr.optString(it) }.filter { it.isNotBlank() }
    } else listOf("guitar")

    val meta = j.optJSONObject("chart_meta")
    val ctrlObj = meta?.optJSONObject("controls")
    val metaPartsArr = meta?.optJSONArray("parts")
    val metaParts = if (metaPartsArr != null && metaPartsArr.length() > 0) {
        (0 until metaPartsArr.length()).map { metaPartsArr.optString(it) }.filter { it.isNotBlank() }
    } else avail

    val parsedControls = if (ctrlObj != null) {
        fun optKnob(k1: String, k2: String): Int? {
            val s = ctrlObj.optString(k1, ctrlObj.optString(k2, "auto")).trim()
            return if (s.isBlank() || s == "auto") null else s.toIntOrNull()?.coerceIn(0, 6)
        }
        val npsStr = ctrlObj.optString("nps", "auto").trim()
        val npsVal = if (npsStr.isBlank() || npsStr == "auto") null else npsStr.toFloatOrNull()?.coerceIn(1f, 12f)
        val gsStr = ctrlObj.optString("guidanceScale", ctrlObj.optString("guidance_scale", "auto")).trim()
        val gsVal = if (gsStr.isBlank() || gsStr == "auto") null else gsStr.toFloatOrNull()?.coerceIn(1f, 8f)
        ChartStyleControls(
            preset = ctrlObj.optString("presetId", ctrlObj.optString("preset", "standard")).ifBlank { "standard" },
            recipeId = ctrlObj.optString("recipe", "classic").ifBlank { "classic" },
            nps = npsVal,
            chords = optKnob("knobChords", "chords"),
            hopos = optKnob("knobHopos", "hopos"),
            taps = optKnob("knobTaps", "taps"),
            movement = optKnob("knobMovement", "movement"),
            guidanceScale = gsVal,
            forceSolo = ctrlObj.optBoolean("forceSolo", false),
            cascadeHopo = ctrlObj.optBoolean("cascadeHopo", false),
            audioEnhance = ctrlObj.optBoolean("audioEnhance", true),
            randomSeed = true,
            parts = metaParts.filter { it in PART_ORDER }.toSet().ifEmpty { setOf("guitar") },
        )
    } else null

    return SongReport(
        ok = j.optBoolean("ok", false),
        errors = errors,
        warnings = warnings,
        bpmMedian = stats?.optDouble("bpm_median", 0.0) ?: 0.0,
        stemDeltaSec = audio?.optDouble("stem_delta_sec", 0.0) ?: 0.0,
        guitarDiffs = parseDiffMap(
            stats?.optJSONObject("difficulties"),
            mapOf("easy" to "EasySingle", "medium" to "MediumSingle", "hard" to "HardSingle", "expert" to "ExpertSingle"),
        ),
        bassDiffs = parseDiffMap(
            extra?.optJSONObject("bass"),
            mapOf("easy" to "EasyDoubleBass", "medium" to "MediumDoubleBass", "hard" to "HardDoubleBass", "expert" to "ExpertDoubleBass"),
        ),
        drumDiffs = parseDiffMap(
            extra?.optJSONObject("drums"),
            mapOf("easy" to "EasyDrums", "medium" to "MediumDrums", "hard" to "HardDrums", "expert" to "ExpertDrums"),
        ),
        lyricEvents = extra?.optJSONObject("vocals")?.optInt("lyric_events", 0) ?: 0,
        availableParts = avail,
        chartMetaPreset = meta?.optString("preset_id")?.ifBlank { null },
        chartMetaSeed = if (meta != null && meta.has("used_seed") && !meta.isNull("used_seed")) meta.optLong("used_seed") else null,
        chartMetaParts = metaParts,
        chartMetaControls = parsedControls,
    )
}

fun syncText(sync: JSONObject?): String {
    if (sync == null) return ""
    fun badge(key: String, label: String): String {
        val v = sync.optString(key, "")
        val mark = when {
            v == "ok" || v == "local" || v == "deleted" || v == "already_absent" -> "✓"
            v == "skipped" -> "–"
            v.isBlank() || v == "null" -> "?"
            else -> "✗"
        }
        return "$label $mark"
    }
    return listOf(badge("desktop", "Desktop"), badge("msi", "MSI"), badge("phone", "Phone")).joinToString(" · ")
}

fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull()

private data class SunoLibrarySnapshot(
    val serverOk: Boolean,
    val serverInfo: String,
    val songs: List<SunoSongRow>,
    val models: ModelsStatus,
)

private object SunoLibraryCache {
    private val map = HashMap<String, SunoLibrarySnapshot>()
    fun get(base: String): SunoLibrarySnapshot? = map[base]
    fun put(base: String, snap: SunoLibrarySnapshot) {
        map[base] = snap
    }
}

data class SunoJobUiState(
    val jobId: String? = null,
    val running: Boolean = false,
    val pct: Int = 0,
    val status: String? = null,
    val isError: Boolean = false,
    val syncBadges: String = "",
    val lastSummary: JobResultSummary? = null,
    val batchItemsProgress: List<BatchItemProgress> = emptyList(),
)

private object SunoJobPoller {
    private val bgScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    var state by mutableStateOf(SunoJobUiState())
        private set
    private var activeJob: kotlinx.coroutines.Job? = null

    fun setUploading(initialStatus: String) {
        activeJob?.cancel()
        state = SunoJobUiState(
            running = true,
            pct = 3,
            status = initialStatus,
            isError = false,
        )
    }

    fun fail(msg: String) {
        state = state.copy(running = false, isError = true, status = msg)
        ActivityMonitor.finish(false, msg)
    }

    fun cancel(api: SunoApi, base: String) {
        activeJob?.cancel()
        activeJob = null
        state = state.copy(running = false, isError = true, status = "Cancelled job")
        ActivityMonitor.finish(false, "Cancelled by user")
        bgScope.launch {
            api.cancelActiveJobs(base)
        }
    }

    fun watch(
        api: SunoApi,
        base: String,
        jobId: String,
        initialStatus: String,
        onDone: suspend () -> Unit = {},
    ) {
        activeJob?.cancel()
        state = state.copy(
            jobId = jobId,
            running = true,
            status = initialStatus,
            isError = false,
            syncBadges = "",
            lastSummary = null,
        )
        activeJob = bgScope.launch {
            try {
                var consecutivePollErrors = 0
                while (true) {
                    delay(1500)
                    val js = try {
                        api.job(base, jobId).also { consecutivePollErrors = 0 }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (pollErr: Exception) {
                        consecutivePollErrors += 1
                        if (consecutivePollErrors >= 5) throw pollErr
                        state = state.copy(status = "Reconnecting ($consecutivePollErrors/5)...")
                        continue
                    }
                    ActivityMonitor.updateFromServerJob(js)
                    state = state.copy(
                        pct = js.pct,
                        status = js.message,
                        batchItemsProgress = if (js.batchItems.isNotEmpty()) js.batchItems else state.batchItemsProgress,
                    )
                    if (js.status == "done") {
                        state = state.copy(
                            running = false,
                            pct = 100,
                            isError = js.partial,
                            syncBadges = js.sync,
                            lastSummary = js.summary,
                        )
                        ActivityMonitor.finish(!js.partial, js.message)
                        withContext(Dispatchers.Main) { onDone() }
                        break
                    }
                    if (js.status == "error") {
                        state = state.copy(running = false, isError = true)
                        ActivityMonitor.finish(false, js.message)
                        break
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "Job failed"
                state = state.copy(running = false, isError = true, status = msg)
                ActivityMonitor.finish(false, msg)
            }
        }
    }
}

private object SunoSplitSessionStore {
    private val bgScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    var studioCreateMode by mutableStateOf("single")
    var analyzing by mutableStateOf(false)
    var activeSession by mutableStateOf<RecordingSessionInfo?>(null)
    var analyzeStatus by mutableStateOf<String?>(null)
    var analyzeError by mutableStateOf(false)
    private var activeAnalyzeJob: kotlinx.coroutines.Job? = null

    fun startAnalyze(
        api: SunoApi,
        base: String,
        context: Context,
        uri: Uri,
        fileName: String,
        title: String,
        pcLabel: String,
    ) {
        activeAnalyzeJob?.cancel()
        analyzing = true
        analyzeError = false
        analyzeStatus = "Scanning video & waveform on $pcLabel..."
        val appCtx = context.applicationContext
        activeAnalyzeJob = bgScope.launch {
            try {
                val sess = api.analyzeRecording(base, appCtx, uri, fileName, title)
                ActivityMonitor.logEvent(
                    "Detected ${sess.initialSegments.size} track(s) in ${fmtRecordingTime(sess.durationMs)}",
                    pct = 100,
                    stage = "done",
                )
                ActivityMonitor.finish(true, "Analyzed ${sess.initialSegments.size} track(s) — ready to slice")
                activeSession = sess
                analyzeStatus = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "Could not analyze recording"
                analyzeError = true
                analyzeStatus = msg
                ActivityMonitor.finish(false, msg)
            } finally {
                analyzing = false
            }
        }
    }

    fun clearSession() {
        activeSession = null
    }

    fun cancelAnalyze() {
        activeAnalyzeJob?.cancel()
        activeAnalyzeJob = null
        analyzing = false
        analyzeStatus = "Cancelled analysis"
        analyzeError = true
        ActivityMonitor.finish(false, "Analysis cancelled")
    }
}

@Composable
fun SunoChSection(
    desktopBridgeUrl: String,
    msiBridgeUrl: String,
    mode: String = "all",
    onSongCountChanged: (Int) -> Unit = {},
    onOpenLibrary: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val api = remember { SunoApi() }
    val desktopConfigured = desktopBridgeUrl.isNotBlank() && !desktopBridgeUrl.contains("<YOUR_")
    val msiConfigured = msiBridgeUrl.isNotBlank() && !msiBridgeUrl.contains("<YOUR_")
    var useDesktop by remember { mutableStateOf(!msiConfigured) }
    LaunchedEffect(desktopBridgeUrl, msiBridgeUrl) {
        if (!useDesktop && !msiConfigured && desktopConfigured) useDesktop = true
        else if (useDesktop && !desktopConfigured && msiConfigured) useDesktop = false
    }
    val pcLabel = if (useDesktop) "Desktop" else "MSI"
    val bridgeUrl = if (useDesktop) desktopBridgeUrl else msiBridgeUrl
    val base = remember(bridgeUrl) { api.sunoBase(bridgeUrl) }
    val jobUi = SunoJobPoller.state
    var running by remember { mutableStateOf(jobUi.running) }
    var pct by remember { mutableStateOf(jobUi.pct) }
    var status by remember { mutableStateOf(jobUi.status) }
    var isError by remember { mutableStateOf(jobUi.isError) }
    var syncBadges by remember { mutableStateOf(jobUi.syncBadges) }
    var lastSummary by remember { mutableStateOf(jobUi.lastSummary) }
    var batchItemsProgress by remember { mutableStateOf(jobUi.batchItemsProgress) }
    LaunchedEffect(jobUi) {
        if (jobUi.running || jobUi.jobId != null) {
            running = jobUi.running
            pct = jobUi.pct
            status = jobUi.status
            isError = jobUi.isError
            syncBadges = jobUi.syncBadges
            lastSummary = jobUi.lastSummary
            batchItemsProgress = jobUi.batchItemsProgress
        }
    }
    val studioCreateMode = SunoSplitSessionStore.studioCreateMode
    var batchFiles by remember { mutableStateOf<List<BatchDraftFile>>(emptyList()) }
    var batchLinksText by remember { mutableStateOf("") }
    var splitFileUri by remember { mutableStateOf<Uri?>(null) }
    var splitFileName by remember { mutableStateOf<String?>(null) }
    var splitTitle by remember { mutableStateOf("") }
    val analyzingRecording = SunoSplitSessionStore.analyzing
    val activeSplitSession = SunoSplitSessionStore.activeSession
    LaunchedEffect(SunoSplitSessionStore.analyzeStatus, SunoSplitSessionStore.analyzing) {
        val st = SunoSplitSessionStore.analyzeStatus
        if (st != null) {
            status = st
            isError = SunoSplitSessionStore.analyzeError
            if (SunoSplitSessionStore.analyzing) pct = 20
        } else if (!SunoSplitSessionStore.analyzing && SunoSplitSessionStore.activeSession != null) {
            status = null
        }
    }

    var fileUri by remember { mutableStateOf<Uri?>(null) }
    var fileName by remember { mutableStateOf<String?>(null) }
    var sunoUrl by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var artist by remember { mutableStateOf("") }
    var controls by remember { mutableStateOf(ChartStyleControls()) }
    var styleExpanded by remember { mutableStateOf(false) }
    val cachedSnap = remember(base) { SunoLibraryCache.get(base) }
    var modelsStatus by remember(base) { mutableStateOf(cachedSnap?.models ?: ModelsStatus()) }
    var installingPack by remember { mutableStateOf(false) }

    var serverInfo by remember(base) { mutableStateOf(cachedSnap?.serverInfo ?: "Checking $pcLabel...") }
    var serverOk by remember(base) { mutableStateOf(cachedSnap?.serverOk ?: false) }
    var songs by remember(base) { mutableStateOf(cachedSnap?.songs ?: emptyList()) }
    var initialLoading by remember(base) { mutableStateOf(cachedSnap == null) }
    var searchQuery by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<SunoSongRow?>(null) }
    var previewSong by remember { mutableStateOf<SunoSongRow?>(null) }
    var playGameSong by remember { mutableStateOf<SunoSongRow?>(null) }
    var longFileGuard by remember { mutableStateOf<Triple<Uri, String, Long>?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val pickedName = queryDisplayName(context, uri) ?: "Selected media"
            if (studioCreateMode == "split") {
                splitFileUri = uri
                splitFileName = pickedName
            } else {
                val durMs = runCatching {
                    val mmr = android.media.MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(context, uri)
                        mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    } finally {
                        runCatching { mmr.release() }
                    }
                }.getOrDefault(0L)
                if (durMs >= 10 * 60_000L) {
                    longFileGuard = Triple(uri, pickedName, durMs)
                } else {
                    fileUri = uri
                    fileName = pickedName
                }
            }
        }
    }

    val batchPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            val added = uris.map { uri ->
                val rawName = queryDisplayName(context, uri) ?: "Track"
                val cleanTitle = rawName.substringBeforeLast('.').replace('_', ' ').trim().ifBlank { rawName }
                BatchDraftFile(uri = uri, fileName = rawName, title = cleanTitle)
            }
            batchFiles = batchFiles + added
        }
    }

    val shared = ShareInbox.pending
    LaunchedEffect(shared) {
        if (shared != null) {
            if (shared.uri != null) {
                fileUri = shared.uri
                fileName = shared.name ?: queryDisplayName(context, shared.uri) ?: "Shared audio"
            }
            if (!shared.text.isNullOrBlank()) {
                val m = Regex("https?://\\S*suno\\.com/\\S+").find(shared.text)
                sunoUrl = (m?.value ?: shared.text).trim()
            }
            ShareInbox.pending = null
        }
    }

    suspend fun refresh() {
        val (ok, info) = api.health(base)
        val fetchedSongs = if (ok) api.listSongs(base) else emptyList()
        val fetchedModels = if (ok) api.getModels(base) else modelsStatus
        serverOk = ok
        serverInfo = if (ok) info else "$pcLabel offline"
        songs = fetchedSongs
        if (ok) modelsStatus = fetchedModels
        initialLoading = false
        SunoLibraryCache.put(base, SunoLibrarySnapshot(ok, serverInfo, fetchedSongs, fetchedModels))
        onSongCountChanged(fetchedSongs.size)
    }

    LaunchedEffect(base) {
        cachedSnap?.let { onSongCountChanged(it.songs.size) }
        refresh()
    }

    // Sleek PC Target Switcher (shown in both Studio and Library)
    Surface(
        color = ChColors.Surface,
        border = BorderStroke(1.dp, ChColors.Border),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(
                Triple(false, "MSI · GPU", Icons.Rounded.Laptop),
                Triple(true, "Desktop", Icons.Rounded.DesktopWindows),
            ).forEach { (desk, label, icon) ->
                val sel = useDesktop == desk
                Surface(
                    color = if (sel) ChColors.Purple.copy(alpha = 0.24f) else Color.Transparent,
                    border = if (sel) BorderStroke(1.dp, ChColors.Purple.copy(alpha = 0.65f)) else null,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f).height(40.dp),
                    onClick = { useDesktop = desk }
                ) {
                    Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        Icon(icon, contentDescription = null, tint = if (sel) ChColors.PurpleBright else ChColors.Muted, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(label, fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium, fontSize = 12.sp, color = if (sel) Color.White else ChColors.Muted)
                    }
                }
            }
            StatusDotPill(
                text = if (serverOk) "Ready" else "Off",
                accent = if (serverOk) ChColors.Green else ChColors.Red,
            )
        }
    }

    if (mode == "all" || mode == "studio") {
    Surface(
        color = ChColors.Surface,
        border = BorderStroke(1.dp, ChColors.Border),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
            SectionHeaderRow(
                icon = Icons.Rounded.AutoAwesome,
                title = "Create Chart",
                accent = ChColors.PurpleBright,
                trailing = {
                    if (serverOk && serverInfo.isNotBlank()) {
                        val isCpu = serverInfo.contains("CPU", ignoreCase = true)
                        StatusDotPill(
                            text = if (isCpu) "CPU (slower)" else "GPU Fast",
                            accent = if (isCpu) ChColors.Amber else ChColors.Green,
                        )
                    }
                },
            )

            // 3-mode Create switcher: Single | Batch | Split Recording
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(11.dp)).background(Color(0xFF0E121B)).padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(
                    Triple("single", "Single", Icons.Rounded.MusicNote),
                    Triple("batch", "Batch", Icons.AutoMirrored.Rounded.QueueMusic),
                    Triple("split", "Split Set", Icons.Rounded.ContentCut),
                ).forEach { (id, lbl, ic) ->
                    val sel = studioCreateMode == id
                    Surface(
                        color = if (sel) ChColors.Purple else Color.Transparent,
                        shape = RoundedCornerShape(9.dp),
                        onClick = { if (!running && !analyzingRecording) SunoSplitSessionStore.studioCreateMode = id },
                        modifier = Modifier.weight(1f).height(34.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(ic, contentDescription = null, tint = if (sel) Color.White else ChColors.Muted, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(lbl, fontSize = 11.5.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium, color = if (sel) Color.White else ChColors.Muted, maxLines = 1)
                        }
                    }
                }
            }

            if (studioCreateMode == "single") {
                // Visual Audio Dropzone Card
                Surface(
                    color = if (fileName != null) ChColors.Green.copy(alpha = 0.14f) else ChColors.SurfaceHigh.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, if (fileName != null) ChColors.Green.copy(alpha = 0.55f) else ChColors.Border),
                    shape = RoundedCornerShape(14.dp),
                    onClick = { picker.launch(arrayOf("audio/*", "video/*", "application/ogg")) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        GlowingIconTile(
                            icon = if (fileName != null) Icons.Rounded.CheckCircle else Icons.Rounded.AudioFile,
                            accent = if (fileName != null) ChColors.Green else ChColors.Cyan,
                            size = 44.dp,
                            iconSize = 24.dp,
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = fileName ?: "Pick Audio or Video",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = ChColors.Text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (fileName != null) "Tap to change" else "MP3 · WAV · MP4 · MOV · MKV · FLAC",
                                fontSize = 11.sp,
                                color = ChColors.Muted,
                            )
                        }
                        if (fileName != null) {
                            IconButton(
                                onClick = { fileUri = null; fileName = null },
                                modifier = Modifier.size(32.dp).clip(CircleShape).background(ChColors.Surface),
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear", tint = ChColors.Muted, modifier = Modifier.size(16.dp))
                            }
                        } else {
                            Icon(Icons.Rounded.UploadFile, contentDescription = null, tint = ChColors.Cyan, modifier = Modifier.size(20.dp))
                        }
                    }
                }

                OutlinedTextField(
                    value = sunoUrl,
                    onValueChange = { sunoUrl = it },
                    label = { Text("Suno or video link (optional)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(Icons.Rounded.Link, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    trailingIcon = if (sunoUrl.isNotBlank()) {
                        { IconButton(onClick = { sunoUrl = "" }) { Icon(Icons.Rounded.Close, contentDescription = "Clear", modifier = Modifier.size(16.dp)) } }
                    } else null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Title") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = artist, onValueChange = { artist = it }, label = { Text("Artist") }, singleLine = true, modifier = Modifier.weight(1f))
                }
            } else if (studioCreateMode == "batch") {
                Surface(
                    color = ChColors.SurfaceHigh.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, ChColors.Cyan.copy(alpha = 0.45f)),
                    shape = RoundedCornerShape(14.dp),
                    onClick = { batchPicker.launch(arrayOf("audio/*", "video/*", "application/ogg")) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        GlowingIconTile(Icons.AutoMirrored.Rounded.QueueMusic, ChColors.Cyan, size = 40.dp, iconSize = 22.dp)
                        Column(Modifier.weight(1f)) {
                            Text("Add Multiple Files", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = ChColors.Text)
                            Text("${batchFiles.size} file(s) queued · Tap to pick more", fontSize = 11.sp, color = ChColors.Muted)
                        }
                        Icon(Icons.Rounded.AddCircleOutline, contentDescription = null, tint = ChColors.Cyan, modifier = Modifier.size(22.dp))
                    }
                }
                if (batchFiles.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        batchFiles.forEachIndexed { idx, bf ->
                            Surface(
                                color = Color(0xFF101520),
                                border = BorderStroke(1.dp, ChColors.BorderSoft),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    OutlinedTextField(
                                        value = bf.title,
                                        onValueChange = { txt ->
                                            batchFiles = batchFiles.mapIndexed { i, it -> if (i == idx) it.copy(title = txt) else it }
                                        },
                                        label = { Text("Song ${idx + 1}", fontSize = 10.sp) },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                    IconButton(
                                        onClick = { batchFiles = batchFiles.filterIndexed { i, _ -> i != idx } },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(Icons.Rounded.Close, contentDescription = "Remove", tint = Color(0xFFFCA5A5), modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = batchLinksText,
                    onValueChange = { batchLinksText = it },
                    label = { Text("Links (1 per line, optional)") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = artist,
                    onValueChange = { artist = it },
                    label = { Text("Shared Artist (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                // Split Recording mode
                Surface(
                    color = if (splitFileName != null) ChColors.Amber.copy(alpha = 0.14f) else ChColors.SurfaceHigh.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, if (splitFileName != null) ChColors.Amber.copy(alpha = 0.60f) else ChColors.Border),
                    shape = RoundedCornerShape(14.dp),
                    onClick = { picker.launch(arrayOf("audio/*", "video/*", "application/ogg")) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        GlowingIconTile(
                            icon = if (splitFileName != null) Icons.Rounded.CheckCircle else Icons.Rounded.ContentCut,
                            accent = ChColors.Amber,
                            size = 44.dp,
                            iconSize = 24.dp,
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = splitFileName ?: "Pick Long Recording",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = ChColors.Text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "Detects songs & gaps on an interactive timeline",
                                fontSize = 11.sp,
                                color = ChColors.Muted,
                            )
                        }
                        Icon(Icons.Rounded.UploadFile, contentDescription = null, tint = ChColors.Amber, modifier = Modifier.size(20.dp))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(value = splitTitle, onValueChange = { splitTitle = it }, label = { Text("Set Name (opt)") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = artist, onValueChange = { artist = it }, label = { Text("Artist (opt)") }, singleLine = true, modifier = Modifier.weight(1f))
                }
            }

            // Collapsible Musical Style & Instruments Drawer
            Surface(
                color = ChColors.SurfaceHigh.copy(alpha = 0.55f),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, ChColors.BorderSoft),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Surface(
                        color = Color.Transparent,
                        onClick = { styleExpanded = !styleExpanded },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                GlowingIconTile(Icons.Rounded.Tune, ChColors.PurpleBright, size = 32.dp, iconSize = 18.dp)
                                Column(Modifier.weight(1f)) {
                                    Text("STYLE & INSTRUMENTS", fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, color = ChColors.PurpleBright)
                                    Text(controls.summaryLabel(), fontSize = 12.sp, color = ChColors.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            Icon(
                                imageVector = if (styleExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = ChColors.Muted,
                            )
                        }
                    }
                    if (styleExpanded) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            var playerProfile by remember(base, serverOk) { mutableStateOf<PlayerProfileInfo?>(null) }
                            LaunchedEffect(base, serverOk) {
                                if (serverOk && base.isNotBlank()) {
                                    playerProfile = api.getPlayerProfile(base)
                                }
                            }
                            ChartStyleControlsEditor(
                                controls = controls,
                                modelsStatus = modelsStatus,
                                onChange = { controls = it },
                                onReset = { controls = ChartStyleControls() },
                                showSeedControls = true,
                                playerProfile = playerProfile,
                            )
                            val missingPacks = controls.parts.mapNotNull { part ->
                                val info = modelsStatus.parts[part]
                                if (info != null && !info.installed && info.packId.isNotBlank()) info else null
                            }
                            if (missingPacks.isNotEmpty() && serverOk) {
                                val packIdsCsv = missingPacks.joinToString(",") { it.packId }
                                val totalMb = missingPacks.sumOf { it.sizeMb }
                                OutlinedButton(
                                    enabled = !running && !installingPack,
                                    onClick = {
                                        installingPack = true
                                        running = true
                                        isError = false
                                        pct = 3
                                        status = "Starting download for ${missingPacks.joinToString(", ") { it.part }} (~${totalMb} MB)..."
                                        scope.launch {
                                            try {
                                                val jid = api.installModelPack(base, packIdsCsv)
                                                while (true) {
                                                    delay(1500)
                                                    val js = api.job(base, jid)
                                                    pct = js.pct
                                                    status = js.message
                                                    if (js.status == "done") { pct = 100; isError = false; break }
                                                    if (js.status == "error") { isError = true; break }
                                                }
                                                refresh()
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                isError = true
                                                status = e.message ?: "Model install failed"
                                            } finally {
                                                installingPack = false
                                                running = false
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Rounded.Download, contentDescription = null, tint = ChColors.Cyan, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Get Packs (~$totalMb MB)", fontSize = 12.sp, color = ChColors.Cyan)
                                }
                            }
                        }
                    }
                }
            }

            val parsedBatchUrls = remember(batchLinksText) {
                batchLinksText.lines().map { it.trim() }.filter { it.isNotBlank() }
            }
            val batchTotalCount = batchFiles.size + parsedBatchUrls.size

            if (studioCreateMode == "split") {
                HeroGradientButton(
                    icon = if (analyzingRecording) Icons.Rounded.HourglassTop else Icons.Rounded.ContentCut,
                    text = if (analyzingRecording) "Analyzing Recording..." else "Analyze & Split Timeline",
                    colors = listOf(Color(0xFFF59E0B), Color(0xFFEA580C)),
                    contentColor = Color(0xFF1F1000),
                    enabled = !running && !analyzingRecording && splitFileUri != null,
                    onClick = {
                        val uri = splitFileUri ?: return@HeroGradientButton
                        isError = false
                        status = "Scanning video & waveform on $pcLabel..."
                        pct = 20
                        ActivityMonitor.start(
                            kind = "Split Set",
                            title = splitTitle.ifBlank { splitFileName ?: "Recording" },
                            targetPc = pcLabel,
                            sourceDetail = splitFileName ?: "",
                        )
                        SunoSplitSessionStore.startAnalyze(
                            api = api,
                            base = base,
                            context = context,
                            uri = uri,
                            fileName = splitFileName ?: "recording.mp4",
                            title = splitTitle,
                            pcLabel = pcLabel,
                        )
                    },
                )
            } else {
                val canSubmit = if (studioCreateMode == "batch") {
                    !running && batchTotalCount > 0
                } else {
                    !running && (fileUri != null || sunoUrl.isNotBlank())
                }
                HeroGradientButton(
                    icon = if (running) Icons.Rounded.HourglassTop else Icons.Rounded.GraphicEq,
                    text = when {
                        running -> "Charting..."
                        studioCreateMode == "batch" -> "Chart Batch ($batchTotalCount)"
                        else -> "Chart & Sync"
                    },
                    colors = listOf(Color(0xFF8B5CF6), Color(0xFF6366F1)),
                    contentColor = Color.White,
                    enabled = canSubmit,
                    onClick = {
                        SunoJobPoller.setUploading("Uploading to $pcLabel...")
                        ActivityMonitor.start(
                            kind = if (studioCreateMode == "batch") "Batch" else "Chart",
                            title = if (studioCreateMode == "batch") "${batchTotalCount} items" else (title.ifBlank { fileName ?: "Suno Link" }),
                            targetPc = pcLabel,
                            sourceDetail = fileName ?: sunoUrl.take(48),
                        )
                        scope.launch {
                            try {
                                val id = if (studioCreateMode == "batch") {
                                    api.submitBatch(base, context, batchFiles, parsedBatchUrls, artist, controls)
                                } else {
                                    api.submit(base, context, fileUri, fileName, sunoUrl, title, artist, controls)
                                }
                                fileUri = null
                                fileName = null
                                batchFiles = emptyList()
                                batchLinksText = ""
                                SunoJobPoller.watch(api, base, id, "Queued on $pcLabel...") {
                                    refresh()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                SunoJobPoller.fail(e.message ?: "Failed")
                            }
                        }
                    },
                )
            }

            if (status != null) {
                LinearProgressIndicator(
                    progress = { (pct.coerceIn(0, 100)) / 100f },
                    modifier = Modifier.fillMaxWidth().height(8.dp)
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        status ?: "",
                        fontSize = 13.sp,
                        color = if (isError) Color(0xFFFCA5A5) else Color(0xFF86EFAC),
                        modifier = Modifier.weight(1f),
                    )
                    if (running || analyzingRecording) {
                        Surface(
                            color = ChColors.Red.copy(alpha = 0.20f),
                            border = BorderStroke(1.dp, ChColors.Red.copy(alpha = 0.65f)),
                            shape = RoundedCornerShape(999.dp),
                            onClick = {
                                if (analyzingRecording) SunoSplitSessionStore.cancelAnalyze()
                                if (running) SunoJobPoller.cancel(api, base)
                                running = false
                                isError = true
                                status = "Cancelled"
                            },
                        ) {
                            Text(
                                "Cancel Job",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFFCA5A5),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
                if (batchItemsProgress.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        batchItemsProgress.forEach { bi ->
                            val bCol = when (bi.status) {
                                "done" -> ChColors.Green
                                "error" -> ChColors.Red
                                "running" -> ChColors.Cyan
                                else -> ChColors.Muted
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("• ${bi.title}", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Text(bi.message.ifBlank { bi.status }, fontSize = 10.sp, color = bCol, maxLines = 1)
                            }
                        }
                    }
                }
                if (syncBadges.isNotBlank()) {
                    Text(syncBadges, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
                val sum = lastSummary
                if (!running && !isError && pct == 100 && sum != null) {
                    Surface(
                        color = Color(0xFF14221B),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color(0xFF22C55E).copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            @OptIn(ExperimentalLayoutApi::class)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                HealthBadge("${"%.0f".format(sum.bpm)} BPM", Color(0xFF38BDF8))
                                HealthBadge(
                                    if (sum.openNotes == 0) "✓ 0 Open" else "✗ ${sum.openNotes} Open",
                                    if (sum.openNotes == 0) Color(0xFF22C55E) else Color(0xFFEF4444)
                                )
                                HealthBadge("★ ${sum.starPowerPhrases} SP", Color(0xFFF59E0B))
                                HealthBadge("Exp ${"%.1f".format(sum.expertNps)}/s · ${sum.expertNotes}", Color(0xFFA78BFA))
                            }
                            IconChipButton(
                                icon = Icons.Rounded.PlayArrow,
                                text = "Open Studio",
                                containerColor = ChColors.Green,
                                contentColor = ChColors.GreenDark,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    previewSong = SunoSongRow(
                                        folder = sum.folderName,
                                        name = sum.title,
                                        artist = sum.artist,
                                        lengthMs = (sum.durationSec * 1000).toLong(),
                                        hasCover = true,
                                        parts = sum.availableParts,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
    }
    } // end mode == studio

    // Visual Library / Recent Songs Card
    val displaySongs = remember(songs, searchQuery, mode) {
        val baseList = if (mode == "studio") songs.take(3) else songs
        if (mode == "library" && searchQuery.isNotBlank()) {
            val q = searchQuery.trim().lowercase()
            baseList.filter { it.name.lowercase().contains(q) || it.artist.lowercase().contains(q) }
        } else baseList
    }

    if (mode == "library" && status != null) {
        Surface(
            color = if (isError) Color(0xFF331317) else Color(0xFF10261A),
            border = BorderStroke(1.dp, if (isError) ChColors.Red else ChColors.Green.copy(alpha = 0.55f)),
            shape = RoundedCornerShape(12.dp),
            onClick = { status = null },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(if (isError) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle, contentDescription = null, tint = if (isError) ChColors.Red else ChColors.Green, modifier = Modifier.size(16.dp))
                Text(status.orEmpty(), fontSize = 12.sp, color = ChColors.Text, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Rounded.Close, contentDescription = "Dismiss", tint = ChColors.Muted, modifier = Modifier.size(14.dp))
            }
        }
    }

    Surface(
        color = ChColors.Surface,
        border = BorderStroke(1.dp, ChColors.Border),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeaderRow(
                icon = Icons.Rounded.LibraryMusic,
                title = if (mode == "studio") "Recent Charts" else "$pcLabel Library (${songs.size})",
                accent = ChColors.Cyan,
                trailing = {
                    if (mode == "studio" && songs.size > 3) {
                        TextButton(onClick = onOpenLibrary, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text("See All", fontSize = 12.sp, color = ChColors.Cyan, fontWeight = FontWeight.Bold)
                            Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = ChColors.Cyan, modifier = Modifier.size(16.dp))
                        }
                    } else {
                        IconButton(onClick = { scope.launch { refresh() } }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Refresh", tint = ChColors.Cyan, modifier = Modifier.size(18.dp))
                        }
                    }
                },
            )

            if (mode == "library" && songs.size > 4) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search songs or artists...", fontSize = 13.sp) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    trailingIcon = if (searchQuery.isNotBlank()) {
                        { IconButton(onClick = { searchQuery = "" }) { Icon(Icons.Rounded.Close, contentDescription = "Clear", modifier = Modifier.size(16.dp)) } }
                    } else null,
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (displaySongs.isEmpty()) {
                Box(Modifier.fillMaxWidth().padding(vertical = 22.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (initialLoading && searchQuery.isBlank()) {
                            CircularProgressIndicator(color = ChColors.Cyan, strokeWidth = 2.5.dp, modifier = Modifier.size(24.dp))
                            Text("Loading songs...", fontSize = 13.sp, color = ChColors.Muted)
                        } else {
                            Icon(Icons.Rounded.MusicOff, contentDescription = null, tint = ChColors.Dim, modifier = Modifier.size(28.dp))
                            Text(
                                if (searchQuery.isNotBlank()) "No matching songs" else "No songs yet",
                                fontSize = 13.sp,
                                color = ChColors.Muted,
                            )
                        }
                    }
                }
            }

            displaySongs.forEach { s ->
                Surface(
                    color = ChColors.SurfaceHigh.copy(alpha = 0.7f),
                    border = BorderStroke(1.dp, ChColors.BorderSoft),
                    shape = RoundedCornerShape(14.dp),
                    onClick = { previewSong = s },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            SongCoverThumbnail(api = api, base = base, song = s, size = 48.dp, cornerRadius = 11.dp)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = s.name,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = ChColors.Text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val secs = (s.lengthMs / 1000).toInt()
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text(
                                        text = "${s.artist} · ${secs / 60}:${(secs % 60).toString().padStart(2, '0')}",
                                        fontSize = 11.sp,
                                        color = ChColors.Muted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    s.parts.take(3).forEach { part ->
                                        val (tag, col) = when (part) {
                                            "guitar" -> "G" to ChColors.Green
                                            "bass" -> "B" to ChColors.Cyan
                                            "drums" -> "D" to ChColors.Amber
                                            else -> "V" to ChColors.PurpleBright
                                        }
                                        Surface(
                                            color = col.copy(alpha = 0.16f),
                                            shape = RoundedCornerShape(5.dp),
                                        ) {
                                            Text(tag, fontSize = 9.sp, fontWeight = FontWeight.ExtraBold, color = col, modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp))
                                        }
                                    }
                                }
                            }
                        }
                        // Crisp action bar — gives song titles full width on row 1
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(
                                color = ChColors.Green,
                                shape = RoundedCornerShape(10.dp),
                                onClick = { playGameSong = s },
                                modifier = Modifier.weight(1f).height(38.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center,
                                    modifier = Modifier.padding(horizontal = 8.dp),
                                ) {
                                    Icon(Icons.Rounded.SportsEsports, contentDescription = "Play Tap Mode", tint = ChColors.GreenDark, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text("Play", fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = ChColors.GreenDark)
                                }
                            }
                            Surface(
                                color = ChColors.Purple,
                                shape = RoundedCornerShape(10.dp),
                                onClick = { previewSong = s },
                                modifier = Modifier.weight(1f).height(38.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center,
                                    modifier = Modifier.padding(horizontal = 8.dp),
                                ) {
                                    Icon(Icons.Rounded.Tune, contentDescription = "Open Studio", tint = Color.White, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text("Studio", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                }
                            }
                            if (mode != "studio") {
                                Surface(
                                    color = ChColors.Surface,
                                    border = BorderStroke(1.dp, ChColors.Border),
                                    shape = RoundedCornerShape(10.dp),
                                    enabled = !running,
                                    onClick = {
                                        scope.launch {
                                            status = "Syncing ${s.name}..."
                                            val res = runCatching { api.syncAll(base, s.folder) }.getOrElse { "Sync failed: ${it.message}" }
                                            syncBadges = res
                                            status = "Sync ${s.name}: $res"
                                        }
                                    },
                                    modifier = Modifier.size(38.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(Icons.Rounded.Sync, contentDescription = "Sync", tint = ChColors.Cyan, modifier = Modifier.size(18.dp))
                                    }
                                }
                                Surface(
                                    color = ChColors.Surface,
                                    border = BorderStroke(1.dp, ChColors.Red.copy(alpha = 0.35f)),
                                    shape = RoundedCornerShape(10.dp),
                                    onClick = { pendingDelete = s },
                                    modifier = Modifier.size(38.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete", tint = Color(0xFFFCA5A5), modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    previewSong?.let { target ->
        ChartPreviewDialog(
            api = api,
            base = base,
            song = target,
            modelsStatus = modelsStatus,
            onDismiss = { previewSong = null },
            onSongUpdated = { scope.launch { refresh() } },
            pcLabel = pcLabel,
            fallbackBase = api.sunoBase(if (useDesktop) msiBridgeUrl else desktopBridgeUrl),
            fallbackLabel = if (useDesktop) "MSI" else "Desktop",
        )
    }

    playGameSong?.let { target ->
        TapPlayDialog(
            api = api,
            base = base,
            song = target,
            onDismiss = { playGameSong = null },
        )
    }

    activeSplitSession?.let { sess ->
        RecordingSplitterDialog(
            api = api,
            base = base,
            session = sess,
            initialArtist = artist,
            controls = controls,
            onDismiss = { SunoSplitSessionStore.clearSession() },
            onBatchStarted = { jid, count ->
                SunoSplitSessionStore.clearSession()
                splitFileUri = null
                splitFileName = null
                ActivityMonitor.start(
                    kind = "Split Batch",
                    title = "$count sliced track(s)",
                    targetPc = pcLabel,
                    sourceDetail = sess.title,
                )
                SunoJobPoller.watch(api, base, jid, "Queued $count sliced track(s)...") {
                    refresh()
                }
            },
        )
    }

    longFileGuard?.let { (gUri, gName, gDur) ->
        AlertDialog(
            onDismissRequest = { longFileGuard = null },
            title = { Text("Long Recording (${fmtRecordingTime(gDur)})") },
            text = {
                Text(
                    "\"$gName\" is ${fmtRecordingTime(gDur)} long. Did you want to split it into individual songs in Split Set instead of charting one giant track?"
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        longFileGuard = null
                        SunoSplitSessionStore.studioCreateMode = "split"
                        splitFileUri = gUri
                        splitFileName = gName
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ChColors.Purple),
                ) {
                    Text("Switch to Split Set", color = Color.White, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        longFileGuard = null
                        fileUri = gUri
                        fileName = gName
                    }
                ) {
                    Text("Keep as 1 Track")
                }
            },
        )
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete song?") },
            text = { Text("Remove \"${target.name}\" from all synced devices (Desktop, MSI & Phone)?") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.launch {
                        val res = api.deleteSong(base, target.folder, propagate = true, deletePhone = true)
                        var otherOk: Boolean? = null
                        val otherBridge = if (useDesktop) msiBridgeUrl else desktopBridgeUrl
                        val otherConfigured = otherBridge.isNotBlank() && !otherBridge.contains("<YOUR_")
                        if (res.ok && otherConfigured && !res.peerHandled) {
                            val otherBase = api.sunoBase(otherBridge)
                            otherOk = api.deleteSong(otherBase, target.folder, propagate = false, deletePhone = false).ok
                        }
                        if (!res.ok) {
                            isError = true
                            status = "Could not delete ${target.name}"
                        } else {
                            isError = false
                            val extra = when {
                                res.syncBadge.isNotBlank() -> " (${res.syncBadge})"
                                otherOk == true -> " (both PCs updated)"
                                otherOk == false -> " (other PC offline)"
                                else -> ""
                            }
                            status = "Deleted ${target.name}$extra"
                        }
                        refresh()
                    }
                }) { Text("Delete Everywhere", color = Color(0xFFEF4444)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
fun HealthBadge(text: String, accent: Color) {
    Surface(
        color = accent.copy(alpha = 0.16f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
    ) {
        Text(
            text = text,
            color = accent,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            maxLines = 1,
        )
    }
}

@Composable
fun TargetSoundSelector(
    selectedTarget: String,
    onSelect: (String) -> Unit,
    title: String = "Target Instrument / Sound",
) {
    val activeOpt = CHART_TARGET_OPTIONS.firstOrNull { it.id == selectedTarget } ?: CHART_TARGET_OPTIONS.first()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CHART_TARGET_OPTIONS.forEach { opt ->
                val sel = opt.id == selectedTarget
                FilterChip(
                    selected = sel,
                    onClick = { onSelect(opt.id) },
                    label = { Text(opt.label, fontSize = 11.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium) },
                )
            }
        }
        Text(activeOpt.hint, fontSize = 10.sp, color = Color(0xFF94A3B8), lineHeight = 13.sp)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChartStyleControlsEditor(
    controls: ChartStyleControls,
    modelsStatus: ModelsStatus,
    onChange: (ChartStyleControls) -> Unit,
    onReset: () -> Unit,
    showSeedControls: Boolean = true,
    showInstruments: Boolean = true,
    currentSongNps: Double? = null,
    startFineTuneExpanded: Boolean = false,
    showVibeHeader: Boolean = true,
    playerProfile: PlayerProfileInfo? = null,
) {
    var fineTuneExpanded by remember { mutableStateOf(startFineTuneExpanded) }
    var showLingoGuide by remember { mutableStateOf(false) }

    if (playerProfile != null && playerProfile.runsCount > 0) {
        Surface(
            color = Color(0xFF172033),
            border = BorderStroke(1.dp, ChColors.Cyan.copy(alpha = 0.4f)),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    val mirLabel = if (playerProfile.basicPitchOnnx) "Basic Pitch ONNX" else "Spectral"
                    Text(
                        "My Play Profile · ${playerProfile.runsCount} run${if (playerProfile.runsCount == 1) "" else "s"}",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = ChColors.Cyan,
                    )
                    Text(
                        "${playerProfile.timingHint} · $mirLabel",
                        fontSize = 10.sp,
                        color = Color(0xFF94A3B8),
                    )
                }
                TextButton(
                    onClick = { onChange(playerProfile.applyTo(controls)) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text("Apply My Style", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, color = ChColors.Green)
                }
            }
        }
    }

    // 1. One-tap Musical Recipes (Material vector icons — zero emoji mismatch)
    if (showVibeHeader) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Pick a Vibe", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Surface(
                color = if (showLingoGuide) ChColors.Cyan.copy(alpha = 0.22f) else ChColors.SurfaceHigh,
                border = BorderStroke(1.dp, if (showLingoGuide) ChColors.Cyan else ChColors.Border),
                shape = RoundedCornerShape(999.dp),
                onClick = { showLingoGuide = !showLingoGuide },
            ) {
                Row(
                    Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.HelpOutline, contentDescription = "Note Guide", tint = ChColors.Cyan, modifier = Modifier.size(13.dp))
                    Text(if (showLingoGuide) "Hide Guide" else "Note Guide", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = ChColors.Cyan)
                }
            }
        }
    }
    if (showLingoGuide) {
        ChartLingoGuideCard(
            onApplyHopoSolo = {
                CHART_RECIPES.firstOrNull { it.id == "hopo_solo" }?.let { onChange(it.applyTo(controls)) }
                showLingoGuide = false
            }
        )
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CHART_RECIPES.forEach { recipe ->
            val sel = controls.recipeId == recipe.id
            val rIcon = when (recipe.id) {
                "classic" -> Icons.Rounded.MusicNote
                "rainfall" -> Icons.Rounded.WaterDrop
                "hopo_solo" -> Icons.AutoMirrored.Rounded.TrendingUp
                "tap_shred" -> Icons.Rounded.AutoAwesome
                "shred" -> Icons.Rounded.LocalFireDepartment
                "rhythm" -> Icons.Rounded.Bolt
                "chill" -> Icons.Rounded.Spa
                else -> Icons.Rounded.Casino
            }
            FilterChip(
                selected = sel,
                onClick = { onChange(recipe.applyTo(controls)) },
                leadingIcon = { Icon(rIcon, contentDescription = null, modifier = Modifier.size(15.dp)) },
                label = { Text(recipe.label, fontSize = 11.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium) },
            )
        }
    }
    val activeTagline = CHART_RECIPES.firstOrNull { it.id == controls.recipeId }?.tagline
        ?: "Custom settings — fine-tune below."
    Text(activeTagline, fontSize = 11.sp, color = Color(0xFF94A3B8), lineHeight = 14.sp)

    TargetSoundSelector(
        selectedTarget = controls.target,
        onSelect = { tgt -> onChange(controls.copy(target = tgt)) },
    )

    // 2. Collapsible Fine-Tune Drawer
    Surface(
        color = Color(0xFF141822),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, Color(0xFF283044)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Surface(
                color = Color.Transparent,
                onClick = { fineTuneExpanded = !fineTuneExpanded },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Rounded.Tune, contentDescription = null, tint = ChColors.Cyan, modifier = Modifier.size(15.dp))
                        Text("Fine-Tune", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                    }
                    Icon(
                        imageVector = if (fineTuneExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = ChColors.Cyan,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (fineTuneExpanded) {
                HorizontalDivider(color = Color(0xFF283044))
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    // Feel (plain English)
                    Text("Playstyle Feel", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("tight" to "Tight\nSafe & clean", "standard" to "Standard\nBalanced", "wild" to "Wild\nCreative").forEach { (id, label) ->
                            val sel = controls.preset == id
                            Surface(
                                color = if (sel) Color(0xFF7C5CFF) else Color.Transparent,
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(1.dp, if (sel) Color(0xFF7C5CFF) else Color(0xFF2B3245)),
                                onClick = { onChange(controls.copy(preset = id, recipeId = "custom")) },
                                modifier = Modifier.weight(1f).height(44.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(label, fontSize = 10.sp, lineHeight = 12.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium, color = if (sel) Color.White else MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }

                    // Target Density (NPS) with current song reference + feel anchors
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            val npsText = if (controls.nps == null) "Auto" else "${formatOneDec(controls.nps)} notes/sec"
                            Text("Density: $npsText", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                            TextButton(
                                onClick = { onChange(controls.copy(nps = if (controls.nps == null) (currentSongNps?.toFloat()?.coerceIn(1f, 12f) ?: 4.0f) else null)) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text(if (controls.nps == null) "Override" else "Use Auto", fontSize = 11.sp)
                            }
                        }
                        val npsHint = buildString {
                            if (currentSongNps != null && currentSongNps > 0.0) {
                                append("Current song: ${"%.1f".format(currentSongNps)} NPS · ")
                            }
                            append("2 = Chill · 4.5 = Classic Rock · 7+ = Shred")
                        }
                        Text(npsHint, fontSize = 10.sp, color = Color(0xFF94A3B8))
                        if (controls.nps != null) {
                            Slider(
                                value = controls.nps,
                                onValueChange = { raw ->
                                    val snapped = ((raw * 2f).roundToInt() / 2f).coerceIn(1f, 12f)
                                    onChange(controls.copy(nps = snapped))
                                },
                                valueRange = 1f..12f,
                                steps = 21,
                                modifier = Modifier.fillMaxWidth().height(26.dp),
                            )
                        }
                    }

                    DescriptiveKnobSlider(
                        label = "Chords",
                        leftEnd = "Mostly Singles",
                        rightEnd = "Heavy Chords",
                        hint = "How often 2- and 3-note chords appear.",
                        value = controls.chords,
                    ) { onChange(controls.copy(chords = it, recipeId = "custom")) }

                    DescriptiveKnobSlider(
                        label = "Hammer-ons (HOPOs)",
                        leftEnd = "All Strums",
                        rightEnd = "Smooth Runs",
                        hint = "Notes you can tap with your fretting hand without strumming.",
                        value = controls.hopos,
                    ) { onChange(controls.copy(hopos = it, recipeId = "custom")) }

                    DescriptiveKnobSlider(
                        label = "Tap Notes",
                        leftEnd = "None",
                        rightEnd = "Tap-Heavy Solos",
                        hint = "Glowing no-strum notes ideal for fast two-hand solos.",
                        value = controls.taps,
                    ) { onChange(controls.copy(taps = it, recipeId = "custom")) }

                    DescriptiveKnobSlider(
                        label = "Fret Travel",
                        leftEnd = "Stay in Position",
                        rightEnd = "Wide Neck Jumps",
                        hint = "How far your hand climbs or drops between Green and Orange.",
                        value = controls.movement,
                    ) { onChange(controls.copy(movement = it, recipeId = "custom")) }

                    // Follow Strength (Fretformer 3 Guidance Scale / CFG)
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            val gsText = if (controls.guidanceScale == null) "Auto" else "${formatOneDec(controls.guidanceScale)} / 8"
                            Text("Follow Strength: $gsText", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                            Surface(
                                color = if (controls.guidanceScale == null) Color(0xFF38BDF8).copy(alpha = 0.2f) else Color.Transparent,
                                shape = RoundedCornerShape(6.dp),
                                border = BorderStroke(1.dp, if (controls.guidanceScale == null) Color(0xFF38BDF8) else Color(0xFF334155)),
                                onClick = { onChange(controls.copy(guidanceScale = if (controls.guidanceScale == null) 4.5f else null, recipeId = "custom")) },
                            ) {
                                Text(
                                    if (controls.guidanceScale == null) "AUTO" else "CUSTOM",
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (controls.guidanceScale == null) Color(0xFF38BDF8) else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                        Text(
                            "How strictly Fretformer 3 obeys your sliders. Crank to 4.5–6.0 for progressive HOPO or tap solos!",
                            fontSize = 10.sp,
                            color = Color(0xFF94A3B8),
                        )
                        if (controls.guidanceScale != null) {
                            Slider(
                                value = controls.guidanceScale,
                                onValueChange = { raw ->
                                    val snapped = ((raw * 2f).roundToInt() / 2f).coerceIn(1f, 8f)
                                    onChange(controls.copy(guidanceScale = snapped, recipeId = "custom"))
                                },
                                valueRange = 1f..8f,
                                steps = 13,
                                modifier = Modifier.fillMaxWidth().height(26.dp),
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("Subtle / Natural", fontSize = 10.sp, color = Color(0xFF64748B))
                                Text("Strict Style Match", fontSize = 10.sp, color = Color(0xFF64748B))
                            }
                        }
                    }

                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilterChip(
                            selected = controls.forceSolo,
                            onClick = { onChange(controls.copy(forceSolo = !controls.forceSolo, recipeId = "custom")) },
                            label = { Text("Force Solo", fontSize = 11.sp) },
                        )
                        FilterChip(
                            selected = controls.cascadeHopo,
                            onClick = { onChange(controls.copy(cascadeHopo = !controls.cascadeHopo, recipeId = "custom")) },
                            label = { Text("Rainfall Flow", fontSize = 11.sp) },
                        )
                        if (showSeedControls) {
                            FilterChip(
                                selected = controls.audioEnhance,
                                onClick = { onChange(controls.copy(audioEnhance = !controls.audioEnhance)) },
                                label = { Text("Clean Audio", fontSize = 11.sp) },
                            )
                            FilterChip(
                                selected = controls.randomSeed,
                                onClick = { onChange(controls.copy(randomSeed = !controls.randomSeed)) },
                                label = { Text(if (controls.randomSeed) "Random Seed" else "Fixed Seed", fontSize = 11.sp) },
                            )
                        }
                        TextButton(onClick = onReset, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)) {
                            Text("Reset", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (showSeedControls && !controls.randomSeed) {
                        OutlinedTextField(
                            value = controls.fixedSeed,
                            onValueChange = { v -> onChange(controls.copy(fixedSeed = v.filter { it.isDigit() }.take(10))) },
                            label = { Text("Seed number (1..2147483646)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }

    if (showInstruments) {
        Text("Instruments (Full-Band)", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                "guitar" to "Guitar",
                "bass" to "Bass",
                "drums" to "Drums (Pro)",
                "vocals" to "Vocals",
            ).forEach { (partId, label) ->
                val info = modelsStatus.parts[partId]
                val selected = partId in controls.parts
                val suffix = when {
                    partId == "guitar" -> " ✓"
                    info?.installed == true -> " ✓"
                    info != null && info.sizeMb > 0 -> " (${info.sizeMb}M)"
                    else -> ""
                }
                FilterChip(
                    selected = selected,
                    onClick = {
                        if (partId == "guitar") return@FilterChip
                        val next = if (selected) controls.parts - partId else controls.parts + partId
                        onChange(controls.copy(parts = next))
                    },
                    label = { Text("$label$suffix", fontSize = 11.sp) },
                )
            }
        }
    }
}

@Composable
fun DescriptiveKnobSlider(
    label: String,
    leftEnd: String,
    rightEnd: String,
    hint: String,
    value: Int?,
    onValueChange: (Int?) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(
                "$label: ${if (value == null) "Auto" else "$value / 6"}",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
            )
            Surface(
                color = if (value == null) Color(0xFF38BDF8).copy(alpha = 0.2f) else Color.Transparent,
                shape = RoundedCornerShape(6.dp),
                border = BorderStroke(1.dp, if (value == null) Color(0xFF38BDF8) else Color(0xFF334155)),
                onClick = { onValueChange(if (value == null) 3 else null) },
            ) {
                Text(
                    if (value == null) "AUTO" else "CUSTOM",
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (value == null) Color(0xFF38BDF8) else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
        }
        Text(hint, fontSize = 10.sp, color = Color(0xFF94A3B8))
        if (value != null) {
            Slider(
                value = value.toFloat(),
                onValueChange = { onValueChange(it.roundToInt().coerceIn(0, 6)) },
                valueRange = 0f..6f,
                steps = 5,
                modifier = Modifier.fillMaxWidth().height(26.dp),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(leftEnd, fontSize = 10.sp, color = Color(0xFF64748B))
                Text(rightEnd, fontSize = 10.sp, color = Color(0xFF64748B))
            }
        }
    }
}

@Composable
fun ChartLingoGuideCard(onApplyHopoSolo: () -> Unit) {
    Surface(
        color = Color(0xFF111827),
        border = BorderStroke(1.dp, ChColors.Cyan.copy(alpha = 0.45f)),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Rounded.AutoStories, contentDescription = null, tint = ChColors.Cyan, modifier = Modifier.size(15.dp))
                    Text("VISUAL NOTE GUIDE", fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.8.sp, color = ChColors.Cyan)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MiniNoteIllustration("Strum", "Hold & strum", "strum", Modifier.weight(1f))
                MiniNoteIllustration("HOPO", "Smooth run", "hopo", Modifier.weight(1f))
                MiniNoteIllustration("Tap", "2-hand glow", "tap", Modifier.weight(1f))
                MiniNoteIllustration("Chord", "2-3 linked", "chord", Modifier.weight(1f))
            }
            Surface(
                color = ChColors.Purple.copy(alpha = 0.20f),
                border = BorderStroke(1.dp, ChColors.PurpleBright.copy(alpha = 0.55f)),
                shape = RoundedCornerShape(9.dp),
                onClick = onApplyHopoSolo,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.TrendingUp, contentDescription = null, tint = ChColors.Cyan, modifier = Modifier.size(18.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Tip: Progressive HOPO Solos", fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
                        Text("Tap to apply: HOPOs 6 · Travel 5 · Chords 0 · Follow 5.0", fontSize = 9.5.sp, color = Color(0xFFCBD5E1))
                    }
                    Text("USE", fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, color = ChColors.Green)
                }
            }
        }
    }
}

@Composable
private fun MiniNoteIllustration(
    title: String,
    subtitle: String,
    kind: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(0xFF0B0F1A),
        border = BorderStroke(1.dp, Color(0xFF232B3D)),
        shape = RoundedCornerShape(9.dp),
        modifier = modifier,
    ) {
        Column(
            Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Canvas(Modifier.fillMaxWidth().height(38.dp)) {
                val w = size.width
                val h = size.height
                val cy = h * 0.54f
                val cx = w * 0.5f

                // Mini lane lines
                for (i in 1..2) {
                    val lx = w * (i / 3f)
                    drawLine(Color.White.copy(alpha = 0.08f), Offset(lx, 2f), Offset(lx, h - 2f), strokeWidth = 1f)
                }

                when (kind) {
                    "strum" -> {
                        val rx = 12f; val ry = 7f
                        drawOval(Color(0xFF22C55E), Offset(cx - rx, cy - ry), Size(rx * 2f, ry * 2f))
                        drawOval(Color.White.copy(alpha = 0.5f), Offset(cx - rx * 0.5f, cy - ry * 0.6f), Size(rx, ry * 0.5f))
                    }
                    "hopo" -> {
                        // Progressive ascending white-core HOPO run!
                        val pts = listOf(
                            Triple(w * 0.25f, h * 0.72f, Color(0xFF22C55E)),
                            Triple(w * 0.50f, h * 0.50f, Color(0xFFEAB308)),
                            Triple(w * 0.75f, h * 0.28f, Color(0xFF3B82F6)),
                        )
                        drawLine(Color.White.copy(alpha = 0.28f), Offset(pts[0].first, pts[0].second), Offset(pts[2].first, pts[2].second), strokeWidth = 2f, cap = StrokeCap.Round)
                        for ((px, py, col) in pts) {
                            val rx = 9f; val ry = 5.5f
                            drawOval(col, Offset(px - rx, py - ry), Size(rx * 2f, ry * 2f))
                            drawOval(Color.White, Offset(px - rx * 0.55f, py - ry * 0.55f), Size(rx * 1.1f, ry * 1.1f))
                        }
                    }
                    "tap" -> {
                        val rx = 12.5f; val ry = 7.5f
                        drawOval(Color(0xFF38BDF8).copy(alpha = 0.3f), Offset(cx - rx * 1.3f, cy - ry * 1.3f), Size(rx * 2.6f, ry * 2.6f))
                        drawOval(Color(0xFFF97316), Offset(cx - rx, cy - ry), Size(rx * 2f, ry * 2f))
                        drawOval(Color(0xFF0B0E14), Offset(cx - rx * 0.58f, cy - ry * 0.58f), Size(rx * 1.16f, ry * 1.16f))
                        drawOval(Color(0xFF38BDF8), Offset(cx - rx * 0.72f, cy - ry * 0.72f), Size(rx * 1.44f, ry * 1.44f), style = Stroke(width = 2.2f))
                    }
                    else -> {
                        // Linked 2-note chord
                        val x1 = w * 0.32f; val x2 = w * 0.68f
                        drawLine(Color.White.copy(alpha = 0.65f), Offset(x1, cy), Offset(x2, cy), strokeWidth = 4f, cap = StrokeCap.Round)
                        for ((px, col) in listOf(x1 to Color(0xFFEF4444), x2 to Color(0xFF3B82F6))) {
                            val rx = 10f; val ry = 6f
                            drawOval(col, Offset(px - rx, cy - ry), Size(rx * 2f, ry * 2f))
                            drawOval(Color.White.copy(alpha = 0.55f), Offset(px - rx * 0.45f, cy - ry * 0.55f), Size(rx * 0.9f, ry * 0.5f))
                        }
                    }
                }
            }
            Text(title, fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, maxLines = 1)
            Text(subtitle, fontSize = 8.sp, color = ChColors.Muted, maxLines = 1)
        }
    }
}
