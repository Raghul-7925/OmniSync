package com.omnisync.app.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omnisync.app.clipboard.AutoClipboardEngine
import com.omnisync.app.clipboard.ClipboardStore
import com.omnisync.app.protocol.OmniPacket
import com.omnisync.app.service.OmniSyncService
import com.omnisync.app.transport.TransportKind
import kotlin.math.roundToInt

enum class OmniThemeMode(val label: String) { DARK("Dark"), GLASS("Glass"), DAY("Day") }

private val BgDark = Color(0xFF0D1117)
private val CardDark = Color(0xFF161B22)
private val KeyDark = Color(0xFF21262D)
private val BorderDark = Color(0xFF30363D)
private val AccentCyan = Color(0xFF38BDF8)
private val EmeraldOk = Color(0xFF10B981)
private val MutedText = Color(0xFF8B949E)

private val OmniDarkColors = darkColorScheme(
    primary = AccentCyan,
    background = BgDark,
    surface = CardDark,
    surfaceVariant = KeyDark,
    onPrimary = Color(0xFF001F2A),
    onBackground = Color(0xFFF0F6FC),
    onSurface = Color(0xFFF0F6FC)
)

private val OmniGlassColors = darkColorScheme(
    primary = Color(0xFF67E8F9),
    background = Color(0xFF090E1A),
    surface = Color(0xB3162033),
    surfaceVariant = Color(0x9923324D),
    onPrimary = Color(0xFF001F2A),
    onBackground = Color(0xFFF8FAFC),
    onSurface = Color(0xFFF8FAFC)
)

private val OmniDayColors = lightColorScheme(
    primary = Color(0xFF0284C7),
    background = Color(0xFFF1F5F9),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFE2E8F0),
    onPrimary = Color.White,
    onBackground = Color(0xFF0F172A),
    onSurface = Color(0xFF0F172A)
)

private fun schemeFor(mode: OmniThemeMode): ColorScheme = when (mode) {
    OmniThemeMode.DARK -> OmniDarkColors
    OmniThemeMode.GLASS -> OmniGlassColors
    OmniThemeMode.DAY -> OmniDayColors
}

class MainActivity : ComponentActivity() {
    private var serviceState = mutableStateOf<OmniSyncService?>(null)
    private var pendingShareUris = mutableStateOf<List<Uri>>(emptyList())
    private var openFilesRequested = mutableStateOf(false)
    private var bound = false

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            serviceState.value = (binder as OmniSyncService.LocalBinder).getService()
            bound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceState.value = null
            bound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        serviceState.value?.transport?.discoverAll()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestRuntimePermissions()
        handleIncomingIntent(intent)

        val svcIntent = Intent(this, OmniSyncService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svcIntent)
        } else {
            startService(svcIntent)
        }
        bindService(svcIntent, conn, Context.BIND_AUTO_CREATE)

        val prefs = getSharedPreferences("omnisync_peers", Context.MODE_PRIVATE)
        val initialTheme = OmniThemeMode.entries.firstOrNull {
            it.name == prefs.getString("theme_mode", "DARK")
        } ?: OmniThemeMode.DARK

        setContent {
            var themeMode by remember { mutableStateOf(initialTheme) }
            MaterialTheme(colorScheme = schemeFor(themeMode)) {
                OmniSyncApp(
                    service = serviceState.value,
                    themeMode = themeMode,
                    onThemeChange = { next ->
                        themeMode = next
                        prefs.edit().putString("theme_mode", next.name).apply()
                    },
                    pendingShareUris = pendingShareUris.value,
                    onClearShareUris = { pendingShareUris.value = emptyList() },
                    openFilesTrigger = openFilesRequested.value,
                    onConsumeOpenFiles = { openFilesRequested.value = false }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Auto-sync clipboard whenever user switches back to OmniSync
        window?.decorView?.postDelayed({
            ClipboardStore.tryReadAndSend(applicationContext, "Foreground")
        }, 120L)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingIntent(intent: Intent?) {
        intent ?: return
        if (intent.getBooleanExtra("open_file_picker", false)) {
            openFilesRequested.value = true
        }
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) pendingShareUris.value = listOf(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (!list.isNullOrEmpty()) pendingShareUris.value = list
            }
        }
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(conn)
            bound = false
        }
        super.onDestroy()
    }

    private fun requestRuntimePermissions() {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= 31) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }.toTypedArray()
        permissionLauncher.launch(perms)
    }
}

private fun isAndroidTv(ctx: Context): Boolean {
    val uiMode = ctx.getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager
    return uiMode?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
        ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK) ||
        !ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
}

