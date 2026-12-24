package com.iqoo.aioperator.service

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import com.iqoo.aioperator.overlay.FloatingOrbService

@RequiresApi(Build.VERSION_CODES.N)
class OperatorTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        if (FloatingOrbService.isRunning.value) {
            FloatingOrbService.stop(this)
        } else {
            FloatingOrbService.start(this)
        }
        syncTileState()
    }

    private fun syncTileState() {
        val tile = qsTile ?: return
        val active = FloatingOrbService.isRunning.value
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (active) "AI HUD ON" else "AI Operator"
        tile.updateTile()
    }
}
