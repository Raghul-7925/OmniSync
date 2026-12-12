package com.omnisync.app.clipboard

import android.app.Activity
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
    private var handled = false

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
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !handled) {
            handled = true
            val source = intent.getStringExtra(EXTRA_SOURCE) ?: "Focus"
            Handler(Looper.getMainLooper()).postDelayed({
                ClipboardStore.tryReadAndSend(applicationContext, source)
                finish()
                overridePendingTransition(0, 0)
            }, 20L)
        }
    }

    companion object {
        const val EXTRA_SOURCE = "source"
    }
}
