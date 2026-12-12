package com.omnisync.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import com.omnisync.app.clipboard.AutoClipboardEngine
import com.omnisync.app.clipboard.ClipboardStore
import com.omnisync.app.hid.BluetoothHidController
import com.omnisync.app.protocol.OmniPacket
import com.omnisync.app.transport.ConnectedPeer
import com.omnisync.app.transport.TransportManager
import com.omnisync.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class OmniSyncService : Service() {
    inner class LocalBinder : Binder() {
        fun getService(): OmniSyncService = this@OmniSyncService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var transport: TransportManager
        private set
    lateinit var clipboardEngine: AutoClipboardEngine
        private set
    lateinit var hidController: BluetoothHidController
        private set

    private lateinit var deviceId: String
    @Volatile private var cursorX: Float = 540f
    @Volatile private var cursorY: Float = 540f

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "android-dev"
        val deviceName = Build.MODEL ?: "Android"

        transport = TransportManager(
            context = applicationContext,
            scope = serviceScope,
            deviceId = deviceId,
            deviceName = deviceName
        ) { _, peerName, pkt ->
            when (pkt.optString("type")) {
                "clip" -> if (pkt.optString("origin") != deviceId) {
                    val text = pkt.optString("text", "")
                    val hash = pkt.optString("hash", OmniPacket.sha256(text))
                    android.os.Handler(mainLooper).post {
                        ClipboardStore.applyRemote(applicationContext, text, hash, peerName)
                        val prefs = getSharedPreferences("omnisync_peers", MODE_PRIVATE)
                        if (prefs.getBoolean("clipboard_notifications", false)) {
                            android.widget.Toast.makeText(
                                applicationContext,
                                "Clipboard synced from $peerName",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
                "remote_toggle" -> handleRemoteToggle(pkt.optString("feature"))
                "key_event" -> handleRemoteKeyEvent(pkt.optString("key"))
                "mouse_move" -> {
                    val dm = resources.displayMetrics
                    cursorX = (cursorX + pkt.optDouble("dx", 0.0).toFloat()).coerceIn(0f, dm.widthPixels.toFloat())
                    cursorY = (cursorY + pkt.optDouble("dy", 0.0).toFloat()).coerceIn(0f, dm.heightPixels.toFloat())
                }
                "mouse_btn" -> {
                    val btn = pkt.optString("button", "left")
                    if (btn == "right") {
                        com.omnisync.app.clipboard.OmniSyncAccessibilityService.instance?.performRemoteKey("back")
                    } else {
                        com.omnisync.app.clipboard.OmniSyncAccessibilityService.instance?.performTap(cursorX, cursorY)
                    }
                }
            }
        }

        ClipboardStore.init(applicationContext)
        ClipboardStore.onOutgoingClip = { text, hash ->
            transport.broadcastClipToGroup(text, hash)
        }

        clipboardEngine = AutoClipboardEngine(applicationContext, serviceScope)
        clipboardEngine.start()

        hidController = BluetoothHidController(applicationContext)
        if (hidController.isBluetoothEnabled()) {
            hidController.start(applicationContext)
        }
        transport.startServersForIncoming()

        val uiMode = getSystemService(android.content.Context.UI_MODE_SERVICE) as? android.app.UiModeManager
        val isTv = uiMode?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK) ||
            !packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
        if (isTv) {
            transport.discoverWifiDirect()
        }

        startForeground(NOTIF_ID, buildNotification(emptyList()))

        // Keep notification channel live-updated with all connected devices
        serviceScope.launch {
            transport.connectedPeers.collect { peers ->
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIF_ID, buildNotification(peers))
            }
        }

        // Live file-transfer progress notification with Cancel button
        serviceScope.launch {
            transport.fileProgress.collect { prog ->
                val nm = getSystemService(NotificationManager::class.java)
                val showFileNotifs = getSharedPreferences("omnisync_peers", MODE_PRIVATE)
                    .getBoolean("file_notifications", true)
                if (prog == null || !showFileNotifs) {
                    nm.cancel(FILE_NOTIF_ID)
                } else {
                    nm.notify(FILE_NOTIF_ID, buildFileNotification(prog.first, prog.second))
                }
            }
        }

        // File transfer completed notification
        serviceScope.launch {
            transport.fileCompletedEvent.collect { msg ->
                val showFileNotifs = getSharedPreferences("omnisync_peers", MODE_PRIVATE)
                    .getBoolean("file_notifications", true)
                if (!msg.isNullOrBlank() && showFileNotifs) {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(FILE_COMPLETE_NOTIF_ID, buildFileCompleteNotification(msg))
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL_TRANSFER -> transport.cancelFileTransfer()
            ACTION_SEND_CLIP -> {
                val txt = intent.getStringExtra(EXTRA_CLIP_TEXT)
                if (!txt.isNullOrEmpty()) {
                    ClipboardStore.sendExplicit(applicationContext, txt, "Text Popup")
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        clipboardEngine.stop()
        hidController.stop()
        transport.shutdown()
        ClipboardStore.onOutgoingClip = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun handleRemoteKeyEvent(key: String) {
        val am = getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
        when (key.lowercase()) {
            "vol_up" -> am?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI)
            "vol_down" -> am?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI)
            "vol_mute" -> am?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_TOGGLE_MUTE, android.media.AudioManager.FLAG_SHOW_UI)
            else -> com.omnisync.app.clipboard.OmniSyncAccessibilityService.instance?.performRemoteKey(key)
        }
    }

    @Suppress("DEPRECATION")
    @android.annotation.SuppressLint("MissingPermission")
    private fun handleRemoteToggle(feature: String) {
        if (feature == "bright_up" || feature == "bright_down") {
            if (android.provider.Settings.System.canWrite(applicationContext)) {
                val cur = runCatching {
                    android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS)
                }.getOrDefault(128)
                val next = (cur + if (feature == "bright_up") 32 else -32).coerceIn(10, 255)
                android.provider.Settings.System.putInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, next)
                return
            }
        }
        if (feature == "bluetooth") {
            val btMgr = applicationContext.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
            val adapter = btMgr?.adapter
            if (adapter != null) {
                val toggled = runCatching {
                    if (adapter.isEnabled) adapter.disable() else adapter.enable()
                }.getOrDefault(false)
                if (toggled) return
            }
        }
        if (feature == "wifi") {
            val wm = applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            if (wm != null) {
                val toggled = runCatching { wm.setWifiEnabled(!wm.isWifiEnabled) }.getOrDefault(false)
                if (toggled) return
            }
        }
        val intent = when (feature) {
            "hotspot", "tethering" -> Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings")
            "bluetooth" -> Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
            "mobile_data", "wifi" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(android.provider.Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            } else {
                Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
            }
            "bright_up", "bright_down", "screen_off" -> Intent(android.provider.Settings.ACTION_DISPLAY_SETTINGS)
            else -> return
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launcherCtx: android.content.Context = com.omnisync.app.clipboard.OmniSyncAccessibilityService.instance ?: this
        val launched = runCatching { launcherCtx.startActivity(intent); true }.getOrDefault(false)
        if (!launched && (feature == "hotspot" || feature == "tethering")) {
            runCatching {
                launcherCtx.startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    private fun buildNotification(peers: List<ConnectedPeer>): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "OmniSync Connected Devices",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows currently connected OmniSync devices and group sync status"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val title = if (peers.isEmpty()) {
            "OmniSync • Ready"
        } else {
            "OmniSync • ${peers.size} Connected"
        }
        val summary = if (peers.isEmpty()) {
            "No devices connected (LAN / Hotspot / Wi-Fi Direct / BT)"
        } else {
            peers.joinToString(", ") { it.name }
        }
        val details = if (peers.isEmpty()) {
            summary
        } else {
            peers.joinToString("\n") { p ->
                val grp = if (p.inGroup) "Group Sync ON" else "Group Sync OFF"
                "• ${p.name} (${p.kind.name}) — $grp"
            }
        }

        val sendClipPi = PendingIntent.getActivity(
            this,
            1,
            Intent(this, com.omnisync.app.clipboard.ClipboardFloatingActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(com.omnisync.app.clipboard.ClipboardFloatingActivity.EXTRA_SOURCE, "Notification")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val sendFilePi = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("open_file_picker", true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(Notification.BigTextStyle().bigText(details))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pi)
            .addAction(Notification.Action.Builder(null, "Send Clipboard", sendClipPi).build())
            .addAction(Notification.Action.Builder(null, "Send File", sendFilePi).build())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun buildFileNotification(filename: String, pct: Int): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                FILE_CHANNEL_ID,
                "OmniSync File Transfers",
                NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
            nm.createNotificationChannel(channel)
        }
        val cancelPi = PendingIntent.getService(
            this,
            9,
            Intent(this, OmniSyncService::class.java).apply { action = ACTION_CANCEL_TRANSFER },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, FILE_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Transferring $filename")
            .setContentText("$pct% complete")
            .setProgress(100, pct, pct == 0)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .addAction(Notification.Action.Builder(null, "Cancel", cancelPi).build())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun buildFileCompleteNotification(message: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                FILE_CHANNEL_ID,
                "OmniSync File Transfers",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(channel)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, FILE_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("OmniSync Transfer Complete ✓")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .build()
    }

    companion object {
        @Volatile
        var isRunning: Boolean = false
        private const val CHANNEL_ID = "omnisync_connected_devices"
        private const val FILE_CHANNEL_ID = "omnisync_file_transfer"
        private const val NOTIF_ID = 1001
        private const val FILE_NOTIF_ID = 1002
        private const val FILE_COMPLETE_NOTIF_ID = 1003
        const val ACTION_CANCEL_TRANSFER = "com.omnisync.app.CANCEL_TRANSFER"
        const val ACTION_SEND_CLIP = "com.omnisync.app.SEND_CLIP"
        const val EXTRA_CLIP_TEXT = "extra_clip_text"
    }
}