@Composable
fun OmniSyncApp(
    service: OmniSyncService?,
    themeMode: OmniThemeMode = OmniThemeMode.DARK,
    onThemeChange: (OmniThemeMode) -> Unit = {},
    pendingShareUris: List<Uri> = emptyList(),
    onClearShareUris: () -> Unit = {},
    openFilesTrigger: Boolean = false,
    onConsumeOpenFiles: () -> Unit = {}
) {
    // Tabs: 0=Trackpad, 1=Keyboard(+Numpad+TV Remote), 2=Devices (CENTER), 3=Files, 4=Clipboard
    val ctxApp = LocalContext.current
    val isTv = remember { isAndroidTv(ctxApp) }
    var tvPage by remember { mutableIntStateOf(2) }
    val pagerState = rememberPagerState(initialPage = 2, pageCount = { 5 })
    val uiScope = rememberCoroutineScope()
    var useBtHid by remember { mutableStateOf(false) }
    var showTopDevices by remember { mutableStateOf(false) }

    val enableBtLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { _ ->
        if (service?.hidController?.isBluetoothEnabled() == true) {
            useBtHid = true
            service.hidController.start(service.applicationContext)
        }
    }

    LaunchedEffect(openFilesTrigger) {
        if (openFilesTrigger) {
            if (isTv) tvPage = 3 else pagerState.animateScrollToPage(3)
            onConsumeOpenFiles()
        }
    }

    val connStatus by (service?.transport?.connectionState?.collectAsState()
        ?: remember { mutableStateOf("Starting...") })
    val hidStatus by (service?.hidController?.status?.collectAsState()
        ?: remember { mutableStateOf("HID Idle") })
    val hidConnected by (service?.hidController?.isConnected?.collectAsState()
        ?: remember { mutableStateOf(false) })
    LaunchedEffect(hidConnected, hidStatus) {
        if (hidConnected || hidStatus.startsWith("HID Connected")) {
            useBtHid = true
        }
    }
    val connectedPeers by (service?.transport?.connectedPeers?.collectAsState()
        ?: remember { mutableStateOf(emptyList()) })
    val peers by (service?.transport?.peers?.collectAsState()
        ?: remember { mutableStateOf(emptyList()) })
    val autoConnect by (service?.transport?.autoConnectNearby?.collectAsState()
        ?: remember { mutableStateOf(true) })
    val fileStatus by (service?.transport?.fileTransferStatus?.collectAsState()
        ?: remember { mutableStateOf<String?>(null) })

    // Share Sheet Device Picker Dialog
    if (pendingShareUris.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = onClearShareUris,
            title = { Text("Send ${pendingShareUris.size} File(s) to...") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (connectedPeers.isEmpty()) {
                        Text("No devices connected yet. Tap Scan or connect a device below:", fontSize = 12.sp, color = MutedText)
                        OutlinedButton(onClick = { service?.transport?.discoverAll() }) { Text("Scan Nearby") }
                        peers.take(6).forEach { p ->
                            OutlinedButton(
                                onClick = { service?.transport?.connectPeer(p) },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Connect: ${p.name}") }
                        }
                    } else {
                        connectedPeers.forEach { cp ->
                            Button(
                                onClick = {
                                    service?.transport?.sendFiles(pendingShareUris, cp.id)
                                    onClearShareUris()
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Send to ${cp.name} (${cp.kind.name})") }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = onClearShareUris) { Text("Cancel") }
            }
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp, modifier = Modifier.statusBarsPadding()) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(9.dp)
                                        .clip(CircleShape)
                                        .background(if (connectedPeers.isNotEmpty() || hidConnected) EmeraldOk else MutedText)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("OmniSync", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            }
                            val dropLabel = when {
                                useBtHid && hidConnected -> hidStatus.removePrefix("HID Connected: ") + " (HID)"
                                useBtHid -> hidStatus
                                connectedPeers.isNotEmpty() -> connectedPeers.first().name + if (connectedPeers.size > 1) " +${connectedPeers.size - 1}" else ""
                                else -> "Not connected"
                            }
                            Row(
                                modifier = Modifier
                                    .clickable { showTopDevices = !showTopDevices }
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    dropLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (connectedPeers.isNotEmpty() || hidConnected) EmeraldOk else MutedText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (showTopDevices) "▲" else "▾", fontSize = 12.sp, color = MutedText)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("HID", style = MaterialTheme.typography.labelSmall, color = MutedText)
                            Spacer(Modifier.width(4.dp))
                            Switch(
                                checked = useBtHid,
                                onCheckedChange = { enabled ->
                                    if (enabled) {
                                        if (service?.hidController?.isBluetoothEnabled() == true) {
                                            useBtHid = true
                                            service.hidController.start(service.applicationContext)
                                        } else {
                                            enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                                        }
                                    } else {
                                        useBtHid = false
                                        service?.hidController?.stop()
                                    }
                                }
                            )
                            Spacer(Modifier.width(6.dp))
                            val act = LocalContext.current as? android.app.Activity
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Color(0xFF2B1418),
                                border = BorderStroke(1.dp, Color(0xFFF87171).copy(alpha = 0.7f)),
                                modifier = Modifier.clickable {
                                    act?.stopService(Intent(act, OmniSyncService::class.java))
                                    act?.finishAndRemoveTask()
                                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                        android.os.Process.killProcess(android.os.Process.myPid())
                                    }, 120L)
                                }
                            ) {
                                Text(
                                    "Quit",
                                    color = Color(0xFFF87171),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }

                    AnimatedVisibility(visible = showTopDevices) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF0F141B))
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Connected & Nearby", style = MaterialTheme.typography.labelMedium, color = AccentCyan)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Auto-Connect", style = MaterialTheme.typography.labelSmall, color = MutedText)
                                    Spacer(Modifier.width(4.dp))
                                    Switch(checked = autoConnect, onCheckedChange = { service?.transport?.setAutoConnectNearby(it) })
                                    Spacer(Modifier.width(6.dp))
                                    OutlinedButton(
                                        onClick = { service?.transport?.discoverAll() },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.height(30.dp)
                                    ) { Text("Scan", fontSize = 11.sp) }
                                }
                            }

                            connectedPeers.forEach { cp ->
                                Surface(
                                    color = Color(0xFF13221F),
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, EmeraldOk.copy(alpha = 0.6f))
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text("● ${cp.name}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                            Text("${cp.kind.name} • Ready", fontSize = 11.sp, color = EmeraldOk)
                                        }
                                        OutlinedButton(
                                            onClick = { service?.transport?.disconnectPeer(cp.id) },
                                            modifier = Modifier.height(30.dp),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                        ) { Text("Disconnect", fontSize = 11.sp, color = Color(0xFFF87171)) }
                                    }
                                }
                            }

                            peers.forEach { peer ->
                                Surface(
                                    color = CardDark,
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, BorderDark),
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        if (useBtHid && peer.kind == TransportKind.BLUETOOTH_RFCOMM && peer.btDevice != null) {
                                            service?.hidController?.connectHost(peer.btDevice)
                                        } else {
                                            service?.transport?.connectPeer(peer)
                                        }
                                    }
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text("${peer.name}${if (peer.isSaved) " ★" else ""}", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                            Text("${peer.kind.name} • ${peer.address}", fontSize = 11.sp, color = MutedText)
                                        }
                                        Text("Connect →", fontSize = 11.sp, color = AccentCyan)
                                    }
                                }
                            }
                        }
                    }

                    if (!fileStatus.isNullOrEmpty()) {
                        Text(
                            fileStatus!!,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF0E2938))
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = AccentCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        },
        bottomBar = {
            NavigationBar(containerColor = CardDark, modifier = Modifier.navigationBarsPadding()) {
                val activePage = if (isTv) tvPage else pagerState.currentPage
                listOf("Trackpad", "Keyboard", "Devices", "Files", "Clipboard").forEachIndexed { idx, label ->
                    NavigationBarItem(
                        selected = activePage == idx,
                        onClick = {
                            if (isTv) tvPage = idx else uiScope.launch { pagerState.animateScrollToPage(idx) }
                        },
                        icon = {
                            Text(
                                when (idx) {
                                    0 -> "🖱"
                                    1 -> "⌨"
                                    2 -> "📱"
                                    3 -> "📁"
                                    else -> "📋"
                                },
                                fontSize = 16.sp
                            )
                        },
                        label = { Text(label, fontSize = 11.sp, maxLines = 1) }
                    )
                }
            }
        }
    ) { padding ->
        if (isTv) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(10.dp)
            ) {
                when (tvPage) {
                    0 -> TouchpadScreen(service, useBtHid)
                    1 -> UnifiedInputScreen(service, useBtHid)
                    2 -> DevicesGroupScreen(service, useBtHid, themeMode, onThemeChange)
                    3 -> FilesTransferScreen(service, onGoDevices = { tvPage = 2 })
                    4 -> ClipboardSetupScreen(service)
                }
            }
        } else {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = pagerState.currentPage != 0,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(10.dp)
            ) { page ->
                when (page) {
                    0 -> TouchpadScreen(service, useBtHid)
                    1 -> UnifiedInputScreen(service, useBtHid)
                    2 -> DevicesGroupScreen(service, useBtHid, themeMode, onThemeChange)
                    3 -> FilesTransferScreen(service, onGoDevices = { uiScope.launch { pagerState.animateScrollToPage(2) } })
                    4 -> ClipboardSetupScreen(service)
                }
            }
        }
    }
}

