package com.iqoo.aioperator.ai

import android.util.Base64
import com.iqoo.aioperator.agent.SomScreenAnnotator
import com.iqoo.aioperator.data.FetchedModelsResult
import com.iqoo.aioperator.data.OperatorSettings
import com.iqoo.aioperator.data.PlannerAction
import com.iqoo.aioperator.data.ProductItem
import com.iqoo.aioperator.data.SomAnnotatedFrame
import com.iqoo.aioperator.data.VisionOcrResult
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

class GeminiRestClient {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val _lastModelWarning = MutableStateFlow<String?>(null)
    val lastModelWarning: StateFlow<String?> = _lastModelWarning.asStateFlow()

    fun clearModelWarning() {
        _lastModelWarning.value = null
    }

    suspend fun fetchAvailableModels(apiKey: String): FetchedModelsResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            return@withContext FetchedModelsResult(errorMessage = "প্রথমে Gemini API Key সেভ করুন।")
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models?key=$cleanKey&pageSize=100"
        val req = Request.Builder().url(url).get().build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val apiMsg = parseApiErrorMessage(body)
                    return@use FetchedModelsResult(
                        errorMessage = "HTTP ${resp.code}: ${apiMsg.ifBlank { "Model list লোড করা যায়নি।" }}"
                    )
                }

                val root = JSONObject(body)
                val models = root.optJSONArray("models") ?: JSONArray()
                val plannerList = mutableListOf<String>()
                val liveList = mutableListOf<String>()

                for (i in 0 until models.length()) {
                    val m = models.optJSONObject(i) ?: continue
                    val fullName = m.optString("name").trim() // e.g. "models/gemini-3-flash-preview"
                    if (fullName.isBlank()) continue
                    val shortName = fullName.removePrefix("models/")
                    val methodsJson = m.optJSONArray("supportedGenerationMethods") ?: JSONArray()
                    val methods = (0 until methodsJson.length()).map { methodsJson.optString(it) }

                    val lower = shortName.lowercase()
                    val isBidi = methods.any { it.equals("bidiGenerateContent", ignoreCase = true) } ||
                        lower.contains("live") ||
                        lower.contains("native-audio")
                    val isGenerate = methods.any { it.equals("generateContent", ignoreCase = true) }

                    if (isBidi) {
                        liveList.add(fullName)
                    }
                    if (isGenerate && lower.contains("gemini") && !lower.contains("embedding") && !lower.contains("imagen")) {
                        plannerList.add(shortName)
                    }
                }

                FetchedModelsResult(
                    plannerModels = plannerList.distinct().sortedBy(::plannerSortRank),
                    liveModels = liveList.distinct().sortedBy(::liveSortRank),
                    errorMessage = if (plannerList.isEmpty() && liveList.isEmpty()) {
                        "এই API Key-তে কোনো সামঞ্জস্যপূর্ণ Gemini মডেল পাওয়া যায়নি।"
                    } else null
                )
            }
        }.getOrElse { err ->
            FetchedModelsResult(errorMessage = "নেটওয়ার্ক ত্রুটি: ${err.localizedMessage ?: "Unknown error"}")
        }
    }

    private fun plannerSortRank(modelId: String): Int {
        val m = modelId.lowercase()
        val majorRank = when {
            m.startsWith("gemini-3.1") -> 0
            m.startsWith("gemini-3") -> 10
            m.startsWith("gemini-2.5") -> 20
            m.startsWith("gemini-2.0") -> 30
            m.startsWith("gemini-1.5") -> 40
            else -> 50
        }
        val tierRank = when {
            m.contains("pro") -> 0
            m.contains("flash") && !m.contains("lite") -> 2
            m.contains("flash-lite") -> 4
            else -> 6
        }
        val previewBias = if (m.contains("preview") || m.contains("exp")) 0 else 1
        return majorRank + tierRank + previewBias
    }

    private fun liveSortRank(modelFullName: String): Int {
        val m = modelFullName.lowercase()
        return when {
            m.contains("gemini-3") -> 0
            m.contains("gemini-2.5") && m.contains("native-audio") -> 1
            m.contains("gemini-2.5") -> 2
            m.contains("gemini-2.0") -> 3
            else -> 4
        }
    }

    suspend fun planNextAction(
        apiKey: String,
        model: String,
        goal: String,
        stepIndex: Int,
        maxSteps: Int,
        history: List<String>,
        frame: SomAnnotatedFrame,
        lastActionFailed: Boolean,
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL
    ): PlannerAction = withContext(Dispatchers.IO) {
        val compactNodes = SomScreenAnnotator.buildCompactElementJson(frame.elements)
        val systemPrompt = """
            You are AI Mobile Operator, an autonomous Android GUI agent.
            Observe the numbered Set-of-Mark screenshot tags [1..N] and compact JSON node list.
            Choose ONE next action and return STRICT JSON ONLY (no markdown fences):
            {
              "action": "TAP_TAG|TYPE_TEXT|SWIPE|OPEN_APP|BACK|WAIT|CLIPBOARD_MERGE_PASTE|ASK_USER|FINISH",
              "tagId": number or null,
              "text": string or null,
              "direction": "UP|DOWN|LEFT|RIGHT" or null,
              "appName": string or null,
              "thoughtBangla": "short Bangla status thought",
              "spokenSummary": "concise Bangla summary when FINISH or ASK_USER"
            }
            Safety rules: Never enter OTP/PIN/passwords or confirm payments. If such a screen appears, return ASK_USER.
        """.trimIndent()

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

        val outcome = callGenerateContentWithFallback(
            apiKey = apiKey,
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
                thoughtBangla = outcome.errorMessage ?: "Gemini রেসপন্স পাওয়া যায়নি। API Key বা Model ID চেক করুন।",
                spokenSummary = "মডেল রেসপন্স পাওয়া যায়নি। সেটিংস ট্যাবে মডেল বা API Key চেক করুন।"
            )
        }

        parsePlannerAction(outcome.text)
    }

    suspend fun analyzeImageOcr(
        apiKey: String,
        model: String,
        jpegBytes: ByteArray,
        targetLang: String = "Bangla",
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL
    ): VisionOcrResult = withContext(Dispatchers.IO) {
        val systemPrompt = """
            Extract all readable text accurately, translate it into natural $targetLang (or English if already in Bangla), and summarize key points in 2-3 lines.
            Return STRICT JSON: {"rawText":"...","translation":"...","summary":"..."}
        """.trimIndent()

        val outcome = callGenerateContentWithFallback(
            apiKey = apiKey,
            primaryModel = model,
            fallbackModel = fallbackModel,
            systemInstruction = systemPrompt,
            textPrompt = "Perform OCR, translation, and concise summary.",
            jpegBytes = jpegBytes,
            jsonMode = true
        )
        val raw = outcome.text ?: return@withContext VisionOcrResult(
            rawText = "",
            translation = outcome.errorMessage ?: "Gemini API Key সেট করা নেই বা সংযোগ পাওয়া যায়নি।",
            summary = "Settings ট্যাব থেকে API Key বা Working Model চেক করে আবার চেষ্টা করুন।",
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

    suspend fun draftBanglishReply(
        apiKey: String,
        model: String,
        senderName: String,
        customerMessage: String,
        products: List<ProductItem>,
        ruleHint: String?,
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL
    ): String = withContext(Dispatchers.IO) {
        val catalogText = products.joinToString("\n") {
            "- ${it.name}: ${it.priceBdt} BDT (${it.stockStatus}) | ${it.deliveryNote}"
        }
        val prompt = buildString {
            appendLine("Customer ($senderName) wrote: \"$customerMessage\"")
            if (!ruleHint.isNullOrBlank()) appendLine("Matched rule template: $ruleHint")
            if (catalogText.isNotBlank()) appendLine("Catalog:\n$catalogText")
            appendLine("Write ONE polite, concise, ready-to-send Banglish reply (max 2 sentences). Never ask for OTP or passwords.")
        }
        val outcome = callGenerateContentWithFallback(
            apiKey = apiKey,
            primaryModel = model,
            fallbackModel = fallbackModel,
            systemInstruction = "You are a helpful Bangladeshi online shop assistant writing natural polite Banglish replies.",
            textPrompt = prompt,
            jpegBytes = null,
            jsonMode = false
        )
        outcome.text?.trim().orEmpty().ifBlank {
            ruleHint ?: "Assalamu Alaikum! Apnar message peyechi. Kono product detail jante chaile janaben please."
        }
    }

    suspend fun transformClipboard(
        apiKey: String,
        model: String,
        mergedText: String,
        instruction: String,
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL
    ): String = withContext(Dispatchers.IO) {
        val outcome = callGenerateContentWithFallback(
            apiKey = apiKey,
            primaryModel = model,
            fallbackModel = fallbackModel,
            systemInstruction = "You clean, combine, format, or translate multi-clipboard snippets accurately without inventing facts.",
            textPrompt = "Instruction: $instruction\n\nContent:\n$mergedText",
            jpegBytes = null,
            jsonMode = false
        )
        outcome.text?.trim().orEmpty().ifBlank { mergedText }
    }

    suspend fun askFallbackVoiceReply(
        apiKey: String,
        model: String,
        userText: String,
        fallbackModel: String = OperatorSettings.FALLBACK_PLANNER_MODEL
    ): String = withContext(Dispatchers.IO) {
        val outcome = callGenerateContentWithFallback(
            apiKey = apiKey,
            primaryModel = model,
            fallbackModel = fallbackModel,
            systemInstruction = "Reply briefly in warm, natural Bangla (1-2 spoken sentences) as AI Mobile Operator.",
            textPrompt = userText,
            jpegBytes = null,
            jsonMode = false
        )
        outcome.text?.trim().orEmpty().ifBlank {
            outcome.errorMessage ?: "আমি এখন অফলাইন/ফলব্যাক মোডে আছি। Settings থেকে Gemini API Key চেক করুন।"
        }
    }

    private data class GenerateOutcome(
        val text: String?,
        val usedModel: String,
        val errorMessage: String? = null
    )

    private fun callGenerateContentWithFallback(
        apiKey: String,
        primaryModel: String,
        fallbackModel: String,
        systemInstruction: String,
        textPrompt: String,
        jpegBytes: ByteArray?,
        jsonMode: Boolean
    ): GenerateOutcome {
        if (apiKey.isBlank()) {
            return GenerateOutcome(null, primaryModel, "Gemini API Key সেট করা নেই।")
        }

        val candidates = listOf(primaryModel, fallbackModel, OperatorSettings.FALLBACK_PLANNER_MODEL)
            .map { it.trim().removePrefix("models/") }
            .filter { it.isNotBlank() }
            .distinct()

        var lastError: String? = null
        candidates.forEachIndexed { idx, candidate ->
            val res = executeGenerateContent(
                apiKey = apiKey,
                model = candidate,
                systemInstruction = systemInstruction,
                textPrompt = textPrompt,
                jpegBytes = jpegBytes,
                jsonMode = jsonMode
            )
            if (res.text != null) {
                if (idx > 0 && lastError != null) {
                    _lastModelWarning.value = "$lastError → স্বয়ংক্রিয়ভাবে '$candidate' ব্যবহার করা হয়েছে।"
                }
                return GenerateOutcome(res.text, candidate)
            }

            lastError = "$candidate (${res.errorMessage})"
            // Only silently fall back on 404 / unsupported method / invalid preview model errors.
            if (!res.shouldFallback) {
                _lastModelWarning.value = lastError
                return GenerateOutcome(null, candidate, lastError)
            }
        }

        _lastModelWarning.value = lastError
        return GenerateOutcome(null, primaryModel, lastError)
    }

    private data class RawAttempt(
        val text: String?,
        val errorMessage: String? = null,
        val shouldFallback: Boolean = false
    )

    private fun executeGenerateContent(
        apiKey: String,
        model: String,
        systemInstruction: String,
        textPrompt: String,
        jpegBytes: ByteArray?,
        jsonMode: Boolean
    ): RawAttempt {
        val cleanModel = model.removePrefix("models/")
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent?key=$apiKey"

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

        val req = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()

        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val msg = parseApiErrorMessage(body)
                    val lower = msg.lowercase()
                    val fallbackable = resp.code == 404 ||
                        resp.code == 400 && (
                            lower.contains("not found") ||
                                lower.contains("not supported") ||
                                lower.contains("unsupported") ||
                                lower.contains("invalid argument")
                            )
                    return@use RawAttempt(
                        text = null,
                        errorMessage = "HTTP ${resp.code}: ${msg.ifBlank { "Request failed" }}",
                        shouldFallback = fallbackable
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
                shouldFallback = false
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
                thoughtBangla = "অ্যাকশন JSON পার্স করা যায়নি।",
                spokenSummary = "স্ক্রিন বুঝতে সমস্যা হচ্ছে, আবার চেষ্টা করবেন কি?"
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
