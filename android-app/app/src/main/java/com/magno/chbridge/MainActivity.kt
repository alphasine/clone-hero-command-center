package com.magno.chbridge

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "CloneHeroBridge"
private const val CLONE_HERO_PKG = "com.srylain.CloneHero"
private const val PREFS_NAME = "ch_bridge_prefs"

// Set your own phone adb address (e.g. <PHONE_IP>:5555) in the app Settings screen.
private const val DEFAULT_PHONE_ADDR = ""
// Set your own PC bridge URLs (e.g. http://<YOUR_PC_IP>:18770) in the app Settings screen.
private const val DEFAULT_DESKTOP_URL = "http://<YOUR_PC_IP>:18770"
private const val DEFAULT_MSI_URL = "http://<YOUR_GAMING_LAPTOP_IP>:18770"

private fun isConfiguredBridgeUrl(raw: String): Boolean {
    val u = raw.trim()
    return u.isNotBlank() && !u.contains("<YOUR_")
}

private fun normalizeBridgeUrl(raw: String): String {
    val t = raw.trim().trimEnd('/')
    if (t.isBlank() || t.contains("<YOUR_")) return t
    val withScheme = if (t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)) t else "http://$t"
    val afterScheme = withScheme.substringAfter("://")
    val hostPart = afterScheme.substringBefore("/")
    val pathPart = if (afterScheme.contains("/")) "/" + afterScheme.substringAfter("/") else ""
    val hasPort = hostPart.contains(":")
    val finalHost = if (hasPort) hostPart else "$hostPart:18770"
    val scheme = withScheme.substringBefore("://").lowercase()
    return "$scheme://$finalHost$pathPart"
}

enum class TargetDevice(val key: String, val label: String, val shortLabel: String) {
    PHONE("phone", "Phone", "Phone"),
    DESKTOP("desktop", "Desktop (HDMI)", "Desktop"),
    MSI("msi", "MSI (HDMI)", "MSI")
}

enum class CalibrationPreset(val key: String, val phoneLabel: String, val pcLabel: String, val defaultAudio: Int, val defaultVideo: Int) {
    SCREEN("phone", "Phone Screen", "Laptop Screen", -7, 0),
    TV("tv", "Living Room TV", "Living Room TV", 40, 40),
    CUSTOM("custom", "Custom", "Custom", 0, 0)
}


data class PairRequest(
    val host: String,
    val port: Int,
    val name: String?,
    val target: String? = null
)

object PairInbox {
    var pending by mutableStateOf<PairRequest?>(null)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val darkScheme = darkColorScheme(
            primary = Color(0xFF22C55E),
            onPrimary = Color(0xFF071A0E),
            secondary = Color(0xFF38BDF8),
            onSecondary = Color(0xFF071824),
            tertiary = Color(0xFFF59E0B),
            background = Color(0xFF0F1117),
            surface = Color(0xFF181C26),
            surfaceVariant = Color(0xFF232836),
            onBackground = Color(0xFFF1F5F9),
            onSurface = Color(0xFFF1F5F9),
            onSurfaceVariant = Color(0xFF94A3B8),
            error = Color(0xFFEF4444)
        )
        handleIncomingIntent(intent)
        setContent {
            MaterialTheme(colorScheme = darkScheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    CloneHeroBridgeScreen()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        handlePairIntent(intent)
        handleShareIntent(intent)
    }

    private fun handlePairIntent(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        if (!uri.scheme.equals("chbridge", ignoreCase = true) || !uri.host.equals("pair", ignoreCase = true)) return
        val host = uri.getQueryParameter("host")?.trim().orEmpty()
        if (host.isBlank()) return
        val port = uri.getQueryParameter("port")?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 18770
        val name = uri.getQueryParameter("name")?.trim()?.ifBlank { null }
        val target = uri.getQueryParameter("target")?.trim()?.lowercase()?.ifBlank { null }
        val url = "http://$host:$port"
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val useMsi = target == "msi" || (target == null && name?.contains("msi", ignoreCase = true) == true)
        prefs.edit()
            .putString(if (useMsi) "msi_url" else "pc_url", url)
            .putString("target_device", if (useMsi) TargetDevice.MSI.key else TargetDevice.DESKTOP.key)
            .apply()
        PairInbox.pending = PairRequest(host = host, port = port, name = name, target = if (useMsi) "msi" else "desktop")
        Log.i(TAG, "Deep-link pair request: $url (name=" + (name ?: "PC") + ", target=" + (if (useMsi) "msi" else "desktop") + ")")
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_SEND) return
        val uri: android.net.Uri? = if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        if (uri != null || !text.isNullOrBlank()) {
            ShareInbox.pending = SharedSuno(uri, text, uri?.let { queryDisplayName(this, it) })
        }
    }
}

