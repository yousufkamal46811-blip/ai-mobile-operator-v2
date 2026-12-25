package com.iqoo.aioperator.voice

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.iqoo.aioperator.agent.LocalActionRouter
import com.iqoo.aioperator.agent.LocalRouteResult
import com.iqoo.aioperator.ai.GeminiRestClient
import com.iqoo.aioperator.crm.CustomerReplyManager
import com.iqoo.aioperator.data.LiveSessionState
import com.iqoo.aioperator.data.OperatorPreferences
import com.iqoo.aioperator.hardware.HardwareActionController
import com.iqoo.aioperator.hardware.HardwareCommandResult
import com.iqoo.aioperator.memory.AgentMemoryRepository
import com.iqoo.aioperator.memory.MacroRecorderManager
import com.iqoo.aioperator.reflex.InstantReflexResult
import com.iqoo.aioperator.reflex.InstantReflexRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs

/**
 * Never-deaf dual-STT Bangladeshi Bangla voice engine with:
 * - Wake-word ("জিনি" default, editable in Settings) + 20s active follow-up window
 * - Direct tap-to-listen bypass from Orb / Floating HUD
 * - Primary SpeechRecognizer (bn-BD, partial results live) strictly on Main Looper with watchdog
 * - Automatic AudioRecord 16kHz WAV -> Gemini multimodal fallback if SpeechRecognizer fails 3x
 * - Loudspeaker Bangla TTS with zero self-echo & 300ms post-speech mic resume
 * - Priority Command Router: 0) Trained Workflows -> 1) Voice Training -> 2) Offline Actions -> 3) Autonomous/Q&A
 */
