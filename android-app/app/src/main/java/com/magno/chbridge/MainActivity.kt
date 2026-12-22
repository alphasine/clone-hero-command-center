package com.magno.chbridge

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.BluetoothSearching
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "CloneHeroBridge"
private const val CLONE_HERO_PKG = "com.srylain.CloneHero"
private const val PREFS_NAME = "ch_bridge_prefs"

private const val DEFAULT_PHONE_ADDR = ""
private const val DEFAULT_DESKTOP_URL = "http://<YOUR_PC_IP>:18770"
private const val DEFAULT_MSI_URL = "http://<YOUR_GAMING_LAPTOP_IP>:18770"

private fun isConfiguredBridgeUrl(raw: String): Boolean {
    val u = raw.trim()
    return u.isNotBlank() && !u.contains("<YOUR_")
}

private fun isTailscaleBridgeUrl(raw: String): Boolean {
    val m = Regex("https?://(\\d{1,3})\\.(\\d{1,3})\\.\\d{1,3}\\.\\d{1,3}").find(raw.trim()) ?: return false
    val a = m.groupValues[1].toIntOrNull() ?: return false
    val b = m.groupValues[2].toIntOrNull() ?: return false
    return a == 100 && b in 64..127
}

private fun isNetworkAvailable(context: Context): Boolean = runCatching {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching true
    val net = cm.activeNetwork ?: return@runCatching false
    val caps = cm.getNetworkCapabilities(net) ?: return@runCatching false
    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}.getOrDefault(true)

@Suppress("DEPRECATION")
private fun isVpnActive(context: Context): Boolean = runCatching {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching false
    cm.allNetworks.any { net ->
        cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }
}.getOrDefault(false)