@Composable
fun TouchpadScreen(service: OmniSyncService?, useBtHid: Boolean) {
    var lastSendNs by remember { mutableStateOf(0L) }
    var accDx by remember { mutableStateOf(0f) }
    var accDy by remember { mutableStateOf(0f) }
    var sensitivity by remember { mutableFloatStateOf(1.5f) }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Speed", style = MaterialTheme.typography.labelSmall, color = MutedText)
            Slider(
                value = sensitivity,
                onValueChange = { sensitivity = it },
                valueRange = 0.6f..3.0f,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
            )
            Text("${String.format("%.1f", sensitivity)}x", style = MaterialTheme.typography.labelSmall, color = AccentCyan)
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(CardDark, RoundedCornerShape(20.dp))
                .border(1.dp, BorderDark, RoundedCornerShape(20.dp))
                .pointerInput(useBtHid, service, sensitivity) {
                    awaitEachGesture {
                        val first = awaitFirstDown(requireUnconsumed = false)
                        val startTime = System.currentTimeMillis()
                        var totalMoved = 0f
                        var maxPointers = 1

                        while (true) {
                            val event = awaitPointerEvent()
                            val active = event.changes.filter { it.pressed }
                            if (active.size > maxPointers) maxPointers = active.size
                            if (active.isEmpty()) {
                                val elapsed = System.currentTimeMillis() - startTime
                                if (elapsed < 220 && totalMoved < 18f) {
                                    val btn = if (maxPointers >= 2) "right" else "left"
                                    if (useBtHid) {
                                        val mask: Byte = if (maxPointers >= 2) 2 else 1
                                        service?.hidController?.sendMouseReport(mask, 0, 0)
                                        service?.hidController?.sendMouseReport(0, 0, 0)
                                    } else {
                                        service?.transport?.sendInput(OmniPacket.mouseBtn(btn, "click"))
                                    }
                                }
                                break
                            }

                            val p = active.first()
                            val dx = p.position.x - p.previousPosition.x
                            val dy = p.position.y - p.previousPosition.y
                            totalMoved += kotlin.math.abs(dx) + kotlin.math.abs(dy)

                            if (active.size >= 2) {
                                val scrollY = (dy / 16f).roundToInt()
                                if (scrollY != 0) {
                                    if (useBtHid) {
                                        service?.hidController?.sendMouseReport(0, 0, 0, -scrollY)
                                    } else {
                                        service?.transport?.sendInput(OmniPacket.mouseScroll(0, -scrollY))
                                    }
                                }
                            } else {
                                accDx += dx * sensitivity
                                accDy += dy * sensitivity
                                val now = System.nanoTime()
                                if (now - lastSendNs >= 8_000_000L) {
                                    val sendX = accDx.roundToInt()
                                    val sendY = accDy.roundToInt()
                                    if (sendX != 0 || sendY != 0) {
                                        accDx -= sendX
                                        accDy -= sendY
                                        lastSendNs = now
                                        if (useBtHid) {
                                            service?.hidController?.sendMouseReport(0, sendX, sendY)
                                        } else {
                                            service?.transport?.sendInput(OmniPacket.mouseMove(sendX, sendY))
                                        }
                                    }
                                }
                            }
                            p.consume()
                        }
                        first.consume()
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Touchpad", style = MaterialTheme.typography.titleMedium, color = MutedText)
                Spacer(Modifier.height(4.dp))
                Text(
                    "1-finger tap = Left • 2-finger tap = Right • 2-finger drag = Scroll",
                    color = Color(0xFF5A6573),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    if (useBtHid) {
                        service?.hidController?.sendMouseReport(1, 0, 0)
                        service?.hidController?.sendMouseReport(0, 0, 0)
                    } else service?.transport?.sendInput(OmniPacket.mouseBtn("left", "click"))
                },
                modifier = Modifier.weight(2f).height(52.dp),
                shape = RoundedCornerShape(14.dp)
            ) { Text("Left Click") }

            OutlinedButton(
                onClick = {
                    if (useBtHid) {
                        service?.hidController?.sendMouseReport(4, 0, 0)
                        service?.hidController?.sendMouseReport(0, 0, 0)
                    } else service?.transport?.sendInput(OmniPacket.mouseBtn("middle", "click"))
                },
                modifier = Modifier.weight(1f).height(52.dp),
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(0.dp)
            ) { Text("Mid") }

            OutlinedButton(
                onClick = {
                    if (useBtHid) {
                        service?.hidController?.sendMouseReport(2, 0, 0)
                        service?.hidController?.sendMouseReport(0, 0, 0)
                    } else service?.transport?.sendInput(OmniPacket.mouseBtn("right", "click"))
                },
                modifier = Modifier.weight(2f).height(52.dp),
                shape = RoundedCornerShape(14.dp)
            ) { Text("Right Click") }
        }
    }
}

