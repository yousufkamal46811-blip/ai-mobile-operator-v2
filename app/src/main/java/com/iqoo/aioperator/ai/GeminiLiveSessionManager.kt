package com.iqoo.aioperator.ai

import android.annotation.SuppressLint
import android.content.Context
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
import android.speech.tts.TextToSpeech
import android.util.Base64
import com.iqoo.aioperator.data.LiveSessionState
import com.iqoo.aioperator.data.OperatorPreferences
import com.iqoo.aioperator.service.OperatorAccessibilityService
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
    private val restClient: GeminiRestClient,
    private val onToolCall: (name: String, args: JSONObject) -> String
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val okHttp = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var micJob: Job? = null
    private var screenFrameJob: Job? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    @Volatile
    private var isModelSpeaking = false

    @Volatile
    private var attemptedFallback = false

    @Volatile
    private var turnHadAudioBytes = false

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

    init {
        runCatching {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val bdLocale = Locale("bn", "BD")
                    val res = tts?.setLanguage(bdLocale)
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        val fallbackRes = tts?.setLanguage(Locale("bn", "IN"))
                        if (fallbackRes == TextToSpeech.LANG_MISSING_DATA || fallbackRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                            tts?.setLanguage(Locale.US)
                        }
                    }
                    tts?.setSpeechRate(0.98f)
                    tts?.setPitch(1.0f)
                    ttsReady = true
                }
            }
        }
    }

    fun startLiveCall() {
        val apiKey = preferences.getApiKey()
        if (apiKey.isBlank()) {
            _state.value = LiveSessionState.Error("Gemini API Key পাওয়া যায়নি। সেটিংস ট্যাবে গিয়ে কী-টি সেভ করুন।")
            speakLocalTts("অনুগ্রহ করে সেটিংস ট্যাবে গিয়ে Gemini API Key যোগ করুন।")
            return
        }

        stopLiveCall()
        attemptedFallback = false
        _liveWarningBanner.value = null
        val settings = preferences.settings.value
        connectWebSocket(apiKey, settings.liveModel, settings.voiceName, settings.streamScreenFrames)
    }

    private fun connectWebSocket(
        apiKey: String,
        modelId: String,
        voiceName: String,
        streamFrames: Boolean
    ) {
        _state.value = LiveSessionState.Connecting
        val normalizedModel = if (modelId.startsWith("models/")) modelId.trim() else "models/${modelId.trim()}"
        val wsUrl =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val request = Request.Builder().url(wsUrl).build()

        webSocket = okHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                routeAudioToSpeakerIfNoHeadset()
                sendSetupMessage(ws, normalizedModel, voiceName)
                startAudioPlayback()
                startMicStreaming(ws)
                if (streamFrames) {
                    startScreenFrameStreaming(ws)
                }
                _state.value = LiveSessionState.Listening(0f, "শুনছি, বলুন...")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleServerMessage(ws, text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleServerMessage(ws, bytes.utf8())
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                stopAudioIo()
                val httpInfo = response?.code?.let { "HTTP $it: " }.orEmpty()
                val msg = "$httpInfo${t.localizedMessage ?: "WebSocket সংযোগ ব্যর্থ হয়েছে"}"
                handleLiveModelFailure(apiKey, normalizedModel, voiceName, streamFrames, msg)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                stopAudioIo()
                val isErrorClose = code != 1000 && reason.isNotBlank()
                if (isErrorClose) {
                    handleLiveModelFailure(
                        apiKey,
                        normalizedModel,
                        voiceName,
                        streamFrames,
                        "Close $code: $reason"
                    )
                } else if (_state.value !is LiveSessionState.Fallback) {
                    _state.value = LiveSessionState.Idle
                }
            }
        })
    }

    private fun handleLiveModelFailure(
        apiKey: String,
        failedModel: String,
        voiceName: String,
        streamFrames: Boolean,
        errorDetail: String
    ) {
        val fallbackRaw = preferences.settings.value.liveFallbackModel.trim()
        val fallbackModel = if (fallbackRaw.startsWith("models/")) fallbackRaw else "models/$fallbackRaw"
        val lower = errorDetail.lowercase()
        val looksUnsupported = lower.contains("404") ||
            lower.contains("not found") ||
            lower.contains("not supported") ||
            lower.contains("unsupported") ||
            lower.contains("1008") ||
            lower.contains("1007")

        if (!attemptedFallback && looksUnsupported && fallbackModel != failedModel) {
            attemptedFallback = true
            _liveWarningBanner.value = "লাইভ মডেল '$failedModel' কাজ করেনি ($errorDetail) — '$fallbackModel'-এ সুইচ করা হচ্ছে।"
            connectWebSocket(apiKey, fallbackModel, voiceName, streamFrames)
            return
        }

        val banner = "লাইভ মডেল '$failedModel' ত্রুটি: $errorDetail — সাধারণ ভয়েস মোডে চালু আছে।"
        _liveWarningBanner.value = banner
        _state.value = LiveSessionState.Fallback(banner)
        speakLocalTts("লাইভ সংযোগে সমস্যা হয়েছে। সাধারণ ভয়েস মোডে কথা বলুন।")
    }

    fun stopLiveCall() {
        micJob?.cancel()
        micJob = null
        screenFrameJob?.cancel()
        screenFrameJob = null
        runCatching { webSocket?.close(1000, "User stopped") }
        webSocket = null
        stopAudioIo()
        runCatching { tts?.stop() }
        isModelSpeaking = false
        turnHadAudioBytes = false
        turnTranscriptBuilder.clear()
        _state.value = LiveSessionState.Idle
    }

    fun interruptPlayback() {
        isModelSpeaking = false
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        }
        runCatching { tts?.stop() }
    }

    fun sendUserText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val ws = webSocket
        if (ws != null && _state.value !is LiveSessionState.Fallback && _state.value !is LiveSessionState.Idle) {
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
            scope.launch {
                val reply = restClient.askFallbackVoiceReply(
                    apiKey = preferences.getApiKey(),
                    model = preferences.settings.value.plannerModel,
                    userText = clean,
                    fallbackModel = preferences.settings.value.plannerFallbackModel
                )
                val cleanReply = stripMarkdownForSpeech(reply)
                _lastTranscript.value = cleanReply
                _state.value = LiveSessionState.Speaking(cleanReply, "উত্তর দিচ্ছি...")
                speakLocalTts(cleanReply)
                delay(1800L)
                if (_state.value is LiveSessionState.Speaking) {
                    _state.value = LiveSessionState.Idle
                }
            }
        }
    }

    fun speakLocalTts(text: String) {
        val spoken = stripMarkdownForSpeech(text)
        if (spoken.isBlank()) return
        routeAudioToSpeakerIfNoHeadset()
        _lastTranscript.value = spoken
        if (ttsReady) {
            runCatching {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                tts?.setAudioAttributes(attrs)
                tts?.setSpeechRate(0.98f)
                tts?.setPitch(1.0f)
                tts?.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, "op_${System.currentTimeMillis()}")
            }
        }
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
                    // Request clean spoken Bangla transcript separately from internal model thoughts.
                    put("outputAudioTranscription", JSONObject())
                    put(
                        "systemInstruction",
                        JSONObject().put(
                            "parts",
                            JSONArray().put(
                                JSONObject().put("text", GeminiRestClient.BANGLA_SYSTEM_INSTRUCTION)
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

    private fun handleServerMessage(ws: WebSocket, raw: String) {
        runCatching {
            val root = JSONObject(raw)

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

            // Capture clean spoken output transcription (separate from internal thoughts).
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
                    // Ignore internal English reasoning / thought parts completely in UI & speech.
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
                    // Fallback: speak cleaned Bangla text aloud if the model returned text only.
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

            val buffer = ByteArray(3200) // ~100ms chunks at 16kHz 16-bit mono
            runCatching { recorder.startRecording() }.onFailure {
                _state.value = LiveSessionState.Fallback("মাইক্রোফোন অনুমতি নেই বা অন্য অ্যাপ ব্যবহার করছে।")
                return@launch
            }

            var speechFrames = 0
            while (isActive) {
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
            while (isActive) {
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
        runCatching { tts?.shutdown() }
        tts = null
    }
}
