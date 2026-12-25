package com.iqoo.aioperator.ai

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.content.ComponentName
import android.util.Base64
import com.iqoo.aioperator.agent.LocalActionRouter
import com.iqoo.aioperator.agent.LocalRouteResult
import com.iqoo.aioperator.data.LiveSessionState
import com.iqoo.aioperator.data.OperatorPreferences
import com.iqoo.aioperator.memory.AgentMemoryRepository
import com.iqoo.aioperator.reflex.InstantReflexResult
import com.iqoo.aioperator.reflex.InstantReflexRouter
import com.iqoo.aioperator.security.ApiKeyPoolManager
import com.iqoo.aioperator.service.OperatorAccessibilityService
import com.iqoo.aioperator.voice.GuaranteedBanglaSpeaker
import com.iqoo.aioperator.voice.VoiceSessionCoordinator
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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min

class GeminiLiveSessionManager(
    context: Context,
    private val preferences: OperatorPreferences,
    private val keyPool: ApiKeyPoolManager,
    private val restClient: GeminiRestClient,
    private val memoryRepository: AgentMemoryRepository,
    private val onStartTaskGoal: (String) -> Unit,
    private val onToolCall: (name: String, args: JSONObject) -> String,
    private val instantReflexRouter: InstantReflexRouter? = null
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // NO pingInterval so sessions never drop with "sent ping but didn't receive pong within 20000ms".
    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var micJob: Job? = null
    private var screenFrameJob: Job? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private val speaker = GuaranteedBanglaSpeaker(
        context = appContext,
        geminiPcmFallbackProvider = { text ->
            restClient.synthesizeBanglaPcm24k(
                text = text,
                voiceName = preferences.settings.value.voiceName
            )
        }
    )

    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    @Volatile
    private var isModelSpeaking = false

    @Volatile
    private var setupCompleted = false

    @Volatile
    private var hybridLoopActive = false

    @Volatile
    private var wsReconnectAttempts = 0

    @Volatile
    private var turnHadAudioBytes = false

    @Volatile
    private var lastHybridPartial = ""

    @Volatile
    private var lastHybridCommit = ""

    @Volatile
    private var lastHybridCommitAtMs = 0L

    private val hybridPartialCommitRunnable = Runnable {
        val pending = lastHybridPartial.trim()
        if (pending.isNotBlank() && hybridLoopActive && !isModelSpeaking) {
            clearHybridPartial()
            destroySpeechRecognizer()
            commitHybridUtterance(pending)
        }
    }

    private val triedWsKeys = mutableSetOf<String>()
    private val turnTranscriptBuilder = StringBuilder()

    private val _state = MutableStateFlow<LiveSessionState>(LiveSessionState.Idle)
    val state: StateFlow<LiveSessionState> = _state.asStateFlow()

    private val _lastTranscript = MutableStateFlow("")
    val lastTranscript: StateFlow<String> = _lastTranscript.asStateFlow()

    private val _liveWarningBanner = MutableStateFlow<String?>(null)
    val liveWarningBanner: StateFlow<String?> = _liveWarningBanner.asStateFlow()

    fun clearLiveWarning() {
        _liveWarningBanner.value = null
    }

    private fun clearHybridPartial() {
        mainHandler.removeCallbacks(hybridPartialCommitRunnable)
        lastHybridPartial = ""
    }

    private fun commitHybridUtterance(raw: String) {
        val clean = raw.trim()
        if (clean.isBlank()) return
        val now = System.currentTimeMillis()
        if (clean.equals(lastHybridCommit, ignoreCase = true) && now - lastHybridCommitAtMs < 3_000L) {
            return
        }
        lastHybridCommit = clean
        lastHybridCommitAtMs = now
        clearHybridPartial()
        handleRecognizedSpeech(clean)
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
        val anyGoogle = installed.firstOrNull {
            it.serviceInfo.packageName == "com.google.android.tts" ||
                it.serviceInfo.packageName == "com.google.android.googlequicksearchbox"
        }
        return anyGoogle?.let { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
    }

    fun startLiveCall() {
        stopLiveCall()
        _liveWarningBanner.value = null

        val settings = preferences.settings.value
        if (settings.useHybridVoiceMode) {
            startHybridVoiceLoop("নির্ভুল বাংলা ভয়েস চালু — শুনছি...")
            return
        }

        val apiKey = keyPool.acquireNextHealthyKey()
        if (apiKey == null) {
            // Even without a live WS key, inform user clearly and switch to hybrid listening if key missing
            _state.value = LiveSessionState.Error("Gemini API Key পাওয়া যায়নি। সেটিংস ট্যাবে যোগ করুন।")
            speakLocalTts("অনুগ্রহ করে সেটিংস ট্যাবে গিয়ে Gemini API Key যোগ করুন।")
            return
        }

        wsReconnectAttempts = 0
        triedWsKeys.clear()
        triedWsKeys.add(apiKey)
        VoiceSessionCoordinator.acquire(VoiceSessionCoordinator.MicOwner.LIVE_WEBSOCKET) {
            stopLiveCall()
        }
        connectWebSocket(apiKey, settings.liveModel, settings.voiceName, settings.streamScreenFrames)
    }

    private fun connectWebSocket(
        apiKey: String,
        modelId: String,
        voiceName: String,
        streamFrames: Boolean,
        useBearerHeader: Boolean = false
    ) {
        setupCompleted = false
        _state.value = LiveSessionState.Connecting
        val normalizedModel = if (modelId.startsWith("models/")) modelId.trim() else "models/${modelId.trim()}"
        val bearer = useBearerHeader || apiKey.startsWith("ya29.")
        val wsUrl = if (bearer) {
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        } else {
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        }
        val reqBuilder = Request.Builder().url(wsUrl)
        if (bearer) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }
        val request = reqBuilder.build()

        webSocket = okHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                routeAudioToSpeakerIfNoHeadset()
                startAudioPlayback()
                sendSetupMessage(ws, normalizedModel, voiceName)
                // Do NOT stream PCM mic until server confirms setupComplete!
                _state.value = LiveSessionState.Connecting
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleServerMessage(ws, apiKey, text, streamFrames)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleServerMessage(ws, apiKey, bytes.utf8(), streamFrames)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                stopAudioIo()
                val httpCode = response?.code ?: 0
                val msg = (if (httpCode > 0) "HTTP $httpCode: " else "") + (t.localizedMessage ?: "WebSocket বন্ধ হয়েছে")
                handleLiveFailureAndRotateOrHybrid(apiKey, httpCode, normalizedModel, voiceName, streamFrames, msg)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                stopAudioIo()
                val isErrorClose = code != 1000 && reason.isNotBlank()
                if (isErrorClose) {
                    handleLiveFailureAndRotateOrHybrid(
                        apiKey,
                        code,
                        normalizedModel,
                        voiceName,
                        streamFrames,
                        "Close $code: $reason"
                    )
                } else if (!hybridLoopActive && _state.value !is LiveSessionState.Fallback) {
                    _state.value = LiveSessionState.Idle
                }
            }
        })
    }

    private fun handleLiveFailureAndRotateOrHybrid(
        failedKey: String,
        code: Int,
        modelId: String,
        voiceName: String,
        streamFrames: Boolean,
        errorDetail: String
    ) {
        if ((code == 401 || code == 403) && ApiKeyPoolManager.isBearerFormat(failedKey) && wsReconnectAttempts == 0) {
            wsReconnectAttempts++
            connectWebSocket(failedKey, modelId, voiceName, streamFrames, useBearerHeader = true)
            return
        }
        val lower = errorDetail.lowercase()
        val isQuota = code == 429 || lower.contains("429") || lower.contains("quota") || lower.contains("resource exhausted")
        val isInvalid = code == 401 || code == 403 || lower.contains("api key") || lower.contains("invalid")

        if (isQuota) keyPool.reportRateLimit(failedKey)
        if (isInvalid) keyPool.reportInvalidKey(failedKey)

        // Seamless key rotation on quota/invalid before falling back to Hybrid Voice!
        if ((isQuota || isInvalid) && wsReconnectAttempts < 4) {
            val nextKey = keyPool.acquireNextHealthyKey(triedWsKeys)
            if (nextKey != null) {
                wsReconnectAttempts++
                triedWsKeys.add(nextKey)
                _liveWarningBanner.value = "কী লিমিট/সমস্যা ($errorDetail) → পরের সচল কী দিয়ে Live Call যুক্ত হচ্ছে..."
                connectWebSocket(nextKey, modelId, voiceName, streamFrames)
                return
            }
        }

        // Automatically switch into ACTIVE Hybrid STT + Gemini + TTS listening loop (never leave mic dead!)
        val banner = "Live WebSocket ($modelId) সংযোগ পাওয়া যায়নি ($errorDetail) — স্বয়ংক্রিয়ভাবে নির্ভুল বাংলা ভয়েস (STT+TTS) চালু হয়েছে।"
        _liveWarningBanner.value = banner
        startHybridVoiceLoop("নির্ভুল বাংলা ভয়েস চালু — শুনছি...")
    }

    // ==================== HYBRID STT + GEMINI + TTS ENGINE ====================

    private fun startHybridVoiceLoop(statusMsg: String) {
        stopWebSocketOnly()
        hybridLoopActive = true
        routeAudioToSpeakerIfNoHeadset()
        _state.value = LiveSessionState.Listening(0.1f, statusMsg)
        mainHandler.post { startHybridListeningCycle() }
    }

    private fun startHybridListeningCycle() {
        if (!hybridLoopActive || isModelSpeaking) return

        mainHandler.post {
            runCatching {
                destroySpeechRecognizer()
                if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                    _state.value = LiveSessionState.Fallback("এই ফোনে SpeechRecognizer পাওয়া যায়নি। নিচে লিখে কথা বলুন।")
                    return@post
                }

                val googleComp = resolvePreferredGoogleRecognizer()
                val sr = if (googleComp != null) {
                    SpeechRecognizer.createSpeechRecognizer(appContext, googleComp)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(appContext)
                }
                speechRecognizer = sr
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        _state.value = LiveSessionState.Listening(0.05f, "শুনছি, বাংলায় বলুন...")
                    }

                    override fun onBeginningOfSpeech() {
                        _state.value = LiveSessionState.Listening(0.45f, "আপনার কথা শুনছি...")
                    }

                    override fun onRmsChanged(rmsdB: Float) {
                        val amp = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        if (_state.value is LiveSessionState.Listening) {
                            _state.value = LiveSessionState.Listening(amp, "শুনছি...")
                        }
                    }

                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() {
                        if (lastHybridPartial.isNotBlank() && hybridLoopActive && !isModelSpeaking) {
                            mainHandler.removeCallbacks(hybridPartialCommitRunnable)
                            mainHandler.postDelayed(hybridPartialCommitRunnable, 800L)
                        }
                    }

                    override fun onError(error: Int) {
                        if (!hybridLoopActive || isModelSpeaking) return
                        if (lastHybridPartial.isNotBlank()) {
                            val pending = lastHybridPartial.trim()
                            clearHybridPartial()
                            destroySpeechRecognizer()
                            commitHybridUtterance(pending)
                            return
                        }
                        // Continuously auto-restart listening on silence/timeout/no-match errors
                        val delayMs = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 900L else 450L
                        mainHandler.postDelayed({ startHybridListeningCycle() }, delayMs)
                    }

                    override fun onResults(results: Bundle?) {
                        mainHandler.removeCallbacks(hybridPartialCommitRunnable)
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val spoken = matches?.firstOrNull()?.trim().orEmpty()
                        val effective = spoken.ifBlank { lastHybridPartial.trim() }
                        clearHybridPartial()
                        if (effective.isNotBlank()) {
                            commitHybridUtterance(effective)
                        } else if (hybridLoopActive && !isModelSpeaking) {
                            mainHandler.postDelayed({ startHybridListeningCycle() }, 350L)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        if (!hybridLoopActive || isModelSpeaking) return
                        val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        if (partial.isNotBlank()) {
                            lastHybridPartial = partial
                            _lastTranscript.value = "আপনি বলছেন: $partial"
                            val delayMs = if (instantReflexRouter?.looksLikeInstantReflexCommand(partial) == true) {
                                700L
                            } else {
                                1_200L
                            }
                            mainHandler.removeCallbacks(hybridPartialCommitRunnable)
                            mainHandler.postDelayed(hybridPartialCommitRunnable, delayMs)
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
                if (hybridLoopActive) {
                    mainHandler.postDelayed({ startHybridListeningCycle() }, 800L)
                }
            }
        }
    }

    private fun handleRecognizedSpeech(userSpeech: String) {
        _lastTranscript.value = "আপনি বলেছেন: $userSpeech"

        // Execute Siri-style zero-wait reflex on millisecond 0 BEFORE any LLM wait!
        when (val reflex = instantReflexRouter?.tryExecuteReflexNow(userSpeech)) {
            is InstantReflexResult.EmergencyStop -> {
                _lastTranscript.value = reflex.spokenBangla
                mainHandler.post { speakLocalTts(reflex.spokenBangla) }
                return
            }
            is InstantReflexResult.Executed -> {
                _lastTranscript.value = "উত্তর: ${reflex.spokenBangla}"
                mainHandler.post { speakLocalTts(reflex.spokenBangla) }
                return
            }
            is InstantReflexResult.LaunchedWithSubGoal -> {
                _lastTranscript.value = "উত্তর: ${reflex.spokenBangla}"
                mainHandler.post { speakLocalTts(reflex.spokenBangla) }
                scope.launch { onStartTaskGoal(reflex.remainingGoal) }
                return
            }
            InstantReflexResult.NotHandled, null -> Unit
        }

        _state.value = LiveSessionState.Speaking("ভাবছি...", "উত্তর তৈরি করছি...")
        scope.launch {
            // 0) Priority: Trained custom workflows first
            val wf = memoryRepository.findMatchingWorkflow(userSpeech)
            if (wf != null) {
                val msg = "জি বস, ট্রেইন্ড ওয়ার্কফ্লো '${wf.title}' চালাচ্ছি।"
                _lastTranscript.value = msg
                speakLocalTts(msg)
                onStartTaskGoal(wf.content)
                return@launch
            }

            // 1) Natural voice teaching command
            val taught = memoryRepository.parseAndSaveTeachingCommand(userSpeech)
            if (taught != null) {
                val msg = "জি বস, আমি এটি স্থায়ীভাবে মনে রাখলাম।"
                _lastTranscript.value = msg
                speakLocalTts(msg)
                return@launch
            }

            // 2) Instant local phone/app commands first
            when (val route = LocalActionRouter.tryHandleLocally(appContext, userSpeech)) {
                is LocalRouteResult.EmergencyStop -> {
                    _lastTranscript.value = route.spokenBangla
                    speakLocalTts(route.spokenBangla)
                    return@launch
                }
                is LocalRouteResult.Handled -> {
                    _lastTranscript.value = route.spokenBangla
                    _state.value = LiveSessionState.Speaking(route.spokenBangla, "বলছি...")
                    speakLocalTts(route.spokenBangla)
                    return@launch
                }
                is LocalRouteResult.LaunchedAndContinue -> {
                    _lastTranscript.value = route.spokenBangla
                    _state.value = LiveSessionState.Speaking(route.spokenBangla, "বলছি...")
                    speakLocalTts(route.spokenBangla)
                    onStartTaskGoal(route.remainingGoal)
                    return@launch
                }
                LocalRouteResult.NotHandled -> Unit
            }

            // 3) Answer via Gemini REST using the rotation pool + trained memories!
            val reply = restClient.askFallbackVoiceReply(
                model = preferences.settings.value.plannerModel,
                userText = userSpeech,
                fallbackModel = preferences.settings.value.plannerFallbackModel,
                memoryInjection = memoryRepository.buildPromptInjectionBlock(userSpeech)
            )
            val cleanReply = stripMarkdownForSpeech(reply)
            _lastTranscript.value = "উত্তর: $cleanReply"
            _state.value = LiveSessionState.Speaking(cleanReply, "বলছি...")
            speakLocalTts(cleanReply)
        }
    }

    private fun destroySpeechRecognizer() {
        runCatching {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
    }

    private fun stopWebSocketOnly() {
        setupCompleted = false
        micJob?.cancel()
        micJob = null
        screenFrameJob?.cancel()
        screenFrameJob = null
        runCatching { webSocket?.close(1000, "Switched mode") }
        webSocket = null
        stopAudioIo()
    }

    fun stopLiveCall() {
        hybridLoopActive = false
        clearHybridPartial()
        mainHandler.post { destroySpeechRecognizer() }
        stopWebSocketOnly()
        speaker.stop()
        isModelSpeaking = false
        turnHadAudioBytes = false
        turnTranscriptBuilder.clear()
        VoiceSessionCoordinator.release(VoiceSessionCoordinator.MicOwner.LIVE_WEBSOCKET)
        _state.value = LiveSessionState.Idle
    }

    fun interruptPlayback() {
        isModelSpeaking = false
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        }
        speaker.stop()
    }

    fun sendUserText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val ws = webSocket
        if (ws != null && setupCompleted && !hybridLoopActive) {
            interruptPlayback()
            turnHadAudioBytes = false
            turnTranscriptBuilder.clear()
            val payload = JSONObject().apply {
                put(
                    "clientContent",
                    JSONObject().apply {
                        put(
                            "turns",
                            JSONArray().put(
                                JSONObject()
                                    .put("role", "user")
                                    .put("parts", JSONArray().put(JSONObject().put("text", clean)))
                            )
                        )
                        put("turnComplete", true)
                    }
                )
            }
            ws.send(payload.toString())
        } else {
            handleRecognizedSpeech(clean)
        }
    }

    fun speakLocalTts(text: String) {
        val spoken = stripMarkdownForSpeech(text)
        if (spoken.isBlank()) return
        clearHybridPartial()
        isModelSpeaking = true
        _lastTranscript.value = "উত্তর: $spoken"
        _state.value = LiveSessionState.Speaking(spoken, "বলছি...")
        speaker.speak(
            text = spoken,
            onBeforeAudio = {
                destroySpeechRecognizer()
                routeAudioToSpeakerIfNoHeadset()
            },
            onFinished = {
                isModelSpeaking = false
                if (hybridLoopActive) {
                    mainHandler.postDelayed({ startHybridListeningCycle() }, 350L)
                }
            }
        )
    }

    private fun stripMarkdownForSpeech(input: String): String {
        return input
            .replace(Regex("""```[\s\S]*?```"""), " ")
            .replace(Regex("""[*#_`~>]+"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    @Suppress("DEPRECATION")
    private fun routeAudioToSpeakerIfNoHeadset() {
        val am = audioManager ?: return
        runCatching {
            val hasExternalAudio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { d ->
                    d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        d.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            (d.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                d.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
                }
            } else {
                am.isWiredHeadsetOn || am.isBluetoothA2dpOn || am.isBluetoothScoOn
            }

            am.mode = AudioManager.MODE_NORMAL
            if (!hasExternalAudio) {
                am.isSpeakerphoneOn = true
            }
        }
    }

    private fun sendSetupMessage(ws: WebSocket, model: String, voiceName: String) {
        val normalizedModel = if (model.startsWith("models/")) model else "models/$model"
        val setup = JSONObject().apply {
            put(
                "setup",
                JSONObject().apply {
                    put("model", normalizedModel)
                    put(
                        "generationConfig",
                        JSONObject().apply {
                            put("responseModalities", JSONArray().put("AUDIO"))
                            put(
                                "speechConfig",
                                JSONObject().put(
                                    "voiceConfig",
                                    JSONObject().put(
                                        "prebuiltVoiceConfig",
                                        JSONObject().put("voiceName", voiceName)
                                    )
                                )
                            )
                        }
                    )
                    put("outputAudioTranscription", JSONObject())
                    val memoryBlock = memoryRepository.buildPromptInjectionBlock()
                    val fullSys = if (memoryBlock.isNotBlank()) {
                        "${GeminiRestClient.BANGLA_SYSTEM_INSTRUCTION}\n\n$memoryBlock"
                    } else {
                        GeminiRestClient.BANGLA_SYSTEM_INSTRUCTION
                    }
                    put(
                        "systemInstruction",
                        JSONObject().put(
                            "parts",
                            JSONArray().put(
                                JSONObject().put("text", fullSys)
                            )
                        )
                    )
                    put("tools", buildToolDeclarations())
                }
            )
        }
        ws.send(setup.toString())
    }

    private fun buildToolDeclarations(): JSONArray {
        fun decl(name: String, description: String, props: JSONObject, required: List<String> = emptyList()): JSONObject {
            return JSONObject().apply {
                put("name", name)
                put("description", description)
                put(
                    "parameters",
                    JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", props)
                        if (required.isNotEmpty()) {
                            put("required", JSONArray(required))
                        }
                    }
                )
            }
        }

        val fnArray = JSONArray().apply {
            put(
                decl(
                    "run_autonomous_screen_task",
                    "Start a multi-step autonomous Android GUI task on the phone screen.",
                    JSONObject().put("goal", JSONObject().put("type", "STRING").put("description", "User task goal")),
                    listOf("goal")
                )
            )
            put(
                decl(
                    "translate_current_screen",
                    "Scan and translate the active Android screen into natural Bangladeshi Bangla.",
                    JSONObject()
                )
            )
            put(
                decl(
                    "send_customer_reply",
                    "Stage or send a user-confirmed polite Bangla reply to a customer chat notification.",
                    JSONObject()
                        .put("messageId", JSONObject().put("type", "STRING"))
                        .put("replyText", JSONObject().put("type", "STRING"))
                        .put("userConfirmed", JSONObject().put("type", "BOOLEAN")),
                    listOf("replyText")
                )
            )
            put(
                decl(
                    "merge_and_paste_clipboard",
                    "Merge recent clipboard snippets and copy them ready to paste.",
                    JSONObject().put("instruction", JSONObject().put("type", "STRING"))
                )
            )
            put(
                decl(
                    "save_order_to_crm",
                    "Save an extracted customer order into the local Order Book CRM.",
                    JSONObject()
                        .put("customerName", JSONObject().put("type", "STRING"))
                        .put("phone", JSONObject().put("type", "STRING"))
                        .put("address", JSONObject().put("type", "STRING"))
                        .put("product", JSONObject().put("type", "STRING"))
                        .put("note", JSONObject().put("type", "STRING")),
                    listOf("phone")
                )
            )
            put(
                decl(
                    "run_playbook",
                    "Run a saved workflow playbook by its voice trigger or title.",
                    JSONObject().put("name", JSONObject().put("type", "STRING")),
                    listOf("name")
                )
            )
            put(
                decl(
                    "stop_everything",
                    "Emergency kill-switch that immediately stops active autonomous screen tasks and playback.",
                    JSONObject()
                )
            )
        }
        return JSONArray().put(JSONObject().put("functionDeclarations", fnArray))
    }

    private fun handleServerMessage(ws: WebSocket, apiKey: String, raw: String, streamFrames: Boolean) {
        runCatching {
            val root = JSONObject(raw)

            // Wait for setupComplete BEFORE starting 16kHz PCM mic streaming!
            if (root.has("setupComplete") && !setupCompleted) {
                setupCompleted = true
                keyPool.reportSuccess(apiKey)
                startMicStreaming(ws)
                if (streamFrames) {
                    startScreenFrameStreaming(ws)
                }
                _state.value = LiveSessionState.Listening(0f, "Live কল চালু — শুনছি...")
                return@runCatching
            }

            val toolCall = root.optJSONObject("toolCall")
            if (toolCall != null) {
                val calls = toolCall.optJSONArray("functionCalls")
                if (calls != null) {
                    val responses = JSONArray()
                    for (i in 0 until calls.length()) {
                        val fc = calls.optJSONObject(i) ?: continue
                        val id = fc.optString("id")
                        val name = fc.optString("name")
                        val args = fc.optJSONObject("args") ?: JSONObject()
                        val resultText = onToolCall(name, args)
                        responses.put(
                            JSONObject().apply {
                                put("id", id)
                                put("name", name)
                                put("response", JSONObject().put("result", resultText))
                            }
                        )
                    }
                    ws.send(
                        JSONObject().put(
                            "toolResponse",
                            JSONObject().put("functionResponses", responses)
                        ).toString()
                    )
                }
            }

            val serverContent = root.optJSONObject("serverContent") ?: return@runCatching
            if (serverContent.optBoolean("interrupted", false)) {
                interruptPlayback()
                turnHadAudioBytes = false
                turnTranscriptBuilder.clear()
                _state.value = LiveSessionState.Listening(0.2f, "থামছি, বলুন...")
                return@runCatching
            }

            val outputTranscription = serverContent.optJSONObject("outputTranscription")
                ?: serverContent.optJSONObject("outputAudioTranscription")
            val spokenChunk = outputTranscription?.optString("text").orEmpty()
            if (spokenChunk.isNotBlank()) {
                turnTranscriptBuilder.append(spokenChunk)
                val cleanText = stripMarkdownForSpeech(turnTranscriptBuilder.toString())
                _lastTranscript.value = cleanText
                _state.value = LiveSessionState.Speaking(cleanText, "বলছি...")
            }

            val modelTurn = serverContent.optJSONObject("modelTurn")
            val parts = modelTurn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought", false)) continue

                    val text = part.optString("text")
                    if (text.isNotBlank() && spokenChunk.isBlank()) {
                        turnTranscriptBuilder.append(text).append(' ')
                        val cleanText = stripMarkdownForSpeech(turnTranscriptBuilder.toString())
                        _lastTranscript.value = cleanText
                        _state.value = LiveSessionState.Speaking(cleanText, "বলছি...")
                    }
                    val inlineData = part.optJSONObject("inlineData")
                    val mime = inlineData?.optString("mimeType").orEmpty()
                    val b64 = inlineData?.optString("data").orEmpty()
                    if (b64.isNotBlank() && mime.startsWith("audio/pcm")) {
                        val pcmBytes = Base64.decode(b64, Base64.DEFAULT)
                        if (pcmBytes.isNotEmpty()) {
                            turnHadAudioBytes = true
                            playPcm24k(pcmBytes)
                        }
                    }
                }
            }

            if (serverContent.optBoolean("turnComplete", false)) {
                val finalCleanText = stripMarkdownForSpeech(turnTranscriptBuilder.toString())
                if (!turnHadAudioBytes && finalCleanText.isNotBlank()) {
                    speakLocalTts(finalCleanText)
                }
                isModelSpeaking = false
                turnHadAudioBytes = false
                turnTranscriptBuilder.clear()
                _state.value = LiveSessionState.Listening(0f, "শুনছি...")
            }
        }
    }

    private fun startAudioPlayback() {
        routeAudioToSpeakerIfNoHeadset()
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf * 2, 16384))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        runCatching { audioTrack?.play() }
    }

    private fun playPcm24k(pcmBytes: ByteArray) {
        val track = audioTrack ?: run {
            startAudioPlayback()
            audioTrack
        } ?: return
        isModelSpeaking = true
        _state.value = LiveSessionState.Speaking(_lastTranscript.value, "বলছি...")
        runCatching {
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
            var offset = 0
            while (offset < pcmBytes.size) {
                val written = track.write(
                    pcmBytes,
                    offset,
                    pcmBytes.size - offset,
                    AudioTrack.WRITE_BLOCKING
                )
                if (written <= 0) break
                offset += written
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicStreaming(ws: WebSocket) {
        micJob?.cancel()
        micJob = scope.launch {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return@launch

            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, 6400)
                )
            }.getOrNull() ?: return@launch

            audioRecord = recorder
            val sessionId = recorder.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }

            val buffer = ByteArray(3200)
            runCatching { recorder.startRecording() }.onFailure {
                startHybridVoiceLoop("মাইক সরাসরি চালু হচ্ছে...")
                return@launch
            }

            var speechFrames = 0
            while (isActive && setupCompleted) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val amp = computeAmplitude(buffer, read)
                    if (isModelSpeaking && amp > 0.28f) {
                        speechFrames++
                        if (speechFrames >= 2) {
                            interruptPlayback()
                            _state.value = LiveSessionState.Listening(amp, "থামছি, বলুন...")
                            speechFrames = 0
                        }
                    } else {
                        speechFrames = 0
                        if (!isModelSpeaking) {
                            _state.value = LiveSessionState.Listening(amp, "শুনছি...")
                        }
                    }

                    val b64 = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                    val msg = JSONObject().put(
                        "realtimeInput",
                        JSONObject().put(
                            "mediaChunks",
                            JSONArray().put(
                                JSONObject()
                                    .put("mimeType", "audio/pcm;rate=16000")
                                    .put("data", b64)
                            )
                        )
                    )
                    ws.send(msg.toString())
                } else {
                    delay(40L)
                }
            }
        }
    }

    private fun startScreenFrameStreaming(ws: WebSocket) {
        screenFrameJob?.cancel()
        screenFrameJob = scope.launch {
            while (isActive && setupCompleted) {
                delay(1800L)
                val svc = OperatorAccessibilityService.instance ?: continue
                val frame = svc.captureSomFrame(hideOverlayBriefly = false)
                val jpeg = frame.jpegBytes ?: continue
                val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                val msg = JSONObject().put(
                    "realtimeInput",
                    JSONObject().put(
                        "mediaChunks",
                        JSONArray().put(
                            JSONObject()
                                .put("mimeType", "image/jpeg")
                                .put("data", b64)
                        )
                    )
                )
                ws.send(msg.toString())
            }
        }
    }

    private fun computeAmplitude(pcm: ByteArray, length: Int): Float {
        var maxSample = 0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val a = abs(sample)
            if (a > maxSample) maxSample = a
            i += 2
        }
        return min(1f, maxSample / 22000f)
    }

    private fun stopAudioIo() {
        runCatching { aec?.release() }; aec = null
        runCatching { ns?.release() }; ns = null
        runCatching { agc?.release() }; agc = null
        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null
        runCatching {
            audioTrack?.stop()
            audioTrack?.release()
        }
        audioTrack = null
    }

    fun release() {
        stopLiveCall()
        speaker.release()
    }
}
