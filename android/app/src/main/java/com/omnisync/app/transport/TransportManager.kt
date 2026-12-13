package com.omnisync.app.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Environment
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import com.omnisync.app.protocol.OmniPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class TransportKind { LAN_OR_HOTSPOT, WIFI_DIRECT, BLUETOOTH_RFCOMM, BLUETOOTH_HID }

data class DiscoveredPeer(
    val id: String,
    val name: String,
    val address: String,
    val kind: TransportKind,
    val btDevice: BluetoothDevice? = null,
    val p2pDevice: WifiP2pDevice? = null,
    val isSaved: Boolean = false
)

data class ConnectedPeer(
    val id: String,
    val name: String,
    val address: String,
    val kind: TransportKind,
    val inGroup: Boolean = true
)

private class PeerSession(
    val id: String,
    var name: String,
    val address: String,
    val kind: TransportKind,
    val closeable: Closeable,
    val output: OutputStream,
    var remoteDeviceId: String = "",
    var inGroup: Boolean = true,
    var job: Job? = null,
    @Volatile var replaced: Boolean = false
)

class TransportManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val deviceId: String,
    private val deviceName: String,
    private val onPacketReceived: (peerId: String, peerName: String, json: JSONObject) -> Unit
) {
    private val prefs = context.getSharedPreferences("omnisync_peers", Context.MODE_PRIVATE)

    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers.asStateFlow()

    private val _connectedPeers = MutableStateFlow<List<ConnectedPeer>>(emptyList())
    val connectedPeers: StateFlow<List<ConnectedPeer>> = _connectedPeers.asStateFlow()

    private val _savedPeerIds = MutableStateFlow<Set<String>>(loadSavedPeerIds())
    val savedPeerIds: StateFlow<Set<String>> = _savedPeerIds.asStateFlow()

    private val _activeTargetId = MutableStateFlow<String?>(null)
    val activeTargetId: StateFlow<String?> = _activeTargetId.asStateFlow()

    private val _connectionState = MutableStateFlow("Ready • Tap Discover")
    val connectionState: StateFlow<String> = _connectionState.asStateFlow()

    private val _groupName = MutableStateFlow("default")
    val groupName: StateFlow<String> = _groupName.asStateFlow()

    private val _fileTransferStatus = MutableStateFlow<String?>(null)
    val fileTransferStatus: StateFlow<String?> = _fileTransferStatus.asStateFlow()

    private val _fileProgress = MutableStateFlow<Pair<String, Int>?>(null)
    val fileProgress: StateFlow<Pair<String, Int>?> = _fileProgress.asStateFlow()

    private val _fileCompletedEvent = MutableStateFlow<String?>(null)
    val fileCompletedEvent: StateFlow<String?> = _fileCompletedEvent.asStateFlow()

    private val _localIps = MutableStateFlow(computeLocalIps())
    val localIps: StateFlow<String> = _localIps.asStateFlow()

    private val _wifiDirectGroupInfo = MutableStateFlow<String?>(null)
    val wifiDirectGroupInfo: StateFlow<String?> = _wifiDirectGroupInfo.asStateFlow()

    private val _autoConnectNearby = MutableStateFlow(prefs.getBoolean("auto_connect_nearby", true))
    val autoConnectNearby: StateFlow<Boolean> = _autoConnectNearby.asStateFlow()

    private val _scanIntervalSec = MutableStateFlow(prefs.getInt("scan_interval_sec", 15).coerceIn(5, 120))
    val scanIntervalSec: StateFlow<Int> = _scanIntervalSec.asStateFlow()

    private val _preferLanOverBt = MutableStateFlow(prefs.getBoolean("prefer_lan_over_bt", true))
    val preferLanOverBt: StateFlow<Boolean> = _preferLanOverBt.asStateFlow()

    private val _autoAcceptFiles = MutableStateFlow(prefs.getBoolean("auto_accept_files", true))
    val autoAcceptFiles: StateFlow<Boolean> = _autoAcceptFiles.asStateFlow()

    @Volatile
    private var cancelTransferFlag = false

    private data class IncomingFileState(
        val out: OutputStream,
        val name: String,
        val totalBytes: Long,
        var receivedBytes: Long = 0L,
        var lastPct: Int = -1
    )

    private val sessions = ConcurrentHashMap<String, PeerSession>()
    private val incomingFiles = ConcurrentHashMap<String, IncomingFileState>()
    private var tcpServerJob: Job? = null
    private var btServerJob: Job? = null
    private var autoScanJob: Job? = null
    private var btReceiverRegistered = false

    private val p2pManager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var p2pReceiverRegistered = false

    private val p2pReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    p2pManager?.requestPeers(p2pChannel) { peerList ->
                        val p2pPeers = peerList.deviceList.map { dev ->
                            val pid = "p2p_${dev.deviceAddress}"
                            DiscoveredPeer(
                                id = pid,
                                name = dev.deviceName,
                                address = dev.deviceAddress,
                                kind = TransportKind.WIFI_DIRECT,
                                p2pDevice = dev,
                                isSaved = _savedPeerIds.value.contains(pid)
                            )
                        }
                        mergePeers(TransportKind.WIFI_DIRECT, p2pPeers)
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    p2pManager?.requestConnectionInfo(p2pChannel) { info ->
                        if (info.groupFormed) {
                            _connectionState.value = "Wi-Fi Direct Group Formed (GO=${info.isGroupOwner})"
                            if (info.isGroupOwner) {
                                startTcpServer()
                                p2pManager.requestGroupInfo(p2pChannel) { g ->
                                    if (g != null) {
                                        _wifiDirectGroupInfo.value = "SSID: ${g.networkName}  •  Pass: ${g.passphrase}  •  IP: 192.168.49.1"
                                    }
                                }
                                discoverLanAndHotspot(autoConnectSaved = true)
                            } else {
                                info.groupOwnerAddress?.hostAddress?.let { goIp ->
                                    connectTcp(goIp, OmniPacket.TCP_DATA_PORT, "Wi-Fi Direct GO", TransportKind.WIFI_DIRECT)
                                }
                            }
                        } else {
                            _wifiDirectGroupInfo.value = null
                        }
                    }
                }
            }
        }
    }

    fun startServersForIncoming() {
        ensureP2pReceiver()
        startTcpServer()
        startBluetoothServer()
        startPeriodicNearbyAutoConnect()
    }

    fun setAutoConnectNearby(enabled: Boolean) {
        _autoConnectNearby.value = enabled
        prefs.edit().putBoolean("auto_connect_nearby", enabled).apply()
    }

    fun setScanIntervalSec(seconds: Int) {
        val clamped = seconds.coerceIn(5, 120)
        _scanIntervalSec.value = clamped
        prefs.edit().putInt("scan_interval_sec", clamped).apply()
    }

    fun setPreferLanOverBt(enabled: Boolean) {
        _preferLanOverBt.value = enabled
        prefs.edit().putBoolean("prefer_lan_over_bt", enabled).apply()
    }

    fun setAutoAcceptFiles(enabled: Boolean) {
        _autoAcceptFiles.value = enabled
        prefs.edit().putBoolean("auto_accept_files", enabled).apply()
    }

    private val lastBtAutoAttemptMs = ConcurrentHashMap<String, Long>()

    private fun startPeriodicNearbyAutoConnect() {
        if (autoScanJob?.isActive == true) return
        autoScanJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                if (_autoConnectNearby.value && _savedPeerIds.value.isNotEmpty()) {
                    if (sessions.isEmpty()) {
                        discoverLanAndHotspot(autoConnectSaved = true)
                        autoConnectSavedBluetooth(silent = true)
                    } else if (_preferLanOverBt.value && sessions.values.any { it.kind == TransportKind.BLUETOOTH_RFCOMM }) {
                        // Upgrade slow Bluetooth session to fast Wi-Fi/Hotspot TCP when available
                        discoverLanAndHotspot(autoConnectSaved = true)
                    }
                }
                delay(_scanIntervalSec.value * 1000L)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun autoConnectSavedBluetooth(silent: Boolean = false) {
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = btMgr.adapter ?: return
        if (!adapter.isEnabled) return
        val now = System.currentTimeMillis()
        val bonded = runCatching { adapter.bondedDevices }.getOrNull() ?: return
        for (dev in bonded) {
            if (sessions.isNotEmpty() && silent) break
            val pid = "bt_${dev.address}"
            if (_savedPeerIds.value.contains(pid) && !sessions.containsKey(pid)) {
                val last = lastBtAutoAttemptMs[pid] ?: 0L
                if (now - last >= 25_000L) {
                    lastBtAutoAttemptMs[pid] = now
                    connectBluetoothRfcomm(dev, silent = silent)
                }
            }
        }
    }

    fun discoverAll() {
        _localIps.value = computeLocalIps()
        _connectionState.value = "Scanning LAN, Hotspot, Wi-Fi Direct, BT..."
        discoverLanAndHotspot(autoConnectSaved = _autoConnectNearby.value)
        discoverBluetoothPaired()
        discoverBluetoothUnpaired()
        discoverWifiDirect()
        discoverNsd()
        if (_autoConnectNearby.value) {
            scope.launch(Dispatchers.IO) { autoConnectSavedBluetooth() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun discoverBluetoothUnpaired() {
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = btMgr.adapter ?: return
        if (!adapter.isEnabled) return
        if (!btReceiverRegistered) {
            val filter = IntentFilter(BluetoothDevice.ACTION_FOUND)
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(btDiscoveryReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(btDiscoveryReceiver, filter)
            }
            btReceiverRegistered = true
        }
        try {
            if (adapter.isDiscovering) adapter.cancelDiscovery()
            adapter.startDiscovery()
        } catch (_: SecurityException) {
        }
    }

    private val btDiscoveryReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == BluetoothDevice.ACTION_FOUND) {
                val dev = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                } ?: return
                val pid = "bt_${dev.address}"
                val rawName = runCatching { dev.name }.getOrNull()
                val name = if (rawName.isNullOrBlank()) "Hidden BT (${dev.address})" else "$rawName (Nearby BT)"
                val cur = _peers.value.toMutableList()
                if (cur.none { it.id == pid }) {
                    cur.add(
                        DiscoveredPeer(
                            id = pid,
                            name = name,
                            address = dev.address,
                            kind = TransportKind.BLUETOOTH_RFCOMM,
                            btDevice = dev,
                            isSaved = _savedPeerIds.value.contains(pid)
                        )
                    )
                    _peers.value = cur
                }
            }
        }
    }

    private fun discoverNsd() {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val types = listOf("_omnisync._tcp.", "_androidtvremote2._tcp.", "_googlecast._tcp.")
        for (stype in types) {
            try {
                val listener = object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(regType: String) {}
                    override fun onServiceFound(service: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        nsd.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
                            override fun onServiceResolved(si: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val ip = si.host?.hostAddress ?: return
                                val label = if (stype.contains("androidtv")) {
                                    "${si.serviceName} (Android TV — use BT HID or install APK)"
                                } else {
                                    si.serviceName
                                }
                                val pid = "tcp_$ip"
                                val current = _peers.value.toMutableList()
                                if (current.none { it.id == pid }) {
                                    current.add(
                                        DiscoveredPeer(
                                            id = pid,
                                            name = label,
                                            address = ip,
                                            kind = TransportKind.LAN_OR_HOTSPOT,
                                            isSaved = _savedPeerIds.value.contains(pid)
                                        )
                                    )
                                    _peers.value = current
                                }
                            }
                        })
                    }
                    override fun onServiceLost(service: NsdServiceInfo) {}
                    override fun onDiscoveryStopped(serviceType: String) {}
                    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                }
                nsd.discoverServices(stype, NsdManager.PROTOCOL_DNS_SD, listener)
                scope.launch(Dispatchers.IO) {
                    delay(4000)
                    runCatching { nsd.stopServiceDiscovery(listener) }
                }
            } catch (_: Exception) {
            }
        }
    }

    fun discoverLanAndHotspot(autoConnectSaved: Boolean = false) {
        scope.launch(Dispatchers.IO) {
            val found = LinkedHashMap<String, DiscoveredPeer>()
            val payload = "OMNISYNC_DISCOVER".toByteArray(Charsets.UTF_8)
            val wifiMgr = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mcastLock = try {
                wifiMgr?.createMulticastLock("omnisync_discovery")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {
                null
            }

            try {
                DatagramSocket().use { udp ->
                    udp.broadcast = true
                    udp.soTimeout = 1200
                    val targets = buildDiscoveryTargets(wifiMgr)
                    // Send twice for reliability on hotspot/Wi-Fi
                    repeat(2) {
                        for (addr in targets) {
                            try {
                                udp.send(DatagramPacket(payload, payload.size, addr, OmniPacket.UDP_DISCOVERY_PORT))
                            } catch (_: Exception) {
                            }
                        }
                        delay(80)
                    }
                    val buf = ByteArray(2048)
                    val deadline = System.currentTimeMillis() + 1200L
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            val pkt = DatagramPacket(buf, buf.size)
                            udp.receive(pkt)
                            val json = JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8))
                            if (json.optString("type") == "discover_reply") {
                                val ip = pkt.address.hostAddress ?: continue
                                val remoteId = json.optString("device_id", "")
                                if (remoteId == deviceId) continue
                                val pid = "tcp_$ip"
                                val peer = DiscoveredPeer(
                                    id = pid,
                                    name = json.optString("device_name", ip),
                                    address = ip,
                                    kind = TransportKind.LAN_OR_HOTSPOT,
                                    isSaved = _savedPeerIds.value.contains(pid)
                                )
                                found[pid] = peer
                                val shouldUpgradeBt = _preferLanOverBt.value && sessions.values.any {
                                    it.kind == TransportKind.BLUETOOTH_RFCOMM &&
                                        (it.name.equals(peer.name, ignoreCase = true) || it.remoteDeviceId == remoteId)
                                }
                                if (autoConnectSaved && (peer.isSaved || shouldUpgradeBt) && !sessions.containsKey(pid)) {
                                    connectTcp(ip, OmniPacket.TCP_DATA_PORT, peer.name, TransportKind.LAN_OR_HOTSPOT)
                                }
                            }
                        } catch (_: Exception) {
                            break
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { mcastLock?.release() } catch (_: Exception) {}
            }

            mergePeers(TransportKind.LAN_OR_HOTSPOT, found.values.toList())
            updateStatusSummary()
        }
    }

    @SuppressLint("MissingPermission")
    fun discoverBluetoothPaired() {
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = btMgr.adapter ?: return
        val paired = try {
            adapter.bondedDevices?.map { dev ->
                val pid = "bt_${dev.address}"
                DiscoveredPeer(
                    id = pid,
                    name = dev.name ?: dev.address,
                    address = dev.address,
                    kind = TransportKind.BLUETOOTH_RFCOMM,
                    btDevice = dev,
                    isSaved = _savedPeerIds.value.contains(pid)
                )
            } ?: emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }
        mergePeers(TransportKind.BLUETOOTH_RFCOMM, paired)
    }

    private fun ensureP2pReceiver(): WifiP2pManager.Channel? {
        val mgr = p2pManager ?: return null
        if (p2pChannel == null) {
            p2pChannel = mgr.initialize(context, Looper.getMainLooper(), null)
        }
        if (!p2pReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(p2pReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(p2pReceiver, filter)
            }
            p2pReceiverRegistered = true
        }
        return p2pChannel
    }

    @SuppressLint("MissingPermission")
    fun discoverWifiDirect() {
        val mgr = p2pManager ?: return
        val ch = ensureP2pReceiver() ?: return
        try {
            mgr.requestPeers(ch) { peerList ->
                val p2pPeers = peerList.deviceList.map { dev ->
                    val pid = "p2p_${dev.deviceAddress}"
                    DiscoveredPeer(
                        id = pid,
                        name = dev.deviceName.ifBlank { dev.deviceAddress },
                        address = dev.deviceAddress,
                        kind = TransportKind.WIFI_DIRECT,
                        p2pDevice = dev,
                        isSaved = _savedPeerIds.value.contains(pid)
                    )
                }
                if (p2pPeers.isNotEmpty()) mergePeers(TransportKind.WIFI_DIRECT, p2pPeers)
            }
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    mgr.requestPeers(ch) { peerList ->
                        val p2pPeers = peerList.deviceList.map { dev ->
                            val pid = "p2p_${dev.deviceAddress}"
                            DiscoveredPeer(
                                id = pid,
                                name = dev.deviceName.ifBlank { dev.deviceAddress },
                                address = dev.deviceAddress,
                                kind = TransportKind.WIFI_DIRECT,
                                p2pDevice = dev,
                                isSaved = _savedPeerIds.value.contains(pid)
                            )
                        }
                        mergePeers(TransportKind.WIFI_DIRECT, p2pPeers)
                    }
                }

                override fun onFailure(reason: Int) {
                    _connectionState.value = "Wi-Fi Direct scan failed ($reason) — turn ON Wi-Fi & Location"
                }
            })
        } catch (_: SecurityException) {
            _connectionState.value = "Wi-Fi Direct permission missing (Nearby Devices / Location)"
        }
    }

    @SuppressLint("MissingPermission")
    fun createWifiDirectGroup(customPassphrase: String = "00000000") {
        val mgr = p2pManager ?: return
        val ch = ensureP2pReceiver() ?: return
        discoverWifiDirect()
        val pass = customPassphrase.trim().let { if (it.length in 8..63) it else "00000000" }
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _connectionState.value = "Wi-Fi Direct Group Active (Pass: $pass)"
                mgr.requestGroupInfo(ch) { g ->
                    if (g != null) {
                        _wifiDirectGroupInfo.value = "SSID: ${g.networkName}  •  Pass: ${g.passphrase}  •  IP: 192.168.49.1"
                    }
                }
            }

            override fun onFailure(reason: Int) {
                if (reason == WifiP2pManager.BUSY) {
                    _connectionState.value = "Wi-Fi Direct Group Active"
                    mgr.requestGroupInfo(ch) { g ->
                        if (g != null) {
                            _wifiDirectGroupInfo.value = "SSID: ${g.networkName}  •  Pass: ${g.passphrase}  •  IP: 192.168.49.1"
                        }
                    }
                } else {
                    _connectionState.value = "Wi-Fi Direct Host status ($reason)"
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cfg = WifiP2pConfig.Builder()
                    .setNetworkName("DIRECT-OS-OmniSync")
                    .setPassphrase(pass)
                    .build()
                mgr.createGroup(ch, cfg, listener)
            } else {
                mgr.createGroup(ch, listener)
            }
        } catch (_: SecurityException) {
            _connectionState.value = "Wi-Fi Direct permission missing"
        }
    }

    @SuppressLint("MissingPermission")
    fun connectPeer(peer: DiscoveredPeer) {
        savePeerId(peer.id)
        when (peer.kind) {
            TransportKind.LAN_OR_HOTSPOT ->
                connectTcp(peer.address, OmniPacket.TCP_DATA_PORT, peer.name, TransportKind.LAN_OR_HOTSPOT)
            TransportKind.BLUETOOTH_RFCOMM ->
                peer.btDevice?.let { connectBluetoothRfcomm(it) }
            TransportKind.WIFI_DIRECT -> peer.p2pDevice?.let { dev ->
                val ch = ensureP2pReceiver() ?: return
                val cfg = WifiP2pConfig().apply {
                    deviceAddress = dev.deviceAddress
                    wps.setup = android.net.wifi.WpsInfo.PBC
                    if (dev.isGroupOwner) groupOwnerIntent = 0
                }
                val doConnect = {
                    p2pManager?.connect(ch, cfg, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            _connectionState.value = "Wi-Fi Direct connecting to ${dev.deviceName}..."
                            scope.launch(Dispatchers.IO) {
                                for (waitMs in listOf(2500L, 3500L)) {
                                    delay(waitMs)
                                    p2pManager?.requestConnectionInfo(ch) { info ->
                                        if (info.groupFormed) {
                                            if (info.isGroupOwner) {
                                                startTcpServer()
                                            } else {
                                                info.groupOwnerAddress?.hostAddress?.let { goIp ->
                                                    connectTcp(goIp, OmniPacket.TCP_DATA_PORT, dev.deviceName, TransportKind.WIFI_DIRECT)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        override fun onFailure(reason: Int) {
                            if (reason == WifiP2pManager.BUSY) {
                                p2pManager.cancelConnect(ch, null)
                            }
                            _connectionState.value = "Wi-Fi Direct connect failed ($reason) — try again"
                        }
                    })
                }
                p2pManager?.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { doConnect() }
                    override fun onFailure(reason: Int) { doConnect() }
                }) ?: doConnect()
                _connectionState.value = "Negotiating Wi-Fi Direct with ${dev.deviceName}..."
            }
            TransportKind.BLUETOOTH_HID -> Unit
        }
    }

    fun connectTcp(
        host: String,
        port: Int = OmniPacket.TCP_DATA_PORT,
        label: String = host,
        kind: TransportKind = TransportKind.LAN_OR_HOTSPOT
    ) {
        scope.launch(Dispatchers.IO) {
            val maxAttempts = if (kind == TransportKind.WIFI_DIRECT) 3 else 1
            var lastErr: Exception? = null
            for (attempt in 1..maxAttempts) {
                _connectionState.value = if (attempt == 1) "Connecting $label ($host)..." else "Retrying $label ($attempt/$maxAttempts)..."
                try {
                    val sock = Socket()
                    sock.connect(InetSocketAddress(host, port), 4000)
                    sock.tcpNoDelay = true
                    sock.keepAlive = true
                    val pid = "tcp_$host"
                    savePeerId(pid)
                    attachStream(pid, label, host, kind, sock, sock.getInputStream(), sock.getOutputStream())
                    return@launch
                } catch (e: Exception) {
                    lastErr = e
                    if (attempt < maxAttempts) delay(900L)
                }
            }
            _connectionState.value = "TCP failed: ${lastErr?.message}"
        }
    }

    @SuppressLint("MissingPermission")
    fun connectBluetoothRfcomm(device: BluetoothDevice, silent: Boolean = false) {
        scope.launch(Dispatchers.IO) {
            val label = runCatching { device.name }.getOrNull() ?: device.address
            if (!silent) _connectionState.value = "Connecting BT ($label)..."
            val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            try { btMgr?.adapter?.cancelDiscovery() } catch (_: Exception) {}

            val uuid = UUID.fromString(OmniPacket.BT_SERVICE_UUID)
            val attempts: List<() -> BluetoothSocket> = listOf(
                { device.createRfcommSocketToServiceRecord(uuid) },
                { device.createInsecureRfcommSocketToServiceRecord(uuid) },
                {
                    val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    m.invoke(device, 4) as BluetoothSocket
                },
                {
                    val m = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
                    m.invoke(device, 4) as BluetoothSocket
                }
            )

            var connectedSock: BluetoothSocket? = null
            var lastErr = ""
            for (makeSock in attempts) {
                var s: BluetoothSocket? = null
                try {
                    s = makeSock()
                    s.connect()
                    connectedSock = s
                    break
                } catch (e: Exception) {
                    lastErr = e.message ?: "connect failed"
                    try { s?.close() } catch (_: Exception) {}
                }
            }

            if (connectedSock == null) {
                if (!silent) {
                    _connectionState.value = "BT Failed ($label): $lastErr — Ensure OmniSync.exe is running or use LAN/Hotspot"
                }
                return@launch
            }
            val pid = "bt_${device.address}"
            savePeerId(pid)
            attachStream(
                pid,
                label,
                device.address,
                TransportKind.BLUETOOTH_RFCOMM,
                connectedSock,
                connectedSock.inputStream,
                connectedSock.outputStream
            )
        }
    }

    private fun startTcpServer() {
        if (tcpServerJob?.isActive == true) return
        tcpServerJob = scope.launch(Dispatchers.IO) {
            try {
                ServerSocket(OmniPacket.TCP_DATA_PORT).use { srv ->
                    while (isActive) {
                        val client = srv.accept()
                        client.tcpNoDelay = true
                        client.keepAlive = true
                        val ip = client.inetAddress.hostAddress ?: "peer"
                        attachStream(
                            "tcp_$ip",
                            ip,
                            ip,
                            TransportKind.LAN_OR_HOTSPOT,
                            client,
                            client.getInputStream(),
                            client.getOutputStream()
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBluetoothServer() {
        if (btServerJob?.isActive == true) return
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter: BluetoothAdapter = btMgr.adapter ?: return
        btServerJob = scope.launch(Dispatchers.IO) {
            var srv: BluetoothServerSocket? = null
            try {
                srv = adapter.listenUsingInsecureRfcommWithServiceRecord(
                    OmniPacket.BT_SERVICE_NAME,
                    UUID.fromString(OmniPacket.BT_SERVICE_UUID)
                )
                while (isActive) {
                    val sock = srv.accept()
                    val addr = sock.remoteDevice?.address ?: "bt"
                    val name = sock.remoteDevice?.name ?: addr
                    attachStream(
                        "bt_$addr",
                        name,
                        addr,
                        TransportKind.BLUETOOTH_RFCOMM,
                        sock,
                        sock.inputStream,
                        sock.outputStream
                    )
                }
            } catch (_: Exception) {
            } finally {
                try { srv?.close() } catch (_: Exception) {}
            }
        }
    }

    private fun attachStream(
        peerId: String,
        initialName: String,
        address: String,
        kind: TransportKind,
        closeable: Closeable,
        input: InputStream,
        output: OutputStream
    ) {
        sessions.remove(peerId)?.let { old ->
            old.job?.cancel()
            try { old.closeable.close() } catch (_: Exception) {}
        }

        val session = PeerSession(peerId, initialName, address, kind, closeable, output, inGroup = true)
        sessions[peerId] = session
        if (_activeTargetId.value == null) {
            _activeTargetId.value = peerId
        }
        publishConnectedPeers()

        if (closeable is Socket) {
            runCatching { closeable.soTimeout = 10_000 }
        }

        session.job = scope.launch(Dispatchers.IO) {
            val heartbeatJob = launch {
                while (isActive) {
                    delay(4_000L)
                    try {
                        OmniPacket.writeFrame(
                            output,
                            JSONObject().apply {
                                put("type", "ping")
                                put("ts", System.currentTimeMillis())
                            }
                        )
                    } catch (_: Exception) {
                        try { closeable.close() } catch (_: Exception) {}
                        break
                    }
                }
            }
            try {
                OmniPacket.writeFrame(output, OmniPacket.hello(deviceId, deviceName, _groupName.value))
                while (isActive) {
                    val pkt = OmniPacket.readFrame(input) ?: break
                    when (pkt.optString("type")) {
                        "hello" -> {
                            val rId = pkt.optString("device_id", "")
                            session.name = pkt.optString("device_name", initialName)
                            session.remoteDeviceId = rId
                            if (rId.isNotEmpty()) {
                                val dup = sessions.values.firstOrNull { it !== session && it.remoteDeviceId == rId }
                                if (dup != null) {
                                    if (session.kind == TransportKind.BLUETOOTH_RFCOMM && dup.kind != TransportKind.BLUETOOTH_RFCOMM) {
                                        // Existing LAN/P2P session is faster; close redundant BT session
                                        break
                                    } else {
                                        // Replace slower/older duplicate session
                                        dup.replaced = true
                                        sessions.remove(dup.id, dup)
                                        dup.job?.cancel()
                                        try { dup.closeable.close() } catch (_: Exception) {}
                                    }
                                }
                            }
                            publishConnectedPeers()
                        }
                        "ping" -> {
                            OmniPacket.writeFrame(
                                output,
                                JSONObject().apply {
                                    put("type", "pong")
                                    put("ts", pkt.optLong("ts", 0L))
                                }
                            )
                        }
                        "pong" -> Unit
                        "file_start" -> handleFileStart(pkt)
                        "file_chunk" -> handleFileChunk(pkt)
                        "file_end" -> handleFileEnd(pkt)
                        else -> onPacketReceived(peerId, session.name, pkt)
                    }
                }
            } catch (_: Exception) {
            } finally {
                heartbeatJob.cancel()
                val wasRemoved = sessions.remove(peerId, session)
                try { closeable.close() } catch (_: Exception) {}
                if (_activeTargetId.value == peerId) {
                    _activeTargetId.value = sessions.keys.firstOrNull()
                }
                publishConnectedPeers()
                if (wasRemoved && !session.replaced && sessions.isEmpty() && _autoConnectNearby.value && _savedPeerIds.value.isNotEmpty()) {
                    scope.launch(Dispatchers.IO) {
                        autoConnectSavedBluetooth(silent = true)
                        discoverLanAndHotspot(autoConnectSaved = true)
                    }
                }
            }
        }
    }

    private fun handleFileStart(pkt: JSONObject) {
        val fid = pkt.optString("id")
        val name = pkt.optString("name", "received_${System.currentTimeMillis()}")
        val totalSize = pkt.optLong("size", 0L)
        try {
            val out = openDownloadOutputStream(name) ?: return
            incomingFiles[fid] = IncomingFileState(out, name, totalSize)
            _fileTransferStatus.value = "Receiving $name: 0%"
            _fileProgress.value = name to 0
        } catch (e: Exception) {
            _fileTransferStatus.value = "Receive error: ${e.message}"
        }
    }

    private fun handleFileChunk(pkt: JSONObject) {
        val fid = pkt.optString("id")
        val state = incomingFiles[fid] ?: return
        val bytes = Base64.decode(pkt.optString("data"), Base64.DEFAULT)
        state.out.write(bytes)
        state.receivedBytes += bytes.size
        if (state.totalBytes > 0L) {
            val pct = ((state.receivedBytes * 100L) / state.totalBytes).toInt().coerceIn(0, 100)
            if (pct != state.lastPct) {
                state.lastPct = pct
                _fileProgress.value = state.name to pct
                _fileTransferStatus.value = "Receiving ${state.name}: $pct%"
            }
        }
    }

    private fun handleFileEnd(pkt: JSONObject) {
        val fid = pkt.optString("id")
        val state = incomingFiles.remove(fid) ?: return
        try {
            state.out.flush()
            state.out.close()
            _fileProgress.value = null
            _fileTransferStatus.value = "Saved to Downloads/OmniSync/${state.name}"
            _fileCompletedEvent.value = "Received: ${state.name} (Downloads/OmniSync)"
        } catch (_: Exception) {
        }
    }

    fun cancelFileTransfer() {
        cancelTransferFlag = true
        _fileProgress.value = null
        _fileTransferStatus.value = "Transfer cancelled"
    }

    @SuppressLint("MissingPermission")
    fun connectManual(input: String) {
        val clean = input.trim()
        val macRegex = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
        if (macRegex.matches(clean)) {
            val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val dev = btMgr?.adapter?.getRemoteDevice(clean.uppercase())
            if (dev != null) connectBluetoothRfcomm(dev)
            else _connectionState.value = "Bluetooth adapter unavailable"
        } else {
            connectTcp(clean)
        }
    }

    private fun computeLocalIps(): String {
        val out = mutableListOf<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in ifaces) {
                if (iface.isLoopback || !iface.isUp) continue
                for (ia in iface.interfaceAddresses) {
                    val a = ia.address
                    if (a is Inet4Address) a.hostAddress?.let { out.add(it) }
                }
            }
        }
        return if (out.isEmpty()) "No active IP" else out.joinToString(", ")
    }

    private fun openDownloadOutputStream(filename: String): OutputStream? {
        val clean = File(filename).name.ifEmpty { "omnisync_file" }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, clean)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/OmniSync")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            context.contentResolver.openOutputStream(uri)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "OmniSync")
            dir.mkdirs()
            FileOutputStream(File(dir, clean))
        }
    }

    fun sendFiles(uris: List<Uri>, targetPeerId: String? = null) {
        if (uris.isEmpty()) return
        cancelTransferFlag = false
        scope.launch(Dispatchers.IO) {
            val target = if (targetPeerId != null) sessions[targetPeerId] else pickFastestSession()
            if (target == null) {
                _fileTransferStatus.value = "No connected device! Connect first."
                return@launch
            }
            for (uri in uris) {
                if (cancelTransferFlag) break
                val (name, size) = queryFileMeta(uri)
                val fid = UUID.randomUUID().toString()
                val startMs = System.currentTimeMillis()
                try {
                    _fileTransferStatus.value = "Sending $name via ${target.kind.name}..."
                    _fileProgress.value = name to 0
                    OmniPacket.writeFrame(target.output, JSONObject().apply {
                        put("type", "file_start")
                        put("id", fid)
                        put("name", name)
                        put("size", size)
                    })
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val buf = ByteArray(256 * 1024)
                        var sent = 0L
                        while (true) {
                            if (cancelTransferFlag) break
                            val n = input.read(buf)
                            if (n <= 0) break
                            val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                            OmniPacket.writeFrame(target.output, JSONObject().apply {
                                put("type", "file_chunk")
                                put("id", fid)
                                put("data", b64)
                            })
                            sent += n
                            val pct = if (size > 0) ((sent * 100) / size).toInt().coerceIn(0, 100) else 0
                            _fileProgress.value = name to pct
                            _fileTransferStatus.value = "Sending $name ($pct%)..."
                        }
                    }
                    if (!cancelTransferFlag) {
                        OmniPacket.writeFrame(target.output, JSONObject().apply {
                            put("type", "file_end")
                            put("id", fid)
                            put("name", name)
                            put("size", size)
                        })
                        val elapsedSec = ((System.currentTimeMillis() - startMs).coerceAtLeast(1)) / 1000.0
                        val mbps = (size / (1024.0 * 1024.0)) / elapsedSec
                        val doneMsg = "Sent $name (${String.format("%.2f", mbps)} MB/s)"
                        _fileTransferStatus.value = doneMsg
                        _fileCompletedEvent.value = doneMsg
                    }
                } catch (e: Exception) {
                    _fileTransferStatus.value = "Send failed: ${e.message}"
                } finally {
                    _fileProgress.value = null
                }
            }
        }
    }

    private fun pickFastestSession(): PeerSession? {
        val list = sessions.values.toList()
        if (list.isEmpty()) return null
        val active = _activeTargetId.value?.let { sessions[it] }
        return list.firstOrNull { it.kind == TransportKind.WIFI_DIRECT }
            ?: list.firstOrNull { it.kind == TransportKind.LAN_OR_HOTSPOT }
            ?: active
            ?: list.first()
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long> {
        var name = "shared_file"
        var size = 0L
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nIdx >= 0) name = c.getString(nIdx) ?: name
                if (sIdx >= 0) size = c.getLong(sIdx)
            }
        }
        return name to size
    }

    fun sendRemoteToggle(feature: String) {
        sendInput(JSONObject().apply {
            put("type", "remote_toggle")
            put("feature", feature)
        })
    }

    fun setActiveTarget(peerId: String) {
        if (sessions.containsKey(peerId)) {
            _activeTargetId.value = peerId
        }
    }

    fun togglePeerGroup(peerId: String, inGroup: Boolean) {
        sessions[peerId]?.inGroup = inGroup
        publishConnectedPeers()
    }

    fun setGroupName(name: String) {
        val clean = name.trim().ifEmpty { "default" }
        _groupName.value = clean
        broadcastRawToAll(JSONObject().apply {
            put("type", "set_group")
            put("group", clean)
        })
    }

    fun disconnectPeer(peerId: String) {
        sessions.remove(peerId)?.let { s ->
            s.job?.cancel()
            try { s.closeable.close() } catch (_: Exception) {}
        }
        if (_activeTargetId.value == peerId) {
            _activeTargetId.value = sessions.keys.firstOrNull()
        }
        publishConnectedPeers()
    }

    fun disconnectAll() {
        sessions.keys.toList().forEach { disconnectPeer(it) }
    }

    fun sendInput(json: JSONObject) {
        val targetId = _activeTargetId.value ?: sessions.keys.firstOrNull() ?: return
        val session = sessions[targetId] ?: return
        scope.launch(Dispatchers.IO) {
            try {
                OmniPacket.writeFrame(session.output, json)
            } catch (_: Exception) {
                disconnectPeer(targetId)
            }
        }
    }

    fun broadcastClipToGroup(text: String, hash: String) {
        val pkt = OmniPacket.clip(text, hash, deviceId, _groupName.value)
        val groupTargets = sessions.values.filter { it.inGroup }
        if (groupTargets.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            for (s in groupTargets) {
                try {
                    OmniPacket.writeFrame(s.output, pkt)
                } catch (_: Exception) {
                    disconnectPeer(s.id)
                }
            }
        }
    }

    private fun broadcastRawToAll(pkt: JSONObject) {
        scope.launch(Dispatchers.IO) {
            for (s in sessions.values) {
                try {
                    OmniPacket.writeFrame(s.output, pkt)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun shutdown() {
        autoScanJob?.cancel()
        disconnectAll()
        tcpServerJob?.cancel()
        btServerJob?.cancel()
        if (p2pReceiverRegistered) {
            try { context.unregisterReceiver(p2pReceiver) } catch (_: Exception) {}
            p2pReceiverRegistered = false
        }
        if (btReceiverRegistered) {
            try { context.unregisterReceiver(btDiscoveryReceiver) } catch (_: Exception) {}
            btReceiverRegistered = false
        }
    }

    private fun savePeerId(id: String) {
        val next = _savedPeerIds.value + id
        _savedPeerIds.value = next
        prefs.edit().putString("saved_ids", JSONArray(next.toList()).toString()).apply()
    }

    private fun loadSavedPeerIds(): Set<String> {
        val raw = prefs.getString("saved_ids", null) ?: return emptySet()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }.getOrDefault(emptySet())
    }

    private fun publishConnectedPeers() {
        _connectedPeers.value = sessions.values.map {
            ConnectedPeer(it.id, it.name, it.address, it.kind, it.inGroup)
        }
        updateStatusSummary()
    }

    private fun updateStatusSummary() {
        val count = sessions.size
        _connectionState.value = if (count == 0) {
            val found = _peers.value.size
            if (found > 0) "Found $found device(s) • Tap Devices to connect" else "Disconnected • Tap Discover"
        } else {
            val grpCount = sessions.values.count { it.inGroup }
            "Connected: $count • Group sync: $grpCount"
        }
    }

    private fun mergePeers(kind: TransportKind, updated: List<DiscoveredPeer>) {
        val kept = _peers.value.filter { it.kind != kind }
        _peers.value = kept + updated
    }

    @Suppress("DEPRECATION")
    private fun buildDiscoveryTargets(wifiMgr: WifiManager?): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        try {
            out.add(InetAddress.getByName("255.255.255.255"))
            listOf("192.168.43.1", "192.168.43.255", "192.168.49.1", "192.168.137.1", "192.168.137.255", "172.20.10.1")
                .forEach { ip -> runCatching { out.add(InetAddress.getByName(ip)) } }

            wifiMgr?.dhcpInfo?.let { dhcp ->
                if (dhcp.gateway != 0) out.add(intToInet(dhcp.gateway))
                if (dhcp.serverAddress != 0) out.add(intToInet(dhcp.serverAddress))
            }

            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                for (iface in interfaces) {
                    if (iface.isLoopback || !iface.isUp) continue
                    for (ia in iface.interfaceAddresses) {
                        ia.broadcast?.let { out.add(it) }
                        val addr = ia.address
                        if (addr is Inet4Address) {
                            val b = addr.address.copyOf()
                            b[3] = 255.toByte()
                            out.add(InetAddress.getByAddress(b))
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out.toList()
    }

    private fun intToInet(ip: Int): InetAddress {
        val bytes = byteArrayOf(
            (ip and 0xff).toByte(),
            (ip shr 8 and 0xff).toByte(),
            (ip shr 16 and 0xff).toByte(),
            (ip shr 24 and 0xff).toByte()
        )
        return InetAddress.getByAddress(bytes)
    }
}
