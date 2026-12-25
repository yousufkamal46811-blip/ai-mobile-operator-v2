package com.iqoo.aioperator.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.R
import com.iqoo.aioperator.data.OperatorPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Monitors OperatorAccessibilityService health.
 * If disconnected:
 * - Attempts automatic re-enable via Settings.Secure when WRITE_SECURE_SETTINGS is granted.
 * - Otherwise posts a high-priority persistent alert notification with a 1-tap reopen button
 *   and triggers an optional Bangla voice notice (rate-limited to avoid spam).
 */
class AccessibilityWatchdog(
    context: Context,
    private val preferences: OperatorPreferences,
    private val onSpeakNotice: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var lastAlertMs = 0L

    fun startMonitoring() {
        if (monitorJob?.isActive == true) return
        ensureChannel()
        monitorJob = scope.launch {
            while (isActive) {
                delay(CHECK_INTERVAL_MS)
                checkNow()
            }
        }
    }

    fun stopMonitoring() {
        monitorJob?.cancel()
        monitorJob = null
        clearAlertNotification()
    }

    fun checkNow() {
        if (!preferences.settings.value.accessibilityWatchdogEnabled) {
            clearAlertNotification()
            return
        }
        val alive = OperatorAccessibilityService.isConnected.value
        if (alive) {
            clearAlertNotification()
            return
        }

        // Try silent self-heal if user previously granted WRITE_SECURE_SETTINGS via ADB/Shizuku
        val healed = tryAutoReEnableSecureSetting()
        if (healed) {
            clearAlertNotification()
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastAlertMs < ALERT_COOLDOWN_MS) return
        lastAlertMs = now
        postReconnectAlert()
        onSpeakNotice("সতর্কতা! Accessibility Service বন্ধ হয়ে গেছে। দয়া করে নোটিফিকেশনে ট্যাপ করে আবার চালু করুন।")
    }

    private fun tryAutoReEnableSecureSetting(): Boolean {
        val hasPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return false

        return runCatching {
            val resolver = appContext.contentResolver
            val targetFlat = ComponentName(appContext, OperatorAccessibilityService::class.java).flattenToString()
            val current = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val updated = if (current.contains(targetFlat)) {
                current
            } else if (current.isBlank()) {
                targetFlat
            } else {
                "$current:$targetFlat"
            }
            Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
            Settings.Secure.putString(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, "1")
            true
        }.getOrDefault(false)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "অ্যাক্সেসিবিলিটি ওয়াচডগ অ্যালার্ট",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Accessibility Service বন্ধ হলে সাথে সাথে সতর্কবার্তা দেয়"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun postReconnectAlert() {
        ensureChannel()
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val fixIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pi = PendingIntent.getActivity(
            appContext,
            901,
            fixIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("⚠ Accessibility বন্ধ হয়ে গেছে")
            .setContentText("অটোমেশন চালু রাখতে এখানে ট্যাপ করে পুনরায় চালু করুন।")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .addAction(0, "চালু করুন", pi)
            .build()
        runCatching { nm.notify(NOTIFICATION_ID, notification) }
    }

    private fun clearAlertNotification() {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(NOTIFICATION_ID) }
    }

    companion object {
        private const val CHANNEL_ID = "ai_operator_watchdog"
        private const val NOTIFICATION_ID = 4309
        private const val CHECK_INTERVAL_MS = 25_000L
        private const val ALERT_COOLDOWN_MS = 180_000L
    }
}