private fun openTailscaleOrVpn(context: Context) {
    val tsIntent = context.packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
    if (tsIntent != null) {
        tsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(tsIntent)
        return
    }
    runCatching {
        context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure {
        context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

private fun openWifiSettings(context: Context) {
    runCatching {
        context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure {
        context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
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

enum class TargetDevice(val key: String, val label: String, val shortLabel: String, val icon: ImageVector) {
    PHONE("phone", "Phone", "Phone", Icons.Rounded.Smartphone),
    DESKTOP("desktop", "Desktop (HDMI)", "Desktop", Icons.Rounded.DesktopWindows),
    MSI("msi", "MSI (HDMI)", "MSI", Icons.Rounded.Laptop)
}

enum class CalibrationPreset(
    val key: String,
    val phoneLabel: String,
    val pcLabel: String,
    val icon: ImageVector,
    val defaultAudio: Int,
    val defaultVideo: Int,
) {
    SCREEN("phone", "Screen", "Laptop", Icons.Rounded.Smartphone, -7, 0),
    TV("tv", "TV", "TV", Icons.Rounded.Tv, 40, 40),
    CUSTOM("custom", "Custom", "Custom", Icons.Rounded.Tune, 0, 0)
}

data class PairRequest(
    val host: String,
    val port: Int,
    val name: String?,
    val target: String? = null,
    val ticket: String? = null,
)

object PairInbox {
    var pending by mutableStateOf<PairRequest?>(null)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BridgeAuth.init(this)
        val darkScheme = darkColorScheme(
            primary = ChColors.Green,
            onPrimary = ChColors.GreenDark,
            secondary = ChColors.Cyan,
            onSecondary = ChColors.CyanDark,
            tertiary = ChColors.Amber,
            background = ChColors.Bg,
            surface = ChColors.Surface,
            surfaceVariant = ChColors.SurfaceHigh,
            onBackground = ChColors.Text,
            onSurface = ChColors.Text,
            onSurfaceVariant = ChColors.Muted,
            error = ChColors.Red
        )
        handleIncomingIntent(intent)
        setContent {
            MaterialTheme(colorScheme = darkScheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = ChColors.Bg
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
        val ticket = uri.getQueryParameter("ticket")?.trim()?.ifBlank { null }
        val url = "http://$host:$port"
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val useMsi = target == "msi" || (target == null && name?.contains("msi", ignoreCase = true) == true)
        prefs.edit()
            .putString(if (useMsi) "msi_url" else "pc_url", url)
            .putString("target_device", if (useMsi) TargetDevice.MSI.key else TargetDevice.DESKTOP.key)
            .apply()
        PairInbox.pending = PairRequest(
            host = host,
            port = port,
            name = name,
            target = if (useMsi) "msi" else "desktop",
            ticket = ticket,
        )
        Log.i(TAG, "Deep-link pair request: $url (name=" + (name ?: "PC") + ", target=" + (if (useMsi) "msi" else "desktop") + ", hasTicket=" + (ticket != null) + ")")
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
    var bridgeTokenInput by remember { mutableStateOf(BridgeAuth.getToken()) }

    var phoneStatus by remember { mutableStateOf(BridgeStatus()) }
    var desktopStatus by remember { mutableStateOf(PcStatus()) }
    var msiStatus by remember { mutableStateOf(PcStatus()) }

    var busy by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    var updatingPcs by remember { mutableStateOf(false) }
    var syncConfirmRunningOpen by remember { mutableStateOf(false) }
    var bannerText by remember { mutableStateOf<String?>(null) }
    var bannerIsError by remember { mutableStateOf(false) }

    var selectedPreset by remember { mutableStateOf(CalibrationPreset.SCREEN) }
    var audioInput by remember { mutableStateOf("-7") }
    var videoInput by remember { mutableStateOf("0") }
    var settingsOpen by remember { mutableStateOf(false) }
    var activityOpen by remember { mutableStateOf(false) }
    var adbPairOpen by remember { mutableStateOf(false) }
    var pairIpPort by remember { mutableStateOf("") }
    var pairCode by remember { mutableStateOf("") }
    var pairBusy by remember { mutableStateOf(false) }
    var pairStatus by remember { mutableStateOf<String?>(null) }
    var pairIsError by remember { mutableStateOf(false) }
    var currentTab by remember { mutableStateOf(AppNavTab.PLAY) }
    var sunoSongCount by remember { mutableIntStateOf(0) }
    val mainScrollState = rememberScrollState()
    LaunchedEffect(currentTab) { mainScrollState.scrollTo(0) }

    val sharedPending = ShareInbox.pending
    LaunchedEffect(sharedPending) {
        if (sharedPending != null) {
            currentTab = AppNavTab.STUDIO
            if (selectedDevice == TargetDevice.PHONE) selectedDevice = TargetDevice.DESKTOP
        }
    }

    fun activePcUrl(dev: TargetDevice): String = when (dev) {
        TargetDevice.MSI -> msiUrl
        else -> desktopUrl
    }

    fun presetPrefKey(dev: TargetDevice, preset: CalibrationPreset, axis: String): String {
        return if (dev == TargetDevice.PHONE) "preset_${preset.key}_$axis" else "preset_${dev.key}_${preset.key}_$axis"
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
            showBanner("Clone Hero app not found on this phone", isError = true)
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
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, desktopUrl, msiUrl, phoneAddr) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                refreshAllStatuses()
                delay(4000L)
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
        var pairNote = "Paired with $label"
        var pairErr = false
        if (!req.ticket.isNullOrBlank()) {
            val (exOk, exToken) = api.exchangePairTicket(newUrl, req.ticket)
            if (exOk && exToken != null) {
                if (exToken.isNotBlank()) {
                    BridgeAuth.setToken(context, exToken)
                    bridgeTokenInput = exToken
                    pairNote = "Paired & authorized with $label"
                }
            } else {
                pairNote = "Paired with $label (re-open QR or enter bridge token)"
                pairErr = true
            }
        }
        showBanner(pairNote, isError = pairErr)
        Toast.makeText(context, pairNote, Toast.LENGTH_LONG).show()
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
    val onlineCount = listOf(phoneStatus.online, desktopStatus.online, msiStatus.online).count { it }
    val networkUp = isNetworkAvailable(context)
    val vpnUp = isVpnActive(context)
    val needsTailscale = (!desktopStatus.online && isTailscaleBridgeUrl(desktopUrl) && !vpnUp) ||
        (!msiStatus.online && isTailscaleBridgeUrl(msiUrl) && !vpnUp)

    fun smartFixBridge(label: String, url: String) {
        if (!isConfiguredBridgeUrl(url)) {
            settingsOpen = true
            return
        }
        if (!isNetworkAvailable(context)) {
            showBanner("Phone offline — turn on Wi-Fi", isError = true)
            openWifiSettings(context)
            return
        }
        if (isTailscaleBridgeUrl(url) && !isVpnActive(context)) {
            showBanner("Tailscale VPN is off — opening Tailscale", isError = true)
            openTailscaleOrVpn(context)
            return
        }
        scope.launch {
            showBanner("Checking $label...")
            refreshAllStatuses()
            val okNow = when (label) {
                "Desktop" -> desktopStatus.online
                "MSI" -> msiStatus.online
                else -> phoneStatus.online
            }
            if (okNow) {
                showBanner("$label connected!")
            } else {
                showBanner("$label unreachable — check IP or power", isError = true)
                settingsOpen = true
            }
        }
    }

    Box(Modifier.fillMaxSize().background(ChColors.Bg)) {
        Column(Modifier.fillMaxSize()) {
            // Fixed sleek header (never scrolls under status bar!)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ChColors.Bg)
                    .statusBarsPadding()
                    .padding(start = 16.dp, end = 10.dp, top = 10.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Brush.linearGradient(listOf(ChColors.Green, ChColors.Cyan)))
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ElectricBolt,
                        contentDescription = null,
                        tint = ChColors.GreenDark,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Column(Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Clone Hero Hub",
                            fontSize = 19.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = ChColors.Text,
                            maxLines = 1,
                        )
                        StatusDotPill(
                            text = "$onlineCount/3",
                            accent = if (onlineCount > 0) ChColors.Green else ChColors.Dim,
                        )
                    }
                    Text(
                        text = when (currentTab) {
                            AppNavTab.PLAY -> "${selectedDevice.shortLabel} · v2.8.0"
                            AppNavTab.STUDIO -> "Suno → Clone Hero"
                            AppNavTab.LIBRARY -> if (sunoSongCount > 0) "$sunoSongCount songs" else "Song Library"
                        },
                        fontSize = 11.sp,
                        color = ChColors.Muted,
                        maxLines = 1,
                    )
                }
                val actSnap = ActivityMonitor.current
                Surface(
                    color = if (actSnap.active) ChColors.Cyan.copy(alpha = 0.20f) else ChColors.SurfaceHigh,
                    border = BorderStroke(1.dp, if (actSnap.active) ChColors.Cyan else ChColors.BorderSoft),
                    shape = CircleShape,
                    onClick = { activityOpen = true },
                    modifier = Modifier.height(38.dp),
                ) {
                    Row(
                        Modifier.padding(horizontal = if (actSnap.active) 9.dp else 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Rounded.Visibility,
                            contentDescription = "God-Eye Activity",
                            tint = if (actSnap.active) ChColors.Cyan else ChColors.Text,
                            modifier = Modifier.size(18.dp),
                        )
                        if (actSnap.active) {
                            Text("${actSnap.pct}%", fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = ChColors.Cyan)
                        }
                    }
                }
                Surface(
                    color = ChColors.SurfaceHigh,
                    border = BorderStroke(1.dp, ChColors.BorderSoft),
                    shape = CircleShape,
                    onClick = {
                        scope.launch {
                            refreshAllStatuses()
                            showBanner(
                                if (isCurrentOnline) "${selectedDevice.shortLabel} refreshed" else "${selectedDevice.shortLabel} offline",
                                !isCurrentOnline
                            )
                        }
                    },
                    modifier = Modifier.size(38.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Refresh", tint = ChColors.Text, modifier = Modifier.size(19.dp))
                    }
                }
                Surface(
                    color = ChColors.SurfaceHigh,
                    border = BorderStroke(1.dp, ChColors.BorderSoft),
                    shape = CircleShape,
                    onClick = { settingsOpen = true },
                    modifier = Modifier.size(38.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Settings", tint = ChColors.Text, modifier = Modifier.size(19.dp))
                    }
                }
            }

            // Scrollable main content
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(mainScrollState)
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (currentTab) {
                    AppNavTab.PLAY -> {
                        // Visual 3-Device Target Switcher
                        Surface(
                            color = ChColors.Surface,
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(1.dp, ChColors.Border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(5.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                TargetDevice.entries.forEach { dev ->
                                    val selected = dev == selectedDevice
                                    val dotOnline = when (dev) {
                                        TargetDevice.PHONE -> phoneStatus.online
                                        TargetDevice.DESKTOP -> desktopStatus.online
                                        TargetDevice.MSI -> msiStatus.online
                                    }
                                    Surface(
                                        color = if (selected) ChColors.Green else Color.Transparent,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable { selectedDevice = dev },
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp),
                                            horizontalArrangement = Arrangement.Center,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Icon(
                                                imageVector = dev.icon,
                                                contentDescription = null,
                                                tint = when {
                                                    selected -> ChColors.GreenDark
                                                    dotOnline -> ChColors.Text
                                                    else -> ChColors.Dim
                                                },
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Spacer(Modifier.width(5.dp))
                                            Text(
                                                text = dev.shortLabel,
                                                fontSize = 12.sp,
                                                fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.SemiBold,
                                                color = when {
                                                    selected -> ChColors.GreenDark
                                                    dotOnline -> ChColors.Text
                                                    else -> ChColors.Dim
                                                },
                                                maxLines = 1,
                                            )
                                            if (!selected && dotOnline) {
                                                Spacer(Modifier.width(4.dp))
                                                Box(Modifier.size(6.dp).clip(CircleShape).background(ChColors.Green))
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Quick Connect Setup Card (brand-new unpaired phones only)
                        if (!isConfiguredBridgeUrl(desktopUrl) && !isConfiguredBridgeUrl(msiUrl)) {
                            Surface(
                                color = Color(0xFF102230),
                                border = BorderStroke(1.dp, ChColors.Cyan.copy(alpha = 0.55f)),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    GlowingIconTile(Icons.Rounded.QrCode2, ChColors.Cyan, size = 44.dp, iconSize = 24.dp)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("Pair Your PC", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = ChColors.Text)
                                        Text("Scan QR at :18770/pair", fontSize = 12.sp, color = ChColors.Muted)
                                    }
                                    Button(
                                        onClick = { settingsOpen = true },
                                        colors = ButtonDefaults.buttonColors(containerColor = ChColors.Cyan, contentColor = ChColors.CyanDark),
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        modifier = Modifier.height(36.dp),
                                    ) {
                                        Text("Setup", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }

                        // Smart Network / Tailscale Alert Banner (shown before generic Fix popups)
                        if (!networkUp) {
                            Surface(
                                color = Color(0xFF331317),
                                border = BorderStroke(1.dp, ChColors.Red.copy(alpha = 0.7f)),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    GlowingIconTile(Icons.Rounded.WifiOff, ChColors.Red, size = 34.dp, iconSize = 18.dp)
                                    Column(Modifier.weight(1f)) {
                                        Text("No Network", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = ChColors.Text)
                                        Text("Turn on Wi-Fi to reach PCs", fontSize = 11.sp, color = ChColors.Muted)
                                    }
                                    Button(
                                        onClick = { openWifiSettings(context) },
                                        colors = ButtonDefaults.buttonColors(containerColor = ChColors.Red, contentColor = Color.White),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.height(34.dp),
                                    ) { Text("Wi-Fi", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                }
                            }
                        } else if (needsTailscale) {
                            Surface(
                                color = Color(0xFF2A1F0D),
                                border = BorderStroke(1.dp, ChColors.Amber.copy(alpha = 0.7f)),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    GlowingIconTile(Icons.Rounded.VpnKey, ChColors.Amber, size = 34.dp, iconSize = 18.dp)
                                    Column(Modifier.weight(1f)) {
                                        Text("Tailscale VPN Off", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = ChColors.Text)
                                        Text("Turn on Tailscale to reconnect", fontSize = 11.sp, color = ChColors.Muted)
                                    }
                                    Button(
                                        onClick = { openTailscaleOrVpn(context) },
                                        colors = ButtonDefaults.buttonColors(containerColor = ChColors.Amber, contentColor = ChColors.AmberDark),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.height(34.dp),
                                    ) { Text("Open", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                }
                            }
                        }

                        // Compact dismissible status toast pill
                        bannerText?.let { msg ->
                            val isRoutine = !bannerIsError && msg.endsWith("refreshed")
                            Surface(
                                color = if (bannerIsError) Color(0xFF331317) else Color(0xFF10261A),
                                border = BorderStroke(1.dp, if (bannerIsError) ChColors.Red.copy(alpha = 0.8f) else ChColors.Green.copy(alpha = 0.55f)),
                                shape = RoundedCornerShape(999.dp),
                                onClick = { bannerText = null },
                                modifier = if (isRoutine) Modifier.wrapContentWidth() else Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = if (isRoutine) 5.dp else 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    Icon(
                                        imageVector = if (bannerIsError) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle,
                                        contentDescription = null,
                                        tint = if (bannerIsError) ChColors.Red else ChColors.Green,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = msg,
                                        color = ChColors.Text,
                                        fontSize = 12.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = if (isRoutine) Modifier else Modifier.weight(1f),
                                    )
                                    Icon(Icons.Rounded.Close, contentDescription = "Dismiss", tint = ChColors.Muted, modifier = Modifier.size(14.dp))
                                }
                            }
                        }

                        // Hero Launch Card
                        Surface(
                            color = ChColors.Surface,
                            border = BorderStroke(1.dp, ChColors.Border),
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                val isGameRunning = selectedDevice != TargetDevice.PHONE && currentPcStatus.cloneHeroRunning
                                HeroGradientButton(
                                    icon = if (isGameRunning) Icons.Rounded.PlayCircle else Icons.Rounded.PlayArrow,
                                    text = when (selectedDevice) {
                                        TargetDevice.PHONE -> "Play on Phone"
                                        TargetDevice.DESKTOP -> if (isGameRunning) "Desktop Playing" else "Play on Desktop"
                                        TargetDevice.MSI -> if (isGameRunning) "MSI Playing" else "Play on MSI"
                                    },
                                    colors = listOf(Color(0xFF22C55E), Color(0xFF10B981)),
                                    contentColor = ChColors.GreenDark,
                                    enabled = !busy,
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
                                )

                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    IconChipButton(
                                        icon = Icons.Rounded.Gamepad,
                                        text = "Controls",
                                        containerColor = ChColors.Cyan,
                                        contentColor = ChColors.CyanDark,
                                        enabled = !busy,
                                        modifier = Modifier.weight(1f),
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
                                    )
                                    IconChipButton(
                                        icon = Icons.AutoMirrored.Rounded.BluetoothSearching,
                                        text = "Pair Wii",
                                        containerColor = ChColors.Amber,
                                        contentColor = ChColors.AmberDark,
                                        enabled = !busy,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            scope.launch {
                                                busy = true
                                                val res = api.syncWii(activePcUrl(selectedDevice))
                                                showBanner(res.message, !res.ok)
                                                busy = false
                                            }
                                        },
                                    )
                                    if (selectedDevice != TargetDevice.PHONE && isGameRunning) {
                                        Surface(
                                            color = ChColors.SurfaceHigh,
                                            border = BorderStroke(1.dp, ChColors.Cyan.copy(alpha = 0.55f)),
                                            shape = RoundedCornerShape(13.dp),
                                            onClick = {
                                                scope.launch {
                                                    busy = true
                                                    showBanner("Restarting ${selectedDevice.shortLabel} Clone Hero...")
                                                    val res = api.restartPc(activePcUrl(selectedDevice))
                                                    res.pcStatus?.let {
                                                        if (selectedDevice == TargetDevice.DESKTOP) desktopStatus = it else msiStatus = it
                                                    }
                                                    showBanner(res.message, !res.ok)
                                                    busy = false
                                                }
                                            },
                                            enabled = !busy,
                                            modifier = Modifier.size(46.dp),
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(Icons.Rounded.RestartAlt, contentDescription = "Restart", tint = ChColors.Cyan, modifier = Modifier.size(22.dp))
                                            }
                                        }
                                    }
                                    Surface(
                                        color = ChColors.SurfaceHigh,
                                        border = BorderStroke(1.dp, ChColors.Border),
                                        shape = RoundedCornerShape(13.dp),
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
                                        modifier = Modifier.size(46.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(Icons.Rounded.Stop, contentDescription = "Stop", tint = ChColors.Red, modifier = Modifier.size(22.dp))
                                        }
                                    }
                                }
                            }
                        }

                        // 2x2 Visual Telemetry Grid
                        val pc = currentPcStatus
                        val isPhone = selectedDevice == TargetDevice.PHONE
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            TelemetryTile(
                                icon = Icons.Rounded.Wifi,
                                label = if (isPhone) "Bridge" else "Daemon",
                                value = if (isCurrentOnline) "Online" else "Fix",
                                accent = if (isCurrentOnline) ChColors.Green else ChColors.Red,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    smartFixBridge(selectedDevice.shortLabel, activePcUrl(selectedDevice))
                                },
                            )
                            val guitars = if (isPhone) phoneStatus.xinputCount else pc.xinputCount
                            val wtOpen = if (isPhone) phoneStatus.wiitarthingRunning else pc.wiitarthingRunning
                            TelemetryTile(
                                icon = Icons.Rounded.MusicNote,
                                label = "Guitars",
                                value = when {
                                    !isCurrentOnline -> "--"
                                    guitars > 0 -> "$guitars Ready"
                                    wtOpen -> "0 (Tap Pair)"
                                    else -> "Tap to Pair"
                                },
                                accent = when {
                                    !isCurrentOnline -> ChColors.Dim
                                    guitars > 0 -> ChColors.Green
                                    else -> ChColors.Amber
                                },
                                modifier = Modifier.weight(1f),
                                onClick = if (isCurrentOnline && guitars == 0 && !busy) {
                                    {
                                        scope.launch {
                                            busy = true
                                            val res = api.syncWii(activePcUrl(selectedDevice))
                                            showBanner(res.message, !res.ok)
                                            busy = false
                                        }
                                    }
                                } else null,
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (isPhone) {
                                TelemetryTile(
                                    icon = Icons.Rounded.CastConnected,
                                    label = "scrcpy",
                                    value = when {
                                        !phoneStatus.online -> "--"
                                        phoneStatus.scrcpyRunning && phoneStatus.adbConnected -> "Active"
                                        phoneStatus.adbConnected -> "ADB Ready"
                                        else -> "Fix ADB"
                                    },
                                    accent = when {
                                        !phoneStatus.online -> ChColors.Dim
                                        phoneStatus.scrcpyRunning && phoneStatus.adbConnected -> ChColors.Green
                                        phoneStatus.adbConnected -> ChColors.Cyan
                                        else -> ChColors.Amber
                                    },
                                    modifier = Modifier.weight(1f),
                                    onClick = if (phoneStatus.online && !phoneStatus.adbConnected) {
                                        {
                                            scope.launch {
                                                showBanner("Auto-connecting phone ADB...")
                                                val (res, target) = api.autoConnectAdb(desktopUrl, phoneAddr)
                                                if (!target.isNullOrBlank() && res.ok) {
                                                    phoneAddr = target
                                                    prefs.edit().putString("phone_addr", target).apply()
                                                }
                                                refreshAllStatuses()
                                                if (phoneStatus.adbConnected || res.ok) {
                                                    showBanner(res.message)
                                                } else {
                                                    pairStatus = null
                                                    adbPairOpen = true
                                                }
                                            }
                                        }
                                    } else null,
                                )
                                TelemetryTile(
                                    icon = Icons.Rounded.Timer,
                                    label = "Latency",
                                    value = if (phoneStatus.audioOffset != null && phoneStatus.videoOffset != null) {
                                        "A${phoneStatus.audioOffset} V${phoneStatus.videoOffset}"
                                    } else "--",
                                    accent = if (phoneStatus.audioOffset != null) ChColors.Cyan else ChColors.Dim,
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                TelemetryTile(
                                    icon = Icons.Rounded.Tv,
                                    label = "Game HDMI",
                                    value = when {
                                        !pc.online -> "--"
                                        pc.cloneHeroRunning -> "Running"
                                        else -> "Stopped"
                                    },
                                    accent = when {
                                        !pc.online -> ChColors.Dim
                                        pc.cloneHeroRunning -> ChColors.Green
                                        else -> ChColors.Cyan
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                TelemetryTile(
                                    icon = Icons.Rounded.LibraryMusic,
                                    label = "Songs",
                                    value = if (pc.online) "${pc.songCount}" else "--",
                                    accent = if (pc.online && pc.songCount > 0) ChColors.PurpleBright else ChColors.Dim,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }

                        // Sync Hub Card (visual 3-device tiles + single button)
                        Surface(
                            color = ChColors.Surface,
                            border = BorderStroke(1.dp, ChColors.Border),
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                SectionHeaderRow(
                                    icon = Icons.Rounded.Sync,
                                    title = "Device Sync",
                                    accent = ChColors.PurpleBright,
                                    trailing = {
                                        val canUpdateAny = (desktopStatus.online && isConfiguredBridgeUrl(desktopUrl)) ||
                                            (msiStatus.online && isConfiguredBridgeUrl(msiUrl))
                                        if (canUpdateAny) {
                                            Surface(
                                                color = ChColors.SurfaceHigh,
                                                border = BorderStroke(1.dp, ChColors.Cyan.copy(alpha = 0.45f)),
                                                shape = RoundedCornerShape(999.dp),
                                                enabled = !updatingPcs && !syncing && !busy,
                                                onClick = {
                                                    scope.launch {
                                                        updatingPcs = true
                                                        showBanner("Sending update to online PCs...")
                                                        val results = mutableListOf<String>()
                                                        var anyErr = false
                                                        if (desktopStatus.online && isConfiguredBridgeUrl(desktopUrl)) {
                                                            val r = api.updatePcDaemon(desktopUrl)
                                                            if (!r.ok) anyErr = true
                                                            results += "Desktop: ${if (r.ok) "updating" else r.message}"
                                                        }
                                                        if (msiStatus.online && isConfiguredBridgeUrl(msiUrl)) {
                                                            val r = api.updatePcDaemon(msiUrl)
                                                            if (!r.ok) anyErr = true
                                                            results += "MSI: ${if (r.ok) "updating" else r.message}"
                                                        }
                                                        showBanner(results.joinToString(" · ") + " (~15s)", anyErr)
                                                        delay(14000L)
                                                        refreshAllStatuses()
                                                        updatingPcs = false
                                                    }
                                                },
                                            ) {
                                                Row(
                                                    Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                ) {
                                                    Icon(Icons.Rounded.SystemUpdateAlt, contentDescription = "Update PCs", tint = ChColors.Cyan, modifier = Modifier.size(13.dp))
                                                    Text(if (updatingPcs) "Updating..." else "Update PCs", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = ChColors.Cyan)
                                                }
                                            }
                                        }
                                    },
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SyncDeviceTile(
                                        icon = Icons.Rounded.DesktopWindows,
                                        label = "Desktop",
                                        value = if (desktopStatus.online) "${desktopStatus.songCount}" else "Fix",
                                        online = desktopStatus.online,
                                        needsAttention = !desktopStatus.online,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            if (desktopStatus.online) {
                                                selectedDevice = TargetDevice.DESKTOP
                                            } else {
                                                smartFixBridge("Desktop", desktopUrl)
                                            }
                                        },
                                    )
                                    SyncDeviceTile(
                                        icon = Icons.Rounded.Laptop,
                                        label = "MSI",
                                        value = if (msiStatus.online) "${msiStatus.songCount}" else "Fix",
                                        online = msiStatus.online,
                                        needsAttention = !msiStatus.online,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            if (msiStatus.online) {
                                                selectedDevice = TargetDevice.MSI
                                            } else {
                                                smartFixBridge("MSI", msiUrl)
                                            }
                                        },
                                    )
                                    SyncDeviceTile(
                                        icon = Icons.Rounded.Smartphone,
                                        label = "Phone",
                                        value = if (phoneStatus.adbConnected) "ADB" else "Fix ADB",
                                        online = phoneStatus.adbConnected,
                                        needsAttention = !phoneStatus.adbConnected,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            if (phoneStatus.adbConnected) {
                                                selectedDevice = TargetDevice.PHONE
                                            } else {
                                                scope.launch {
                                                    showBanner("Auto-connecting phone ADB...")
                                                    val (res, target) = api.autoConnectAdb(desktopUrl, phoneAddr)
                                                    if (!target.isNullOrBlank() && res.ok) {
                                                        phoneAddr = target
                                                        prefs.edit().putString("phone_addr", target).apply()
                                                    }
                                                    refreshAllStatuses()
                                                    if (phoneStatus.adbConnected || res.ok) {
                                                        showBanner(res.message)
                                                    } else {
                                                        pairStatus = null
                                                        adbPairOpen = true
                                                    }
                                                }
                                            }
                                        },
                                    )
                                }
                                IconChipButton(
                                    icon = Icons.Rounded.CloudSync,
                                    text = if (syncing) "Syncing All..." else "Sync All (Songs & Scores)",
                                    containerColor = Color(0xFF6366F1),
                                    contentColor = Color.White,
                                    enabled = !syncing && !busy && !updatingPcs,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        if (desktopStatus.cloneHeroRunning || msiStatus.cloneHeroRunning) {
                                            syncConfirmRunningOpen = true
                                        } else {
                                            scope.launch {
                                                syncing = true
                                                val res = api.smartSyncAll(desktopUrl, msiUrl, phoneAddr)
                                                showBanner(res.message, !res.ok)
                                                refreshAllStatuses()
                                                syncing = false
                                            }
                                        }
                                    },
                                )
                            }
                        }

                        // Visual Calibration Card (with quick -5/+5 nudge steppers!)
                        Surface(
                            color = ChColors.Surface,
                            border = BorderStroke(1.dp, ChColors.Border),
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                SectionHeaderRow(
                                    icon = Icons.Rounded.Timer,
                                    title = "${selectedDevice.shortLabel} Calibration",
                                    accent = ChColors.Cyan,
                                    trailing = {
                                        val curA = if (isPhone) phoneStatus.audioOffset else pc.audioOffset
                                        val curV = if (isPhone) phoneStatus.videoOffset else pc.videoOffset
                                        if (curA != null && curV != null) {
                                            Text("Live: ${curA}ms / ${curV}ms", fontSize = 10.sp, color = ChColors.Cyan, fontWeight = FontWeight.SemiBold)
                                        }
                                    },
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    CalibrationPreset.entries.forEach { preset ->
                                        val isSel = preset == selectedPreset
                                        val pLabel = when {
                                            selectedDevice == TargetDevice.PHONE -> preset.phoneLabel
                                            selectedDevice == TargetDevice.DESKTOP && preset == CalibrationPreset.SCREEN -> "Monitor"
                                            else -> preset.pcLabel
                                        }
                                        val pIcon = when {
                                            selectedDevice == TargetDevice.DESKTOP && preset == CalibrationPreset.SCREEN -> Icons.Rounded.DesktopWindows
                                            selectedDevice == TargetDevice.MSI && preset == CalibrationPreset.SCREEN -> Icons.Rounded.Laptop
                                            else -> preset.icon
                                        }
                                        Surface(
                                            color = if (isSel) ChColors.Cyan.copy(alpha = 0.2f) else ChColors.SurfaceHigh,
                                            border = BorderStroke(1.dp, if (isSel) ChColors.Cyan else ChColors.BorderSoft),
                                            shape = RoundedCornerShape(10.dp),
                                            onClick = { loadPresetInputs(selectedDevice, preset) },
                                            modifier = Modifier.weight(1f).height(38.dp),
                                        ) {
                                            Row(
                                                horizontalArrangement = Arrangement.Center,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Icon(pIcon, contentDescription = null, tint = if (isSel) ChColors.Cyan else ChColors.Muted, modifier = Modifier.size(15.dp))
                                                Spacer(Modifier.width(5.dp))
                                                Text(pLabel, fontSize = 12.sp, fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium, color = if (isSel) ChColors.Cyan else ChColors.Text)
                                            }
                                        }
                                    }
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    OffsetStepperBox(
                                        label = "Audio",
                                        value = audioInput,
                                        onValueChange = { audioInput = it },
                                        onNudge = { d ->
                                            val cur = audioInput.trim().toIntOrNull() ?: 0
                                            audioInput = (cur + d).coerceIn(-500, 500).toString()
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                    OffsetStepperBox(
                                        label = "Video",
                                        value = videoInput,
                                        onValueChange = { videoInput = it },
                                        onNudge = { d ->
                                            val cur = videoInput.trim().toIntOrNull() ?: 0
                                            videoInput = (cur + d).coerceIn(-500, 500).toString()
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                IconChipButton(
                                    icon = Icons.Rounded.Check,
                                    text = "Apply to ${selectedDevice.shortLabel}",
                                    containerColor = ChColors.Green.copy(alpha = 0.2f),
                                    borderColor = ChColors.Green.copy(alpha = 0.6f),
                                    contentColor = ChColors.Green,
                                    enabled = !busy,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        val a = audioInput.trim().toIntOrNull()
                                        val v = videoInput.trim().toIntOrNull()
                                        if (a == null || v == null || a !in -500..500 || v !in -500..500) {
                                            showBanner("Offsets must be -500 to 500 ms", isError = true)
                                            return@IconChipButton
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
                                )
                            }
                        }
                    }

                    AppNavTab.STUDIO -> {
                        SunoChSection(
                            desktopBridgeUrl = desktopUrl,
                            msiBridgeUrl = msiUrl,
                            mode = "studio",
                            onSongCountChanged = { sunoSongCount = it },
                            onOpenLibrary = { currentTab = AppNavTab.LIBRARY },
                        )
                    }

                    AppNavTab.LIBRARY -> {
                        SunoChSection(
                            desktopBridgeUrl = desktopUrl,
                            msiBridgeUrl = msiUrl,
                            mode = "library",
                            onSongCountChanged = { sunoSongCount = it },
                            onOpenLibrary = { currentTab = AppNavTab.LIBRARY },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            // Modern floating-style bottom navigation bar
            ChBottomNavBar(
                current = currentTab,
                onSelect = { currentTab = it },
                libraryCount = if (sunoSongCount > 0) sunoSongCount else null,
            )
        }
    }

    // Smart 1-Tap Wireless ADB Pairing & Auto-Reconnect Dialog
    if (activityOpen) {
        GodEyeActivityDialog(onDismiss = { activityOpen = false })
    }

    if (syncConfirmRunningOpen) {
        val runningNames = buildList {
            if (desktopStatus.cloneHeroRunning) add("Desktop")
            if (msiStatus.cloneHeroRunning) add("MSI")
        }.joinToString(" & ").ifBlank { "PC" }
        AlertDialog(
            onDismissRequest = { syncConfirmRunningOpen = false },
            title = { Text("Clone Hero is Running") },
            text = {
                Text("Clone Hero is open on $runningNames. Syncing while the game is running won't load new profiles or scores until it restarts.\n\nClose, sync, and relaunch automatically?")
            },
            confirmButton = {
                TextButton(onClick = {
                    val restartDesktop = desktopStatus.cloneHeroRunning
                    val restartMsi = msiStatus.cloneHeroRunning
                    syncConfirmRunningOpen = false
                    scope.launch {
                        syncing = true
                        showBanner("Closing Clone Hero on $runningNames...")
                        if (restartDesktop) api.stopPc(desktopUrl)
                        if (restartMsi) api.stopPc(msiUrl)
                        delay(800L)
                        val res = api.smartSyncAll(desktopUrl, msiUrl, phoneAddr)
                        if (restartDesktop) api.startPc(desktopUrl)
                        if (restartMsi) api.startPc(msiUrl)
                        showBanner(res.message + " (relaunched $runningNames)", !res.ok)
                        refreshAllStatuses()
                        syncing = false
                    }
                }) {
                    Text("Close, Sync & Relaunch", color = ChColors.Green, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { syncConfirmRunningOpen = false }) { Text("Cancel") }
                    TextButton(onClick = {
                        syncConfirmRunningOpen = false
                        scope.launch {
                            syncing = true
                            val res = api.smartSyncAll(desktopUrl, msiUrl, phoneAddr)
                            showBanner(res.message, !res.ok)
                            refreshAllStatuses()
                            syncing = false
                        }
                    }) { Text("Sync Anyway") }
                }
            },
        )
    }

    if (adbPairOpen) {
        Dialog(
            onDismissRequest = { if (!pairBusy) adbPairOpen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                color = ChColors.Surface,
                border = BorderStroke(1.dp, ChColors.Amber.copy(alpha = 0.55f)),
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GlowingIconTile(Icons.Rounded.Adb, ChColors.Amber, size = 34.dp, iconSize = 18.dp)
                            Text("Pair Phone ADB", fontSize = 17.sp, fontWeight = FontWeight.ExtraBold, color = ChColors.Text)
                        }
                        IconButton(onClick = { if (!pairBusy) adbPairOpen = false }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = ChColors.Muted)
                        }
                    }

                    Text(
                        text = "One-time Wireless Debug pair — after this, your PC auto-reconnects automatically.",
                        fontSize = 12.sp,
                        color = ChColors.Muted,
                    )

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IconChipButton(
                            icon = Icons.Rounded.DeveloperMode,
                            text = "Wireless Debug",
                            containerColor = ChColors.SurfaceHigh,
                            borderColor = ChColors.Border,
                            contentColor = ChColors.Text,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                runCatching { context.startActivity(devIntent) }.onFailure {
                                    context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                            },
                        )
                        IconChipButton(
                            icon = Icons.Rounded.Refresh,
                            text = "Auto-Connect",
                            containerColor = ChColors.Cyan.copy(alpha = 0.2f),
                            borderColor = ChColors.Cyan.copy(alpha = 0.6f),
                            contentColor = ChColors.Cyan,
                            enabled = !pairBusy,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                scope.launch {
                                    pairBusy = true
                                    pairStatus = "Searching LAN & USB..."
                                    pairIsError = false
                                    val (res, target) = api.autoConnectAdb(desktopUrl, phoneAddr)
                                    if (!target.isNullOrBlank() && res.ok) {
                                        phoneAddr = target
                                        prefs.edit().putString("phone_addr", target).apply()
                                    }
                                    refreshAllStatuses()
                                    pairStatus = res.message
                                    pairIsError = !res.ok
                                    if (res.ok) {
                                        showBanner(res.message)
                                        adbPairOpen = false
                                    }
                                    pairBusy = false
                                }
                            },
                        )
                    }

                    OutlinedTextField(
                        value = pairIpPort,
                        onValueChange = { pairIpPort = it },
                        label = { Text("Pair IP:Port (from popup)") },
                        leadingIcon = { Icon(Icons.Rounded.Wifi, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = pairCode,
                        onValueChange = { if (it.length <= 6 && it.all { ch -> ch.isDigit() }) pairCode = it },
                        label = { Text("6-digit Pairing Code") },
                        leadingIcon = { Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    pairStatus?.let { msg ->
                        Text(msg, fontSize = 12.sp, color = if (pairIsError) ChColors.Red else ChColors.Green)
                    }

                    IconChipButton(
                        icon = Icons.Rounded.Link,
                        text = if (pairBusy) "Pairing..." else "Pair & Connect",
                        containerColor = ChColors.Green,
                        contentColor = ChColors.GreenDark,
                        enabled = !pairBusy && pairIpPort.contains(":") && pairCode.length == 6,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                pairBusy = true
                                pairIsError = false
                                pairStatus = "Pairing with PC..."
                                val (res, target) = api.pairWirelessAdb(desktopUrl, pairIpPort, pairCode)
                                pairCode = "" // never leave code in memory
                                if (!target.isNullOrBlank() && res.ok) {
                                    phoneAddr = target
                                    prefs.edit().putString("phone_addr", target).apply()
                                }
                                refreshAllStatuses()
                                pairStatus = res.message
                                pairIsError = !res.ok
                                if (res.ok) {
                                    showBanner(res.message)
                                    adbPairOpen = false
                                }
                                pairBusy = false
                            }
                        },
                    )
                    Text(
                        text = "Tip: plug in USB once and tap Auto-Connect — zero typing needed.",
                        fontSize = 11.sp,
                        color = ChColors.Muted,
                    )
                }
            }
        }
    }

    // Sleek Connection Settings Modal Dialog
    if (settingsOpen) {
        Dialog(
            onDismissRequest = { settingsOpen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                color = ChColors.Surface,
                border = BorderStroke(1.dp, ChColors.Border),
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GlowingIconTile(Icons.Rounded.Settings, ChColors.Cyan, size = 34.dp, iconSize = 18.dp)
                            Text("Connections", fontSize = 17.sp, fontWeight = FontWeight.ExtraBold, color = ChColors.Text)
                        }
                        IconButton(onClick = { settingsOpen = false }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = ChColors.Muted)
                        }
                    }

                    OutlinedTextField(
                        value = desktopUrl,
                        onValueChange = { desktopUrl = it },
                        label = { Text("Desktop PC (IP or URL)") },
                        leadingIcon = { Icon(Icons.Rounded.DesktopWindows, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = msiUrl,
                        onValueChange = { msiUrl = it },
                        label = { Text("Laptop / MSI (IP or URL)") },
                        leadingIcon = { Icon(Icons.Rounded.Laptop, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = phoneAddr,
                        onValueChange = { phoneAddr = it },
                        label = { Text("Wireless Debug (IP:Port)") },
                        leadingIcon = { Icon(Icons.Rounded.Adb, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = bridgeTokenInput,
                        onValueChange = { bridgeTokenInput = it },
                        label = { Text("Bridge Token (optional)") },
                        leadingIcon = { Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IconChipButton(
                            icon = Icons.Rounded.DeveloperMode,
                            text = "Wireless Debug",
                            containerColor = ChColors.SurfaceHigh,
                            borderColor = ChColors.Border,
                            contentColor = ChColors.Text,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                runCatching { context.startActivity(devIntent) }.onFailure {
                                    context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                            },
                        )
                        IconChipButton(
                            icon = Icons.Rounded.Check,
                            text = "Save",
                            containerColor = ChColors.Green,
                            contentColor = ChColors.GreenDark,
                            modifier = Modifier.weight(1f),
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
                                BridgeAuth.setToken(context, bridgeTokenInput)
                                settingsOpen = false
                                showBanner("Connections saved")
                                scope.launch { refreshAllStatuses() }
                            },
                        )
                    }
                    Text(
                        text = "Tip: scan http://localhost:18770/pair on any PC to auto-fill.",
                        fontSize = 11.sp,
                        color = ChColors.Muted,
                    )
                }
            }
        }
    }
}

@Composable
private fun SyncDeviceTile(
    icon: ImageVector,
    label: String,
    value: String,
    online: Boolean,
    modifier: Modifier = Modifier,
    needsAttention: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val accent = when {
        online -> ChColors.Green
        needsAttention -> ChColors.Amber
        else -> ChColors.Dim
    }
    Surface(
        color = if (needsAttention && !online) ChColors.Amber.copy(alpha = 0.08f) else ChColors.SurfaceHigh.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, if (online) ChColors.Green.copy(alpha = 0.35f) else if (needsAttention) ChColors.Amber.copy(alpha = 0.45f) else ChColors.BorderSoft),
        shape = RoundedCornerShape(12.dp),
        modifier = if (onClick != null) modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick) else modifier,
    ) {
        Column(
            modifier = Modifier.padding(vertical = 9.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(18.dp),
            )
            Text(label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = ChColors.Text, maxLines = 1)
            Text(
                text = value,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = accent,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun OffsetStepperBox(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    onNudge: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = ChColors.SurfaceHigh.copy(alpha = 0.75f),
        border = BorderStroke(1.dp, ChColors.BorderSoft),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(label.uppercase(), fontSize = 10.sp, fontWeight = FontWeight.Bold, color = ChColors.Muted, letterSpacing = 0.8.sp)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Surface(
                    color = ChColors.SurfacePress,
                    shape = RoundedCornerShape(8.dp),
                    onClick = { onNudge(-5) },
                    modifier = Modifier.size(30.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Remove, contentDescription = "-5", tint = ChColors.Text, modifier = Modifier.size(16.dp))
                    }
                }
                androidx.compose.foundation.text.BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = LocalTextStyle.current.copy(
                        color = ChColors.Text,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.ExtraBold,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    ),
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    color = ChColors.SurfacePress,
                    shape = RoundedCornerShape(8.dp),
                    onClick = { onNudge(5) },
                    modifier = Modifier.size(30.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Add, contentDescription = "+5", tint = ChColors.Text, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}
