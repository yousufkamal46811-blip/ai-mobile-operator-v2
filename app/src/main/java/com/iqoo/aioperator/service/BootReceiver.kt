package com.iqoo.aioperator.service

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.iqoo.aioperator.core.OperatorContainer
import com.iqoo.aioperator.voice.VoiceOperatorForegroundService

/**
 * Restarts the 24/7 "জিনি" voice foreground service after device boot, quickboot, or app update.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        runCatching {
            val container = OperatorContainer.getInstance(context.applicationContext)
            val hasMic = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (container.preferences.settings.value.alwaysAwakeEnabled && hasMic) {
                VoiceOperatorForegroundService.startAlwaysAwake(context.applicationContext)
            }
            if (container.preferences.settings.value.accessibilityWatchdogEnabled) {
                container.accessibilityWatchdog.checkNow()
            }
        }
    }
}
