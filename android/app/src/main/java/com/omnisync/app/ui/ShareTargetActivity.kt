package com.omnisync.app.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.omnisync.app.clipboard.ClipboardStore
import com.omnisync.app.service.OmniSyncService

/**
 * Floating Share Sheet dialog so sharing from Gallery/Chrome/WhatsApp sends directly
 * over the current app without switching to MainActivity.
 */
class ShareTargetActivity : ComponentActivity() {
    private var serviceState = mutableStateOf<OmniSyncService?>(null)
    private var bound = false

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            serviceState.value = (binder as? OmniSyncService.LocalBinder)?.getService()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            serviceState.value = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val svcIntent = Intent(this, OmniSyncService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svcIntent)
        } else {
            startService(svcIntent)
        }
        bound = bindService(svcIntent, conn, Context.BIND_AUTO_CREATE)

        val sharedUris = extractSharedUris(intent)
        val sharedText = if (sharedUris.isEmpty()) intent?.getStringExtra(Intent.EXTRA_TEXT) else null

        if (sharedUris.isEmpty() && sharedText.isNullOrBlank()) {
            finish()
            return
        }

        setContent {
            val svc by serviceState
            val peers by (svc?.transport?.connectedPeers
                ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
            val selectedIds = remember { mutableStateMapOf<String, Boolean>() }

            LaunchedEffect(peers) {
                peers.forEach { p ->
                    if (!selectedIds.containsKey(p.id)) selectedIds[p.id] = true
                }
            }

            MaterialTheme(colorScheme = darkColorScheme(surface = Color(0xFF0F172A), primary = Color(0xFF38BDF8))) {
                Dialog(onDismissRequest = { finish() }) {
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF0F172A)),
                        border = BorderStroke(1.dp, Color(0xFF334155))
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = if (sharedUris.isNotEmpty()) "Share ${sharedUris.size} file(s) via OmniSync" else "Share text via OmniSync",
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                                color = Color(0xFF38BDF8)
                            )
                            if (peers.isEmpty()) {
                                Text(
                                    "No devices connected yet. Connecting or open OmniSync to pair.",
                                    color = Color(0xFF94A3B8),
                                    fontSize = 12.sp
                                )
                            } else {
                                LazyColumn(modifier = Modifier.heightIn(max = 220.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(peers) { p ->
                                        val checked = selectedIds[p.id] ?: true
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { selectedIds[p.id] = !checked }
                                                .padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Checkbox(checked = checked, onCheckedChange = { selectedIds[p.id] = it })
                                            Column {
                                                Text(p.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                                Text(p.kind.name, color = Color(0xFF94A3B8), fontSize = 11.sp)
                                            }
                                        }
                                    }
                                }
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = { finish() }) { Text("Cancel") }
                                Spacer(Modifier.width(8.dp))
                                Button(
                                    enabled = peers.isNotEmpty(),
                                    onClick = {
                                        val targets = peers.filter { selectedIds[it.id] == true }.map { it.id }
                                        if (targets.isEmpty()) {
                                            Toast.makeText(this@ShareTargetActivity, "Select at least 1 device", Toast.LENGTH_SHORT).show()
                                            return@Button
                                        }
                                        if (sharedUris.isNotEmpty()) {
                                            for (tid in targets) {
                                                svc?.transport?.sendFiles(sharedUris, tid)
                                            }
                                            Toast.makeText(this@ShareTargetActivity, "Sending ${sharedUris.size} file(s)...", Toast.LENGTH_SHORT).show()
                                        } else if (!sharedText.isNullOrBlank()) {
                                            ClipboardStore.sendExplicit(applicationContext, sharedText, "Share")
                                            Toast.makeText(this@ShareTargetActivity, "Sent text to OmniSync", Toast.LENGTH_SHORT).show()
                                        }
                                        finish()
                                    }
                                ) { Text("Send") }
                            }
                        }
                    }
                }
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

    @Suppress("DEPRECATION")
    private fun extractSharedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
            else -> emptyList()
        }
    }
}
