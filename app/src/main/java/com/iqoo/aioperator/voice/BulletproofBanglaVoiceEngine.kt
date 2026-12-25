package com.iqoo.aioperator.voice

import android.annotation.SuppressLint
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
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.iqoo.aioperator.agent.LocalActionRouter
import com.iqoo.aioperator.agent.LocalRouteResult
import com.iqoo.aioperator.ai.GeminiRestClient
import com.iqoo.aioperator.data.LiveSessionState
import com.iqoo.aioperator.data.OperatorPreferences
import com.iqoo.aioperator.memory.AgentMemoryRepository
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
    private val onEmergencyStop: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var wavFallbackJob: Job? = null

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

    private val _state = MutableStateFlow<LiveSessionState>(LiveSessionState.Idle)
    val state: StateFlow<LiveSessionState> = _state.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _lastTranscript = MutableStateFlow("")
    val lastTranscript: StateFlow<String> = _lastTranscript.asStateFlow()

    private val _isAlwaysAwake = MutableStateFlow(false)
    val isAlwaysAwake: StateFlow<Boolean> = _isAlwaysAwake.asStateFlow()

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!engineRunning) return
            if (!isSpeaking && !useWavFallback && speechRecognizer == null) {
                startSpeechRecognizerCycle()
            }
            mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    init {
        initTts()
    }

    private fun initTts() {
        runCatching {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val bd = Locale("bn", "BD")
                    val res = tts?.setLanguage(bd)
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        val inRes = tts?.setLanguage(Locale("bn", "IN"))
                        if (inRes == TextToSpeech.LANG_MISSING_DATA || inRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                            tts?.setLanguage(Locale.US)
                        }
                    }
                    tts?.setSpeechRate(0.98f)
                    tts?.setPitch(1.0f)
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            isSpeaking = true
                            mainHandler.post { destroySpeechRecognizer() }
                        }

                        override fun onDone(utteranceId: String?) {
                            isSpeaking = false
                            if (engineRunning) {
                                // Resume mic strictly 300ms after TTS completes (zero self-echo)
                                mainHandler.postDelayed({ resumeListeningAfterSpeech() }, 300L)
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            isSpeaking = false
                            if (engineRunning) {
                                mainHandler.postDelayed({ resumeListeningAfterSpeech() }, 450L)
                            }
                        }
                    })
                    ttsReady = true
                }
            }
        }
    }

    /**
     * Starts always-awake background listening waiting for the wake-word (e.g. "জিনি").
     */
    fun startAlwaysAwake() {
        _isAlwaysAwake.value = true
        requireWakeWord = true
        engineRunning = true
        consecutiveHardErrors = 0
        useWavFallback = !SpeechRecognizer.isRecognitionAvailable(appContext)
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
        engineRunning = true
        requireWakeWord = false
        activeWindowUntilMs = System.currentTimeMillis() + ACTIVE_WINDOW_MS
        consecutiveHardErrors = 0
        useWavFallback = !SpeechRecognizer.isRecognitionAvailable(appContext)
        routeSpeakerLoud()
        _partialTranscript.value = ""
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

    fun stopAll() {
        engineRunning = false
        _isAlwaysAwake.value = false
        requireWakeWord = false
        activeWindowUntilMs = 0L
        mainHandler.removeCallbacks(watchdogRunnable)
        wavFallbackJob?.cancel()
        wavFallbackJob = null
        mainHandler.post { destroySpeechRecognizer() }
        runCatching { tts?.stop() }
        isSpeaking = false
        _partialTranscript.value = ""
        _state.value = LiveSessionState.Idle
    }

    fun interruptPlayback() {
        isSpeaking = false
        runCatching { tts?.stop() }
    }

    fun speakLoud(text: String) {
        val clean = stripMarkdown(text)
        if (clean.isBlank()) return
        routeSpeakerLoud()
        _lastTranscript.value = clean
        _state.value = LiveSessionState.Speaking(clean, "বলছি...")
        if (ttsReady) {
            isSpeaking = true
            mainHandler.post {
                destroySpeechRecognizer()
                runCatching {
                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                    tts?.setAudioAttributes(attrs)
                    tts?.setSpeechRate(0.98f)
                    tts?.setPitch(1.0f)
                    tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "genie_${System.currentTimeMillis()}")
                }.onFailure {
                    isSpeaking = false
                    if (engineRunning) {
                        mainHandler.postDelayed({ resumeListeningAfterSpeech() }, 450L)
                    }
                }
            }
        } else {
            scope.launch {
                delay(1600L)
                isSpeaking = false
                if (engineRunning) resumeListeningAfterSpeech()
            }
        }
    }

    fun processTextOrSpeechCommand(rawText: String, bypassWakeWord: Boolean = true) {
        val text = rawText.trim()
        if (text.isEmpty()) return

        if (!bypassWakeWord && requireWakeWord && System.currentTimeMillis() > activeWindowUntilMs) {
            val wake = currentWakeWord().lowercase()
            val wakeVariants = listOf(wake, "হেই $wake", "hey $wake", "ওকে $wake", "জিনি", "gini", "jini", "genie", "অপারেটর")
                .map { it.lowercase() }
                .distinct()

            val matched = wakeVariants.firstOrNull { text.lowercase().contains(it) }
            if (matched == null) {
                // Keep listening silently for wake-word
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
                speakLoud("জি বস, বলুন?")
                return
            }
            activeWindowUntilMs = System.currentTimeMillis() + ACTIVE_WINDOW_MS
            routeCommandByPriority(afterWake)
            return
        }

        // Extend active follow-up window when user interacts
        if (requireWakeWord) {
            activeWindowUntilMs = System.currentTimeMillis() + ACTIVE_WINDOW_MS
        }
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
        _state.value = LiveSessionState.Speaking("বুঝছি...", "কাজ যাচাই করছি...")

        scope.launch {
            // Emergency stop ALWAYS executes instantaneously
            if (LocalActionRouter.isEmergencyStopCommand(userCommand)) {
                onEmergencyStop("জি বস, সব কাজ এখনই থামিয়ে দিয়েছি।")
                speakLoud("জি বস, সব কাজ এখনই থামিয়ে দিয়েছি।")
                return@launch
            }

            // Priority 0: User-Trained Custom Workflows from AgentMemoryRepository FIRST!
            val workflow = memoryRepository.findMatchingWorkflow(userCommand)
            if (workflow != null) {
                val msg = "জি বস, আপনার শেখানো ওয়ার্কফ্লো '${workflow.title}' চালাচ্ছি।"
                speakLoud(msg)
                onStartTaskGoal(workflow.content)
                return@launch
            }

            // Priority 1: Natural Voice Training / Corrections ("শিখে রাখো...", "মনে রাখবে...", "সংশোধন করো...")
            val taught = memoryRepository.parseAndSaveTeachingCommand(userCommand)
            if (taught != null) {
                speakLoud("জি বস, আমি এটি স্থায়ীভাবে মনে রাখলাম।")
                return@launch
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
        val statusMsg = if (requireWakeWord && System.currentTimeMillis() > activeWindowUntilMs) {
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

            val sr = SpeechRecognizer.createSpeechRecognizer(appContext)
            speechRecognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    val label = if (requireWakeWord && System.currentTimeMillis() > activeWindowUntilMs) {
                        "জাগ্রত — '${currentWakeWord()}' বলুন..."
                    } else {
                        "শুনছি, বাংলায় বলুন..."
                    }
                    _state.value = LiveSessionState.Listening(0.08f, label)
                }

                override fun onBeginningOfSpeech() {
                    _state.value = LiveSessionState.Listening(0.45f, "আপনার কথা শুনছি...")
                }

                override fun onRmsChanged(rmsdB: Float) {
                    val amp = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    val cur = _state.value
                    if (cur is LiveSessionState.Listening) {
                        _state.value = cur.copy(amplitude = amp)
                    }
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onError(error: Int) {
                    if (!engineRunning || isSpeaking) return
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            consecutiveHardErrors = 0
                            mainHandler.postDelayed({ startSpeechRecognizerCycle() }, 300L)
                        }
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            destroySpeechRecognizer()
                            mainHandler.postDelayed({ startSpeechRecognizerCycle() }, 850L)
                        }
                        else -> {
                            consecutiveHardErrors++
                            if (consecutiveHardErrors >= 3) {
                                switchToWavFallback()
                            } else {
                                destroySpeechRecognizer()
                                mainHandler.postDelayed({ startSpeechRecognizerCycle() }, 650L)
                            }
                        }
                    }
                }

                override fun onResults(results: Bundle?) {
                    consecutiveHardErrors = 0
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (spoken.isNotBlank()) {
                        processTextOrSpeechCommand(spoken, bypassWakeWord = !requireWakeWord)
                    } else if (engineRunning && !isSpeaking) {
                        mainHandler.postDelayed({ startSpeechRecognizerCycle() }, 250L)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (partial.isNotBlank()) {
                        _partialTranscript.value = partial
                        _lastTranscript.value = "আপনি বলছেন: $partial"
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
            if (consecutiveHardErrors >= 3) {
                switchToWavFallback()
            } else if (engineRunning) {
                mainHandler.postDelayed({ startSpeechRecognizerCycle() }, 800L)
            }
        }
    }

    private fun switchToWavFallback() {
        useWavFallback = true
        mainHandler.post { destroySpeechRecognizer() }
        _state.value = LiveSessionState.Listening(0.1f, "অডিও ফলব্যাক (Gemini WAV) চালু...")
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
                    delay(200L)
                    continue
                }
                val pcmOut = ByteArrayOutputStream()
                val recorder = runCatching {
                    AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf * 2, 6400)
                    )
                }.getOrNull() ?: break

                val buf = ByteArray(3200)
                var heardSpeech = false
                var silenceChunks = 0
                runCatching { recorder.startRecording() }.onFailure {
                    runCatching { recorder.release() }
                    delay(600L)
                    continue
                }

                val maxChunks = 60 // ~6 seconds utterance max
                var chunks = 0
                while (isActive && engineRunning && !isSpeaking && chunks < maxChunks) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        val amp = computeAmp(buf, read)
                        _state.value = LiveSessionState.Listening(
                            amp,
                            if (heardSpeech) "রেকর্ড হচ্ছে..." else "শুনছি (WAV ফলব্যাক)..."
                        )
                        if (amp > 0.08f) {
                            heardSpeech = true
                            silenceChunks = 0
                            pcmOut.write(buf, 0, read)
                        } else if (heardSpeech) {
                            pcmOut.write(buf, 0, read)
                            silenceChunks++
                            if (silenceChunks >= 9) break
                        }
                    }
                    chunks++
                }
                runCatching {
                    recorder.stop()
                    recorder.release()
                }

                val pcmBytes = pcmOut.toByteArray()
                if (heardSpeech && pcmBytes.size > sampleRate) {
                    val wav = wrapPcmAsWav(pcmBytes, sampleRate)
                    val transcript = restClient.transcribeAudioWithGemini(
                        model = preferences.settings.value.plannerModel,
                        wavBytes = wav,
                        fallbackModel = preferences.settings.value.plannerFallbackModel
                    )
                    if (transcript.isNotBlank()) {
                        processTextOrSpeechCommand(transcript, bypassWakeWord = !requireWakeWord)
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
        runCatching { tts?.shutdown() }
        tts = null
    }

    companion object {
        private const val ACTIVE_WINDOW_MS = 20_000L
        private const val WATCHDOG_INTERVAL_MS = 4_500L
    }
}