@Composable
fun UnifiedInputScreen(service: OmniSyncService?, useBtHid: Boolean) {
    var mode by remember { mutableIntStateOf(0) } // 0=QWERTY, 1=Numpad, 2=TV Remote
    var keyHeightDp by remember { mutableFloatStateOf(44f) }
    var typedText by remember { mutableStateOf("") }
    var showTogglesInQwerty by remember { mutableStateOf(true) }

    fun sendKey(key: String) {
        if (useBtHid) service?.hidController?.sendNamedKey(key)
        else service?.transport?.sendInput(OmniPacket.keyEvent(key, "tap"))
    }
    fun sendText(txt: String) {
        if (useBtHid) txt.forEach { service?.hidController?.sendNamedKey(it.toString()) }
        else service?.transport?.sendInput(OmniPacket.keyText(txt))
    }
    fun sendCombo(vararg keys: String) {
        if (!useBtHid) service?.transport?.sendInput(OmniPacket.keyCombo(*keys))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Mode Switcher: QWERTY | Numpad | TV Remote
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("QWERTY", "Numpad", "Media").forEachIndexed { idx, label ->
                FilterChip(
                    selected = mode == idx,
                    onClick = { mode = idx },
                    label = { Text(label) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Resizable Key Size Slider (for QWERTY / Numpad)
        if (mode != 2) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Key Size", style = MaterialTheme.typography.labelSmall, color = MutedText)
                Slider(
                    value = keyHeightDp,
                    onValueChange = { keyHeightDp = it },
                    valueRange = 34f..64f,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
                Text("${keyHeightDp.roundToInt()}dp", style = MaterialTheme.typography.labelSmall, color = AccentCyan)
            }
        }

        when (mode) {
            0 -> {
                if (showTogglesInQwerty) {
                    Card(colors = CardDefaults.cardColors(containerColor = CardDark), border = BorderStroke(1.dp, BorderDark)) {
                        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Remote Toggles", style = MaterialTheme.typography.labelMedium, color = AccentCyan)
                                Text(
                                    "✕",
                                    color = MutedText,
                                    modifier = Modifier.clickable { showTogglesInQwerty = false }.padding(horizontal = 6.dp)
                                )
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                RemoteBtn("Hotspot", Modifier.weight(1f)) { service?.transport?.sendRemoteToggle("hotspot") }
                                RemoteBtn("Tether", Modifier.weight(1f)) { service?.transport?.sendRemoteToggle("tethering") }
                                RemoteBtn("Data", Modifier.weight(1f)) { service?.transport?.sendRemoteToggle("mobile_data") }
                                RemoteBtn("BT", Modifier.weight(1f)) { service?.transport?.sendRemoteToggle("bluetooth") }
                                RemoteBtn("Wi-Fi", Modifier.weight(1f)) { service?.transport?.sendRemoteToggle("wifi") }
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                RemoteBtn("🔅 Bright-", Modifier.weight(1f)) { service?.transport?.sendRemoteToggle("bright_down") }
                                RemoteBtn("🔆 Bright+", Modifier.weight(1f)) { service?.transport?.sendRemoteToggle("bright_up") }
                            }
                        }
                    }
                } else {
                    FilterChip(
                        selected = false,
                        onClick = { showTogglesInQwerty = true },
                        label = { Text("Show Remote Toggles") }
                    )
                }

                val ctxInput = LocalContext.current
                val isTvInput = remember { isAndroidTv(ctxInput) }
                var editTypedOpen by remember { mutableStateOf(false) }
                if (editTypedOpen) {
                    var tmp by remember { mutableStateOf("") }
                    AlertDialog(
                        onDismissRequest = { editTypedOpen = false },
                        title = { Text("Send Text") },
                        text = { OutlinedTextField(value = tmp, onValueChange = { tmp = it }, singleLine = true) },
                        confirmButton = {
                            Button(onClick = { if (tmp.isNotEmpty()) sendText(tmp); editTypedOpen = false }) { Text("Send") }
                        },
                        dismissButton = {
                            TextButton(onClick = { editTypedOpen = false }) { Text("Cancel") }
                        }
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isTvInput) {
                        OutlinedButton(onClick = { editTypedOpen = true }, modifier = Modifier.weight(1f)) {
                            Text("Tap to Type & Send Text...")
                        }
                    } else {
                        OutlinedTextField(
                            value = typedText,
                            onValueChange = { newVal ->
                                if (newVal.length > typedText.length) sendText(newVal.substring(typedText.length))
                                else if (newVal.length < typedText.length) sendKey("backspace")
                                typedText = newVal
                            },
                            placeholder = { Text("Type using phone keyboard...") },
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                    }
                    Button(onClick = { sendKey("enter") }, modifier = Modifier.height(54.dp)) { Text("⏎") }
                }

                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    KeyCap("Esc", height = keyHeightDp.dp) { sendKey("esc") }
                    KeyCap("Copy", tint = AccentCyan, height = keyHeightDp.dp) { sendCombo("ctrl", "c") }
                    KeyCap("Paste", tint = AccentCyan, height = keyHeightDp.dp) { sendCombo("ctrl", "v") }
                    KeyCap("Cut", height = keyHeightDp.dp) { sendCombo("ctrl", "x") }
                    KeyCap("Undo", height = keyHeightDp.dp) { sendCombo("ctrl", "z") }
                    KeyCap("Alt+Tab", height = keyHeightDp.dp) { sendCombo("alt", "tab") }
                    (1..12).forEach { n -> KeyCap("F$n", height = keyHeightDp.dp) { sendKey("f$n") } }
                }

                Card(colors = CardDefaults.cardColors(containerColor = CardDark), border = BorderStroke(1.dp, BorderDark)) {
                    Column(modifier = Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        val rows = listOf(
                            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
                            listOf("Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P"),
                            listOf("A", "S", "D", "F", "G", "H", "J", "K", "L"),
                            listOf("Z", "X", "C", "V", "B", "N", "M")
                        )
                        rows.forEachIndexed { rIdx, row ->
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (rIdx == 3) KeyCap("Shift", Modifier.weight(1.3f), height = keyHeightDp.dp) { sendKey("shift") }
                                row.forEach { ch -> KeyCap(ch, Modifier.weight(1f), height = keyHeightDp.dp) { sendText(ch.lowercase()) } }
                                if (rIdx == 3) KeyCap("⌫", Modifier.weight(1.3f), height = keyHeightDp.dp) { sendKey("backspace") }
                            }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            KeyCap("Ctrl", Modifier.weight(1.2f), height = keyHeightDp.dp) { sendKey("ctrl") }
                            KeyCap("Win", Modifier.weight(1.1f), height = keyHeightDp.dp) { sendKey("win") }
                            KeyCap("Alt", Modifier.weight(1.1f), height = keyHeightDp.dp) { sendKey("alt") }
                            KeyCap("Space", Modifier.weight(3.2f), height = keyHeightDp.dp) { sendKey("space") }
                            KeyCap("Tab", Modifier.weight(1.1f), height = keyHeightDp.dp) { sendKey("tab") }
                            KeyCap("Del", Modifier.weight(1.1f), height = keyHeightDp.dp) { sendKey("del") }
                            KeyCap("Enter", Modifier.weight(1.4f), AccentCyan, height = keyHeightDp.dp) { sendKey("enter") }
                        }
                    }
                }
            }

            1 -> {
                // Dedicated Number Pad
                Card(colors = CardDefaults.cardColors(containerColor = CardDark), border = BorderStroke(1.dp, BorderDark)) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            listOf("7", "8", "9", "/"),
                            listOf("4", "5", "6", "*"),
                            listOf("1", "2", "3", "-"),
                            listOf("0", ".", "⌫", "+")
                        ).forEach { row ->
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { k ->
                                    KeyCap(k, Modifier.weight(1f), height = keyHeightDp.dp) {
                                        if (k == "⌫") sendKey("backspace") else sendText(k)
                                    }
                                }
                            }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            KeyCap("Tab", Modifier.weight(1f), height = keyHeightDp.dp) { sendKey("tab") }
                            KeyCap("Enter", Modifier.weight(2f), AccentCyan, height = keyHeightDp.dp) { sendKey("enter") }
                        }
                    }
                }
            }

            2 -> {
                // Multimedia & TV Remote (matches reference Multimedia layout)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RemoteBtn("🔇 Mute", Modifier.weight(1f)) { sendKey("vol_mute") }
                    RemoteBtn("🔉 Vol -", Modifier.weight(1f)) { sendKey("vol_down") }
                    RemoteBtn("🔊 Vol +", Modifier.weight(1f)) { sendKey("vol_up") }
                    RemoteBtn("🔒 Lock", Modifier.weight(1f)) { sendCombo("win", "l") }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RemoteBtn("⏮ Prev", Modifier.weight(1f)) { sendKey("prev_track") }
                    RemoteBtn("Next ⏭", Modifier.weight(1f)) { sendKey("next_track") }
                }

                Card(
                    colors = CardDefaults.cardColors(containerColor = CardDark),
                    border = BorderStroke(1.dp, BorderDark),
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp).fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(onClick = { sendKey("up") }, shape = RoundedCornerShape(14.dp), modifier = Modifier.size(68.dp, 54.dp)) { Text("▲", fontSize = 20.sp) }
                        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Button(onClick = { sendKey("left") }, shape = RoundedCornerShape(14.dp), modifier = Modifier.size(68.dp, 54.dp)) { Text("◀", fontSize = 20.sp) }
                            Button(
                                onClick = { sendKey("ok") },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.size(76.dp, 58.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = EmeraldOk, contentColor = Color.Black)
                            ) { Text("OK", fontWeight = FontWeight.Bold, fontSize = 16.sp) }
                            Button(onClick = { sendKey("right") }, shape = RoundedCornerShape(14.dp), modifier = Modifier.size(68.dp, 54.dp)) { Text("▶", fontSize = 20.sp) }
                        }
                        Button(onClick = { sendKey("down") }, shape = RoundedCornerShape(14.dp), modifier = Modifier.size(68.dp, 54.dp)) { Text("▼", fontSize = 20.sp) }
                    }
                }

                Button(
                    onClick = { sendKey("play_pause") },
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldOk, contentColor = Color.Black)
                ) { Text("⏯  Play / Pause", fontWeight = FontWeight.Bold, fontSize = 15.sp) }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RemoteBtn("⬅ Back", Modifier.weight(1f)) { sendKey("back") }
                    RemoteBtn("🏠 Home", Modifier.weight(1f)) { sendKey("home") }
                    RemoteBtn("Esc", Modifier.weight(1f)) { sendKey("esc") }
                }

                Card(colors = CardDefaults.cardColors(containerColor = CardDark), border = BorderStroke(1.dp, BorderDark)) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Remote Device Toggles", style = MaterialTheme.typography.labelLarge, color = AccentCyan)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            RemoteBtn("📡 Hotspot", Modifier.weight(1f)) { service?.transport?.sendRemoteToggle("hotspot") }
                            RemoteBtn("🔗 Tether", Modifier.weight(1f)) { service?.transport?.sendRemoteToggle("tethering") }
                            RemoteBtn("📶 Data", Modifier.weight(1f)) { service?.transport?.sendRemoteToggle("mobile_data") }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            RemoteBtn("ᛒ Bluetooth", Modifier.weight(1f)) { service?.transport?.sendRemoteToggle("bluetooth") }
                            RemoteBtn("🌐 Wi-Fi", Modifier.weight(1f)) { service?.transport?.sendRemoteToggle("wifi") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyCap(
    label: String,
    modifier: Modifier = Modifier,
    tint: Color = Color(0xFFF0F6FC),
    height: Dp = 44.dp,
    onClick: () -> Unit
) {
    Surface(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        color = KeyDark,
        border = BorderStroke(1.dp, BorderDark),
        shape = RoundedCornerShape(8.dp)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp)) {
            Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = tint, maxLines = 1)
        }
    }
}

