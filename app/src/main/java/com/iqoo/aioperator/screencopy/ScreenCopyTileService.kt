package com.iqoo.aioperator.screencopy

import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.iqoo.aioperator.service.OperatorAccessibilityService

/**
 * Quick Settings Tile ("Screen Copy") for instant screen text selection from any app.
 * Collapses the notification shade via GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE (API 31+)
 * and waits 350ms before launching the selection overlay.
 */
class ScreenCopyTileService : TileService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            label = "Screen Copy"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val appCtx = applicationContext

        if (!Settings.canDrawOverlays(appCtx)) {
            Toast.makeText(appCtx, "Please enable Display Over Other Apps permission.", Toast.LENGTH_SHORT).show()
            return
        }

        val service = OperatorAccessibilityService.instance
        if (service == null) {
            Toast.makeText(appCtx, "Please enable Accessibility Service first.", Toast.LENGTH_SHORT).show()
            return
        }

        // Collapse notification shade cleanly (API 31+ safe)
        service.dismissNotificationShade()

        // Wait 350ms for shade animation to finish before scanning underlying screen
        mainHandler.postDelayed({
            ScreenCopyOverlayManager.showAndScan(appCtx, startWithImageOcr = false)
        }, 350L)
    }
}
