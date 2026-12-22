package com.magno.chbridge

import android.content.Context
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object BridgeAuth {
    private const val PREFS_NAME = "ch_bridge_prefs"
    private const val KEY_TOKEN = "bridge_token"

    @Volatile
    private var cachedToken: String = ""

    fun init(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        cachedToken = prefs.getString(KEY_TOKEN, "")?.trim().orEmpty()
    }

    fun getToken(): String = cachedToken

    fun setToken(context: Context, token: String) {
        val clean = token.trim()
        cachedToken = clean
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TOKEN, clean)
            .apply()
    }

    fun interceptor(): Interceptor = Interceptor { chain ->
        val tok = cachedToken
        val req = if (tok.isNotBlank() && chain.request().header("Authorization") == null) {
            chain.request().newBuilder()
                .header("Authorization", "Bearer $tok")
                .build()
        } else {
            chain.request()
        }
        chain.proceed(req)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun buildExoPlayer(context: Context): ExoPlayer {
        val dsFactory = DefaultHttpDataSource.Factory()
        val tok = cachedToken
        if (tok.isNotBlank()) {
            dsFactory.setDefaultRequestProperties(mapOf("Authorization" to "Bearer $tok"))
        }
        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
            .build()
    }
}

data class BridgeStatus(
    val online: Boolean = false,
    val wiitarthingRunning: Boolean = false,
    val scrcpyRunning: Boolean = false,
    val xinputCount: Int = 0,
    val adbTarget: String = "",
    val adbConnected: Boolean = false,
    val audioOffset: Int? = null,
    val videoOffset: Int? = null,
    val error: String? = null
)

data class PcStatus(
    val online: Boolean = false,
    val hostname: String = "",
    val wiitarthingRunning: Boolean = false,
    val cloneHeroRunning: Boolean = false,
    val xinputCount: Int = 0,
    val audioOffset: Int? = null,
    val videoOffset: Int? = null,
    val songCount: Int = 0,
    val scoreMtime: Double? = null,
    val error: String? = null
)

data class SyncManifest(
    val online: Boolean = false,
    val hostname: String = "",
    val scoreMtime: Double = 0.0,
    val newestMtime: Double = 0.0,
    val fileCount: Int = 0,
    val songCount: Int = 0,
    val phoneSongCount: Int? = null,
    val error: String? = null
)

data class ActionResult(
    val ok: Boolean,
    val message: String,
    val status: BridgeStatus? = null,
    val pcStatus: PcStatus? = null
)

class BridgeApi {
    private val client = OkHttpClient.Builder()
        .addInterceptor(BridgeAuth.interceptor())
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val zipMediaType = "application/zip".toMediaType()

    private fun cleanBase(baseUrl: String): String = baseUrl.trim().trimEnd('/')

    fun isConfiguredUrl(baseUrl: String): Boolean {
        val b = cleanBase(baseUrl)
        return b.isNotBlank() && !b.contains("<") && !b.contains(">") &&
            (b.startsWith("http://") || b.startsWith("https://"))
    }

    private fun parseStatus(json: JSONObject): BridgeStatus {
        val cal = json.optJSONObject("calibration")
        val audio = if (cal != null && !cal.isNull("audio_offset")) cal.optInt("audio_offset") else null
        val video = if (cal != null && !cal.isNull("video_offset")) cal.optInt("video_offset") else null
        return BridgeStatus(
            online = json.optBoolean("ok", true),
            wiitarthingRunning = json.optBoolean("wiitarthing_running", false),
            scrcpyRunning = json.optBoolean("scrcpy_running", false),
            xinputCount = json.optInt("xinput_count", 0),
            adbTarget = json.optString("adb_target", ""),
            adbConnected = json.optBoolean("adb_connected", false),
            audioOffset = audio,
            videoOffset = video,
            error = null
        )
    }

    private fun parsePcStatus(json: JSONObject): PcStatus {
        val cal = json.optJSONObject("calibration")
        val audio = if (cal != null && !cal.isNull("audio_offset")) cal.optInt("audio_offset") else null
        val video = if (cal != null && !cal.isNull("video_offset")) cal.optInt("video_offset") else null
        val scoreMtime = if (!json.isNull("score_mtime")) json.optDouble("score_mtime") else null
        return PcStatus(
            online = json.optBoolean("ok", true),
            hostname = json.optString("hostname", ""),
            wiitarthingRunning = json.optBoolean("wiitarthing_running", false),
            cloneHeroRunning = json.optBoolean("clone_hero_running", false),
            xinputCount = json.optInt("xinput_count", 0),
            audioOffset = audio,
            videoOffset = video,
            songCount = json.optInt("song_count", 0),
            scoreMtime = scoreMtime,
            error = null
        )
    }