@Composable
private fun RemoteBtn(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(44.dp),
        shape = RoundedCornerShape(12.dp),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
    ) {
        Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun DevicesGroupScreen(
    service: OmniSyncService?,
    useBtHid: Boolean,
    themeMode: OmniThemeMode = OmniThemeMode.DARK,
    onThemeChange: (OmniThemeMode) -> Unit = {}
) {
    val ctx = LocalContext.current
    val peers by (service?.transport?.peers?.collectAsState() ?: remember { mutableStateOf(emptyList()) })
    val connected by (service?.transport?.connectedPeers?.collectAsState() ?: remember { mutableStateOf(emptyList()) })
    val activeTargetId by (service?.transport?.activeTargetId?.collectAsState() ?: remember { mutableStateOf<String?>(null) })
    val groupName by (service?.transport?.groupName?.collectAsState() ?: remember { mutableStateOf("default") })
    val localIps by (service?.transport?.localIps?.collectAsState() ?: remember { mutableStateOf("...") })
    val autoConnect by (service?.transport?.autoConnectNearby?.collectAsState() ?: remember { mutableStateOf(true) })

    var manualInput by remember { mutableStateOf("192.168.43.1") }
    var groupInput by remember(groupName) { mutableStateOf(groupName) }
    var showSettings by remember { mutableStateOf(false) }

    val lanPeers = peers.filter { it.kind == TransportKind.LAN_OR_HOTSPOT }
    val p2pPeers = peers.filter { it.kind == TransportKind.WIFI_DIRECT }
    val btPeers = peers.filter { it.kind == TransportKind.BLUETOOTH_RFCOMM }

    LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), border = BorderStroke(1.dp, BorderDark)) {
                Row(
                    modifier = Modifier.padding(10.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("This Device: ${Build.MODEL}", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
                        Text("IP: $localIps  •  TCP :45121", style = MaterialTheme.typography.bodySmall, color = MutedText)
                    }
                    OutlinedButton(onClick = { showSettings = !showSettings }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                        Text(if (showSettings) "Close ⚙" else "⚙ Settings", fontSize = 12.sp)
                    }
                }
            }
        }

        if (showSettings) {
            item {
                val canWriteSys = Settings.System.canWrite(ctx)
                val hasOverlay = AutoClipboardEngine.canDrawOverlays(ctx)
                val hasAcc = AutoClipboardEngine.isAccessibilityEnabled(ctx)
                val scanSec by (service?.transport?.scanIntervalSec ?: remember { kotlinx.coroutines.flow.MutableStateFlow(15) }).collectAsState()
                val preferLan by (service?.transport?.preferLanOverBt ?: remember { kotlinx.coroutines.flow.MutableStateFlow(true) }).collectAsState()
                val autoAcceptFiles by (service?.transport?.autoAcceptFiles ?: remember { kotlinx.coroutines.flow.MutableStateFlow(true) }).collectAsState()
                val settingsPrefs = remember { ctx.getSharedPreferences("omnisync_peers", Context.MODE_PRIVATE) }
                var autoSyncClip by remember { mutableStateOf(settingsPrefs.getBoolean("auto_sync_clipboard", true)) }
                var fileNotifs by remember { mutableStateOf(settingsPrefs.getBoolean("file_notifications", true)) }
                var clipNotifs by remember { mutableStateOf(settingsPrefs.getBoolean("clipboard_notifications", false)) }

                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary)) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("App Theme", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OmniThemeMode.entries.forEach { m ->
                                FilterChip(
                                    selected = themeMode == m,
                                    onClick = { onThemeChange(m) },
                                    label = { Text(m.label) }
                                )
                            }
                        }

                        Box(Modifier.fillMaxWidth().height(1.dp).background(BorderDark))
                        Text("Network & Discovery", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Text("Auto-Scan Interval", fontSize = 12.sp, color = MutedText)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(5, 10, 15, 30).forEach { sec ->
                                FilterChip(
                                    selected = scanSec == sec,
                                    onClick = { service?.transport?.setScanIntervalSec(sec) },
                                    label = { Text("${sec}s") }
                                )
                            }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Auto-Connect Nearby", fontSize = 13.sp)
                            Switch(checked = autoConnect, onCheckedChange = { service?.transport?.setAutoConnectNearby(it) })
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Prefer Wi-Fi / LAN over Bluetooth", fontSize = 13.sp)
                            Switch(checked = preferLan, onCheckedChange = { service?.transport?.setPreferLanOverBt(it) })
                        }

                        Box(Modifier.fillMaxWidth().height(1.dp).background(BorderDark))
                        Text("Files & Notifications", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Auto-Accept Incoming Files", fontSize = 13.sp)
                            Switch(checked = autoAcceptFiles, onCheckedChange = { service?.transport?.setAutoAcceptFiles(it) })
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("File Transfer Notifications", fontSize = 13.sp)
                            Switch(checked = fileNotifs, onCheckedChange = {
                                fileNotifs = it
                                settingsPrefs.edit().putBoolean("file_notifications", it).apply()
                            })
                        }
                        Text("Save Folder: Downloads/OmniSync", fontSize = 11.sp, color = MutedText)

                        Box(Modifier.fillMaxWidth().height(1.dp).background(BorderDark))
                        Text("Clipboard Sync", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Auto-Sync Clipboard", fontSize = 13.sp)
                            Switch(checked = autoSyncClip, onCheckedChange = {
                                autoSyncClip = it
                                settingsPrefs.edit().putBoolean("auto_sync_clipboard", it).apply()
                            })
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Clipboard Sync Alerts", fontSize = 13.sp)
                            Switch(checked = clipNotifs, onCheckedChange = {
                                clipNotifs = it
                                settingsPrefs.edit().putBoolean("clipboard_notifications", it).apply()
                            })
                        }

                        Box(Modifier.fillMaxWidth().height(1.dp).background(BorderDark))
                        Text("Permissions & One-Time ADB", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = canWriteSys,
                                onClick = { ctx.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}"))) },
                                label = { Text(if (canWriteSys) "Write Settings ✓" else "Write Settings") }
                            )
                            FilterChip(
                                selected = hasOverlay,
                                onClick = { ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))) },
                                label = { Text(if (hasOverlay) "Overlay ✓" else "Overlay") }
                            )
                            FilterChip(
                                selected = hasAcc,
                                onClick = { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                                label = { Text(if (hasAcc) "Accessibility ✓" else "Accessibility") }
                            )
                            FilterChip(
                                selected = false,
                                onClick = {
                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(
                                        ClipData.newPlainText(
                                            "ADB",
                                            "adb shell pm grant com.omnisync.app android.permission.READ_LOGS && adb shell pm grant com.omnisync.app android.permission.WRITE_SECURE_SETTINGS && adb shell appops set com.omnisync.app SYSTEM_ALERT_WINDOW allow && adb shell appops set com.omnisync.app WRITE_SETTINGS allow"
                                        )
                                    )
                                },
                                label = { Text("Copy Full ADB Cmd") }
                            )
                        }
                    }
                }
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { service?.transport?.discoverAll() }, modifier = Modifier.weight(1f)) {
                    Text("Discover All")
                }
                OutlinedButton(onClick = { service?.transport?.disconnectAll() }) {
                    Text("Disconnect All")
                }
            }
        }

        item {
val isTvDev = remember { isAndroidTv(ctx) }
            var editManualOpen by remember { mutableStateOf(false) }
            if (editManualOpen) {
                var tmp by remember { mutableStateOf(manualInput) }
                AlertDialog(
                    onDismissRequest = { editManualOpen = false },
                    title = { Text("Manual IP or BT MAC") },
                    text = { OutlinedTextField(value = tmp, onValueChange = { tmp = it }, singleLine = true) },
                    confirmButton = {
                        Button(onClick = { manualInput = tmp; editManualOpen = false }) { Text("Done") }
                    },
                    dismissButton = {
                        TextButton(onClick = { editManualOpen = false }) { Text("Cancel") }
                    }
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isTvDev) {
                    OutlinedButton(onClick = { editManualOpen = true }, modifier = Modifier.weight(1f)) {
                        Text("IP/MAC: $manualInput", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    OutlinedTextField(
                        value = manualInput,
                        onValueChange = { manualInput = it },
                        label = { Text("Manual IP or BT MAC") },
                        placeholder = { Text("192.168.1.5 or 30:03:C8:3D:C3:46") },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                }
                Button(
                    onClick = { service?.transport?.connectManual(manualInput) },
                    modifier = Modifier.align(Alignment.CenterVertically),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) { Text("Connect") }
                if (manualInput.contains(":")) {
                    OutlinedButton(
                        onClick = {
                            service?.hidController?.start(ctx.applicationContext)
                            service?.hidController?.connectHidByMac(manualInput)
                        },
                        modifier = Modifier.align(Alignment.CenterVertically),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                    ) { Text("HID") }
                }
            }
        }

        item {
val isTvDev = remember { isAndroidTv(ctx) }
            var editGroupOpen by remember { mutableStateOf(false) }
            if (editGroupOpen) {
                var tmp by remember { mutableStateOf(groupInput) }
                AlertDialog(
                    onDismissRequest = { editGroupOpen = false },
                    title = { Text("Group Name") },
                    text = { OutlinedTextField(value = tmp, onValueChange = { tmp = it }, singleLine = true) },
                    confirmButton = {
                        Button(onClick = { groupInput = tmp; editGroupOpen = false }) { Text("Done") }
                    },
                    dismissButton = {
                        TextButton(onClick = { editGroupOpen = false }) { Text("Cancel") }
                    }
                )
            }
            Card(colors = CardDefaults.cardColors(containerColor = CardDark), border = BorderStroke(1.dp, BorderDark)) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Multi-Device Clipboard Group", style = MaterialTheme.typography.titleSmall, color = AccentCyan)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (isTvDev) {
                            OutlinedButton(onClick = { editGroupOpen = true }, modifier = Modifier.weight(1f)) {
                                Text("Group: $groupInput", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        } else {
                            OutlinedTextField(
                                value = groupInput,
                                onValueChange = { groupInput = it },
                                label = { Text("Group Name") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                        }
                        Button(
                            onClick = { service?.transport?.setGroupName(groupInput) },
                            modifier = Modifier.align(Alignment.CenterVertically)
                        ) { Text("Apply") }
                    }
                }
            }
        }

        if (connected.isNotEmpty()) {
            item { Text("Connected Devices", style = MaterialTheme.typography.labelLarge, color = EmeraldOk) }
            items(connected, key = { "conn_${it.id}" }) { peer ->
                val isTarget = peer.id == activeTargetId
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF13221F)),
                    border = BorderStroke(1.dp, EmeraldOk.copy(alpha = 0.5f))
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(peer.name, fontWeight = FontWeight.Bold, color = Color.White)
                                Text("${peer.kind.name} • ${peer.address}", style = MaterialTheme.typography.bodySmall, color = MutedText)
                            }
                            OutlinedButton(
                                onClick = { service?.transport?.disconnectPeer(peer.id) },
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFF87171))
                            ) { Text("Disconnect") }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilterChip(
                                selected = isTarget,
                                onClick = { service?.transport?.setActiveTarget(peer.id) },
                                label = { Text(if (isTarget) "Active Input Target ✓" else "Set Input Target") }
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Group Clip", style = MaterialTheme.typography.labelSmall, color = MutedText)
                                Spacer(Modifier.width(4.dp))
                                Switch(checked = peer.inGroup, onCheckedChange = { service?.transport?.togglePeerGroup(peer.id, it) })
                            }
                        }
                    }
                }
            }
        }

        item { Text("📶 LAN / Wi-Fi / Hotspot (${lanPeers.size})", style = MaterialTheme.typography.labelLarge, color = AccentCyan) }
        if (lanPeers.isEmpty()) {
            item { Text("No LAN/Wi-Fi peers found yet. Tap Discover All or enter IP.", style = MaterialTheme.typography.bodySmall, color = MutedText) }
        } else {
            items(lanPeers, key = { it.id }) { peer ->
                PeerCard(peer) { service?.transport?.connectPeer(peer) }
            }
        }

        item { Text("📡 Wi-Fi Direct (${p2pPeers.size})", style = MaterialTheme.typography.labelLarge, color = AccentCyan) }
        item {
            val p2pGroupInfo by (service?.transport?.wifiDirectGroupInfo
                ?: remember { kotlinx.coroutines.flow.MutableStateFlow<String?>(null) }).collectAsState()
            val isTvP2p = remember { isAndroidTv(ctx) }
            var wifiDirectPass by remember { mutableStateOf("00000000") }
            var editPassOpen by remember { mutableStateOf(false) }
            if (editPassOpen) {
                var tmp by remember { mutableStateOf(wifiDirectPass) }
                AlertDialog(
                    onDismissRequest = { editPassOpen = false },
                    title = { Text("Wi-Fi Direct Password (8+ chars)") },
                    text = { OutlinedTextField(value = tmp, onValueChange = { tmp = it }, singleLine = true) },
                    confirmButton = {
                        Button(onClick = {
                            if (tmp.trim().length >= 8) wifiDirectPass = tmp.trim()
                            editPassOpen = false
                        }) { Text("Done") }
                    },
                    dismissButton = {
                        TextButton(onClick = { editPassOpen = false }) { Text("Cancel") }
                    }
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (isTvP2p) {
                        OutlinedButton(onClick = { editPassOpen = true }, modifier = Modifier.weight(1f)) {
                            Text("Pass: $wifiDirectPass", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    } else {
                        OutlinedTextField(
                            value = wifiDirectPass,
                            onValueChange = { wifiDirectPass = it },
                            label = { Text("Group Password (8+ chars)") },
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                    }
                    Button(onClick = { service?.transport?.createWifiDirectGroup(wifiDirectPass) }) {
                        Text("Host Group")
                    }
                }
                if (!p2pGroupInfo.isNullOrBlank()) {
                    Text(p2pGroupInfo!!, style = MaterialTheme.typography.bodySmall, color = EmeraldOk, fontWeight = FontWeight.SemiBold)
                }
                Text(
                    "On TV: tap Host Group (default pass: 00000000). On Phone: tap Discover All → tap TV below (or join SSID above).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MutedText
                )
            }
        }
        if (p2pPeers.isEmpty()) {
            item { Text("No Wi-Fi Direct peers found (Location must be ON).", style = MaterialTheme.typography.bodySmall, color = MutedText) }
        } else {
            items(p2pPeers, key = { it.id }) { peer ->
                PeerCard(peer) { service?.transport?.connectPeer(peer) }
            }
        }

        item { Text("ᛒ Bluetooth (${btPeers.size})", style = MaterialTheme.typography.labelLarge, color = AccentCyan) }
        item {
            val hidStatus by (service?.hidController?.status ?: remember { kotlinx.coroutines.flow.MutableStateFlow("HID Idle") }).collectAsState()
            Card(colors = CardDefaults.cardColors(containerColor = CardDark), border = BorderStroke(1.dp, AccentCyan.copy(alpha = 0.5f))) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Android TV / Driverless Bluetooth HID", style = MaterialTheme.typography.labelMedium, color = AccentCyan)
                    Text("Status: $hidStatus", style = MaterialTheme.typography.bodySmall, color = MutedText)
                    Button(
                        onClick = {
                            if (service?.hidController?.isBluetoothEnabled() != true) {
                                ctx.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                            } else {
                                service.hidController.start(ctx.applicationContext)
                                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                    val discIntent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                                        putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
                                    }
                                    runCatching { ctx.startActivity(discIntent) }
                                }, 350L)
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("📡 Make Discoverable for TV (300s)")
                    }
                    Text(
                        "Tap above → tap Allow on the popup → On Android TV open Settings → Remotes & Accessories → Add accessory.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MutedText
                    )
                }
            }
        }
        if (btPeers.isEmpty()) {
            item { Text("No Bluetooth devices found.", style = MaterialTheme.typography.bodySmall, color = MutedText) }
        } else {
            items(btPeers, key = { it.id }) { peer ->
                PeerCard(peer) {
                    if (useBtHid && peer.btDevice != null) service?.hidController?.connectHost(peer.btDevice)
                    else service?.transport?.connectPeer(peer)
                }
            }
        }
    }
}

