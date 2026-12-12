package com.omnisync.app.clipboard

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.omnisync.app.service.OmniSyncService

/**
 * Quick Settings Tile that toggles OmniSync completely ON or OFF (zero background usage when OFF).
 */
class ClipboardTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        val svcIntent = Intent(this, OmniSyncService::class.java)
        if (OmniSyncService.isRunning) {
            stopService(svcIntent)
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svcIntent)
            } else {
                startService(svcIntent)
            }
        }
        qsTile?.let { tile ->
            tile.state = if (OmniSyncService.isRunning) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            tile.updateTile()
        }
    }

    private fun updateTileState() {
        qsTile?.let { tile ->
            tile.state = if (OmniSyncService.isRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            tile.label = "OmniSync"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = if (OmniSyncService.isRunning) "Active" else "Off"
            }
            tile.updateTile()
        }
    }
}
