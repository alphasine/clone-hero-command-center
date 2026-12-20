package com.magno.chbridge

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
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
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** A file or link shared into the app via Android's Share sheet. */
data class SharedSuno(val uri: Uri? = null, val text: String? = null, val name: String? = null)

object ShareInbox {
    var pending by mutableStateOf<SharedSuno?>(null)
}

data class SunoSongRow(val folder: String, val name: String, val artist: String, val lengthMs: Long)

class SunoApi {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .build()

    /** Turn the bridge URL (port 18770) into the Suno2CH URL (port 18771) on the same PC. */
    fun sunoBase(bridgeUrl: String): String {
        val b = bridgeUrl.trim().trimEnd('/')
        return if (b.endsWith("/suno")) b else "$b/suno"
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

    suspend fun listSongs(base: String): List<SunoSongRow> = withContext(Dispatchers.IO) {
        try {
            client.newCall(Request.Builder().url("$base/api/songs").build()).execute().use { r ->
                val arr = JSONObject(r.body?.string().orEmpty()).optJSONArray("songs") ?: return@withContext emptyList()
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    SunoSongRow(o.optString("folder"), o.optString("name"), o.optString("artist"), o.optLong("song_length_ms"))
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    suspend fun deleteSong(base: String, folder: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val url = "$base/api/songs/" + URLEncoder.encode(folder, "UTF-8").replace("+", "%20")
            client.newCall(Request.Builder().url(url).delete().build()).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            false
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
        density: String,
    ): String = withContext(Dispatchers.IO) {
        val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
        if (fileUri != null) {
            val mime = context.contentResolver.getType(fileUri) ?: "audio/mpeg"
            val body = object : RequestBody() {
                override fun contentType() = mime.toMediaType()
                // Known length => OkHttp sends Content-Length instead of chunked transfer.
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
        mb.addFormDataPart("density", density)
        client.newCall(Request.Builder().url("$base/api/chart").post(mb.build()).build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = runCatching { JSONObject(txt).optString("detail") }.getOrNull()
                throw IllegalStateException(detail?.ifBlank { null } ?: "Upload failed (HTTP ${r.code})")
            }
            JSONObject(txt).getString("job_id")
        }
    }

    /** returns status, pct, message, sync badges text (may be empty) */
    suspend fun job(base: String, id: String): JobState = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url("$base/api/jobs/$id").build()).execute().use { r ->
            val j = JSONObject(r.body?.string().orEmpty())
            JobState(j.optString("status"), j.optInt("pct"), j.optString("message"), syncText(j.optJSONObject("sync")))
        }
    }

    suspend fun syncAll(base: String, folder: String): String = withContext(Dispatchers.IO) {
        val url = "$base/api/songs/" + URLEncoder.encode(folder, "UTF-8").replace("+", "%20") + "/sync"
        client.newCall(Request.Builder().url(url).post(ByteArray(0).toRequestBody(null)).build()).execute().use { r ->
            val j = JSONObject(r.body?.string().orEmpty())
            syncText(j.optJSONObject("sync")).ifBlank { "Sync failed (HTTP ${r.code})" }
        }
    }
}

data class JobState(val status: String, val pct: Int, val message: String, val sync: String)

fun syncText(sync: JSONObject?): String {
    if (sync == null) return ""
    fun badge(key: String, label: String): String {
        val v = sync.optString(key, "")
        val mark = when {
            v == "ok" || v == "local" -> "✓"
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
    // Converter target: MSI (RTX 3060) by default, toggle to Desktop. Songs sync to all devices either way.
    var useDesktop by remember { mutableStateOf(false) }
    val pcLabel = if (useDesktop) "Desktop" else "MSI"
    val bridgeUrl = if (useDesktop) desktopBridgeUrl else msiBridgeUrl
    val base = remember(bridgeUrl) { api.sunoBase(bridgeUrl) }
    var syncBadges by remember { mutableStateOf("") }

    var fileUri by remember { mutableStateOf<Uri?>(null) }
    var fileName by remember { mutableStateOf<String?>(null) }
    var sunoUrl by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var artist by remember { mutableStateOf("") }
    val density = "auto"
    var running by remember { mutableStateOf(false) }
    var pct by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var serverInfo by remember { mutableStateOf("Checking $pcLabel...") }
    var serverOk by remember { mutableStateOf(false) }
    var songs by remember { mutableStateOf<List<SunoSongRow>>(emptyList()) }
    var pendingDelete by remember { mutableStateOf<SunoSongRow?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            fileUri = uri
            fileName = queryDisplayName(context, uri) ?: "Selected audio"
        }
    }

    // Incoming Share → Clone Hero Bridge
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
            Text("Finished songs are copied to Desktop, MSI and your phone automatically.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

            Button(
                onClick = { picker.launch(arrayOf("audio/*")) },
                modifier = Modifier.fillMaxWidth().height(58.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(
                    if (fileName == null) "Pick Suno Audio (MP3/WAV)" else "✓ $fileName",
                    fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis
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

            Text(
                "Auto difficulty · Fretformer 3 (Easy → Expert)",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 2.dp)
            )

            Button(
                enabled = !running && (fileUri != null || sunoUrl.isNotBlank()),
                onClick = {
                    running = true
                    isError = false
                    pct = 3
                    syncBadges = ""
                    status = "Uploading to $pcLabel..."
                    scope.launch {
                        try {
                            val id = api.submit(base, context, fileUri, fileName, sunoUrl, title, artist, density)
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
                                if (st == "done") { pct = 100; isError = false; fileUri = null; fileName = null; syncBadges = js.sync; break }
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
                modifier = Modifier.fillMaxWidth().height(62.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7C5CFF), contentColor = Color.White)
            ) {
                Text(if (running) "Converting..." else "Convert & Add to Clone Hero", fontSize = 17.sp, fontWeight = FontWeight.Bold)
            }

            if (status != null) {
                LinearProgressIndicator(
                    progress = { (pct.coerceIn(0, 100)) / 100f },
                    modifier = Modifier.fillMaxWidth().height(10.dp)
                )
                Text(status ?: "", fontSize = 13.sp, color = if (isError) Color(0xFFFCA5A5) else Color(0xFF86EFAC))
                if (syncBadges.isNotBlank()) {
                    Text(syncBadges, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
                if (!running && !isError && pct == 100) {
                    Text("Rescan songs in Clone Hero to play it.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.name, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val secs = (s.lengthMs / 1000).toInt()
                        Text("${s.artist} · ${secs / 60}:${(secs % 60).toString().padStart(2, '0')}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(enabled = !running, onClick = {
                        scope.launch {
                            status = "Syncing ${s.name} to all devices..."
                            val res = runCatching { api.syncAll(base, s.folder) }.getOrElse { "Sync failed: ${it.message}" }
                            syncBadges = res
                            status = "Sync ${s.name}: $res"
                        }
                    }) { Text("Sync All", fontSize = 12.sp) }
                    OutlinedButton(onClick = { pendingDelete = s }) { Text("Delete", color = Color(0xFFFCA5A5)) }
                }
            }
        }
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete song?") },
            text = { Text("Remove \"${target.name}\" from $pcLabel Clone Hero library?") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.launch {
                        val ok = api.deleteSong(base, target.folder)
                        if (!ok) {
                            isError = true
                            status = "Could not delete ${target.name}"
                        }
                        refresh()
                    }
                }) { Text("Delete", color = Color(0xFFEF4444)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
            }
        )
    }
}