@Composable
fun CloneHeroBridgeScreen() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    val api = remember { BridgeApi() }
    val scope = rememberCoroutineScope()

    var selectedDevice by remember {
        val savedKey = prefs.getString("target_device", TargetDevice.PHONE.key)
        mutableStateOf(TargetDevice.entries.firstOrNull { it.key == savedKey } ?: TargetDevice.PHONE)
    }

    var phoneAddr by remember { mutableStateOf(prefs.getString("phone_addr", DEFAULT_PHONE_ADDR) ?: DEFAULT_PHONE_ADDR) }
    var desktopUrl by remember { mutableStateOf(prefs.getString("pc_url", DEFAULT_DESKTOP_URL) ?: DEFAULT_DESKTOP_URL) }
    var msiUrl by remember { mutableStateOf(prefs.getString("msi_url", DEFAULT_MSI_URL) ?: DEFAULT_MSI_URL) }

    var phoneStatus by remember { mutableStateOf(BridgeStatus()) }
    var desktopStatus by remember { mutableStateOf(PcStatus()) }
    var msiStatus by remember { mutableStateOf(PcStatus()) }

    var busy by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    var bannerText by remember { mutableStateOf<String?>(null) }
    var bannerIsError by remember { mutableStateOf(false) }

    var selectedPreset by remember { mutableStateOf(CalibrationPreset.SCREEN) }
    var audioInput by remember { mutableStateOf("-7") }
    var videoInput by remember { mutableStateOf("0") }
    var settingsExpanded by remember { mutableStateOf(false) }
    var sunoSection by remember { mutableStateOf(false) }
    val sharedPending = ShareInbox.pending
    LaunchedEffect(sharedPending) {
        if (sharedPending != null) {
            sunoSection = true
            if (selectedDevice == TargetDevice.PHONE) selectedDevice = TargetDevice.DESKTOP
        }
    }

    fun activePcUrl(dev: TargetDevice): String = when (dev) {
        TargetDevice.MSI -> msiUrl
        else -> desktopUrl
    }

    fun presetPrefKey(dev: TargetDevice, preset: CalibrationPreset, axis: String): String {
        return if (dev == TargetDevice.PHONE) {
            "preset_${preset.key}_$axis"
        } else {
            "preset_${dev.key}_${preset.key}_$axis"
        }
    }

    fun loadPresetInputs(dev: TargetDevice, preset: CalibrationPreset) {
        selectedPreset = preset
        val defaultA = if (dev == TargetDevice.PHONE) preset.defaultAudio else if (preset == CalibrationPreset.SCREEN) 0 else preset.defaultAudio
        val defaultV = if (dev == TargetDevice.PHONE) preset.defaultVideo else if (preset == CalibrationPreset.SCREEN) 0 else preset.defaultVideo
        audioInput = prefs.getInt(presetPrefKey(dev, preset, "audio"), defaultA).toString()
        videoInput = prefs.getInt(presetPrefKey(dev, preset, "video"), defaultV).toString()
    }

    LaunchedEffect(selectedDevice) {
        prefs.edit().putString("target_device", selectedDevice.key).apply()
        loadPresetInputs(selectedDevice, CalibrationPreset.SCREEN)
    }

    fun showBanner(msg: String, isError: Boolean = false) {
        bannerText = msg
        bannerIsError = isError
    }

    fun launchPhoneCloneHero(): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(CLONE_HERO_PKG)
        return if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } else {
            showBanner("Clone Hero ($CLONE_HERO_PKG) not found on this phone.", isError = true)
            false
        }
    }

    suspend fun refreshAllStatuses() {
        coroutineScope {
            val dPhone = async { api.getStatus(desktopUrl, phoneAddr) }
            val dDesktop = async { api.getPcStatus(desktopUrl) }
            val dMsi = async { api.getPcStatus(msiUrl) }
            phoneStatus = dPhone.await()
            desktopStatus = dDesktop.await()
            msiStatus = dMsi.await()
            Log.i(
                TAG,
                "Status: desktop=${desktopStatus.online}(songs=${desktopStatus.songCount},ch=${desktopStatus.cloneHeroRunning}) " +
                    "msi=${msiStatus.online}(songs=${msiStatus.songCount}) phoneAdb=${phoneStatus.adbConnected}"
            )
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, desktopUrl, msiUrl, phoneAddr) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                refreshAllStatuses()
                delay(3500L)
            }
        }
    }

    val pairPending = PairInbox.pending
    LaunchedEffect(pairPending) {
        val req = pairPending ?: return@LaunchedEffect
        val newUrl = "http://" + req.host + ":" + req.port
        val useMsi = req.target == "msi"
        if (useMsi) {
            msiUrl = newUrl
            prefs.edit().putString("msi_url", newUrl).putString("target_device", TargetDevice.MSI.key).apply()
            selectedDevice = TargetDevice.MSI
        } else {
            desktopUrl = newUrl
            prefs.edit().putString("pc_url", newUrl).putString("target_device", TargetDevice.DESKTOP.key).apply()
            selectedDevice = TargetDevice.DESKTOP
        }
        val label = req.name ?: req.host
        val msg = "Paired with " + label + " (" + req.host + ":" + req.port + ")"
        showBanner(msg, isError = false)
        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        PairInbox.pending = null
        refreshAllStatuses()
    }

    val currentPcStatus = when (selectedDevice) {
        TargetDevice.DESKTOP -> desktopStatus
        TargetDevice.MSI -> msiStatus
        TargetDevice.PHONE -> desktopStatus
    }
    val isCurrentOnline = when (selectedDevice) {
        TargetDevice.PHONE -> phoneStatus.online
        TargetDevice.DESKTOP -> desktopStatus.online
        TargetDevice.MSI -> msiStatus.online
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Clone Hero Remote",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "3-Device Guitar, HDMI & Sync Hub · v2.6.1",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedButton(
                onClick = {
                    scope.launch {
                        refreshAllStatuses()
                        showBanner(
                            if (isCurrentOnline) "${selectedDevice.shortLabel} status refreshed" else "${selectedDevice.shortLabel} offline",
                            !isCurrentOnline
                        )
                    }
                },
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text("Refresh", fontSize = 13.sp)
            }
        }

        // Target Device Switcher (3 Segmented Pills)
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TargetDevice.entries.forEach { dev ->
                    val selected = dev == selectedDevice
                    val dotOnline = when (dev) {
                        TargetDevice.PHONE -> phoneStatus.online
                        TargetDevice.DESKTOP -> desktopStatus.online
                        TargetDevice.MSI -> msiStatus.online
                    }
                    Surface(
                        color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { selectedDevice = dev }
                    ) {
                        Row(
                            modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            selected && dotOnline -> Color(0xFF071A0E)
                                            selected -> Color(0xFF7F1D1D)
                                            dotOnline -> Color(0xFF22C55E)
                                            else -> Color(0xFF64748B)
                                        }
                                    )
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = dev.shortLabel,
                                fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // Section tabs: Bridge | Suno → CH
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(false to "Bridge", true to "Suno → CH").forEach { (isSuno, label) ->
                    val selected = sunoSection == isSuno
                    Surface(
                        color = if (selected) MaterialTheme.colorScheme.secondary else Color.Transparent,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { sunoSection = isSuno }
                    ) {
                        Box(Modifier.padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = label,
                                fontSize = 15.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) MaterialTheme.colorScheme.onSecondary else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }

        if (sunoSection) {
            SunoChSection(desktopBridgeUrl = desktopUrl, msiBridgeUrl = msiUrl)
        } else {

        // Quick Connect Setup card (shown on brand-new phones before pairing any PC)
        if (!sunoSection && !isConfiguredBridgeUrl(desktopUrl) && !isConfiguredBridgeUrl(msiUrl)) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF14212B)),
                border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.55f)),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "QUICK CONNECT SETUP",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp,
                        color = Color(0xFF38BDF8)
                    )
                    Text(
                        text = "Open http://localhost:18770/pair on your PC and scan the QR code to connect automatically — or enter your PC IP below.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Button(
                        onClick = { settingsExpanded = true },
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF38BDF8),
                            contentColor = Color(0xFF071824)
                        ),
                        modifier = Modifier.fillMaxWidth().height(42.dp)
                    ) {
                        Text("Enter PC IP Manually", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    }
                }
            }
        }

        // Feedback Banner (slim dismissible pill for routine refreshes)
        bannerText?.let { msg ->
            val isRoutine = !bannerIsError && msg.endsWith("status refreshed")
            Surface(
                color = if (bannerIsError) Color(0xFF3B1518) else Color(0xFF132A1E),
                border = BorderStroke(
                    1.dp,
                    if (bannerIsError) Color(0xFFEF4444) else Color(0xFF22C55E).copy(alpha = if (isRoutine) 0.55f else 1f)
                ),
                shape = RoundedCornerShape(if (isRoutine) 20.dp else 12.dp),
                onClick = { bannerText = null },
                modifier = if (isRoutine) Modifier.wrapContentWidth() else Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = if (isRoutine) 6.dp else 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = msg,
                        color = Color.White,
                        fontSize = if (isRoutine) 12.sp else 13.sp,
                        maxLines = if (isRoutine) 1 else 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "×",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // Live Status Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "${selectedDevice.label.uppercase()} STATUS",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (selectedDevice == TargetDevice.PHONE) {
                    StatusRow(
                        label = "PC Bridge (Desktop)",
                        value = if (phoneStatus.online) "Online" else "Offline (${phoneStatus.error ?: "unreachable"})",
                        dotColor = if (phoneStatus.online) Color(0xFF22C55E) else Color(0xFFEF4444)
                    )
                    StatusRow(
                        label = "Connected Guitars",
                        value = when {
                            !phoneStatus.online -> "—"
                            phoneStatus.xinputCount == 1 -> "1 Guitar Ready"
                            phoneStatus.xinputCount > 1 -> "${phoneStatus.xinputCount} Guitars Ready"
                            phoneStatus.wiitarthingRunning -> "0 (WiitarThing open)"
                            else -> "0 (WiitarThing stopped)"
                        },
                        dotColor = when {
                            !phoneStatus.online -> Color(0xFF64748B)
                            phoneStatus.xinputCount > 0 -> Color(0xFF22C55E)
                            else -> Color(0xFFF59E0B)
                        }
                    )
                    StatusRow(
                        label = "Phone Bridge (scrcpy)",
                        value = when {
                            !phoneStatus.online -> "—"
                            phoneStatus.scrcpyRunning && phoneStatus.adbConnected -> "Active"
                            phoneStatus.scrcpyRunning -> "Running (ADB reconnecting)"
                            phoneStatus.adbConnected -> "Standby (ADB ready)"
                            else -> "Disconnected"
                        },
                        dotColor = when {
                            !phoneStatus.online -> Color(0xFF64748B)
                            phoneStatus.scrcpyRunning && phoneStatus.adbConnected -> Color(0xFF22C55E)
                            phoneStatus.adbConnected -> Color(0xFF38BDF8)
                            else -> Color(0xFFF59E0B)
                        }
                    )
                    StatusRow(
                        label = "Phone Calibration",
                        value = if (phoneStatus.audioOffset != null && phoneStatus.videoOffset != null) {
                            "Audio ${phoneStatus.audioOffset}ms / Video ${phoneStatus.videoOffset}ms"
                        } else "Not read yet",
                        dotColor = if (phoneStatus.audioOffset != null) Color(0xFF38BDF8) else Color(0xFF64748B)
                    )
                } else {
                    val pc = currentPcStatus
                    StatusRow(
                        label = "${selectedDevice.shortLabel} Daemon",
                        value = if (pc.online) "Online (${pc.hostname.ifBlank { selectedDevice.shortLabel }})" else "Offline (${pc.error ?: "unreachable"})",
                        dotColor = if (pc.online) Color(0xFF22C55E) else Color(0xFFEF4444)
                    )
                    StatusRow(
                        label = "Wii Guitars",
                        value = when {
                            !pc.online -> "—"
                            pc.xinputCount == 1 -> "1 Guitar Ready"
                            pc.xinputCount > 1 -> "${pc.xinputCount} Guitars Ready"
                            pc.wiitarthingRunning -> "0 (WiitarThing open)"
                            else -> "0 (WiitarThing stopped)"
                        },
                        dotColor = when {
                            !pc.online -> Color(0xFF64748B)
                            pc.xinputCount > 0 -> Color(0xFF22C55E)
                            else -> Color(0xFFF59E0B)
                        }
                    )
                    StatusRow(
                        label = "Clone Hero (HDMI)",
                        value = when {
                            !pc.online -> "—"
                            pc.cloneHeroRunning -> "Running (Zero-Lag Native)"
                            else -> "Stopped"
                        },
                        dotColor = when {
                            !pc.online -> Color(0xFF64748B)
                            pc.cloneHeroRunning -> Color(0xFF22C55E)
                            else -> Color(0xFF38BDF8)
                        }
                    )
                    StatusRow(
                        label = "Song Library",
                        value = if (pc.online) "${pc.songCount} songs" else "—",
                        dotColor = if (pc.online && pc.songCount > 0) Color(0xFF22C55E) else Color(0xFF64748B)
                    )
                    StatusRow(
                        label = "${selectedDevice.shortLabel} Calibration",
                        value = if (pc.audioOffset != null && pc.videoOffset != null) {
                            "Audio ${pc.audioOffset}ms / Video ${pc.videoOffset}ms"
                        } else "—",
                        dotColor = if (pc.online) Color(0xFF38BDF8) else Color(0xFF64748B)
                    )
                }
            }
        }

        // Primary Actions
        Button(
            onClick = {
                scope.launch {
                    busy = true
                    if (selectedDevice == TargetDevice.PHONE) {
                        val res = api.startBridge(desktopUrl, phoneAddr)
                        res.status?.let { phoneStatus = it }
                        showBanner(res.message, !res.ok)
                        if (res.ok) launchPhoneCloneHero()
                    } else {
                        val res = api.startPc(activePcUrl(selectedDevice))
                        res.pcStatus?.let {
                            if (selectedDevice == TargetDevice.DESKTOP) desktopStatus = it else msiStatus = it
                        }
                        showBanner(res.message, !res.ok)
                    }
                    busy = false
                }
            },
            enabled = !busy,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
        ) {
            Text(
                text = when (selectedDevice) {
                    TargetDevice.PHONE -> "Connect & Play on Phone"
                    TargetDevice.DESKTOP -> "Connect & Play on Desktop (HDMI)"
                    TargetDevice.MSI -> "Connect & Play on MSI (HDMI)"
                },
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = {
                    scope.launch {
                        busy = true
                        if (selectedDevice == TargetDevice.PHONE) {
                            val res = api.openControls(desktopUrl, phoneAddr, 3.0)
                            showBanner(res.message, !res.ok)
                            if (res.ok) launchPhoneCloneHero()
                        } else {
                            val res = api.openPcControls(activePcUrl(selectedDevice))
                            showBanner(res.message, !res.ok)
                        }
                        busy = false
                    }
                },
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
            ) {
                Text("Open Controls", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }

            Button(
                onClick = {
                    scope.launch {
                        busy = true
                        val res = api.syncWii(activePcUrl(selectedDevice))
                        showBanner(res.message, !res.ok)
                        busy = false
                    }
                },
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.tertiary,
                    contentColor = Color(0xFF1F1300)
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
            ) {
                Text("Sync Wii Guitar", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
        }

        OutlinedButton(
            onClick = {
                scope.launch {
                    busy = true
                    if (selectedDevice == TargetDevice.PHONE) {
                        val res = api.stopBridge(desktopUrl, phoneAddr)
                        res.status?.let { phoneStatus = it }
                        showBanner(res.message, !res.ok)
                    } else {
                        val res = api.stopPc(activePcUrl(selectedDevice))
                        res.pcStatus?.let {
                            if (selectedDevice == TargetDevice.DESKTOP) desktopStatus = it else msiStatus = it
                        }
                        showBanner(res.message, !res.ok)
                    }
                    busy = false
                }
            },
            enabled = !busy,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
        ) {
            Text(
                text = if (selectedDevice == TargetDevice.PHONE) "Disconnect Phone Bridge" else "Stop Clone Hero on ${selectedDevice.shortLabel}",
                fontSize = 14.sp
            )
        }

        // Cross-Device Sync Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "CROSS-DEVICE SYNC",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "Keeps scores, profiles & setlists matching across Desktop, MSI, and Phone (never overwrites your calibration offsets).",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SyncBadge(
                        label = "Desktop",
                        detail = if (desktopStatus.online) "${desktopStatus.songCount} songs" else "Offline",
                        online = desktopStatus.online,
                        modifier = Modifier.weight(1f)
                    )
                    SyncBadge(
                        label = "MSI",
                        detail = if (msiStatus.online) "${msiStatus.songCount} songs" else "Offline",
                        online = msiStatus.online,
                        modifier = Modifier.weight(1f)
                    )
                    SyncBadge(
                        label = "Phone",
                        detail = if (phoneStatus.adbConnected) "ADB Ready" else "Standby",
                        online = phoneStatus.adbConnected,
                        modifier = Modifier.weight(1f)
                    )
                }
                Button(
                    onClick = {
                        scope.launch {
                            syncing = true
                            val res = api.smartSyncAll(desktopUrl, msiUrl, phoneAddr)
                            showBanner(res.message, !res.ok)
                            refreshAllStatuses()
                            syncing = false
                        }
                    },
                    enabled = !syncing && !busy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF6366F1),
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                ) {
                    Text(
                        text = if (syncing) "Syncing Devices..." else "Sync Scores, Profiles & Setlists",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                }
            }
        }

        // Calibration Presets Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "${selectedDevice.shortLabel.uppercase()} CALIBRATION PRESETS",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CalibrationPreset.entries.forEach { preset ->
                        val isSel = preset == selectedPreset
                        val presetTitle = if (selectedDevice == TargetDevice.PHONE) preset.phoneLabel else preset.pcLabel
                        FilterChip(
                            selected = isSel,
                            onClick = { loadPresetInputs(selectedDevice, preset) },
                            label = {
                                Text(
                                    text = presetTitle,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = audioInput,
                        onValueChange = { audioInput = it },
                        label = { Text("Audio (ms)", fontSize = 12.sp) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = videoInput,
                        onValueChange = { videoInput = it },
                        label = { Text("Video (ms)", fontSize = 12.sp) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }

                Button(
                    onClick = {
                        val a = audioInput.trim().toIntOrNull()
                        val v = videoInput.trim().toIntOrNull()
                        if (a == null || v == null || a !in -500..500 || v !in -500..500) {
                            showBanner("Enter integer offsets between -500 and 500 ms.", isError = true)
                            return@Button
                        }
                        prefs.edit()
                            .putInt(presetPrefKey(selectedDevice, selectedPreset, "audio"), a)
                            .putInt(presetPrefKey(selectedDevice, selectedPreset, "video"), v)
                            .apply()

                        scope.launch {
                            busy = true
                            val res = if (selectedDevice == TargetDevice.PHONE) {
                                api.writeCalibration(desktopUrl, phoneAddr, a, v)
                            } else {
                                api.writePcCalibration(activePcUrl(selectedDevice), a, v)
                            }
                            showBanner(res.message, !res.ok)
                            refreshAllStatuses()
                            busy = false
                        }
                    },
                    enabled = !busy,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                ) {
                    Text(
                        text = "Save & Apply to ${selectedDevice.shortLabel}",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                }
            }
        }

        // Collapsible Connection Settings Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { settingsExpanded = !settingsExpanded },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "CONNECTION SETTINGS",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (settingsExpanded) "Hide" else "Edit",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }

                if (settingsExpanded) {
                    OutlinedTextField(
                        value = desktopUrl,
                        onValueChange = { desktopUrl = it },
                        label = { Text("Desktop Bridge URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = msiUrl,
                        onValueChange = { msiUrl = it },
                        label = { Text("MSI Bridge URL (LAN or Tailscale)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = phoneAddr,
                        onValueChange = { phoneAddr = it },
                        label = { Text("Phone Wireless Debug (IP:Port)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                val cleanDesktop = normalizeBridgeUrl(desktopUrl)
                                val cleanMsi = normalizeBridgeUrl(msiUrl)
                                val cleanPhone = phoneAddr.trim()
                                desktopUrl = cleanDesktop
                                msiUrl = cleanMsi
                                phoneAddr = cleanPhone
                                prefs.edit()
                                    .putString("pc_url", cleanDesktop)
                                    .putString("msi_url", cleanMsi)
                                    .putString("phone_addr", cleanPhone)
                                    .apply()
                                showBanner("Connection settings saved")
                                scope.launch { refreshAllStatuses() }
                            },
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Save")
                        }
                        OutlinedButton(
                            onClick = {
                                val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                runCatching { context.startActivity(devIntent) }.onFailure {
                                    context.startActivity(
                                        Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Wireless Debug", fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}
}

@Composable
private fun SyncBadge(label: String, detail: String, online: Boolean, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (online) Color(0xFF22C55E) else Color(0xFF64748B))
                )
                Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
            }
            Text(
                text = detail,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String, dotColor: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = value,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