    suspend fun getStatus(baseUrl: String, phone: String): BridgeStatus = withContext(Dispatchers.IO) {
        if (!isConfiguredUrl(baseUrl)) return@withContext BridgeStatus(online = false, error = "Not configured")
        try {
            val encodedPhone = URLEncoder.encode(phone.trim(), "UTF-8")
            val req = Request.Builder()
                .url("${cleanBase(baseUrl)}/status?phone=$encodedPhone")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext BridgeStatus(online = false, error = "HTTP ${resp.code}")
                }
                parseStatus(JSONObject(body))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            BridgeStatus(online = false, error = e.message ?: "PC bridge unreachable")
        }
    }

    suspend fun startBridge(baseUrl: String, phone: String): ActionResult = withContext(Dispatchers.IO) {
        postJson(baseUrl, "/start", JSONObject().put("phone", phone.trim()), parsePhoneStatus = true)
    }

    suspend fun stopBridge(baseUrl: String, phone: String): ActionResult = withContext(Dispatchers.IO) {
        postJson(
            baseUrl,
            "/stop",
            JSONObject().put("phone", phone.trim()).put("stop_wiitarthing", false),
            parsePhoneStatus = true
        )
    }

    suspend fun syncWii(baseUrl: String): ActionResult = withContext(Dispatchers.IO) {
        postJson(baseUrl, "/sync-wii", JSONObject())
    }

    suspend fun openControls(baseUrl: String, phone: String, delaySec: Double = 3.0): ActionResult =
        withContext(Dispatchers.IO) {
            postJson(
                baseUrl,
                "/open-controls",
                JSONObject().put("phone", phone.trim()).put("delay_sec", delaySec)
            )
        }

    suspend fun writeCalibration(
        baseUrl: String,
        phone: String,
        audioOffset: Int,
        videoOffset: Int
    ): ActionResult = withContext(Dispatchers.IO) {
        postJson(
            baseUrl,
            "/calibration",
            JSONObject()
                .put("phone", phone.trim())
                .put("audio_offset", audioOffset)
                .put("video_offset", videoOffset)
        )
    }

    suspend fun getPcStatus(baseUrl: String): PcStatus = withContext(Dispatchers.IO) {
        if (!isConfiguredUrl(baseUrl)) return@withContext PcStatus(online = false, error = "Not configured")
        try {
            val req = Request.Builder()
                .url("${cleanBase(baseUrl)}/pc/status")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext PcStatus(online = false, error = "HTTP ${resp.code}")
                }
                parsePcStatus(JSONObject(body))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PcStatus(online = false, error = e.message ?: "PC unreachable")
        }
    }

    suspend fun startPc(baseUrl: String): ActionResult = withContext(Dispatchers.IO) {
        postJson(baseUrl, "/pc/start", JSONObject(), parsePcStatusObj = true)
    }

    suspend fun stopPc(baseUrl: String): ActionResult = withContext(Dispatchers.IO) {
        postJson(baseUrl, "/pc/stop", JSONObject().put("stop_wiitarthing", false), parsePcStatusObj = true)
    }

    suspend fun restartPc(baseUrl: String): ActionResult = withContext(Dispatchers.IO) {
        postJson(baseUrl, "/pc/restart", JSONObject(), parsePcStatusObj = true)
    }

    suspend fun updatePcDaemon(baseUrl: String): ActionResult = withContext(Dispatchers.IO) {
        postJson(baseUrl, "/pc/self-update", JSONObject())
    }

    suspend fun openPcControls(baseUrl: String): ActionResult = withContext(Dispatchers.IO) {
        postJson(baseUrl, "/pc/open-controls", JSONObject().put("delay_sec", 0.5))
    }

    suspend fun writePcCalibration(
        baseUrl: String,
        audioOffset: Int,
        videoOffset: Int
    ): ActionResult = withContext(Dispatchers.IO) {
        postJson(
            baseUrl,
            "/pc/calibration",
            JSONObject()
                .put("audio_offset", audioOffset)
                .put("video_offset", videoOffset)
        )
    }

    suspend fun getSyncManifest(baseUrl: String, phone: String? = null): SyncManifest = withContext(Dispatchers.IO) {
        if (!isConfiguredUrl(baseUrl)) return@withContext SyncManifest(online = false, error = "Not configured")
        try {
            val suffix = if (!phone.isNullOrBlank()) {
                "?phone=${URLEncoder.encode(phone.trim(), "UTF-8")}"
            } else ""
            val req = Request.Builder()
                .url("${cleanBase(baseUrl)}/sync/manifest$suffix")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext SyncManifest(online = false, error = "HTTP ${resp.code}")
                }
                val obj = JSONObject(body)
                val phoneObj = obj.optJSONObject("phone")
                val phoneSongs = if (phoneObj != null && !phoneObj.isNull("song_count")) {
                    phoneObj.optInt("song_count")
                } else null
                SyncManifest(
                    online = obj.optBoolean("ok", true),
                    hostname = obj.optString("hostname", ""),
                    scoreMtime = obj.optDouble("score_mtime", 0.0),
                    newestMtime = obj.optDouble("newest_mtime", 0.0),
                    fileCount = obj.optInt("file_count", 0),
                    songCount = obj.optInt("song_count", 0),
                    phoneSongCount = phoneSongs
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncManifest(online = false, error = e.message ?: "Offline")
        }
    }

    private fun downloadBundle(baseUrl: String): ByteArray? {
        return try {
            val req = Request.Builder()
                .url("${cleanBase(baseUrl)}/sync/bundle")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.bytes()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun uploadBundle(baseUrl: String, bundle: ByteArray): Pair<Boolean, String> {
        return try {
            val req = Request.Builder()
                .url("${cleanBase(baseUrl)}/sync/apply-bundle")
                .post(bundle.toRequestBody(zipMediaType))
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val obj = runCatching { JSONObject(body) }.getOrNull()
                val ok = resp.isSuccessful && (obj?.optBoolean("ok", true) ?: true)
                val msg = obj?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: obj?.optString("error")?.takeIf { it.isNotBlank() }
                    ?: if (ok) "Applied" else "HTTP ${resp.code}"
                Pair(ok, msg)
            }
        } catch (e: Exception) {
            Pair(false, e.message ?: "Upload failed")
        }
    }

    suspend fun autoConnectAdb(baseUrl: String, phoneAddr: String): Pair<ActionResult, String?> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().put("phone", phoneAddr.trim()).toString()
            val req = Request.Builder()
                .url("${cleanBase(baseUrl)}/adb/auto-connect")
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val obj = runCatching { JSONObject(body) }.getOrNull()
                val connected = obj?.optBoolean("adb_connected", false) ?: false
                val target = obj?.optString("adb_target", "")?.ifBlank { null }
                val msg = obj?.optString("message", "")?.ifBlank { null }
                    ?: if (connected) "Phone ADB connected" else "No paired phone found"
                Pair(ActionResult(connected, msg), target)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Pair(ActionResult(false, e.message ?: "Auto-connect failed"), null)
        }
    }

    suspend fun pairWirelessAdb(
        baseUrl: String,
        ipPort: String,
        code: String,
        connectPort: String = "",
    ): Pair<ActionResult, String?> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject()
                .put("ip", ipPort.trim())
                .put("code", code.trim())
                .put("connect_port", connectPort.trim())
                .toString()
            val req = Request.Builder()
                .url("${cleanBase(baseUrl)}/adb/pair")
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val obj = runCatching { JSONObject(body) }.getOrNull()
                val ok = resp.isSuccessful && (obj?.optBoolean("ok", false) ?: false)
                val connected = obj?.optBoolean("adb_connected", false) ?: false
                val target = obj?.optString("adb_target", "")?.ifBlank { null }
                val msg = obj?.optString("message", "")?.ifBlank { null }
                    ?: if (ok) "Paired!" else "Pairing failed"
                Pair(ActionResult(ok && connected || ok, msg), target)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Pair(ActionResult(false, e.message ?: "Pairing request failed"), null)
        }
    }

    suspend fun exchangePairTicket(baseUrl: String, ticket: String): Pair<Boolean, String?> = withContext(Dispatchers.IO) {
        if (!isConfiguredUrl(baseUrl) || ticket.isBlank()) return@withContext false to null
        try {
            val payload = JSONObject().put("ticket", ticket.trim()).toString()
            val req = Request.Builder()
                .url("${cleanBase(baseUrl)}/api/pair-exchange")
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext false to null
                val obj = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
                    ?: return@withContext false to null
                if (!obj.optBoolean("ok", false)) return@withContext false to null
                val tok = obj.optString("token", "").trim()
                if (tok.isBlank()) true to "" else true to tok
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false to null
        }
    }

    suspend fun smartSyncAll(
        desktopUrl: String,
        msiUrl: String,
        phoneAddr: String
    ): ActionResult = withContext(Dispatchers.IO) {
        val dMan = getSyncManifest(desktopUrl)
        val mMan = getSyncManifest(msiUrl)

        if (!dMan.online && !mMan.online) {
            return@withContext ActionResult(false, "Both Desktop and MSI are offline — cannot sync.")
        }

        val notes = mutableListOf<String>()
        var allOk = true

        if (dMan.online && mMan.online) {
            val msiTime = maxOf(mMan.scoreMtime, mMan.newestMtime)
            val desktopTime = maxOf(dMan.scoreMtime, dMan.newestMtime)
            val msiNewer = msiTime > desktopTime + 1.0
            val srcUrl = if (msiNewer) msiUrl else desktopUrl
            val dstUrl = if (msiNewer) desktopUrl else msiUrl
            val dirLabel = if (msiNewer) "MSI -> Desktop" else "Desktop -> MSI"
            val bundle = downloadBundle(srcUrl)
            if (bundle != null && bundle.isNotEmpty()) {
                val (ok, msg) = uploadBundle(dstUrl, bundle)
                if (!ok) allOk = false
                notes.add("$dirLabel: $msg")
            } else {
                allOk = false
                notes.add("$dirLabel: failed to read bundle")
            }
        } else if (dMan.online) {
            if (isConfiguredUrl(msiUrl)) allOk = false
            notes.add("MSI offline (skipped)")
        } else {
            if (isConfiguredUrl(desktopUrl)) allOk = false
            notes.add("Desktop offline (skipped)")
        }

        val phoneHostUrl = when {
            dMan.online -> desktopUrl
            mMan.online -> msiUrl
            else -> null
        }
        if (phoneHostUrl != null && phoneAddr.isNotBlank()) {
            val phoneRes = postJson(
                phoneHostUrl,
                "/sync/push-peer",
                JSONObject()
                    .put("push_phone", true)
                    .put("phone", phoneAddr.trim())
            )
            if (!phoneRes.ok) allOk = false
            notes.add("Phone: ${phoneRes.message}")
        }

        // Smart union sync for ALL missing songs (Suno Originals + custom packs)
        if (phoneHostUrl != null) {
            val peerUrl = if (dMan.online && mMan.online) msiUrl else ""
            val startRes = try {
                val payload = JSONObject()
                    .put("peer_url", peerUrl)
                    .put("push_phone", phoneAddr.isNotBlank())
                    .put("phone", phoneAddr.trim())
                    .toString()
                val req = Request.Builder()
                    .url("${cleanBase(phoneHostUrl)}/sync/songs-diff")
                    .post(payload.toRequestBody(jsonMediaType))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else JSONObject(resp.body?.string().orEmpty()).optString("job_id", "").ifBlank { null }
                }
            } catch (_: Exception) {
                null
            }
            if (startRes != null) {
                var finalMsg: String? = null
                for (attempt in 0 until 120) {
                    kotlinx.coroutines.delay(1000L)
                    val poll = try {
                        val req = Request.Builder()
                            .url("${cleanBase(phoneHostUrl)}/sync/songs-job/$startRes")
                            .get()
                            .build()
                        client.newCall(req).execute().use { r ->
                            if (!r.isSuccessful) null else JSONObject(r.body?.string().orEmpty())
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (poll != null) {
                        val st = poll.optString("status")
                        if (st == "done") {
                            finalMsg = poll.optString("message", "All songs in sync")
                            if (!poll.optBoolean("ok", true) || poll.optBoolean("partial", false)) allOk = false
                            break
                        }
                        if (st == "error") {
                            finalMsg = "Songs err: ${poll.optString("message")}"
                            allOk = false
                            break
                        }
                    }
                }
                if (finalMsg != null) {
                    notes.add("Songs: $finalMsg")
                } else {
                    allOk = false
                    notes.add("Songs: timed out waiting for sync job")
                }
            } else {
                allOk = false
                notes.add("Songs: failed to start song diff job")
            }
        }

        ActionResult(allOk, notes.joinToString(" • "))
    }

    private fun postJson(
        baseUrl: String,
        path: String,
        payload: JSONObject,
        parsePhoneStatus: Boolean = false,
        parsePcStatusObj: Boolean = false
    ): ActionResult {
        return try {
            val req = Request.Builder()
                .url("${cleanBase(baseUrl)}$path")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val obj = runCatching { JSONObject(body) }.getOrNull()
                val ok = resp.isSuccessful && (obj?.optBoolean("ok", true) ?: true)
                val msg = obj?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: obj?.optString("error")?.takeIf { it.isNotBlank() }
                    ?: if (ok) "Done" else "HTTP ${resp.code}"
                val status = if (parsePhoneStatus && obj != null) parseStatus(obj) else null
                val pcStatus = if (parsePcStatusObj && obj != null) parsePcStatus(obj) else null
                ActionResult(ok = ok, message = msg, status = status, pcStatus = pcStatus)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ActionResult(ok = false, message = e.message ?: "Request failed")
        }
    }
}
