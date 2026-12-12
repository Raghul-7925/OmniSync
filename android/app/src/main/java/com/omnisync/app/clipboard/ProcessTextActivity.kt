package com.omnisync.app.clipboard

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.omnisync.app.service.OmniSyncService

/**
 * Handles Android's floating text selection menu ("Copy to OmniSync") via ACTION_PROCESS_TEXT.
 * Ensures OmniSyncService is running and broadcasts the selected text to connected PC/devices.
 */
class ProcessTextActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = (intent?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
            ?: intent?.getCharSequenceExtra(Intent.EXTRA_TEXT))?.toString()?.trim()
        if (!text.isNullOrEmpty()) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("OmniSync", text))

            if (ClipboardStore.onOutgoingClip != null) {
                ClipboardStore.sendExplicit(applicationContext, text, "Text Popup")
                Toast.makeText(applicationContext, "Synced to PC / OmniSync", Toast.LENGTH_SHORT).show()
            } else {
                // Service wasn't active yet — start it and pass the clip to broadcast
                val svcIntent = Intent(applicationContext, OmniSyncService::class.java).apply {
                    action = OmniSyncService.ACTION_SEND_CLIP
                    putExtra(OmniSyncService.EXTRA_CLIP_TEXT, text)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svcIntent)
                } else {
                    startService(svcIntent)
                }
                Toast.makeText(applicationContext, "Starting OmniSync & syncing...", Toast.LENGTH_SHORT).show()
            }
        }
        finish()
    }
}
