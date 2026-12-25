package com.iqoo.aioperator.screencopy

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Compact, semi-transparent draggable edge-docked floating button for instant
 * Smart Screen Text Select & Copy (distinct from Ghost HUD so they never overlap).
 * Auto-snaps to the left/right screen edge on release and hides for 120ms before scanning.
 */
class ScreenCopyFloatingBubble : LifecycleService() {

    private var windowManager: WindowManager? = null
    private var bubbleView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureChannel()
        startSafeForeground()
        if (Settings.canDrawOverlays(this)) {
            createEdgeBubble()
        }
        _isRunning.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    override fun onDestroy() {
        super.onDestroy()
        removeBubble()
        if (instance === this) instance = null
        _isRunning.value = false
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_screen_copy_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.channel_screen_copy_desc)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun startSafeForeground() {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCopyFloatingBubble::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_crop)
            .setContentTitle("Screen Copy Button Active")
            .setContentText("Tap the edge TXT pill anytime to select & copy screen text.")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Turn Off", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createEdgeBubble() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        windowManager = wm
        val dm = resources.displayMetrics
        val density = dm.density
        fun dp(v: Int) = (v * density).toInt()

        val pill = TextView(this).apply {
            text = "TXT"
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#00E5FF"))
            gravity = Gravity.CENTER
            alpha = 0.85f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#CC0A111D"))
                setStroke(dp(1), Color.parseColor("#AA00E5FF"))
            }
            contentDescription = "Scan Screen Text"
        }

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Dock cleanly on right-middle edge (well away from Ghost HUD at top-left)
            x = dm.widthPixels - dp(62)
            y = (dm.heightPixels * 0.46f).toInt()
        }
        layoutParams = params

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        pill.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    pill.alpha = 1f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        moved = true
                        params.x = startX + dx
                        params.y = startY + dy
                        runCatching { wm.updateViewLayout(pill, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    pill.alpha = 0.85f
                    if (!moved) {
                        ScreenCopyOverlayManager.showAndScan(applicationContext, startWithImageOcr = false)
                    } else {
                        // Auto-snap cleanly to nearest left/right screen edge
                        val screenW = resources.displayMetrics.widthPixels
                        val mid = screenW / 2
                        params.x = if (params.x + pill.width / 2 < mid) {
                            dp(6)
                        } else {
                            (screenW - pill.width - dp(6)).coerceAtLeast(0)
                        }
                        runCatching { wm.updateViewLayout(pill, params) }
                    }
                    true
                }
                else -> false
            }
        }

        bubbleView = pill
        runCatching { wm.addView(pill, params) }
    }

    private fun removeBubble() {
        bubbleView?.let { v ->
            runCatching { windowManager?.removeView(v) }
        }
        bubbleView = null
        windowManager = null
    }

    companion object {
        private const val CHANNEL_ID = "screen_copy_bubble_channel"
        private const val NOTIFICATION_ID = 4310
        const val ACTION_STOP = "com.iqoo.aioperator.screencopy.STOP_BUBBLE"

        @Volatile
        private var instance: ScreenCopyFloatingBubble? = null

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, ScreenCopyFloatingBubble::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCopyFloatingBubble::class.java))
        }

        fun setTemporaryHidden(hidden: Boolean) {
            val svc = instance ?: return
            val view = svc.bubbleView ?: return
            view.post {
                view.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            }
        }
    }
}