@Composable
private fun PeerCard(peer: com.omnisync.app.transport.DiscoveredPeer, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = CardDark),
        border = BorderStroke(1.dp, BorderDark)
    ) {
        Row(
            modifier = Modifier.padding(12.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("${peer.name}${if (peer.isSaved) " ★" else ""}", fontWeight = FontWeight.SemiBold)
                Text(peer.address, style = MaterialTheme.typography.bodySmall, color = MutedText)
            }
            Text("Connect →", color = AccentCyan, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
fun FilesTransferScreen(service: OmniSyncService?, onGoDevices: () -> Unit) {
    val connected by (service?.transport?.connectedPeers?.collectAsState() ?: remember { mutableStateOf(emptyList()) })
    val fileProgress by (service?.transport?.fileProgress?.collectAsState() ?: remember { mutableStateOf<Pair<String, Int>?>(null) })
    val fileStatus by (service?.transport?.fileTransferStatus?.collectAsState() ?: remember { mutableStateOf<String?>(null) })

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            service?.transport?.sendFiles(uris)
        }
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(
            onClick = { filePicker.launch(arrayOf("*/*")) },
            modifier = Modifier.fillMaxWidth().height(54.dp),
            colors = ButtonDefaults.buttonColors(containerColor = EmeraldOk, contentColor = Color.Black)
        ) { Text("📤 Pick & Send File(s) (High Speed)", fontWeight = FontWeight.Bold) }

        if (fileProgress != null) {
            Card(colors = CardDefaults.cardColors(containerColor = CardDark), border = BorderStroke(1.dp, AccentCyan)) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Transferring: ${fileProgress!!.first} (${fileProgress!!.second}%)", color = AccentCyan)
                    OutlinedButton(
                        onClick = { service?.transport?.cancelFileTransfer() },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFF87171)),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Cancel Transfer") }
                }
            }
        }

        if (!fileStatus.isNullOrEmpty()) {
            Text(fileStatus!!, style = MaterialTheme.typography.bodyMedium, color = EmeraldOk)
        }

        Card(colors = CardDefaults.cardColors(containerColor = CardDark), border = BorderStroke(1.dp, BorderDark)) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Transfer Info", style = MaterialTheme.typography.titleSmall, color = AccentCyan)
                Text(
                    if (connected.isNotEmpty()) "Connected (${connected.size}) — uses Wi-Fi Direct / LAN over Bluetooth automatically."
                    else "No device connected. Connect in the Devices tab first.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MutedText
                )
                Text("Received files are saved to: Downloads/OmniSync/", style = MaterialTheme.typography.bodySmall, color = MutedText)
                if (connected.isEmpty()) {
                    OutlinedButton(onClick = onGoDevices, modifier = Modifier.fillMaxWidth()) {
                        Text("Go to Devices Tab")
                    }
                }
            }
        }
    }
}

