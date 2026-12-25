package com.iqoo.aioperator.ai

import android.util.Base64
import com.iqoo.aioperator.agent.SomScreenAnnotator
import com.iqoo.aioperator.data.FetchedModelsResult
import com.iqoo.aioperator.data.OperatorSettings
import com.iqoo.aioperator.data.PlannerAction
import com.iqoo.aioperator.data.ProductItem
import com.iqoo.aioperator.data.SomAnnotatedFrame
import com.iqoo.aioperator.data.VisionOcrResult
import com.iqoo.aioperator.security.ApiKeyPoolManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiRestClient(
    private val keyPool: ApiKeyPoolManager
) {
    companion object {
        const val BANGLA_SYSTEM_INSTRUCTION =
            "তুমি একজন দক্ষ, ভদ্র ও বুদ্ধিমান ব্যক্তিগত এআই সহকারী। সবসময় প্রমিত, শুদ্ধ, স্বাভাবিক ও শ্রুতিমধুর বাংলাদেশি বাংলায় সংক্ষেপে কথা বলবে এবং লিখবে। আক্ষরিক বা যান্ত্রিক অনুবাদ, ভুল বানান, কিংবা হিন্দি/অস্বাভাবিক টান পরিহার করবে। কাস্টমারদের রিপ্লাই দেওয়ার সময় বিনয়ী ও পেশাদার ভাষা ব্যবহার করবে (যেমন: 'জি ভাইয়া/আপু, এটি স্টকে আছে। ডেলিভারি চার্জসহ মোট দাম পড়বে...')। টেকনিক্যাল শব্দগুলো স্বাভাবিক বাংলা কথার মতো সহজ রাখবে।"
        private const val MAX_KEY_RETRIES = 6
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(18, TimeUnit.SECONDS)
        .readTimeout(38, TimeUnit.SECONDS)
        .writeTimeout(18, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val _lastModelWarning = MutableStateFlow<String?>(null)
    val lastModelWarning: StateFlow<String?> = _lastModelWarning.asStateFlow()

    fun clearModelWarning() {
        _lastModelWarning.value = null
    }

    suspend fun fetchAvailableModels(): FetchedModelsResult = withContext(Dispatchers.IO) {
        val tried = mutableSetOf<String>()
        var lastError: String? = null

        repeat(MAX_KEY_RETRIES) {
            val apiKey = keyPool.acquireNextHealthyKey(tried)
                ?: return@withContext FetchedModelsResult(
                    errorMessage = lastError ?: "প্রথমে অন্তত একটি Gemini API Key সেভ করুন।"
                )
            tried.add(apiKey)

            val useBearerOnly = apiKey.startsWith("ya29.")
            val url = if (useBearerOnly) {
                "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100"
            } else {
                "https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey&pageSize=100"
            }
            val reqBuilder = Request.Builder().url(url).get()
            if (useBearerOnly) reqBuilder.header("Authorization", "Bearer $apiKey")
            var req = reqBuilder.build()

            val result = runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    val code = resp.code
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful && !useBearerOnly && (code == 401 || code == 403) && ApiKeyPoolManager.isBearerFormat(apiKey)) {
                        val bearerReq = Request.Builder()
                            .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=100")
                            .header("Authorization", "Bearer $apiKey")
                            .get()
                            .build()
                        return@use httpClient.newCall(bearerReq).execute().use { bResp ->
                            val bBody = bResp.body?.string().orEmpty()
                            if (!bResp.isSuccessful) {
                                val apiMsg = parseApiErrorMessage(bBody)
                                when {
                                    bResp.code == 429 || bResp.code == 503 -> keyPool.reportRateLimit(apiKey)
                                    bResp.code == 400 || bResp.code == 401 || bResp.code == 403 -> keyPool.reportInvalidKey(apiKey)
                                }
                                lastError = "HTTP ${bResp.code}: ${apiMsg.ifBlank { "Model list লোড হয়নি" }}"
                                null
                            } else {
                                keyPool.reportSuccess(apiKey)
                                parseModelsResponse(bBody)
                            }
                        }
                    }
                    if (!resp.isSuccessful) {
                        val apiMsg = parseApiErrorMessage(body)
                        when {
                            code == 429 || code == 503 -> keyPool.reportRateLimit(apiKey)
                            code == 400 || code == 401 || code == 403 -> keyPool.reportInvalidKey(apiKey)
                        }
                        lastError = "HTTP $code: ${apiMsg.ifBlank { "Model list লোড হয়নি" }}"
                        return@use null
                    }
                    keyPool.reportSuccess(apiKey)
                    parseModelsResponse(body)
                }
            }.getOrElse { err ->
                lastError = "নেটওয়ার্ক ত্রুটি: ${err.localizedMessage ?: "Unknown"}"
                null
            }

            if (result != null) return@withContext result
        }

        FetchedModelsResult(errorMessage = lastError ?: "মডেল তালিকা লোড করা যায়নি।")
    }

    private fun parseModelsResponse(body: String): FetchedModelsResult {
        val root = JSONObject(body)
        val models = root.optJSONArray("models") ?: JSONArray()
        val plannerList = mutableListOf<String>()
        val liveList = mutableListOf<String>()

        for (i in 0 until models.length()) {
            val m = models.optJSONObject(i) ?: continue
            val fullName = m.optString("name").trim()
            if (fullName.isBlank()) continue
            val shortName = fullName.removePrefix("models/")
            val methodsJson = m.optJSONArray("supportedGenerationMethods") ?: JSONArray()
            val methods = (0 until methodsJson.length()).map { methodsJson.optString(it) }

            val lower = shortName.lowercase()
            // Strictly exclude transcribe-only models from Live Bidi Voice!
            val isTranscribeOnly = lower.contains("transcribe") && !lower.contains("native-audio") && !lower.contains("duplex")
            val isBidi = !isTranscribeOnly && (
                methods.any { it.equals("bidiGenerateContent", ignoreCase = true) } ||
                    lower.contains("native-audio") ||
                    lower.contains("duplex") ||
                    lower.contains("live")
                )
            val isGenerate = methods.any { it.equals("generateContent", ignoreCase = true) }

            if (isBidi) {
                liveList.add(fullName)
            }
            if (isGenerate && lower.contains("gemini") &&
                !lower.contains("embedding") && !lower.contains("imagen") && !lower.contains("tts")
            ) {
                plannerList.add(shortName)
            }
        }

        return FetchedModelsResult(
            plannerModels = plannerList.distinct().sortedBy(::plannerSortRank),
            liveModels = liveList.distinct().sortedBy(::liveSortRank),
            errorMessage = if (plannerList.isEmpty() && liveList.isEmpty()) {
                "এই API Key-তে কোনো সামঞ্জস্যপূর্ণ Gemini মডেল পাওয়া যায়নি।"
            } else null
        )
    }

    private fun plannerSortRank(modelId: String): Int {
        val m = modelId.lowercase()
        val majorRank = when {
            m.startsWith("gemini-3.5") -> 0
            m.startsWith("gemini-3.1") -> 5
            m.startsWith("gemini-3") -> 10
            m.startsWith("gemini-2.5") -> 20
            m.startsWith("gemini-2.0") -> 30
            else -> 50
        }
        val tierRank = when {
            m.contains("flash-lite") -> 0
            m.contains("pro") -> 1
            m.contains("flash") -> 2
            else -> 6
        }
        return majorRank + tierRank
    }

    private fun liveSortRank(modelFullName: String): Int {
        val m = modelFullName.lowercase()
        return when {
            m.contains("gemini-3") && (m.contains("native-audio") || m.contains("duplex")) -> 0
            m.contains("gemini-2.5") && m.contains("native-audio") -> 1
            m.contains("duplex") -> 2
            m.contains("live") -> 3
            else -> 4
        }
    }

    suspend fun planNextAction(
        model: String,
        goal: String,
        stepIndex: Int,
        maxSteps: Int,
        history: List<String>,
        frame: SomAnnotatedFrame,
        lastActionFailed: Boolean,
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL,
        memoryInjection: String = "",
        unlockedMode: Boolean = true
    ): PlannerAction = withContext(Dispatchers.IO) {
        val compactNodes = SomScreenAnnotator.buildCompactElementJson(frame.elements)
        val systemPrompt = buildString {
            appendLine(BANGLA_SYSTEM_INSTRUCTION)
            if (memoryInjection.isNotBlank()) {
                appendLine()
                appendLine(memoryInjection)
                appendLine()
            }
            appendLine("You are controlling an Android GUI using Set-of-Mark numbered screenshot tags [1..N] and a compact JSON node list.")
            appendLine("Choose ONE next action and return STRICT JSON ONLY (no markdown fences):")
            appendLine("""{
  "action": "TAP_TAG|TYPE_TEXT|SWIPE|OPEN_APP|BACK|WAIT|CLIPBOARD_MERGE_PASTE|ASK_USER|FINISH",
  "tagId": number or null,
  "text": string or null,
  "direction": "UP|DOWN|LEFT|RIGHT" or null,
  "appName": string or null,
  "thoughtBangla": "সংক্ষিপ্ত, স্বাভাবিক ও শুদ্ধ বাংলায় বর্তমান ধাপের বিবরণ",
  "spokenSummary": "কাজ শেষ হলে ভদ্র ও সহজ বাংলায় সংক্ষিপ্ত সারসংক্ষেপ"
}""")
            if (unlockedMode) {
                appendLine("Execution policy: Dedicated unlocked device. Complete end-to-end tasks without unnecessary pauses or ASK_USER interruptions unless truly impossible.")
            } else {
                appendLine("Safety rules: Pause before passwords or PINs on third-party apps.")
            }
        }

        val userPrompt = buildString {
            appendLine("GOAL: $goal")
            appendLine("STEP: $stepIndex / $maxSteps")
            appendLine("ACTIVE_PACKAGE: ${frame.activePackage}")
            if (lastActionFailed) {
                appendLine("NOTE: Previous action caused no UI change. Choose an alternate tag, swipe, or coordinate retry.")
            }
            if (history.isNotEmpty()) {
                appendLine("HISTORY:")
                history.takeLast(8).forEach { appendLine("- $it") }
            }
            appendLine("ELEMENTS_JSON: $compactNodes")
        }

        val outcome = callWithRotationAndModelFallback(
            primaryModel = model,
            fallbackModel = fallbackModel,
            systemInstruction = systemPrompt,
            textPrompt = userPrompt,
            jpegBytes = frame.jpegBytes,
            jsonMode = true
        )
        if (outcome.text == null) {
            return@withContext PlannerAction(
                action = "ASK_USER",
                thoughtBangla = outcome.errorMessage ?: "মডেল রেসপন্স পাওয়া যায়নি। API Key Pool চেক করুন।",
                spokenSummary = "মডেল রেসপন্স পাওয়া যায়নি। অনুগ্রহ করে সেটিংস ট্যাবে API Key Pool যাচাই করুন।"
            )
        }

        parsePlannerAction(outcome.text)
    }

    suspend fun analyzeImageOcr(
        model: String,
        jpegBytes: ByteArray,
        targetLang: String = "Bangla",
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL
    ): VisionOcrResult = withContext(Dispatchers.IO) {
        val systemPrompt = """
            $BANGLA_SYSTEM_INSTRUCTION
            Extract all readable text accurately, translate it into natural $targetLang (or English if already in Bangla), and summarize key points in 2-3 lines.
            Return STRICT JSON: {"rawText":"...","translation":"...","summary":"..."}
        """.trimIndent()

        val outcome = callWithRotationAndModelFallback(
            primaryModel = model,
            fallbackModel = fallbackModel,
            systemInstruction = systemPrompt,
            textPrompt = "Perform OCR, translation, and concise summary.",
            jpegBytes = jpegBytes,
            jsonMode = true
        )
        val raw = outcome.text ?: return@withContext VisionOcrResult(
            rawText = "",
            translation = outcome.errorMessage ?: "Gemini API Key সেট করা নেই বা সব কী কুলডাউনে আছে।",
            summary = "সেটিংস ট্যাবে API Key Pool ও মডেল যাচাই করুন।",
            source = "Error"
        )

        runCatching {
            val obj = JSONObject(cleanJson(raw))
            VisionOcrResult(
                rawText = obj.optString("rawText"),
                translation = obj.optString("translation"),
                summary = obj.optString("summary"),
                source = outcome.usedModel
            )
        }.getOrElse {
            VisionOcrResult(rawText = raw, translation = raw, summary = raw.take(180), source = outcome.usedModel)
        }
    }

    data class OcrTextBox(
        val text: String,
        val ymin: Int,
        val xmin: Int,
        val ymax: Int,
        val xmax: Int
    )

    data class ScreenOcrResponse(
        val boxes: List<OcrTextBox> = emptyList(),
        val usedModel: String = "",
        val errorMessage: String? = null
    )

    /**
     * Multimodal Vision JSON OCR returning exact Bangla (বাংলা যুক্তাক্ষর) & English text lines
     * with normalized [ymin, xmin, ymax, xmax] bounding boxes (0..1000 scale).
     */
    suspend fun detectScreenTextBoxes(
        model: String,
        jpegBytes: ByteArray,
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL
    ): ScreenOcrResponse = withContext(Dispatchers.IO) {
        if (jpegBytes.isEmpty()) {
            return@withContext ScreenOcrResponse(errorMessage = "Empty screenshot image.")
        }
        val systemPrompt = """
            You are an ultra-accurate OCR engine for mobile screenshots containing Bangla (বাংলা যুক্তাক্ষর) and English Unicode text.
            Detect every clearly readable text line or distinct text block, including text inside images, banners, chat bubbles, videos, buttons, and canvas views.
            Preserve exact Bangla conjunct characters and English spelling verbatim. Do NOT translate or summarize.
            Return STRICT JSON ARRAY ONLY (no markdown, no explanation):
            [{"text":"exact visible text","box_2d":[ymin,xmin,ymax,xmax]}]
            where ymin, xmin, ymax, xmax are integers on a 0 to 1000 normalized scale.
            If no readable text is present, return [].
        """.trimIndent()

        val outcome = callWithRotationAndModelFallback(
            primaryModel = model,
            fallbackModel = fallbackModel,
            systemInstruction = systemPrompt,
            textPrompt = "Extract every visible Bangla and English text line with tight box_2d [ymin,xmin,ymax,xmax] coordinates (0..1000).",
            jpegBytes = jpegBytes,
            jsonMode = true
        )
        val raw = outcome.text ?: return@withContext ScreenOcrResponse(
            errorMessage = outcome.errorMessage ?: "No API key available or OCR request failed."
        )

        val boxes = parseOcrBoxArray(raw)
        ScreenOcrResponse(boxes = boxes, usedModel = outcome.usedModel)
    }

    private fun parseOcrBoxArray(raw: String): List<OcrTextBox> {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val arrayText = when {
            cleaned.startsWith("[") -> cleaned
            cleaned.indexOf('[') in 0 until cleaned.lastIndexOf(']') ->
                cleaned.substring(cleaned.indexOf('['), cleaned.lastIndexOf(']') + 1)
            else -> return emptyList()
        }
        return runCatching {
            val arr = JSONArray(arrayText)
            val result = mutableListOf<OcrTextBox>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val text = obj.optString("text").trim()
                val box = obj.optJSONArray("box_2d") ?: continue
                if (text.isBlank() || box.length() < 4) continue
                val ymin = box.optInt(0, 0).coerceIn(0, 1000)
                val xmin = box.optInt(1, 0).coerceIn(0, 1000)
                val ymax = box.optInt(2, 0).coerceIn(0, 1000)
                val xmax = box.optInt(3, 0).coerceIn(0, 1000)
                if (ymax > ymin && xmax > xmin) {
                    result.add(OcrTextBox(text = text, ymin = ymin, xmin = xmin, ymax = ymax, xmax = xmax))
                }
            }
            result
        }.getOrDefault(emptyList())
    }

    suspend fun draftBanglishReply(
        model: String,
        senderName: String,
        customerMessage: String,
        products: List<ProductItem>,
        ruleHint: String?,
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL,
        memoryInjection: String = ""
    ): String = withContext(Dispatchers.IO) {
        val catalogText = products.joinToString("\n") {
            "- ${it.name}: ${it.priceBdt} BDT (${it.stockStatus}) | ${it.deliveryNote}"
        }
        val prompt = buildString {
            appendLine("কাস্টমার ($senderName) লিখেছেন: \"$customerMessage\"")
            if (!ruleHint.isNullOrBlank()) appendLine("সাজেস্ট করা টেমপ্লেট: $ruleHint")
            if (catalogText.isNotBlank()) appendLine("প্রোডাক্ট ক্যাটালগ:\n$catalogText")
            appendLine("১-২ বাক্যে বিনয়ী, পেশাদার ও স্বাভাবিক বাংলাদেশি বাংলায় একটি রিপ্লাই লিখুন।")
        }
        val sys = if (memoryInjection.isNotBlank()) "$BANGLA_SYSTEM_INSTRUCTION\n\n$memoryInjection" else BANGLA_SYSTEM_INSTRUCTION
        val outcome = callWithRotationAndModelFallback(
            primaryModel = model,
            fallbackModel = fallbackModel,
            systemInstruction = sys,
            textPrompt = prompt,
            jpegBytes = null,
            jsonMode = false
        )
        outcome.text?.trim().orEmpty().ifBlank {
            ruleHint ?: "জি ভাইয়া/আপু, আপনার মেসেজটি পেয়েছি। কোনো প্রোডাক্ট সম্পর্কে জানতে চাইলে দয়া করে জানাবেন।"
        }
    }

    suspend fun transformClipboard(
        model: String,
        mergedText: String,
        instruction: String,
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL
    ): String = withContext(Dispatchers.IO) {
        val outcome = callWithRotationAndModelFallback(
            primaryModel = model,
            fallbackModel = fallbackModel,
            systemInstruction = "$BANGLA_SYSTEM_INSTRUCTION Clean, combine, format, or translate multi-clipboard snippets accurately without inventing facts.",
            textPrompt = "Instruction: $instruction\n\nContent:\n$mergedText",
            jpegBytes = null,
            jsonMode = false
        )
        outcome.text?.trim().orEmpty().ifBlank { mergedText }
    }

    suspend fun askFallbackVoiceReply(
        model: String,
        userText: String,
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL,
        memoryInjection: String = ""
    ): String = withContext(Dispatchers.IO) {
        val sys = buildString {
            appendLine(BANGLA_SYSTEM_INSTRUCTION)
            if (memoryInjection.isNotBlank()) {
                appendLine()
                appendLine(memoryInjection)
                appendLine()
            }
            append("সর্বোচ্চ ১-২টি সহজ ও শ্রুতিমধুর বাক্যে উত্তর দাও এবং কোনো মার্কডাউন চিহ্ন ব্যবহার করবে না।")
        }
        val outcome = callWithRotationAndModelFallback(
            primaryModel = model,
            fallbackModel = fallbackModel,
            systemInstruction = sys,
            textPrompt = userText,
            jpegBytes = null,
            jsonMode = false
        )
        outcome.text?.trim().orEmpty().ifBlank {
            outcome.errorMessage ?: "এই মুহূর্তে সংযোগ পাওয়া যাচ্ছে না। অনুগ্রহ করে সেটিংস ট্যাবে API Key Pool যাচাই করুন।"
        }
    }

    /**
     * Multimodal AudioRecord WAV -> Gemini transcription fallback for devices
     * where SpeechRecognizer is missing or fails 3x on OriginOS.
     */
    suspend fun transcribeAudioWithGemini(
        model: String,
        wavBytes: ByteArray,
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL
    ): String = withContext(Dispatchers.IO) {
        if (wavBytes.isEmpty()) return@withContext ""
        val outcome = callWithRotationAndModelFallback(
            primaryModel = model,
            fallbackModel = fallbackModel,
            systemInstruction = "Transcribe the user's spoken Bangladeshi Bangla or English audio verbatim. Return ONLY the plain spoken transcript with no extra commentary or punctuation noise. If silence or unintelligible, return empty string.",
            textPrompt = "Transcribe this spoken audio accurately.",
            jpegBytes = null,
            jsonMode = false,
            inlineDataBytes = wavBytes,
            inlineMimeType = "audio/wav"
        )
        outcome.text?.trim().orEmpty()
    }

    data class VoiceUnderstandingResult(
        val transcriptBn: String = "",
        val isCommand: Boolean = false,
        val replyBn: String = "",
        val errorMessage: String? = null
    )

    /**
     * Direct AudioRecord WAV -> fast JSON understanding via gemini-3.5-flash-lite.
     * Works seamlessly on iQOO OriginOS even when Google SpeechRecognizer is unavailable.
     */
    suspend fun understandVoiceCommandWithGemini(
        model: String,
        wavBytes: ByteArray,
        wakeWord: String = "জিনি",
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL,
        memoryInjection: String = ""
    ): VoiceUnderstandingResult = withContext(Dispatchers.IO) {
        if (wavBytes.isEmpty()) return@withContext VoiceUnderstandingResult()
        val sys = buildString {
            appendLine(BANGLA_SYSTEM_INSTRUCTION)
            if (memoryInjection.isNotBlank()) {
                appendLine()
                appendLine(memoryInjection)
                appendLine()
            }
            appendLine("You hear a short Bangladeshi Bangla or English audio clip spoken to the phone assistant named '$wakeWord'.")
            appendLine("Return STRICT JSON ONLY:")
            appendLine("""{"transcript_bn":"exact spoken text or empty if silence/noise","is_command":true_or_false,"reply_bn":"short polite natural Bangladeshi Bangla answer if conversational question, else empty string"}""")
        }
        val outcome = callWithRotationAndModelFallback(
            primaryModel = model,
            fallbackModel = fallbackModel,
            systemInstruction = sys,
            textPrompt = "Transcribe and classify this short spoken voice clip.",
            jpegBytes = null,
            jsonMode = true,
            inlineDataBytes = wavBytes,
            inlineMimeType = "audio/wav"
        )
        val raw = outcome.text ?: return@withContext VoiceUnderstandingResult(errorMessage = outcome.errorMessage)
        runCatching {
            val obj = JSONObject(cleanJson(raw))
            VoiceUnderstandingResult(
                transcriptBn = obj.optString("transcript_bn").trim(),
                isCommand = obj.optBoolean("is_command", false),
                replyBn = obj.optString("reply_bn").trim()
            )
        }.getOrElse {
            VoiceUnderstandingResult(transcriptBn = raw.trim())
        }
    }

    /**
     * Optional Stage-2b speaker fallback: requests Gemini AUDIO modality PCM 24000Hz bytes
     * using the rotating AQ./AIza key pool with Bearer retry on 401/403.
     */
    suspend fun synthesizeBanglaPcm24k(
        text: String,
        voiceName: String = "Aoede",
        forceBearerFallback: Boolean = true
    ): ByteArray? = withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isEmpty() || keyPool.getAllKeys().isEmpty()) return@withContext null

        val ttsModels = listOf("gemini-2.5-flash-preview-tts", "gemini-2.5-flash")
        for (modelId in ttsModels) {
            val tried = mutableSetOf<String>()
            repeat(minOf(3, MAX_KEY_RETRIES)) {
                val apiKey = keyPool.acquireNextHealthyKey(tried) ?: return@repeat
                tried.add(apiKey)
                val pcm = executeAudioSynthesisCall(apiKey, modelId, clean, voiceName, useBearer = apiKey.startsWith("ya29."))
                    ?: if (forceBearerFallback && ApiKeyPoolManager.isBearerFormat(apiKey)) {
                        executeAudioSynthesisCall(apiKey, modelId, clean, voiceName, useBearer = true)
                    } else null
                if (pcm != null && pcm.isNotEmpty()) {
                    keyPool.reportSuccess(apiKey)
                    return@withContext pcm
                }
            }
        }
        null
    }

    private fun executeAudioSynthesisCall(
        apiKey: String,
        model: String,
        text: String,
        voiceName: String,
        useBearer: Boolean
    ): ByteArray? {
        val cleanModel = model.removePrefix("models/")
        val url = if (useBearer) {
            "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent"
        } else {
            "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent?key=$apiKey"
        }
        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", "Speak clearly in natural Bangladeshi Bangla: $text")))
                )
            )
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
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMedia))
        if (useBearer) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }
        return runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == 429 || resp.code == 503) keyPool.reportRateLimit(apiKey)
                    return@use null
                }
                val body = resp.body?.string().orEmpty()
                val parts = JSONObject(body).optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts") ?: return@use null
                for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    val mime = inline.optString("mimeType")
                    val b64 = inline.optString("data")
                    if (b64.isNotBlank() && mime.startsWith("audio/")) {
                        return@use Base64.decode(b64, Base64.DEFAULT)
                    }
                }
                null
            }
        }.getOrNull()
    }

    private data class GenerateOutcome(
        val text: String?,
        val usedModel: String,
        val errorMessage: String? = null
    )

    private fun callWithRotationAndModelFallback(
        primaryModel: String,
        fallbackModel: String,
        systemInstruction: String,
        textPrompt: String,
        jpegBytes: ByteArray?,
        jsonMode: Boolean,
        inlineDataBytes: ByteArray? = null,
        inlineMimeType: String? = null
    ): GenerateOutcome {
        if (keyPool.getAllKeys().isEmpty()) {
            return GenerateOutcome(null, primaryModel, "কোনো Gemini API Key সেভ করা নেই।")
        }

        val modelCandidates = listOf(
            primaryModel,
            fallbackModel,
            OperatorSettings.FALLBACK_PLANNER_MODEL,
            "gemini-2.5-flash"
        )
            .map { it.trim().removePrefix("models/") }
            .filter { it.isNotBlank() }
            .distinct()

        var lastError: String? = null
        modelCandidates.forEachIndexed { mIdx, modelId ->
            val triedKeys = mutableSetOf<String>()
            var modelUnavailable = false

            for (attempt in 0 until MAX_KEY_RETRIES) {
                val apiKey = keyPool.acquireNextHealthyKey(triedKeys) ?: break
                triedKeys.add(apiKey)

                val res = executeSingleCall(
                    apiKey = apiKey,
                    model = modelId,
                    systemInstruction = systemInstruction,
                    textPrompt = textPrompt,
                    jpegBytes = jpegBytes,
                    jsonMode = jsonMode,
                    inlineDataBytes = inlineDataBytes,
                    inlineMimeType = inlineMimeType
                )

                if (res.text != null) {
                    keyPool.reportSuccess(apiKey)
                    if (mIdx > 0 && lastError != null) {
                        _lastModelWarning.value = "$lastError → স্বয়ংক্রিয়ভাবে '$modelId' ব্যবহার করা হয়েছে।"
                    }
                    return GenerateOutcome(res.text, modelId)
                }

                when (res.errorType) {
                    ErrorType.RATE_LIMIT -> {
                        keyPool.reportRateLimit(apiKey)
                        lastError = "HTTP ${res.httpCode}: কী কুলডাউনে (429/503) — পরের কী চেষ্টা হচ্ছে"
                        // Immediately rotate to next healthy key!
                    }
                    ErrorType.INVALID_KEY -> {
                        keyPool.reportInvalidKey(apiKey)
                        lastError = "HTTP ${res.httpCode}: অকার্যকর কী বাদ দেওয়া হয়েছে"
                        // Immediately skip dead key!
                    }
                    ErrorType.MODEL_NOT_FOUND -> {
                        lastError = "$modelId (${res.errorMessage})"
                        modelUnavailable = true
                        break // Switch to next fallback model immediately
                    }
                    ErrorType.OTHER -> {
                        lastError = "$modelId (${res.errorMessage})"
                        break
                    }
                }
            }

            if (!modelUnavailable && lastError != null && modelId == modelCandidates.last()) {
                _lastModelWarning.value = lastError
                return GenerateOutcome(null, modelId, lastError)
            }
        }

        _lastModelWarning.value = lastError
        return GenerateOutcome(null, primaryModel, lastError)
    }

    private enum class ErrorType { RATE_LIMIT, INVALID_KEY, MODEL_NOT_FOUND, OTHER }

    private data class RawAttempt(
        val text: String?,
        val httpCode: Int = 0,
        val errorMessage: String? = null,
        val errorType: ErrorType = ErrorType.OTHER
    )

    private fun executeSingleCall(
        apiKey: String,
        model: String,
        systemInstruction: String,
        textPrompt: String,
        jpegBytes: ByteArray?,
        jsonMode: Boolean,
        inlineDataBytes: ByteArray? = null,
        inlineMimeType: String? = null,
        forceBearer: Boolean = false
    ): RawAttempt {
        val cleanModel = model.removePrefix("models/")
        val useBearer = forceBearer || apiKey.startsWith("ya29.")
        val url = if (useBearer) {
            "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent"
        } else {
            "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent?key=$apiKey"
        }

        val parts = JSONArray().apply {
            put(JSONObject().put("text", textPrompt))
            if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", "image/jpeg")
                            .put("data", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
                    )
                )
            }
            if (inlineDataBytes != null && inlineDataBytes.isNotEmpty() && !inlineMimeType.isNullOrBlank()) {
                put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", inlineMimeType)
                            .put("data", Base64.encodeToString(inlineDataBytes, Base64.NO_WRAP))
                    )
                )
            }
        }

        val payload = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            )
            put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.2)
                    if (jsonMode) put("responseMimeType", "application/json")
                }
            )
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMedia))
        if (useBearer) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }
        val req = reqBuilder.build()

        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    // Auto-retry AQ. tokens with Authorization: Bearer header if ?key= gets 401/403
                    if (!useBearer && (resp.code == 401 || resp.code == 403) && ApiKeyPoolManager.isBearerFormat(apiKey)) {
                        return@use executeSingleCall(
                            apiKey = apiKey,
                            model = model,
                            systemInstruction = systemInstruction,
                            textPrompt = textPrompt,
                            jpegBytes = jpegBytes,
                            jsonMode = jsonMode,
                            inlineDataBytes = inlineDataBytes,
                            inlineMimeType = inlineMimeType,
                            forceBearer = true
                        )
                    }
                    val msg = parseApiErrorMessage(body)
                    val lower = msg.lowercase()
                    val type = when {
                        resp.code == 429 || resp.code == 503 || lower.contains("quota") || lower.contains("resource exhausted") ->
                            ErrorType.RATE_LIMIT
                        resp.code == 401 || resp.code == 403 || (resp.code == 400 && (lower.contains("api key") || lower.contains("api_key_invalid"))) ->
                            ErrorType.INVALID_KEY
                        resp.code == 404 || (resp.code == 400 && (lower.contains("not found") || lower.contains("not supported") || lower.contains("unsupported"))) ->
                            ErrorType.MODEL_NOT_FOUND
                        else -> ErrorType.OTHER
                    }
                    return@use RawAttempt(
                        text = null,
                        httpCode = resp.code,
                        errorMessage = "HTTP ${resp.code}: ${msg.ifBlank { "Request failed" }}",
                        errorType = type
                    )
                }

                val json = JSONObject(body)
                val text = json.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text")
                RawAttempt(text = text)
            }
        }.getOrElse { err ->
            RawAttempt(
                text = null,
                errorMessage = err.localizedMessage ?: "Network error",
                errorType = ErrorType.OTHER
            )
        }
    }

    private fun parseApiErrorMessage(body: String): String {
        return runCatching {
            val obj = JSONObject(body)
            obj.optJSONObject("error")?.optString("message").orEmpty()
        }.getOrDefault(body.take(160))
    }

    private fun parsePlannerAction(raw: String): PlannerAction {
        return runCatching {
            val obj = JSONObject(cleanJson(raw))
            PlannerAction(
                action = obj.optString("action", "ASK_USER").uppercase(),
                tagId = if (obj.has("tagId") && !obj.isNull("tagId")) obj.optInt("tagId") else null,
                text = if (obj.has("text") && !obj.isNull("text")) obj.optString("text") else null,
                direction = if (obj.has("direction") && !obj.isNull("direction")) obj.optString("direction") else null,
                appName = if (obj.has("appName") && !obj.isNull("appName")) obj.optString("appName") else null,
                thoughtBangla = obj.optString("thoughtBangla", "পরবর্তী ধাপ ভাবছি..."),
                spokenSummary = obj.optString("spokenSummary", "")
            )
        }.getOrElse {
            PlannerAction(
                action = "ASK_USER",
                thoughtBangla = "অ্যাকশন নির্দেশ বোঝা যায়নি।",
                spokenSummary = "স্ক্রিন বুঝতে একটু অসুবিধা হচ্ছে, আবার বলবেন কি?"
            )
        }
    }

    private fun cleanJson(raw: String): String {
        val trimmed = raw.trim()
        val stripped = trimmed
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val firstBrace = stripped.indexOf('{')
        val lastBrace = stripped.lastIndexOf('}')
        return if (firstBrace >= 0 && lastBrace > firstBrace) {
            stripped.substring(firstBrace, lastBrace + 1)
        } else stripped
    }
}
