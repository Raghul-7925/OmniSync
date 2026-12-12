package com.omnisync.app.clipboard

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates all supported Android 10+ auto-clipboard methods with 0% idle polling:
 * 1. ClipboardManager.OnPrimaryClipChangedListener (instant when permitted)
 * 2. READ_LOGS (ADB-granted once) -> filtered blocking logcat pipe -> 1px focus read
 * 3. AccessibilityService (no ADB needed) -> event-driven trigger
 * 4. SYSTEM_ALERT_WINDOW -> allows ClipboardFloatingActivity from background
 */
class AutoClipboardEngine(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private var logcatJob: Job? = null
    private var logcatProc: Process? = null

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (!ClipboardStore.tryReadAndSend(context, "Listener")) {
            if (!ClipboardStore.canReadClipInBackground(context)) {
                launchFocusRead(context, "Listener+Focus")
            }
        }
    }

    fun start() {
        cm.addPrimaryClipChangedListener(clipListener)
        val prefs = context.getSharedPreferences("omnisync_peers", Context.MODE_PRIVATE)
        val userEnabledLogcat = prefs.getBoolean("enable_logcat_clip", android.os.Build.VERSION.SDK_INT < 33)
        if (userEnabledLogcat && hasReadLogsPermission(context)) {
            startLogcatWatcher()
        }
    }

    fun setLogcatEnabled(enabled: Boolean) {
        context.getSharedPreferences("omnisync_peers", Context.MODE_PRIVATE)
            .edit().putBoolean("enable_logcat_clip", enabled).apply()
        if (enabled && hasReadLogsPermission(context)) {
            startLogcatWatcher()
        } else {
            logcatJob?.cancel()
            logcatProc?.destroy()
            logcatProc = null
        }
    }

    fun stop() {
        cm.removePrimaryClipChangedListener(clipListener)
        logcatJob?.cancel()
        logcatProc?.destroy()
        logcatProc = null
    }

    private fun startLogcatWatcher() {
        logcatJob?.cancel()
        logcatJob = scope.launch(Dispatchers.IO) {
            try {
                // Clear old buffer first, then block on ClipboardService logs only (0% CPU when idle)
                Runtime.getRuntime().exec(arrayOf("logcat", "-c")).waitFor()
                val proc = Runtime.getRuntime().exec(
                    arrayOf("logcat", "-v", "brief", "ClipboardService:V", "*:S")
                )
                logcatProc = proc
                proc.inputStream.bufferedReader().use { reader ->
                    while (isActive) {
                        val line = reader.readLine() ?: break
                        if (line.contains("Clipboard", ignoreCase = true) ||
                            line.contains(context.packageName) ||
                            line.contains("Denying")
                        ) {
                            if (!ClipboardStore.tryReadAndSend(context, "ReadLogs")) {
                                launchFocusRead(context, "ReadLogs")
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Logcat unavailable or cancelled
            }
        }
    }

    companion object {
        fun hasReadLogsPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_LOGS) ==
                PackageManager.PERMISSION_GRANTED

        fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

        fun isAccessibilityEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.contains(context.packageName)
        }

        fun launchFocusRead(context: Context, source: String) {
            if (!canDrawOverlays(context) && !isAccessibilityEnabled(context) && !hasReadLogsPermission(context)) return
            val intent = Intent(context, ClipboardFloatingActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
                putExtra(ClipboardFloatingActivity.EXTRA_SOURCE, source)
            }
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
            }
        }
    }
}