@Composable
fun ClipboardSetupScreen(service: OmniSyncService? = null) {
    val ctx = LocalContext.current
    val history by ClipboardStore.history.collectAsState()
    val hasReadLogs = AutoClipboardEngine.hasReadLogsPermission(ctx)
    val hasOverlay = AutoClipboardEngine.canDrawOverlays(ctx)
    val hasAcc = AutoClipboardEngine.isAccessibilityEnabled(ctx)
    val prefs = remember { ctx.getSharedPreferences("omnisync_peers", Context.MODE_PRIVATE) }
    var logcatEnabled by remember { mutableStateOf(prefs.getBoolean("enable_logcat_clip", Build.VERSION.SDK_INT < 33)) }

    LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Button(
                onClick = {
                    if (!ClipboardStore.tryReadAndSend(ctx, "Manual")) {
                        AutoClipboardEngine.launchFocusRead(ctx, "Manual")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = AccentCyan, contentColor = Color.Black)
            ) { Text("📋 Send Clipboard Now (Fallback)", fontWeight = FontWeight.Bold) }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = CardDark), border = BorderStroke(1.dp, BorderDark)) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Auto-Clipboard Setup (One-Time)", style = MaterialTheme.typography.titleSmall, color = AccentCyan)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = hasReadLogs,
                            onClick = {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("ADB", "adb shell pm grant com.omnisync.app android.permission.READ_LOGS"))
                            },
                            label = { Text(if (hasReadLogs) "ADB READ_LOGS ✓" else "Copy ADB cmd") }
                        )
                        FilterChip(
                            selected = hasOverlay,
                            onClick = { ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))) },
                            label = { Text(if (hasOverlay) "Overlay ✓" else "Overlay") }
                        )
                        FilterChip(
                            selected = hasAcc,
                            onClick = { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                            label = { Text(if (hasAcc) "Accessibility ✓" else "Accessibility") }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Logcat Watcher (Android 13+ asks once/session)", fontSize = 12.sp, color = Color.White)
                            Text("Keep OFF if using Accessibility + Overlay without prompt", fontSize = 11.sp, color = MutedText)
                        }
                        Switch(
                            checked = logcatEnabled,
                            onCheckedChange = {
                                logcatEnabled = it
                                service?.clipboardEngine?.setLogcatEnabled(it)
                            }
                        )
                    }
                    Text(
                        "One-Time ADB Guide:\n" +
                            "• Windows → Android (USB): Enable USB Debugging, run setup_adb_permissions.bat (or: adb shell pm grant com.omnisync.app android.permission.READ_LOGS)\n" +
                            "• Windows → Android TV (Wi-Fi): Enable Network/ADB Debugging on TV, then run:\n" +
                            "  adb connect <TV_IP>:5555\n" +
                            "  adb install OmniSync.apk\n" +
                            "  adb shell pm grant com.omnisync.app android.permission.READ_LOGS",
                        style = MaterialTheme.typography.bodySmall,
                        color = MutedText
                    )
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = CardDark), border = BorderStroke(1.dp, BorderDark)) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Text Selection Popup Fallback", style = MaterialTheme.typography.labelMedium, color = AccentCyan)
                    Text(
                        "Highlight text in any app → tap 'Copy to OmniSync' in the text edit popup menu to sync immediately.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MutedText
                    )
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Synced Clipboard Logs (${history.size})", style = MaterialTheme.typography.labelLarge, color = AccentCyan)
                if (history.isNotEmpty()) {
                    TextButton(
                        onClick = { ClipboardStore.clearHistory(ctx) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) { Text("Clear", fontSize = 12.sp, color = MutedText) }
                }
            }
        }

        items(history) { item ->
            val timeStr = remember(item.timestampMs) {
                java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                    .format(java.util.Date(item.timestampMs))
            }
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = CardDark),
                border = BorderStroke(1.dp, BorderDark)
            ) {
                Row(
                    modifier = Modifier.padding(10.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("${item.source} • $timeStr", style = MaterialTheme.typography.labelSmall, color = EmeraldOk)
                        Spacer(Modifier.height(2.dp))
                        Text(item.text, maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = {
                            ClipboardStore.copyFromHistory(ctx, item.text)
                            android.widget.Toast.makeText(ctx, "Copied to clipboard", android.widget.Toast.LENGTH_SHORT).show()
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("Copy", fontSize = 12.sp)
                    }
                }
            }
        }
    }
}
