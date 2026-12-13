package com.omnisync.app.clipboard

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Event-driven AccessibilityService for:
 * 1. Background Mobile -> PC clipboard sync (Copy clicks, "Copied" toasts/snackbars, selection collapse)
 * 2. Remote TV/Android control over LAN/Wi-Fi Direct (Back, Home, OK, Swipes, Mouse Click, Settings launch)
 */
class OmniSyncAccessibilityService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var pendingRead: Runnable? = null
    private var lastTriggerMs = 0L
    private var lastContentScanMs = 0L
    private var hadSelection = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    fun performRemoteKey(key: String): Boolean {
        return when (key.lowercase()) {
            "back", "esc", "escape" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "power", "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            } else false
            "ok", "enter" -> {
                val root = rootInActiveWindow ?: return false
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
                    ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                val ok = focused?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
                @Suppress("DEPRECATION")
                try { focused?.recycle() } catch (_: Exception) {}
                ok
            }
            "up", "down", "left", "right" -> {
                val dm = resources.displayMetrics
                val cx = dm.widthPixels / 2f
                val cy = dm.heightPixels / 2f
                val dx = when (key.lowercase()) {
                    "left" -> -220f
                    "right" -> 220f
                    else -> 0f
                }
                val dy = when (key.lowercase()) {
                    "up" -> -220f
                    "down" -> 220f
                    else -> 0f
                }
                val path = Path().apply {
                    moveTo(cx, cy)
                    lineTo(cx + dx, cy + dy)
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, 120L))
                    .build()
                dispatchGesture(gesture, null, null)
            }
            else -> false
        }
    }

    fun performTap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 40L))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private fun nodeMatchesWords(node: AccessibilityNodeInfo?, words: List<String>, depth: Int = 0, maxDepth: Int = 4): Boolean {
        if (node == null || depth > maxDepth) return false
        val txt = node.text?.toString()?.lowercase() ?: ""
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        if (words.any { txt.contains(it) || desc.contains(it) }) {
            return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            val matched = nodeMatchesWords(child, words, depth + 1, maxDepth)
            @Suppress("DEPRECATION")
            try { child?.recycle() } catch (_: Exception) {}
            if (matched) return true
        }
        return false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (event.packageName?.toString() == packageName) return

        val now = System.currentTimeMillis()
        val isCopyEvent = when (event.eventType) {
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                val msg = event.text.joinToString(" ").lowercase()
                msg.contains("copied") || msg.contains("clipboard") || msg.contains("copy")
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val msg = event.text.joinToString(" ").lowercase()
                val desc = event.contentDescription?.toString()?.lowercase() ?: ""
                if (msg.contains("copied") || msg.contains("clipboard") || desc.contains("copied") || desc.contains("clipboard")) {
                    true
                } else if (event.packageName?.toString() == "com.android.systemui") {
                    val src = event.source
                    val matched = nodeMatchesWords(src, listOf("copied", "clipboard"), maxDepth = 5)
                    @Suppress("DEPRECATION")
                    try { src?.recycle() } catch (_: Exception) {}
                    matched
                } else {
                    false
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // Catch Telegram/WhatsApp in-app snackbars ("Text copied to clipboard") without firing on typing
                val msg = event.text.joinToString(" ").lowercase()
                if (msg.contains("copied") || msg.contains("clipboard")) {
                    true
                } else if (now - lastContentScanMs >= 250L) {
                    lastContentScanMs = now
                    val src = event.source
                    val matched = nodeMatchesWords(
                        src,
                        listOf("copied to clipboard", "message copied", "link copied", "text copied", "copied"),
                        maxDepth = 6
                    )
                    @Suppress("DEPRECATION")
                    try { src?.recycle() } catch (_: Exception) {}
                    matched
                } else {
                    false
                }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val txt = event.text.joinToString(" ").lowercase()
                val desc = event.contentDescription?.toString()?.lowercase() ?: ""
                if (txt.contains("copy") || desc.contains("copy") || txt.contains("cut") || desc.contains("cut")) {
                    true
                } else {
                    val src = event.source
                    val matched = nodeMatchesWords(src, listOf("copy", "cut"), maxDepth = 5)
                    @Suppress("DEPRECATION")
                    try { src?.recycle() } catch (_: Exception) {}
                    matched
                }
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                val hasRange = event.fromIndex >= 0 && event.toIndex > event.fromIndex
                if (hasRange) {
                    hadSelection = true
                    false
                } else if (hadSelection) {
                    hadSelection = false
                    true
                } else {
                    false
                }
            }
            else -> false
        }
        if (!isCopyEvent) return

        if (now - lastTriggerMs < 500L) return
        lastTriggerMs = now

        pendingRead?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            if (!ClipboardStore.tryReadAndSend(applicationContext, "Accessibility")) {
                if (!ClipboardStore.canReadClipInBackground(applicationContext)) {
                    val intent = Intent(this@OmniSyncAccessibilityService, ClipboardFloatingActivity::class.java).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_NO_ANIMATION or
                                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                        )
                        putExtra(ClipboardFloatingActivity.EXTRA_SOURCE, "Accessibility")
                    }
                    runCatching { startActivity(intent) }
                }
            }
        }
        pendingRead = task
        handler.postDelayed(task, 200L)
    }

    override fun onInterrupt() {
        pendingRead?.let { handler.removeCallbacks(it) }
    }

    companion object {
        @Volatile
        var instance: OmniSyncAccessibilityService? = null
    }
}
