package com.omnisync.app.clipboard

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager

/**
 * 1x1px transparent focusable activity that briefly gains focus on Android 10+
 * to read ClipboardManager.getPrimaryClip() (works on MIUI/HyperOS/ColorOS/AOSP).
 */
class ClipboardFloatingActivity : Activity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var handled = false
    private val safetyFinish = Runnable {
        if (!isFinishing) {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.apply {
            setGravity(Gravity.TOP or Gravity.START)
            attributes = attributes.apply {
                width = 1
                height = 1
                flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            }
        }
        mainHandler.postDelayed(safetyFinish, 600L)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handled = false
        if (hasWindowFocus()) {
            readAndFinish()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !handled) {
            handled = true
            readAndFinish()
        }
    }

    private fun readAndFinish() {
        val source = intent.getStringExtra(EXTRA_SOURCE) ?: "Focus"
        mainHandler.postDelayed({
            ClipboardStore.tryReadAndSend(this@ClipboardFloatingActivity, source)
            mainHandler.removeCallbacks(safetyFinish)
            if (!isFinishing) {
                finish()
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        }, 50L)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(safetyFinish)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SOURCE = "source"
    }
}
