package com.iqoo.aioperator.overlay

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.example.MainActivity
import com.example.R
import com.iqoo.aioperator.core.OperatorContainer
import com.iqoo.aioperator.data.AgentRunState
import com.iqoo.aioperator.data.LiveSessionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs

class FloatingOrbService : LifecycleService() {

    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var statusPill: TextView? = null
    private var continueBtn: Button? = null
    private var saveMacroBtn: Button? = null
    private var stopBtn: Button? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isExpanded = true

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureNotificationChannel()
        startSafeForeground()
        if (Settings.canDrawOverlays(this)) {
            setupOverlayView()
            observeAgentStates()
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
        removeOverlayView()
        if (instance === this) instance = null
        _isRunning.value = false
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_overlay_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.channel_overlay_desc)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun startSafeForeground() {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingOrbService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("AI Mobile Operator HUD")
            .setContentText("ভাসমান AI Orb ও Emergency Kill-Switch সক্রিয়")
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Stop HUD", stopIntent)
            .build()

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (hasMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            runCatching {
                startForeground(NOTIFICATION_ID, notification, type)
            }.onFailure {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val type = if (hasMic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupOverlayView() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(28).toFloat()
                setColor(Color.parseColor("#E60A0F17"))
                setStroke(dp(1), Color.parseColor("#8000E5FF"))
            }
        }

        val orbDot = TextView(this).apply {
            text = "AI"
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#05070A"))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#00E5FF"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginEnd = dp(8)
            }
        }

        val pillText = TextView(this).apply {
            text = "প্রস্তুত • Ghost HUD"
            textSize = 12f
            setTextColor(Color.parseColor("#F0F6FC"))
            maxWidth = dp(185)
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
        }
        statusPill = pillText

        val resume = Button(this).apply {
            text = "Continue"
            textSize = 10f
            isAllCaps = false
            visibility = View.GONE
            setTextColor(Color.parseColor("#05070A"))
            setPadding(dp(10), 0, dp(10), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#FFB300"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(32)
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                OperatorContainer.getOrNull(applicationContext)?.taskRunner?.continueAfterCheckpoint()
            }
        }
        continueBtn = resume

        val saveMacro = Button(this).apply {
            text = "💾 সেভ"
            textSize = 10f
            isAllCaps = false
            visibility = View.GONE
            setTextColor(Color.parseColor("#05070A"))
            setPadding(dp(10), 0, dp(10), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#00E5FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(32)
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                val c = OperatorContainer.getOrNull(applicationContext)
                c?.macroRecorder?.stopRecording(openSaveDialog = true)
                val openIntent = Intent(this@FloatingOrbService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra("open_tab", "TRAINING")
                }
                runCatching { startActivity(openIntent) }
            }
        }
        saveMacroBtn = saveMacro

        val kill = Button(this).apply {
            text = "⏹ থামুন"
            textSize = 10f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setPadding(dp(10), 0, dp(10), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#FF3B5C"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(32)
            )
            setOnClickListener {
                val c = OperatorContainer.getOrNull(applicationContext)
                if (c?.macroRecorder?.isRecording?.value == true) {
                    c.macroRecorder.stopRecording(openSaveDialog = true)
                } else {
                    c?.taskRunner?.stopEverything("Ghost HUD থেকে Kill-Switch চাপা হয়েছে।")
                    c?.liveSessionManager?.stopLiveCall()
                    c?.voiceEngine?.stopAll()
                }
            }
        }
        stopBtn = kill

        container.addView(orbDot)
        container.addView(pillText)
        container.addView(resume)
        container.addView(saveMacro)
        container.addView(kill)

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
            x = dp(16)
            y = dp(140)
        }
        layoutParams = params

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        orbDot.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        moved = true
                        params.x = startX + dx
                        params.y = startY + dy
                        runCatching { windowManager?.updateViewLayout(container, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val c = OperatorContainer.getOrNull(applicationContext)
                        if (c != null) {
                            // Tapping the floating AI bubble listens immediately without wake-word!
                            c.voiceEngine.startActiveListening("জি বস, বলুন...")
                            pillText.visibility = View.VISIBLE
                            kill.visibility = View.VISIBLE
                            isExpanded = true
                            pillText.text = "🎙 শুনছি, বলুন..."
                            runCatching { windowManager?.updateViewLayout(container, params) }
                        } else {
                            isExpanded = !isExpanded
                            pillText.visibility = if (isExpanded) View.VISIBLE else View.GONE
                            kill.visibility = if (isExpanded) View.VISIBLE else View.GONE
                            runCatching { windowManager?.updateViewLayout(container, params) }
                        }
                    }
                    true
                }
                else -> false
            }
        }

        rootView = container
        runCatching { windowManager?.addView(container, params) }
    }

    private fun observeAgentStates() {
        val c = OperatorContainer.getInstance(applicationContext)
        lifecycleScope.launch {
            combine(
                c.taskRunner.state,
                c.liveSessionManager.state,
                c.voiceEngine.state,
                c.voiceEngine.partialTranscript,
                c.macroRecorder.isRecording,
                c.macroRecorder.recordedSteps
            ) { values -> values }.collect { tuple ->
                val agent = tuple[0] as AgentRunState
                val live = tuple[1] as LiveSessionState
                val voice = tuple[2] as LiveSessionState
                val partial = tuple[3] as String
                val isRec = tuple[4] as Boolean
                @Suppress("UNCHECKED_CAST")
                val recSteps = tuple[5] as List<*>
                val pill = statusPill ?: return@collect
                val resume = continueBtn ?: return@collect
                val saveMacro = saveMacroBtn ?: return@collect

                if (isRec) {
                    pill.text = "🔴 রেকর্ড: ${recSteps.size} ধাপ"
                    resume.visibility = View.GONE
                    saveMacro.visibility = View.VISIBLE
                    return@collect
                }
                saveMacro.visibility = View.GONE

                when (agent) {
                    is AgentRunState.Running -> {
                        pill.text = agent.thought
                        resume.visibility = View.GONE
                    }
                    is AgentRunState.PausedForHuman -> {
                        pill.text = "⚠ যাচাই প্রয়োজন"
                        resume.visibility = View.VISIBLE
                    }
                    is AgentRunState.Completed -> {
                        pill.text = "✓ সম্পন্ন"
                        resume.visibility = View.GONE
                    }
                    is AgentRunState.Stopped -> {
                        pill.text = "⏹ থামানো হয়েছে"
                        resume.visibility = View.GONE
                    }
                    is AgentRunState.Failed -> {
                        pill.text = "⚠ ${agent.reason.take(26)}"
                        resume.visibility = View.GONE
                    }
                    AgentRunState.Idle -> {
                        resume.visibility = View.GONE
                        val activeVoice = if (voice !is LiveSessionState.Idle) voice else live
                        pill.text = when {
                            partial.isNotBlank() -> "🎙 $partial"
                            activeVoice is LiveSessionState.Connecting -> "সংযোগ হচ্ছে..."
                            activeVoice is LiveSessionState.Listening -> "🎙 ${activeVoice.statusText}"
                            activeVoice is LiveSessionState.Speaking -> "🔊 ${activeVoice.statusText}"
                            activeVoice is LiveSessionState.Fallback -> "সাধারণ ভয়েস মোড"
                            activeVoice is LiveSessionState.Error -> "API Key দিন"
                            else -> "AI ট্যাপ করুন"
                        }
                    }
                }
            }
        }
    }

    private fun removeOverlayView() {
        rootView?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        rootView = null
        statusPill = null
        continueBtn = null
        saveMacroBtn = null
        stopBtn = null
    }

    companion object {
        private const val CHANNEL_ID = "ai_operator_hud"
        private const val NOTIFICATION_ID = 4102
        const val ACTION_STOP = "com.iqoo.aioperator.STOP_HUD"

        @Volatile
        private var instance: FloatingOrbService? = null

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, FloatingOrbService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingOrbService::class.java))
        }

        fun setTemporaryHidden(hidden: Boolean) {
            val svc = instance ?: return
            val view = svc.rootView ?: return
            view.post {
                view.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            }
        }
    }
}