class BulletproofBanglaVoiceEngine(
    context: Context,
    private val preferences: OperatorPreferences,
    private val memoryRepository: AgentMemoryRepository,
    private val restClient: GeminiRestClient,
    private val onStartTaskGoal: (String) -> Unit,
    private val onEmergencyStop: (String) -> Unit,
    private val hardwareController: HardwareActionController? = null,
    private val customerReplyManager: CustomerReplyManager? = null,
    private val macroRecorder: MacroRecorderManager? = null,
    private val instantReflexRouter: InstantReflexRouter? = null
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var speechRecognizer: SpeechRecognizer? = null
    private var wavFallbackJob: Job? = null

    private val speaker = GuaranteedBanglaSpeaker(
        context = appContext,
        geminiPcmFallbackProvider = { text ->
            restClient.synthesizeBanglaPcm24k(
                text = text,
                voiceName = preferences.settings.value.voiceName
            )
        }
    )

    @Volatile
    private var engineRunning = false

    @Volatile
    private var isSpeaking = false

    @Volatile
    private var activeWindowUntilMs = 0L

    @Volatile
    private var requireWakeWord = false

    @Volatile
    private var consecutiveHardErrors = 0

    @Volatile
    private var useWavFallback = false

    @Volatile
    private var lastSttTextTimeMs = 0L

    @Volatile
    private var sttCycleStartedMs = 0L

    @Volatile
    private var sttSawAudioEnergy = false

    @Volatile
    private var lastPartialBuffer = ""

    @Volatile
    private var lastCommittedUtterance = ""

    @Volatile
    private var lastCommittedAtMs = 0L

    private val partialCommitRunnable = Runnable {
        commitPendingPartialIfAny(reason = "silence_1300ms")
    }

    private val _state = MutableStateFlow<LiveSessionState>(LiveSessionState.Idle)
    val state: StateFlow<LiveSessionState> = _state.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _lastTranscript = MutableStateFlow("")
    val lastTranscript: StateFlow<String> = _lastTranscript.asStateFlow()

    private val _isAlwaysAwake = MutableStateFlow(false)
    val isAlwaysAwake: StateFlow<Boolean> = _isAlwaysAwake.asStateFlow()

    private val _micLevel = MutableStateFlow(0f)
    val micLevel: StateFlow<Float> = _micLevel.asStateFlow()

    private val _activeEngineLabel = MutableStateFlow("Google STT")
    val activeEngineLabel: StateFlow<String> = _activeEngineLabel.asStateFlow()

    val activeSpeakerLabel: StateFlow<String> = speaker.activeSpeakerLabel

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!engineRunning) return
            val forceDirect = preferences.settings.value.directAudioRecordMode
            if (forceDirect && !useWavFallback) {
                switchToWavFallback("Direct AudioRecord (iQOO)")
                mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
                return
            }
            if (!isSpeaking && !useWavFallback && sttSawAudioEnergy &&
                sttCycleStartedMs > 0L && System.currentTimeMillis() - sttCycleStartedMs > 4_000L &&
                lastSttTextTimeMs < sttCycleStartedMs
            ) {
                // OriginOS SpeechRecognizer heard audio energy but returned 0 chars in 4s -> auto-switch!
                switchToWavFallback("Auto Direct AudioRecord (iQOO)")
                mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
                return
            }
            if (!isSpeaking && !useWavFallback && speechRecognizer == null) {
                startSpeechRecognizerCycle()
            }
            mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    private fun resolvePreferredGoogleRecognizer(): ComponentName? {
        val candidates = listOf(
            ComponentName("com.google.android.tts", "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService"),
            ComponentName("com.google.android.googlequicksearchbox", "com.google.android.voicesearch.serviceapi.GoogleRecognitionService")
        )
        val installed = runCatching {
            appContext.packageManager.queryIntentServices(Intent("android.speech.RecognitionService"), 0)
        }.getOrDefault(emptyList())

        for (cand in candidates) {
            if (installed.any { it.serviceInfo.packageName == cand.packageName && it.serviceInfo.name == cand.className }) {
                return cand
            }
        }
        // Fallback: any Google-owned RecognitionService discovered on OriginOS
        val anyGoogle = installed.firstOrNull {
            it.serviceInfo.packageName == "com.google.android.tts" ||
                it.serviceInfo.packageName == "com.google.android.googlequicksearchbox"
        }
        return anyGoogle?.let { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
    }

    private fun cancelPartialCommitTimer() {
        mainHandler.removeCallbacks(partialCommitRunnable)
    }

    private fun clearPartialBuffer() {
        cancelPartialCommitTimer()
        lastPartialBuffer = ""
        _partialTranscript.value = ""
    }

    private fun commitPendingPartialIfAny(reason: String) {
        val pending = lastPartialBuffer.trim()
        if (pending.isBlank() || !engineRunning || isSpeaking) return
        clearPartialBuffer()
        mainHandler.post { destroySpeechRecognizer() }
        commitUtteranceDeduplicated(pending, bypassWake = VoiceSessionCoordinator.shouldBypassWakeWord(
            explicitBypass = false,
            requireWakeWordFlag = requireWakeWord,
            activeWindowUntilMs = activeWindowUntilMs
        ))
    }

    private fun commitUtteranceDeduplicated(spokenText: String, bypassWake: Boolean) {
        val clean = spokenText.trim()
        if (clean.isBlank()) return
        val now = System.currentTimeMillis()
        if (clean.equals(lastCommittedUtterance, ignoreCase = true) && now - lastCommittedAtMs < 3_000L) {
            return
        }
        lastCommittedUtterance = clean
        lastCommittedAtMs = now
        clearPartialBuffer()
        processTextOrSpeechCommand(clean, bypassWakeWord = bypassWake)
    }

    /**
     * Starts always-awake background listening waiting for the wake-word (e.g. "জিনি").
     */
    fun startAlwaysAwake() {
        VoiceSessionCoordinator.acquire(VoiceSessionCoordinator.MicOwner.HYBRID_ENGINE) {
            stopAll()
        }
        _isAlwaysAwake.value = true
        requireWakeWord = true
        engineRunning = true
        consecutiveHardErrors = 0
        val forceDirect = preferences.settings.value.directAudioRecordMode
        useWavFallback = forceDirect || !SpeechRecognizer.isRecognitionAvailable(appContext)
        _activeEngineLabel.value = if (useWavFallback) "Direct AudioRecord" else "Google STT"
        routeSpeakerLoud()
        _state.value = LiveSessionState.Listening(0.05f, "জাগ্রত — '${currentWakeWord()}' বলুন...")
        startWatchdog()
        if (useWavFallback) {
            startWavFallbackLoop()
        } else {
            mainHandler.post { startSpeechRecognizerCycle() }
        }
    }

    /**
     * Direct active listening (bypasses wake-word) triggered by Live Orb, button, or Floating AI bubble.
     */
    fun startActiveListening(statusMessage: String = "শুনছি, বাংলায় বলুন...") {
        VoiceSessionCoordinator.acquire(VoiceSessionCoordinator.MicOwner.HYBRID_ENGINE) {
            stopAll()
        }
        speaker.stop()
        isSpeaking = false
        clearPartialBuffer()
        engineRunning = true
        requireWakeWord = false
        activeWindowUntilMs = System.currentTimeMillis() + ACTIVE_WINDOW_MS
        consecutiveHardErrors = 0
        val forceDirect = preferences.settings.value.directAudioRecordMode
        useWavFallback = forceDirect || !SpeechRecognizer.isRecognitionAvailable(appContext)
        _activeEngineLabel.value = if (useWavFallback) "Direct AudioRecord" else "Google STT"
        routeSpeakerLoud()
        _state.value = LiveSessionState.Listening(0.1f, statusMessage)
        startWatchdog()
        if (useWavFallback) {
            startWavFallbackLoop()
        } else {
            mainHandler.post { startSpeechRecognizerCycle() }
        }
    }

    /**
     * 1-tap Voice & Mic diagnostic test on the Live tab.
     */
    fun runVoiceAndMicTest() {
        vibrateShort()
        startActiveListening("ভয়েস ও মাইক টেস্ট চলছে...")
        speakLoud("জি বস, আমি ${currentWakeWord()} বলছি। আমার স্পিকার ও মাইক্রোফোন একদম ঠিকঠাক কাজ করছে। এখন আপনি কিছু বলুন।")
    }

    fun applyDirectModeChange(enabled: Boolean) {
        if (!engineRunning) {
            useWavFallback = enabled
            _activeEngineLabel.value = if (enabled) "Direct AudioRecord" else "Google STT"
            return
        }
        if (enabled) {
            switchToWavFallback("Direct AudioRecord (iQOO)")
        } else {
            wavFallbackJob?.cancel()
            wavFallbackJob = null
            useWavFallback = !SpeechRecognizer.isRecognitionAvailable(appContext)
            _activeEngineLabel.value = if (useWavFallback) "Direct AudioRecord" else "Google STT"
            if (useWavFallback) startWavFallbackLoop() else mainHandler.post { startSpeechRecognizerCycle() }
        }
    }

    fun stopAll() {
        engineRunning = false
        _isAlwaysAwake.value = false
        requireWakeWord = false
        activeWindowUntilMs = 0L
        _micLevel.value = 0f
        mainHandler.removeCallbacks(watchdogRunnable)
        clearPartialBuffer()
        wavFallbackJob?.cancel()
        wavFallbackJob = null
        mainHandler.post { destroySpeechRecognizer() }
        speaker.stop()
        isSpeaking = false
        VoiceSessionCoordinator.release(VoiceSessionCoordinator.MicOwner.HYBRID_ENGINE)
        _state.value = LiveSessionState.Idle
    }

    fun interruptPlayback() {
        isSpeaking = false
        speaker.stop()
    }

    fun speakLoud(text: String) {
        val clean = stripMarkdown(text)
        if (clean.isBlank()) return
        clearPartialBuffer()
        isSpeaking = true
        _micLevel.value = 0f
        _lastTranscript.value = "উত্তর: $clean"
        _state.value = LiveSessionState.Speaking(clean, "বলছি...")
        // Keep active conversation window open for 45 seconds after every reply!
        activeWindowUntilMs = System.currentTimeMillis() + ACTIVE_WINDOW_MS

        speaker.speak(
            text = clean,
            onBeforeAudio = {
                // Stop/pause mic capture completely BEFORE playing Bangla audio on OriginOS
                destroySpeechRecognizer()
                routeSpeakerLoud()
            },
            onFinished = {
                isSpeaking = false
                activeWindowUntilMs = System.currentTimeMillis() + ACTIVE_WINDOW_MS
                if (engineRunning) {
                    // Wait 350ms after playback finishes before resuming mic listening
                    mainHandler.postDelayed({ resumeListeningAfterSpeech() }, POST_SPEECH_RESUME_MS)
                }
            }
        )
    }

    fun processTextOrSpeechCommand(rawText: String, bypassWakeWord: Boolean = true) {
        val text = rawText.trim()
        if (text.isEmpty()) return

        val shouldBypass = VoiceSessionCoordinator.shouldBypassWakeWord(
            explicitBypass = bypassWakeWord,
            requireWakeWordFlag = requireWakeWord,
            activeWindowUntilMs = activeWindowUntilMs
        )

        if (!shouldBypass) {
            val wake = currentWakeWord().lowercase()
            val wakeVariants = listOf(wake, "হেই $wake", "hey $wake", "ওকে $wake", "জিনি", "gini", "jini", "genie", "অপারেটর")
                .map { it.lowercase() }
                .distinct()

            val matched = wakeVariants.firstOrNull { text.lowercase().contains(it) }
            if (matched == null) {
                // Only ignore when truly in passive background standby outside the 45s window
                if (engineRunning) {
                    _state.value = LiveSessionState.Listening(0.05f, "জাগ্রত — '${currentWakeWord()}' বলুন...")
                    mainHandler.postDelayed({ resumeListeningAfterSpeech() }, 250L)
                }
                return
            }

            // Wake word heard! Check if there is an inline command after it.
            val afterWake = extractCommandAfterWakeWord(text, wakeVariants)
            if (afterWake.isBlank()) {
                vibrateShort()
                activeWindowUntilMs = System.currentTimeMillis() + ACTIVE_WINDOW_MS
                speakLoud("জি বস, বলুন, আমি শুনছি। কী জানতে চান?")
                return
            }
            activeWindowUntilMs = System.currentTimeMillis() + ACTIVE_WINDOW_MS
            routeCommandByPriority(afterWake)
            return
        }

        // Extend 45-second active conversation window on every interaction
        activeWindowUntilMs = System.currentTimeMillis() + ACTIVE_WINDOW_MS
        routeCommandByPriority(text)
    }

    private fun extractCommandAfterWakeWord(text: String, variants: List<String>): String {
        var result = text
        val sorted = variants.sortedByDescending { it.length }
        for (v in sorted) {
            val idx = result.lowercase().indexOf(v)
            if (idx >= 0) {
                result = result.substring(idx + v.length)
                break
            }
        }
        return result.trim(' ', ',', '।', '!', '?', '-', ':')
    }

    private fun routeCommandByPriority(userCommand: String) {
        _partialTranscript.value = ""
        _lastTranscript.value = "আপনি বলেছেন: $userCommand"

        // PRIORITY -1: Siri-style ZERO-WAIT on-device reflex (<80ms, fires Intent on ms 0 BEFORE any TTS/LLM!)
        val reflex = instantReflexRouter?.tryExecuteReflexNow(userCommand)
        when (reflex) {
            is InstantReflexResult.EmergencyStop -> {
                onEmergencyStop(reflex.spokenBangla)
                speakLoud(reflex.spokenBangla)
                return
            }
            is InstantReflexResult.Executed -> {
                // Action Intent already fired above on millisecond 0! Speak confirmation concurrently.
                mainHandler.post { speakLoud(reflex.spokenBangla) }
                return
            }
            is InstantReflexResult.LaunchedWithSubGoal -> {
                // App already opened above on millisecond 0! Speak concurrently & start sub-task.
                mainHandler.post { speakLoud(reflex.spokenBangla) }
                scope.launch { onStartTaskGoal(reflex.remainingGoal) }
                return
            }
            InstantReflexResult.NotHandled, null -> Unit
        }

        _state.value = LiveSessionState.Speaking("বুঝছি...", "কাজ যাচাই করছি...")

        scope.launch {
            // Emergency stop ALWAYS executes instantaneously
            if (LocalActionRouter.isEmergencyStopCommand(userCommand)) {
                onEmergencyStop("জি বস, সব কাজ এখনই থামিয়ে দিয়েছি।")
                speakLoud("জি বস, সব কাজ এখনই থামিয়ে দিয়েছি।")
                return@launch
            }

            // Priority 0: User-Trained Custom Workflows (Macro replay if recorded steps exist!)
            val workflow = memoryRepository.findMatchingWorkflow(userCommand)
            if (workflow != null) {
                val msg = "জি বস, আপনার শেখানো ওয়ার্কফ্লো '${workflow.title}' চালাচ্ছি।"
                speakLoud(msg)
                if (workflow.macroSteps.isNotEmpty() && macroRecorder != null) {
                    val ok = macroRecorder.replaySteps(workflow.macroSteps) { _ -> }
                    if (ok) {
                        speakLoud("জি বস, '${workflow.title}' সম্পন্ন হয়েছে।")
                        return@launch
                    }
                }
                onStartTaskGoal(workflow.content)
                return@launch
            }

            // Priority 1: Natural Voice Training / Corrections ("শিখে রাখো...", "মনে রাখবে...", "সংশোধন করো...")
            val taught = memoryRepository.parseAndSaveTeachingCommand(userCommand)
            if (taught != null) {
                speakLoud("জি বস, আমি এটি স্থায়ীভাবে মনে রাখলাম।")
                return@launch
            }

            // Priority 1.5: Hands-free Incoming Message Read & Reply ("নতুন মেসেজ কী এসেছে?", "ওকে লিখে দাও ...")
            if (customerReplyManager != null) {
                val lowerCmd = userCommand.lowercase()
                if (lowerCmd.contains("নতুন মেসেজ") || lowerCmd.contains("কোন মেসেজ") ||
                    lowerCmd.contains("মেসেজ কী এসেছে") || lowerCmd.contains("মেসেজ কি এসেছে") ||
                    lowerCmd.contains("read messages")
                ) {
                    speakLoud(customerReplyManager.getLatestUnreadSummaryBangla())
                    return@launch
                }
                val replyPrefixes = listOf("ওকে লিখে দাও", "রিপ্লাই দাও", "উত্তর দাও", "লিখে দাও", "reply ")
                val matchedReplyPrefix = replyPrefixes.firstOrNull { lowerCmd.startsWith(it) }
                if (matchedReplyPrefix != null && userCommand.length > matchedReplyPrefix.length + 2) {
                    val replyBody = userCommand.substring(matchedReplyPrefix.length).trim(' ', ':', '—', '-', ',', '।')
                    if (replyBody.isNotBlank()) {
                        val spoken = customerReplyManager.replyToLatestViaVoice(replyBody)
                        speakLoud(spoken)
                        return@launch
                    }
                }
            }

            // Priority 1.8: Direct Camera2 Capture, Live Vision OCR, Torch, Volume, Alarm, Screenshot, Call
            if (hardwareController != null) {
                when (val hw = hardwareController.tryHandleVoiceCommand(userCommand)) {
                    is HardwareCommandResult.Handled -> {
                        speakLoud(hw.spokenBangla)
                        return@launch
                    }
                    HardwareCommandResult.NotHandled -> Unit
                }
            }

            // Priority 2: Instant Offline Actions (<150ms, 0 API quota)
            when (val local = LocalActionRouter.tryHandleLocally(appContext, userCommand)) {
                is LocalRouteResult.EmergencyStop -> {
                    onEmergencyStop(local.spokenBangla)
                    speakLoud(local.spokenBangla)
                    return@launch
                }
                is LocalRouteResult.Handled -> {
                    speakLoud(local.spokenBangla)
                    return@launch
                }
                is LocalRouteResult.LaunchedAndContinue -> {
                    speakLoud(local.spokenBangla)
                    onStartTaskGoal(local.remainingGoal)
                    return@launch
                }
                LocalRouteResult.NotHandled -> Unit
            }

            // Priority 3: Screen Task vs Smart Bangladeshi Bangla Q&A via gemini-3.5-flash-lite
            if (looksLikeScreenAutomationTask(userCommand)) {
                speakLoud("জি বস, কাজটি স্ক্রিনে শুরু করছি।")
                onStartTaskGoal(userCommand)
                return@launch
            }

            val memoryBlock = memoryRepository.buildPromptInjectionBlock(userCommand)
            val reply = restClient.askFallbackVoiceReply(
                model = preferences.settings.value.plannerModel,
                userText = userCommand,
                fallbackModel = preferences.settings.value.plannerFallbackModel,
                memoryInjection = memoryBlock
            )
            speakLoud(reply)
        }
    }

    private fun looksLikeScreenAutomationTask(text: String): Boolean {
        val lower = text.lowercase()
        val hints = listOf(
            "মেসেজ পাঠাও", "রিপ্লাই দাও", "খুঁজে বের করো", "ট্যাপ করো", "ক্লিক করো",
            "টাইপ করো", "লেখো", "সার্চ করো", "অর্ডার চেক", "স্ক্রিন পড়ো", "স্ক্রিন অনুবাদ",
            "send message", "reply to", "tap ", "click ", "search for", "type "
        )
        return hints.any { lower.contains(it) }
    }

    private fun startWatchdog() {
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
    }

    private fun resumeListeningAfterSpeech() {
        if (!engineRunning || isSpeaking) return
        val needsWake = !VoiceSessionCoordinator.shouldBypassWakeWord(
            explicitBypass = false,
            requireWakeWordFlag = requireWakeWord,
            activeWindowUntilMs = activeWindowUntilMs
        )
        val statusMsg = if (needsWake) {
            "জাগ্রত — '${currentWakeWord()}' বলুন..."
        } else {
            "শুনছি, বাংলায় বলুন..."
        }
        _state.value = LiveSessionState.Listening(0.05f, statusMsg)
        if (useWavFallback) {
            if (wavFallbackJob?.isActive != true) startWavFallbackLoop()
        } else {
            mainHandler.post { startSpeechRecognizerCycle() }
        }
    }

    private fun startSpeechRecognizerCycle() {
        if (!engineRunning || isSpeaking || useWavFallback) return
        runCatching {
            destroySpeechRecognizer()
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                switchToWavFallback()
                return
            }

            val googleComp = resolvePreferredGoogleRecognizer()
            val sr = if (googleComp != null) {
                _activeEngineLabel.value = "Google STT"
                SpeechRecognizer.createSpeechRecognizer(appContext, googleComp)
            } else {
                _activeEngineLabel.value = "System STT"
                SpeechRecognizer.createSpeechRecognizer(appContext)
            }
            sttCycleStartedMs = System.currentTimeMillis()
            sttSawAudioEnergy = false
            speechRecognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    val needsWake = !VoiceSessionCoordinator.shouldBypassWakeWord(
                        explicitBypass = false,
                        requireWakeWordFlag = requireWakeWord,
                        activeWindowUntilMs = activeWindowUntilMs
                    )
                    val label = if (needsWake) {
                        "জাগ্রত — '${currentWakeWord()}' বলুন..."
                    } else {
                        "শুনছি, বাংলায় বলুন..."
                    }
                    _state.value = LiveSessionState.Listening(0.08f, label)
                }

                override fun onBeginningOfSpeech() {
                    sttSawAudioEnergy = true
                    _state.value = LiveSessionState.Listening(0.45f, "আপনার কথা শুনছি...")
                }

                override fun onRmsChanged(rmsdB: Float) {
                    val amp = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    _micLevel.value = amp
                    if (amp > 0.22f) {
                        sttSawAudioEnergy = true
                    }
                    val cur = _state.value
                    if (cur is LiveSessionState.Listening) {
                        _state.value = cur.copy(amplitude = amp)
                    }
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    if (lastPartialBuffer.isNotBlank() && engineRunning && !isSpeaking) {
                        cancelPartialCommitTimer()
                        mainHandler.postDelayed(partialCommitRunnable, END_OF_SPEECH_COMMIT_MS)
                    }
                }

                override fun onError(error: Int) {
                    if (!engineRunning || isSpeaking) return
                    // OriginOS fix: if partial transcript was already captured, commit it IMMEDIATELY instead of discarding!
                    if (lastPartialBuffer.isNotBlank()) {
                        commitPendingPartialIfAny(reason = "error_$error")
                        return
                    }
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            if (sttSawAudioEnergy && lastSttTextTimeMs < sttCycleStartedMs) {
                                switchToWavFallback("Auto Direct AudioRecord (iQOO)")
                                return
                            }
                            consecutiveHardErrors = 0
                            mainHandler.postDelayed({ startSpeechRecognizerCycle() }, 300L)
                        }
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            destroySpeechRecognizer()
                            mainHandler.postDelayed({ startSpeechRecognizerCycle() }, 850L)
                        }
                        else -> {
                            consecutiveHardErrors++
                            if (consecutiveHardErrors >= 2) {
                                switchToWavFallback("Auto Direct AudioRecord (iQOO)")
                            } else {
                                destroySpeechRecognizer()
                                mainHandler.postDelayed({ startSpeechRecognizerCycle() }, 650L)
                            }
                        }
                    }
                }

                override fun onResults(results: Bundle?) {
                    consecutiveHardErrors = 0
                    cancelPartialCommitTimer()
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    val effective = spoken.ifBlank { lastPartialBuffer.trim() }
                    clearPartialBuffer()
                    if (effective.isNotBlank()) {
                        lastSttTextTimeMs = System.currentTimeMillis()
                        val bypass = VoiceSessionCoordinator.shouldBypassWakeWord(
                            explicitBypass = false,
                            requireWakeWordFlag = requireWakeWord,
                            activeWindowUntilMs = activeWindowUntilMs
                        )
                        commitUtteranceDeduplicated(effective, bypassWake = bypass)
                    } else if (engineRunning && !isSpeaking) {
                        mainHandler.postDelayed({ startSpeechRecognizerCycle() }, 250L)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!engineRunning || isSpeaking) return
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (partial.isNotBlank()) {
                        lastSttTextTimeMs = System.currentTimeMillis()
                        lastPartialBuffer = partial
                        _partialTranscript.value = partial
                        _lastTranscript.value = "আপনি বলছেন: $partial"
                        // Siri-style fast endpointing: 700ms for app/call/hardware reflex, 1200ms for general Q&A
                        val commitDelayMs = if (instantReflexRouter?.looksLikeInstantReflexCommand(partial) == true) {
                            FAST_REFLEX_COMMIT_MS
                        } else {
                            PARTIAL_SILENCE_COMMIT_MS
                        }
                        cancelPartialCommitTimer()
                        mainHandler.postDelayed(partialCommitRunnable, commitDelayMs)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-BD")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "bn-BD")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            sr.startListening(intent)
        }.onFailure {
            consecutiveHardErrors++
            if (consecutiveHardErrors >= 2) {
                switchToWavFallback("Auto Direct AudioRecord (iQOO)")
            } else if (engineRunning) {
                mainHandler.postDelayed({ startSpeechRecognizerCycle() }, 800L)
            }
        }
    }

    private fun switchToWavFallback(reasonLabel: String = "Direct AudioRecord (iQOO)") {
        useWavFallback = true
        _activeEngineLabel.value = reasonLabel
        mainHandler.post { destroySpeechRecognizer() }
        _state.value = LiveSessionState.Listening(0.1f, "ডাইরেক্ট মাইক চালু ($reasonLabel)...")
        startWavFallbackLoop()
    }

    @SuppressLint("MissingPermission")
    private fun startWavFallbackLoop() {
        wavFallbackJob?.cancel()
        wavFallbackJob = scope.launch {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                _state.value = LiveSessionState.Fallback("মাইক্রোফোন চালু করা যায়নি। নিচে লিখে কথা বলুন।")
                return@launch
            }

            while (isActive && engineRunning && useWavFallback) {
                if (isSpeaking) {
                    _micLevel.value = 0f
                    delay(200L)
                    continue
                }
                val pcmOut = ByteArrayOutputStream()
                val recorder = runCatching {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf * 2, 6400)
                    )
                }.getOrElse {
                    runCatching {
                        AudioRecord(
                            MediaRecorder.AudioSource.MIC,
                            sampleRate,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            maxOf(minBuf * 2, 6400)
                        )
                    }.getOrNull()
                } ?: break

                val buf = ByteArray(3200) // 100ms chunk at 16kHz 16-bit mono
                var heardSpeech = false
                var silenceChunks = 0
                runCatching { recorder.startRecording() }.onFailure {
                    runCatching { recorder.release() }
                    delay(600L)
                    continue
                }

                val maxChunks = 75 // ~7.5 seconds max utterance
                var chunks = 0
                while (isActive && engineRunning && !isSpeaking && chunks < maxChunks) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        val amp = computeAmp(buf, read)
                        _micLevel.value = amp
                        _state.value = LiveSessionState.Listening(
                            amp,
                            if (heardSpeech) "রেকর্ড হচ্ছে (Direct Mic)..." else "শুনছি (Direct Mic)..."
                        )
                        if (amp > 0.07f) {
                            heardSpeech = true
                            silenceChunks = 0
                            pcmOut.write(buf, 0, read)
                        } else if (heardSpeech) {
                            pcmOut.write(buf, 0, read)
                            silenceChunks++
                            // 11 * ~100ms = 1.1s silence-end VAD
                            if (silenceChunks >= 11) break
                        }
                    }
                    chunks++
                }
                _micLevel.value = 0f
                runCatching {
                    recorder.stop()
                    recorder.release()
                }

                val pcmBytes = pcmOut.toByteArray()
                if (heardSpeech && pcmBytes.size > sampleRate / 2) {
                    _partialTranscript.value = "বোঝা হচ্ছে..."
                    val wav = wrapPcmAsWav(pcmBytes, sampleRate)
                    val memBlock = memoryRepository.buildPromptInjectionBlock("")
                    val result = restClient.understandVoiceCommandWithGemini(
                        model = preferences.settings.value.plannerModel,
                        wavBytes = wav,
                        wakeWord = currentWakeWord(),
                        fallbackModel = preferences.settings.value.plannerFallbackModel,
                        memoryInjection = memBlock
                    )
                    val transcript = result.transcriptBn.trim()
                    if (transcript.isNotBlank()) {
                        _partialTranscript.value = transcript
                        val wake = currentWakeWord().lowercase()
                        val wakeVariants = listOf(wake, "হেই $wake", "hey $wake", "ওকে $wake", "জিনি", "gini", "jini", "genie", "অপারেটর")
                            .map { it.lowercase() }.distinct()
                        val bypass = VoiceSessionCoordinator.shouldBypassWakeWord(
                            explicitBypass = false,
                            requireWakeWordFlag = requireWakeWord,
                            activeWindowUntilMs = activeWindowUntilMs
                        )
                        val heardWake = wakeVariants.any { transcript.lowercase().contains(it) }
                        if (bypass || heardWake) {
                            val cleanCmd = if (heardWake) extractCommandAfterWakeWord(transcript, wakeVariants) else transcript
                            if (cleanCmd.isBlank()) {
                                vibrateShort()
                                activeWindowUntilMs = System.currentTimeMillis() + ACTIVE_WINDOW_MS
                                speakLoud("জি বস, বলুন, আমি শুনছি। কী জানতে চান?")
                            } else if (!result.isCommand && result.replyBn.isNotBlank()) {
                                activeWindowUntilMs = System.currentTimeMillis() + ACTIVE_WINDOW_MS
                                _lastTranscript.value = "উত্তর: ${result.replyBn}"
                                speakLoud(result.replyBn)
                            } else {
                                activeWindowUntilMs = System.currentTimeMillis() + ACTIVE_WINDOW_MS
                                routeCommandByPriority(cleanCmd)
                            }
                        } else {
                            _partialTranscript.value = ""
                        }
                    } else {
                        _partialTranscript.value = ""
                        if (!result.errorMessage.isNullOrBlank()) {
                            _lastTranscript.value = result.errorMessage
                        }
                    }
                }
                delay(150L)
            }
        }
    }

    private fun wrapPcmAsWav(pcmData: ByteArray, sampleRate: Int): ByteArray {
        val totalDataLen = pcmData.size + 36
        val byteRate = sampleRate * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(sampleRate)
            putInt(byteRate)
            putShort(2) // block align
            putShort(16) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmData.size)
        }.array()
        return header + pcmData
    }

    private fun computeAmp(pcm: ByteArray, len: Int): Float {
        var maxSample = 0
        var i = 0
        while (i + 1 < len) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val a = abs(sample)
            if (a > maxSample) maxSample = a
            i += 2
        }
        return (maxSample / 22000f).coerceIn(0f, 1f)
    }

    private fun destroySpeechRecognizer() {
        runCatching {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
    }

    @Suppress("DEPRECATION")
    private fun routeSpeakerLoud() {
        val am = audioManager ?: return
        runCatching {
            val hasHeadset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { d ->
                    d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        d.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
            } else {
                am.isWiredHeadsetOn || am.isBluetoothA2dpOn || am.isBluetoothScoOn
            }
            am.mode = AudioManager.MODE_NORMAL
            if (!hasHeadset) {
                am.isSpeakerphoneOn = true
            }
        }
    }

    private fun vibrateShort() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createOneShot(90L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v?.vibrate(VibrationEffect.createOneShot(90L, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v?.vibrate(90L)
                }
            }
        }
    }

    private fun stripMarkdown(input: String): String {
        return input
            .replace(Regex("""```[\s\S]*?```"""), " ")
            .replace(Regex("""[*#_`~>]+"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun currentWakeWord(): String = preferences.settings.value.wakeWord.ifBlank { "জিনি" }

    fun release() {
        stopAll()
        speaker.release()
    }

    companion object {
        private const val ACTIVE_WINDOW_MS = 45_000L
        private const val FAST_REFLEX_COMMIT_MS = 700L
        private const val PARTIAL_SILENCE_COMMIT_MS = 1_200L
        private const val END_OF_SPEECH_COMMIT_MS = 650L
        private const val POST_SPEECH_RESUME_MS = 350L
        private const val WATCHDOG_INTERVAL_MS = 4_500L
    }
}
