package com.iqoo.aioperator.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.example.MainActivity
import com.example.R
import com.iqoo.aioperator.core.OperatorContainer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class VoiceOperatorForegroundService : LifecycleService() {

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        startMicForeground()
        _isRunning.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val container = OperatorContainer.getInstance(applicationContext)
        when (intent?.action) {
            ACTION_STOP -> {
                container.voiceEngine.stopAll()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_LISTEN_NOW -> {
                container.voiceEngine.startActiveListening("জি বস, বলুন...")
            }
            else -> {
                container.voiceEngine.startAlwaysAwake()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    override fun onDestroy() {
        super.onDestroy()
        _isRunning.value = false
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "জিনি বাংলা ভয়েস অপারেটর",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "সর্বদা জাগ্রত বাংলা ওয়েক-ওয়ার্ড ভয়েস লিসেনার"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun startMicForeground() {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val listenIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VoiceOperatorForegroundService::class.java).setAction(ACTION_LISTEN_NOW),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, VoiceOperatorForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )

        val wakeWord = OperatorContainer.getInstance(applicationContext).preferences.settings.value.wakeWord
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("জিনি ভয়েস সক্রিয় ('$wakeWord')")
            .setContentText("যেকোনো অ্যাপ থেকে '$wakeWord' বলে নির্দেশ দিন")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "শুনুন", listenIntent)
            .addAction(0, "বন্ধ", stopIntent)
            .build()

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val hasCamera = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var type = 0
            if (hasMic) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (hasCamera) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            runCatching {
                startForeground(NOTIFICATION_ID, notification, type)
            }.onFailure {
                if (hasMic) {
                    runCatching {
                        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                    }.onFailure { startForeground(NOTIFICATION_ID, notification) }
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "ai_operator_voice_bg"
        private const val NOTIFICATION_ID = 4208
        const val ACTION_STOP = "com.iqoo.aioperator.voice.STOP"
        const val ACTION_LISTEN_NOW = "com.iqoo.aioperator.voice.LISTEN_NOW"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun startAlwaysAwake(context: Context) {
            val intent = Intent(context, VoiceOperatorForegroundService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun listenNow(context: Context) {
            val intent = Intent(context, VoiceOperatorForegroundService::class.java)
                .setAction(ACTION_LISTEN_NOW)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, VoiceOperatorForegroundService::class.java)
                .setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }
    }
}
