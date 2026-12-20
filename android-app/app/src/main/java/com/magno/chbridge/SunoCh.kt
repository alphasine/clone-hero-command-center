package com.magno.chbridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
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
    val preset: String = "standard", // tight | standard | wild
    val recipeId: String = "classic",
    val nps: Float? = null,          // null = auto, else 1.0..12.0 (step 0.5)
    val chords: Int? = null,         // null = auto, else 0..6
    val hopos: Int? = null,
    val taps: Int? = null,
    val movement: Int? = null,
    val forceSolo: Boolean = false,
    val randomSeed: Boolean = true,
    val fixedSeed: String = "",
    val parts: Set<String> = setOf("guitar"),
) {
    fun summaryLabel(): String {
        val recLabel = CHART_RECIPES.firstOrNull { it.id == recipeId }?.shortLabel
            ?: preset.replaceFirstChar { it.uppercase() }
        val npsLabel = if (nps == null) "Auto Density" else "${formatOneDec(nps)} NPS"
        val partLabel = parts.sortedBy { PART_ORDER.indexOf(it).takeIf { i -> i >= 0 } ?: 99 }
            .joinToString("+") { it.replaceFirstChar { c -> c.uppercase() } }
        return "$recLabel · $npsLabel · $partLabel"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("preset", preset)
        put("recipe", recipeId)
        put("nps", if (nps == null) "auto" else formatOneDec(nps))
        put("chords", chords?.toString() ?: "auto")
        put("hopos", hopos?.toString() ?: "auto")
        put("taps", taps?.toString() ?: "auto")
        put("movement", movement?.toString() ?: "auto")
        put("force_solo", forceSolo)
        put("solos", true)
        put("seed_mode", if (randomSeed || fixedSeed.isBlank()) "random" else "fixed")
        put("seed", if (randomSeed) "" else fixedSeed.trim())
        put("parts", parts.joinToString(","))
    }
}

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
        label = "🎸 Classic GH",
        shortLabel = "Classic GH",
        tagline = "Balanced strums, chords & hammer-ons — feels like classic Guitar Hero.",
        applyTo = { c ->
            c.copy(recipeId = "classic", preset = "standard", chords = null, hopos = null, taps = null, movement = null, forceSolo = false)
        },
    ),
    ChartRecipe(
        id = "shred",
        label = "🔥 Shred / Solo",
        shortLabel = "Shred",
        tagline = "More hammer-ons, tap runs & wider neck jumps — built for flashy leads.",
        applyTo = { c ->
            c.copy(recipeId = "shred", preset = "wild", chords = null, hopos = 5, taps = 4, movement = 4, forceSolo = true)
        },
    ),
    ChartRecipe(
        id = "rhythm",
        label = "🤘 Heavy Rhythm",
        shortLabel = "Rhythm",
        tagline = "Punchy 2- and 3-note power chords with fewer busy single-note runs.",
        applyTo = { c ->
            c.copy(recipeId = "rhythm", preset = "tight", chords = 5, hopos = 1, taps = 0, movement = 2, forceSolo = false)
        },
    ),
    ChartRecipe(
        id = "chill",
        label = "😌 Chill",
        shortLabel = "Chill",
        tagline = "Simpler patterns and tighter hand movement — great for relaxed cruising.",
        applyTo = { c ->
            c.copy(recipeId = "chill", preset = "tight", chords = 1, hopos = 2, taps = 0, movement = 1, forceSolo = false)
        },
    ),
    ChartRecipe(
        id = "fresh",
        label = "🎲 Fresh Take",
        shortLabel = "Fresh Take",
        tagline = "Same style, just a brand-new riff pattern to compare against your current take.",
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

data class JobState(
    val status: String,
    val pct: Int,
    val message: String,
    val sync: String,
    val summary: JobResultSummary? = null,
    val draftTakeId: String? = null,
    val draftTake: TakeInfo? = null,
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
        if (fileUri != null) {
            val mime = context.contentResolver.getType(fileUri) ?: "audio/mpeg"
            val body = object : RequestBody() {
                override fun contentType() = mime.toMediaType()
                override fun contentLength(): Long = try {
                    context.contentResolver.openAssetFileDescriptor(fileUri, "r")?.use { it.length } ?: -1L
                } catch (e: Exception) {
                    -1L
                }
                override fun writeTo(sink: BufferedSink) {
                    context.contentResolver.openInputStream(fileUri)?.use { input ->
                        sink.writeAll(input.source())
                    } ?: throw IllegalStateException("Could not read the selected audio file")
                }
            }
            mb.addFormDataPart("file", fileName ?: "suno_song.mp3", body)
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
        mb.addFormDataPart("force_solo", if (controls.forceSolo) "true" else "false")
        mb.addFormDataPart("solos", "true")
        mb.addFormDataPart("seed_mode", if (controls.randomSeed || controls.fixedSeed.isBlank()) "random" else "fixed")
        mb.addFormDataPart("seed", if (controls.randomSeed) "" else controls.fixedSeed.trim())
        mb.addFormDataPart("parts", controls.parts.joinToString(","))

        client.newCall(Request.Builder().url("$base/api/chart").post(mb.build()).build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                throw IllegalStateException(detail?.ifBlank { null } ?: "Upload failed (HTTP ${r.code})")
            }
            JSONObject(txt).getString("job_id")
        }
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
            val j = JSONObject(r.body?.string().orEmpty())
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
            JobState(
                status = j.optString("status"),
                pct = j.optInt("pct"),
                message = j.optString("message"),
                sync = syncText(j.optJSONObject("sync")),
                summary = summary,
                draftTakeId = draftTakeId,
                draftTake = draftTake,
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
        ChartStyleControls(
            preset = ctrlObj.optString("presetId", ctrlObj.optString("preset", "standard")).ifBlank { "standard" },
            recipeId = ctrlObj.optString("recipe", "classic").ifBlank { "classic" },
            nps = npsVal,
            chords = optKnob("knobChords", "chords"),
            hopos = optKnob("knobHopos", "hopos"),
            taps = optKnob("knobTaps", "taps"),
            movement = optKnob("knobMovement", "movement"),
            forceSolo = ctrlObj.optBoolean("forceSolo", false),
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

@Composable
fun SunoChSection(desktopBridgeUrl: String, msiBridgeUrl: String) {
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
    var syncBadges by remember { mutableStateOf("") }

    var fileUri by remember { mutableStateOf<Uri?>(null) }
    var fileName by remember { mutableStateOf<String?>(null) }
    var sunoUrl by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var artist by remember { mutableStateOf("") }
    var controls by remember { mutableStateOf(ChartStyleControls()) }
    var styleExpanded by remember { mutableStateOf(false) }
    var modelsStatus by remember { mutableStateOf(ModelsStatus()) }
    var installingPack by remember { mutableStateOf(false) }

    var running by remember { mutableStateOf(false) }
    var pct by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var lastSummary by remember { mutableStateOf<JobResultSummary?>(null) }
    var serverInfo by remember { mutableStateOf("Checking $pcLabel...") }
    var serverOk by remember { mutableStateOf(false) }
    var songs by remember { mutableStateOf<List<SunoSongRow>>(emptyList()) }
    var pendingDelete by remember { mutableStateOf<SunoSongRow?>(null) }
    var previewSong by remember { mutableStateOf<SunoSongRow?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            fileUri = uri
            fileName = queryDisplayName(context, uri) ?: "Selected audio"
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
        serverOk = ok
        serverInfo = if (ok) info else "$pcLabel Suno2CH offline"
        songs = if (ok) api.listSongs(base) else emptyList()
        if (ok) modelsStatus = api.getModels(base)
    }

    LaunchedEffect(base) { refresh() }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("SUNO → CLONE HERO", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "● $serverInfo",
                    fontSize = 12.sp,
                    color = if (serverOk) Color(0xFF22C55E) else Color(0xFFEF4444),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Convert on:", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                listOf(false to "MSI (RTX 3060)", true to "Desktop").forEach { (desk, label) ->
                    val sel = useDesktop == desk
                    Surface(
                        color = if (sel) MaterialTheme.colorScheme.secondary else Color.Transparent,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.weight(1f).height(42.dp),
                        onClick = { useDesktop = desk }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(label, fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium, fontSize = 13.sp)
                        }
                    }
                }
            }
            Text("Finished songs sync to Desktop, MSI and your phone automatically.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

            Button(
                onClick = { picker.launch(arrayOf("audio/*")) },
                modifier = Modifier.fillMaxWidth().height(54.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(
                    if (fileName == null) "Pick Suno Audio (MP3/WAV)" else "✓ $fileName",
                    fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            if (fileName != null) {
                TextButton(onClick = { fileUri = null; fileName = null }) { Text("Clear file") }
            }

            OutlinedTextField(
                value = sunoUrl,
                onValueChange = { sunoUrl = it },
                label = { Text("Suno link (optional — auto title, artist & cover)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Title") }, singleLine = true, modifier = Modifier.weight(1f))
                OutlinedTextField(value = artist, onValueChange = { artist = it }, label = { Text("Artist") }, singleLine = true, modifier = Modifier.weight(1f))
            }

            // Collapsible Musical Style & Instruments Drawer
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant),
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
                            Column(Modifier.weight(1f)) {
                                Text("CHART STYLE & INSTRUMENTS", fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, color = Color(0xFFA78BFA))
                                Text(controls.summaryLabel(), fontSize = 12.sp, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text(if (styleExpanded) "▲" else "▼", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                        }
                    }
                    if (styleExpanded) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            ChartStyleControlsEditor(
                                controls = controls,
                                modelsStatus = modelsStatus,
                                onChange = { controls = it },
                                onReset = { controls = ChartStyleControls() },
                                showSeedControls = true,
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
                                    Text("Download missing packs (~$totalMb MB)", fontSize = 12.sp, color = Color(0xFF38BDF8))
                                }
                            }
                        }
                    }
                }
            }

            Button(
                enabled = !running && (fileUri != null || sunoUrl.isNotBlank()),
                onClick = {
                    running = true
                    isError = false
                    pct = 3
                    syncBadges = ""
                    lastSummary = null
                    status = "Uploading to $pcLabel..."
                    scope.launch {
                        try {
                            val id = api.submit(base, context, fileUri, fileName, sunoUrl, title, artist, controls)
                            var consecutivePollErrors = 0
                            while (true) {
                                delay(1500)
                                val js = try {
                                    api.job(base, id).also { consecutivePollErrors = 0 }
                                } catch (pollErr: Exception) {
                                    consecutivePollErrors += 1
                                    if (consecutivePollErrors >= 5) throw pollErr
                                    status = "Reconnecting ($consecutivePollErrors/5)..."
                                    continue
                                }
                                val st = js.status
                                pct = js.pct
                                status = js.message
                                if (st == "done") {
                                    pct = 100
                                    isError = false
                                    fileUri = null
                                    fileName = null
                                    syncBadges = js.sync
                                    lastSummary = js.summary
                                    break
                                }
                                if (st == "error") { isError = true; break }
                            }
                            refresh()
                        } catch (e: Exception) {
                            isError = true
                            status = e.message ?: "Failed"
                        } finally {
                            running = false
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth().height(58.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7C5CFF), contentColor = Color.White)
            ) {
                Text(if (running) "Working..." else "Convert & Add to Clone Hero", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }

            if (status != null) {
                LinearProgressIndicator(
                    progress = { (pct.coerceIn(0, 100)) / 100f },
                    modifier = Modifier.fillMaxWidth().height(8.dp)
                )
                Text(status ?: "", fontSize = 13.sp, color = if (isError) Color(0xFFFCA5A5) else Color(0xFF86EFAC))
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
                            Button(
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
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF22C55E), contentColor = Color(0xFF071A0E)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("▶ Open Compose Studio", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("RECENT SUNO CHARTS ON ${pcLabel.uppercase()}", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { scope.launch { refresh() } }) { Text("Refresh") }
            }
            if (songs.isEmpty()) {
                Text("No Suno songs charted yet.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            songs.forEach { s ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(s.name, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val secs = (s.lengthMs / 1000).toInt()
                            val partTags = s.parts.joinToString(" · ") {
                                when (it) {
                                    "guitar" -> "GTR"
                                    "bass" -> "BASS"
                                    "drums" -> "DRUMS"
                                    "vocals" -> "VOC"
                                    else -> it.uppercase()
                                }
                            }
                            Text(
                                "${s.artist} · ${secs / 60}:${(secs % 60).toString().padStart(2, '0')} · $partTags",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(
                                onClick = { previewSong = s },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7C5CFF), contentColor = Color.White),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(1.3f).height(38.dp)
                            ) {
                                Text("▶ Preview & Edit", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                            OutlinedButton(
                                enabled = !running,
                                onClick = {
                                    scope.launch {
                                        status = "Syncing ${s.name} to all devices..."
                                        val res = runCatching { api.syncAll(base, s.folder) }.getOrElse { "Sync failed: ${it.message}" }
                                        syncBadges = res
                                        status = "Sync ${s.name}: $res"
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(0.9f).height(38.dp)
                            ) {
                                Text("Sync", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = { pendingDelete = s },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(0.7f).height(38.dp)
                            ) {
                                Text("Del", fontSize = 12.sp, color = Color(0xFFFCA5A5))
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
) {
    var fineTuneExpanded by remember { mutableStateOf(startFineTuneExpanded) }

    // 1. One-tap Musical Recipes (Guitar Hero language)
    Text("Pick a Vibe", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CHART_RECIPES.forEach { recipe ->
            val sel = controls.recipeId == recipe.id
            FilterChip(
                selected = sel,
                onClick = { onChange(recipe.applyTo(controls)) },
                label = { Text(recipe.label, fontSize = 11.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium) },
            )
        }
    }
    val activeTagline = CHART_RECIPES.firstOrNull { it.id == controls.recipeId }?.tagline
        ?: "Custom settings — fine-tune below."
    Text(activeTagline, fontSize = 11.sp, color = Color(0xFF94A3B8), lineHeight = 14.sp)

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
                    Text("⚙️ Fine-Tune Controls", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                    Text(if (fineTuneExpanded) "Hide ▲" else "Adjust ▼", fontSize = 11.sp, color = Color(0xFF38BDF8))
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
                        hint = "How far your hand moves between Green and Orange.",
                        value = controls.movement,
                    ) { onChange(controls.copy(movement = it, recipeId = "custom")) }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(
                            selected = controls.forceSolo,
                            onClick = { onChange(controls.copy(forceSolo = !controls.forceSolo, recipeId = "custom")) },
                            label = { Text("Force Solo", fontSize = 11.sp) },
                        )
                        if (showSeedControls) {
                            FilterChip(
                                selected = controls.randomSeed,
                                onClick = { onChange(controls.copy(randomSeed = !controls.randomSeed)) },
                                label = { Text(if (controls.randomSeed) "Random Seed" else "Fixed Seed", fontSize = 11.sp) },
                            )
                        }
                        Spacer(Modifier.weight(1f))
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
