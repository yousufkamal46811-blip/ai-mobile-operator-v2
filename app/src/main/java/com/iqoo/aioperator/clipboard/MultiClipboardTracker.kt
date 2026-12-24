package com.iqoo.aioperator.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.iqoo.aioperator.ai.GeminiRestClient
import com.iqoo.aioperator.data.ClipboardEntry
import com.iqoo.aioperator.data.OperatorDatabase
import com.iqoo.aioperator.data.OperatorPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MultiClipboardTracker(
    context: Context,
    private val database: OperatorDatabase,
    private val preferences: OperatorPreferences,
    private val restClient: GeminiRestClient
) {
    private val appContext = context.applicationContext
    private val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastCaptured = ""

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        val text = currentClipText()
        if (text.isNotBlank() && text != lastCaptured) {
            lastCaptured = text
            scope.launch {
                database.addClipboardItem(text, label = inferLabel(text))
            }
        }
    }

    fun startTracking() {
        runCatching { clipboard?.addPrimaryClipChangedListener(listener) }
        val initial = currentClipText()
        if (initial.isNotBlank()) {
            lastCaptured = initial
            scope.launch { database.addClipboardItem(initial, label = inferLabel(initial)) }
        }
    }

    fun stopTracking() {
        runCatching { clipboard?.removePrimaryClipChangedListener(listener) }
    }

    fun currentClipText(): String {
        val item = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        return item?.coerceToText(appContext)?.toString()?.trim().orEmpty()
    }

    fun copyToSystemClipboard(text: String, label: String = "AI Operator") {
        lastCaptured = text.trim()
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, lastCaptured))
    }

    fun mergeItemsSync(items: List<ClipboardEntry>): String {
        return items.joinToString(separator = "\n") { it.content.trim() }.trim()
    }

    suspend fun smartTransform(
        items: List<ClipboardEntry>,
        instruction: String
    ): String {
        val merged = mergeItemsSync(items)
        if (merged.isBlank()) return ""
        val apiKey = preferences.getApiKey()
        val result = if (apiKey.isNotBlank()) {
            restClient.transformClipboard(
                apiKey = apiKey,
                model = preferences.settings.value.plannerModel,
                mergedText = merged,
                instruction = instruction,
                fallbackModel = preferences.settings.value.plannerFallbackModel
            )
        } else {
            merged.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")
        }
        copyToSystemClipboard(result, "Merged Clip")
        database.addClipboardItem(result, label = "Merged")
        return result
    }

    private fun inferLabel(text: String): String {
        val phoneRegex = Regex("""01[3-9]\d{8}""")
        return when {
            phoneRegex.containsMatchIn(text) -> "Phone/Order"
            text.contains("http://") || text.contains("https://") -> "Link"
            text.length > 90 -> "Note"
            else -> "Clip"
        }
    }
}
