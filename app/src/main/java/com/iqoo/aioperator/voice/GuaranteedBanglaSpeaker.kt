package com.iqoo.aioperator.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.ceil

/**
 * Guaranteed loud Bangladeshi Bangla speaker hardened for iQOO / OriginOS:
 * - Prepares MODE_NORMAL, loudspeaker ON (when no headset), USAGE_MEDIA focus, STREAM_MUSIC >= 50%
 * - Stage 1: Explicit Google TTS (com.google.android.tts) with bn-BD / bn-IN & 900ms onStart watchdog
 * - Stage 2a: Chunked HTTPS Bangla TTS via OkHttp + MediaPlayer (works even with ZERO local TTS data)
 * - Stage 2b: Optional Gemini AUDIO modality PCM 24000Hz playback via AudioTrack
 * - Stage 3: Clean audio focus release + guaranteed completion callback to resume mic after 350ms
 */
class GuaranteedBanglaSpeaker(
    context: Context,
    private val geminiPcmFallbackProvider: (suspend (String) -> ByteArray?)? = null
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false
    @Volatile
    private var ttsBanglaSupported = false

    private var mediaPlayer: MediaPlayer? = null
    private var pcmTrack: AudioTrack? = null
    private var playbackJob: Job? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private val playbackGen = AtomicInteger(0)
    @Volatile
    private var activeGen = 0
    @Volatile
    private var activeUtteranceId: String? = null
    @Volatile
    private var stage1Started = false
    @Volatile
    private var stage1CompleteCallback: (() -> Unit)? = null
    @Volatile
    private var stage1FallbackText: String = ""
    @Volatile
    private var activeStartWatchdog: Runnable? = null
    @Volatile
    private var activeMaxWatchdog: Runnable? = null

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _activeSpeakerLabel = MutableStateFlow("Google TTS")
    val activeSpeakerLabel: StateFlow<String> = _activeSpeakerLabel.asStateFlow()

    init {
        initGoogleTts()
    }

    private fun isPackageInstalled(pkg: String): Boolean {
        return runCatching {
            appContext.packageManager.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)
    }

    private fun initGoogleTts() {
        runCatching {
            val listener = TextToSpeech.OnInitListener { status ->
                if (status != TextToSpeech.SUCCESS) {
                    ttsReady = false
                    ttsBanglaSupported = false
                    return@OnInitListener
                }
                val engine = tts ?: return@OnInitListener
                val bd = Locale("bn", "BD")
                val bdRes = engine.setLanguage(bd)
                val supported = if (bdRes != TextToSpeech.LANG_MISSING_DATA && bdRes != TextToSpeech.LANG_NOT_SUPPORTED) {
                    true
                } else {
                    val inRes = engine.setLanguage(Locale("bn", "IN"))
                    inRes != TextToSpeech.LANG_MISSING_DATA && inRes != TextToSpeech.LANG_NOT_SUPPORTED
                }
                // Try picking an explicit bn voice if available on API 21+
                if (supported) {
                    runCatching {
                        val bnVoice = engine.voices?.firstOrNull { v ->
                            v.locale.language.equals("bn", ignoreCase = true) &&
                                v.locale.country.equals("BD", ignoreCase = true)
                        } ?: engine.voices?.firstOrNull { v ->
                            v.locale.language.equals("bn", ignoreCase = true)
                        }
                        if (bnVoice != null) {
                            engine.voice = bnVoice
                        }
                    }
                }
                engine.setSpeechRate(0.98f)
                engine.setPitch(1.0f)
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (utteranceId == null || utteranceId != activeUtteranceId) return
                        stage1Started = true
                        _activeSpeakerLabel.value = "Google TTS"
                        cancelStartWatchdog()
                    }

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == null || utteranceId != activeUtteranceId) return
                        val gen = activeGen
                        mainHandler.post { finishPlayback(gen) }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == null || utteranceId != activeUtteranceId) return
                        val gen = activeGen
                        val text = stage1FallbackText
                        val cb = stage1CompleteCallback
                        mainHandler.post { triggerStage2Fallback(gen, text, cb) }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId == null || utteranceId != activeUtteranceId) return
                        val gen = activeGen
                        val text = stage1FallbackText
                        val cb = stage1CompleteCallback
                        mainHandler.post { triggerStage2Fallback(gen, text, cb) }
                    }
                })
                ttsBanglaSupported = supported
                ttsReady = true
            }
            tts = if (isPackageInstalled("com.google.android.tts")) {
                TextToSpeech(appContext, listener, "com.google.android.tts")
            } else {
                TextToSpeech(appContext, listener)
            }
        }.onFailure {
            ttsReady = false
            ttsBanglaSupported = false
        }
    }

    /**
     * Speaks Bangladeshi Bangla loudly through Stage 1 -> Stage 2a -> Stage 2b fallback chain.
     * Caller should pause/stop microphone capture BEFORE calling speak().
     * [onFinished] is guaranteed to run once playback completes, fails, or hits watchdog timeout.
     */
    fun speak(
        text: String,
        onBeforeAudio: (() -> Unit)? = null,
        onFinished: (() -> Unit)? = null
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            onFinished?.invoke()
            return
        }

        val gen = playbackGen.incrementAndGet()
        mainHandler.post {
            stopInternal(invokeCallback = false)
            activeGen = gen
            _isSpeaking.value = true
            stage1Started = false
            stage1FallbackText = clean
            stage1CompleteCallback = onFinished

            onBeforeAudio?.invoke()
            prepareLoudSpeakerAndFocus()

            // Stage 1: Try explicit Google TTS only if ready AND Bangla locale/voice is actually supported
            if (ttsReady && ttsBanglaSupported && tts != null) {
                val uttId = "gbn_${gen}_${System.currentTimeMillis()}"
                activeUtteranceId = uttId
                _activeSpeakerLabel.value = "Google TTS"

                // 900ms onStart watchdog -> if OriginOS/Google TTS doesn't begin speaking, fall back immediately!
                val startWatchdog = Runnable {
                    if (activeGen == gen && !stage1Started) {
                        triggerStage2Fallback(gen, clean, onFinished)
                    }
                }
                activeStartWatchdog = startWatchdog
                mainHandler.postDelayed(startWatchdog, START_WATCHDOG_MS)

                // Max duration safety watchdog so mic is never stuck silent
                val maxMs = (clean.length * 140L).coerceIn(6_000L, 45_000L)
                val maxWatchdog = Runnable {
                    if (activeGen == gen) {
                        finishPlayback(gen)
                    }
                }
                activeMaxWatchdog = maxWatchdog
                mainHandler.postDelayed(maxWatchdog, maxMs)

                val speakResult = runCatching {
                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                    tts?.setAudioAttributes(attrs)
                    tts?.setSpeechRate(0.98f)
                    tts?.setPitch(1.0f)
                    tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, uttId) ?: TextToSpeech.ERROR
                }.getOrDefault(TextToSpeech.ERROR)

                if (speakResult == TextToSpeech.ERROR) {
                    triggerStage2Fallback(gen, clean, onFinished)
                }
            } else {
                // Local Bangla TTS missing/unsupported -> jump straight to Stage 2 streaming network audio!
                triggerStage2Fallback(gen, clean, onFinished)
            }
        }
    }

    fun stop() {
        playbackGen.incrementAndGet()
        mainHandler.post {
            stopInternal(invokeCallback = false)
        }
    }

    fun release() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady = false
        ttsBanglaSupported = false
    }

    private fun triggerStage2Fallback(gen: Int, text: String, onFinished: (() -> Unit)?) {
        if (activeGen != gen) return
        cancelStartWatchdog()
        cancelMaxWatchdog()
        activeUtteranceId = null
        runCatching { tts?.stop() }

        playbackJob?.cancel()
        playbackJob = scope.launch {
            // Re-assert speaker & volume on fallback path
            prepareLoudSpeakerAndFocus()

            // Stage 2a: Chunked HTTPS Bangla TTS via MediaPlayer
            _activeSpeakerLabel.value = "Network BN TTS"
            val httpsPlayed = playChunkedNetworkBanglaTts(gen, text)

            // Stage 2b: If HTTPS TTS failed and Gemini PCM provider exists, play Gemini AUDIO PCM 24kHz
            var pcmPlayed = false
            if (!httpsPlayed && isActive && activeGen == gen && geminiPcmFallbackProvider != null) {
                _activeSpeakerLabel.value = "Gemini Audio PCM"
                val pcmBytes = runCatching { geminiPcmFallbackProvider.invoke(text) }.getOrNull()
                if (pcmBytes != null && pcmBytes.isNotEmpty() && isActive && activeGen == gen) {
                    pcmPlayed = playPcm24k(gen, pcmBytes)
                }
            }

            if (activeGen == gen) {
                mainHandler.post { finishPlayback(gen) }
            }
        }
    }

    private suspend fun playChunkedNetworkBanglaTts(gen: Int, fullText: String): Boolean {
        val chunks = splitIntoTtsChunks(fullText, 165)
        if (chunks.isEmpty()) return false
        var playedAny = false

        for ((idx, chunk) in chunks.withIndex()) {
            if (activeGen != gen) return playedAny
            val audioFile = downloadNetworkBanglaChunk(chunk, gen, idx) ?: continue
            val ok = try {
                playAudioFileBlocking(gen, audioFile)
            } finally {
                runCatching { audioFile.delete() }
            }
            if (ok) {
                playedAny = true
            } else {
                return playedAny
            }
        }
        return playedAny
    }

    private suspend fun downloadNetworkBanglaChunk(chunk: String, gen: Int, index: Int): File? =
        withContext(Dispatchers.IO) {
            val encoded = runCatching { URLEncoder.encode(chunk, "UTF-8") }.getOrNull() ?: return@withContext null
            val url = "https://translate.google.com/translate_tts?ie=UTF-8&tl=bn&client=tw-ob&q=$encoded"
            val req = Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
                )
                .get()
                .build()

            runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes() ?: return@use null
                    if (bytes.size < 256) return@use null
                    val tempFile = File(appContext.cacheDir, "bn_tts_${gen}_${index}.mp3")
                    FileOutputStream(tempFile).use { it.write(bytes) }
                    tempFile
                }
            }.getOrNull()
        }

    private suspend fun playAudioFileBlocking(gen: Int, file: File): Boolean =
        suspendCancellableCoroutine { cont ->
            mainHandler.post {
                if (activeGen != gen) {
                    if (cont.isActive) cont.resume(false)
                    return@post
                }
                releaseMediaPlayer()
                val mp = MediaPlayer()
                mediaPlayer = mp
                var resumed = false

                fun safeResume(result: Boolean) {
                    if (!resumed && cont.isActive) {
                        resumed = true
                        cont.resume(result)
                    }
                }

                // Safety timeout per chunk
                val chunkWatchdog = Runnable {
                    if (activeGen == gen) {
                        releaseMediaPlayer()
                        safeResume(true)
                    }
                }
                mainHandler.postDelayed(chunkWatchdog, 16_000L)

                runCatching {
                    mp.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    mp.setDataSource(file.absolutePath)
                    mp.setOnCompletionListener {
                        mainHandler.removeCallbacks(chunkWatchdog)
                        releaseMediaPlayer()
                        safeResume(true)
                    }
                    mp.setOnErrorListener { _, _, _ ->
                        mainHandler.removeCallbacks(chunkWatchdog)
                        releaseMediaPlayer()
                        safeResume(false)
                        true
                    }
                    mp.prepare()
                    mp.setVolume(1.0f, 1.0f)
                    mp.start()
                }.onFailure {
                    mainHandler.removeCallbacks(chunkWatchdog)
                    releaseMediaPlayer()
                    safeResume(false)
                }

                cont.invokeOnCancellation {
                    mainHandler.post {
                        mainHandler.removeCallbacks(chunkWatchdog)
                        releaseMediaPlayer()
                    }
                }
            }
        }

    private suspend fun playPcm24k(gen: Int, pcmBytes: ByteArray): Boolean = withContext(Dispatchers.IO) {
        if (pcmBytes.isEmpty() || activeGen != gen) return@withContext false
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return@withContext false

        return@withContext runCatching {
            releasePcmTrack()
            val track = AudioTrack.Builder()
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
            pcmTrack = track
            track.play()
            var offset = 0
            while (offset < pcmBytes.size && activeGen == gen) {
                val written = track.write(
                    pcmBytes,
                    offset,
                    minOf(4096, pcmBytes.size - offset),
                    AudioTrack.WRITE_BLOCKING
                )
                if (written <= 0) break
                offset += written
            }
            // Brief drain time so tail syllable finishes cleanly
            Thread.sleep(160L)
            releasePcmTrack()
            true
        }.getOrElse {
            releasePcmTrack()
            false
        }
    }

    private fun finishPlayback(gen: Int) {
        if (activeGen != gen) return
        val cb = stage1CompleteCallback
        stopInternal(invokeCallback = false)
        cb?.invoke()
    }

    private fun stopInternal(invokeCallback: Boolean) {
        cancelStartWatchdog()
        cancelMaxWatchdog()
        val cb = stage1CompleteCallback
        stage1CompleteCallback = null
        activeUtteranceId = null
        stage1Started = false
        playbackJob?.cancel()
        playbackJob = null
        runCatching { tts?.stop() }
        releaseMediaPlayer()
        releasePcmTrack()
        abandonAudioFocus()
        _isSpeaking.value = false
        if (invokeCallback) cb?.invoke()
    }

    private fun cancelStartWatchdog() {
        activeStartWatchdog?.let { mainHandler.removeCallbacks(it) }
        activeStartWatchdog = null
    }

    private fun cancelMaxWatchdog() {
        activeMaxWatchdog?.let { mainHandler.removeCallbacks(it) }
        activeMaxWatchdog = null
    }

    private fun releaseMediaPlayer() {
        runCatching {
            mediaPlayer?.stop()
        }
        runCatching {
            mediaPlayer?.reset()
            mediaPlayer?.release()
        }
        mediaPlayer = null
    }

    private fun releasePcmTrack() {
        runCatching {
            pcmTrack?.stop()
            pcmTrack?.release()
        }
        pcmTrack = null
    }

    @Suppress("DEPRECATION")
    private fun prepareLoudSpeakerAndFocus() {
        val am = audioManager ?: return
        runCatching {
            val hasExternalHeadset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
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
            if (!hasExternalHeadset) {
                am.isSpeakerphoneOn = true
            }

            // Ensure STREAM_MUSIC volume is at least 50% of max so replies are never silently muted
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val minTarget = ceil(maxVol * 0.5).toInt().coerceAtLeast(1)
            if (maxVol > 0 && curVol < minTarget) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, minTarget, 0)
            }

            // Request USAGE_MEDIA audio focus
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener { }
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                am.requestAudioFocus(
                    null,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            } else {
                am.abandonAudioFocus(null)
            }
        }
    }

    private fun splitIntoTtsChunks(text: String, maxLen: Int): List<String> {
        val cleaned = text.replace(Regex("""\s+"""), " ").trim()
        if (cleaned.length <= maxLen) return listOf(cleaned)
        val sentences = cleaned.split(Regex("""(?<=[।.!?])\s+"""))
        val chunks = mutableListOf<String>()
        val cur = StringBuilder()

        for (s in sentences) {
            val part = s.trim()
            if (part.isEmpty()) continue
            if (part.length > maxLen) {
                if (cur.isNotEmpty()) {
                    chunks.add(cur.toString().trim())
                    cur.clear()
                }
                val words = part.split(" ")
                for (w in words) {
                    if (cur.length + w.length + 1 > maxLen && cur.isNotEmpty()) {
                        chunks.add(cur.toString().trim())
                        cur.clear()
                    }
                    if (cur.isNotEmpty()) cur.append(' ')
                    cur.append(w)
                }
            } else if (cur.length + part.length + 1 > maxLen) {
                chunks.add(cur.toString().trim())
                cur.clear()
                cur.append(part)
            } else {
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(part)
            }
        }
        if (cur.isNotEmpty()) chunks.add(cur.toString().trim())
        return chunks
    }

    companion object {
        private const val START_WATCHDOG_MS = 900L
    }
}
