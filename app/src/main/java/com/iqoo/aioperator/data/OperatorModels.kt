package com.iqoo.aioperator.data

import android.graphics.Bitmap
import android.graphics.Rect

data class WorkflowPlaybook(
    val id: Long = 0,
    val title: String,
    val voiceTrigger: String,
    val promptTemplate: String,
    val maxSteps: Int = 12,
    val lastRunAt: Long = 0L
)

data class ProductItem(
    val id: Long = 0,
    val name: String,
    val priceBdt: Int,
    val stockStatus: String,
    val deliveryNote: String,
    val details: String
)

data class KeywordRule(
    val id: Long = 0,
    val keyword: String,
    val replyTemplate: String,
    val requireConfirm: Boolean = true
)

data class CustomerOrder(
    val id: Long = 0,
    val customerName: String,
    val phone: String,
    val address: String,
    val product: String,
    val note: String,
    val sourceApp: String,
    val status: String = "NEW",
    val createdAt: Long = System.currentTimeMillis()
)

data class ClipboardEntry(
    val id: Long = 0,
    val content: String,
    val label: String,
    val isPinned: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)

data class VaultMacro(
    val id: Long = 0,
    val title: String,
    val category: String,
    val encryptedValue: String,
    val voiceShortcut: String
)

data class AuditLogEntry(
    val id: Long = 0,
    val taskGoal: String,
    val stepIndex: Int,
    val actionType: String,
    val targetSummary: String,
    val resultStatus: String,
    val checkpointTriggered: Boolean = false,
    val timestamp: Long = System.currentTimeMillis()
)

data class PendingCustomerMessage(
    val id: String,
    val senderName: String,
    val messageText: String,
    val sourcePackage: String,
    val sourceAppLabel: String,
    val suggestedReply: String,
    val extractedPhone: String? = null,
    val extractedAddress: String? = null,
    val receivedAt: Long = System.currentTimeMillis(),
    val hasRemoteInput: Boolean = false
)

data class FetchedModelsResult(
    val plannerModels: List<String> = emptyList(),
    val liveModels: List<String> = emptyList(),
    val errorMessage: String? = null,
    val fetchedAt: Long = System.currentTimeMillis()
)

data class OperatorSettings(
    val liveModel: String = DEFAULT_LIVE_MODEL,
    val liveFallbackModel: String = FALLBACK_LIVE_MODEL,
    val plannerModel: String = DEFAULT_PLANNER_MODEL,
    val plannerFallbackModel: String = FALLBACK_PLANNER_MODEL,
    val voiceName: String = "Aoede",
    val wakeWord: String = "জিনি",
    val alwaysAwakeEnabled: Boolean = false,
    val maxSteps: Int = 25,
    val streamScreenFrames: Boolean = false,
    val useHybridVoiceMode: Boolean = true,
    val directAudioRecordMode: Boolean = false,
    val safetyCheckpointEnabled: Boolean = false,
    val handsFreeReplyConfirm: Boolean = true,
    val semiAutoFaqMode: Boolean = true,
    val bgAutoOperatorEnabled: Boolean = false,
    val bgVoiceAnnounceEnabled: Boolean = true,
    val bgAutoReplyEnabled: Boolean = false,
    val homeLauncherEnabled: Boolean = false,
    val accessibilityWatchdogEnabled: Boolean = true,
    val screenCopyFloatingEnabled: Boolean = false,
    val quietHoursEnabled: Boolean = false,
    val quietStartHour: Int = 23,
    val quietEndHour: Int = 7,
    val monitoredPackages: Set<String> = DEFAULT_MONITORED_PACKAGES,
    val hasApiKey: Boolean = false
) {
    companion object {
        const val DEFAULT_LIVE_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"
        const val FALLBACK_LIVE_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"
        const val ALT_LIVE_MODEL = "models/gemini-2.0-flash-live-001"
        const val DEFAULT_PLANNER_MODEL = "gemini-3.5-flash-lite"
        const val FALLBACK_PLANNER_MODEL = "gemini-3-flash-preview"
        const val PRO_PLANNER_MODEL = "gemini-2.5-pro"

        val PLANNER_PRESETS = listOf(
            "gemini-3.5-flash-lite" to "3.5 Flash Lite (Default)",
            "gemini-3.1-pro-preview" to "3.1 Pro Preview",
            "gemini-3-pro-preview" to "3 Pro Preview",
            "gemini-3-flash-preview" to "3 Flash Preview",
            "gemini-2.5-pro" to "2.5 Pro (Stable)",
            "gemini-2.5-flash" to "2.5 Flash (Stable)"
        )

        val LIVE_PRESETS = listOf(
            DEFAULT_LIVE_MODEL to "2.5 Flash Native Audio",
            ALT_LIVE_MODEL to "2.0 Flash Live"
        )

        val AVAILABLE_VOICES = listOf("Aoede", "Kore", "Puck", "Charon", "Fenrir")

        val DEFAULT_MONITORED_PACKAGES = setOf(
            "com.facebook.orca",
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.telegram.messenger",
            "com.instagram.android"
        )

        val CHAT_APP_LABELS = mapOf(
            "com.facebook.orca" to "Messenger",
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "org.telegram.messenger" to "Telegram",
            "com.instagram.android" to "Instagram"
        )
    }
}

sealed interface LiveSessionState {
    data object Idle : LiveSessionState
    data object Connecting : LiveSessionState
    data class Listening(val amplitude: Float = 0f, val statusText: String = "শুনছি...") : LiveSessionState
    data class Speaking(val transcript: String = "", val statusText: String = "বলছি...") : LiveSessionState
    data class Fallback(val reason: String) : LiveSessionState
    data class Error(val message: String) : LiveSessionState
}

sealed interface AgentRunState {
    data object Idle : AgentRunState
    data class Running(
        val goal: String,
        val step: Int,
        val maxSteps: Int,
        val thought: String
    ) : AgentRunState
    data class PausedForHuman(
        val goal: String,
        val step: Int,
        val maxSteps: Int,
        val triggerReason: String
    ) : AgentRunState
    data class Completed(val goal: String, val summaryBangla: String) : AgentRunState
    data class Stopped(val reason: String) : AgentRunState
    data class Failed(val reason: String) : AgentRunState
}

data class SoMElement(
    val tagId: Int,
    val bounds: Rect,
    val className: String,
    val text: String,
    val contentDescription: String,
    val viewId: String,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val password: Boolean
) {
    val labelSummary: String
        get() = when {
            text.isNotBlank() -> text
            contentDescription.isNotBlank() -> contentDescription
            viewId.isNotBlank() -> viewId.substringAfterLast('/')
            else -> className.substringAfterLast('.')
        }.take(64)
}

data class SomAnnotatedFrame(
    val annotatedBitmap: Bitmap?,
    val jpegBytes: ByteArray?,
    val elements: List<SoMElement>,
    val activePackage: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val uiHash: Int,
    val capturedAt: Long = System.currentTimeMillis()
)

data class PlannerAction(
    val action: String,
    val tagId: Int? = null,
    val text: String? = null,
    val direction: String? = null,
    val appName: String? = null,
    val thoughtBangla: String = "",
    val spokenSummary: String = ""
)

data class VisionOcrResult(
    val rawText: String,
    val translation: String,
    val summary: String,
    val source: String
)

data class PermissionSnapshot(
    val accessibilityEnabled: Boolean = false,
    val notificationListenerEnabled: Boolean = false,
    val overlayEnabled: Boolean = false,
    val micEnabled: Boolean = false,
    val postNotificationsEnabled: Boolean = false,
    val batteryOptimizedIgnored: Boolean = false
) {
    val coreReadyCount: Int
        get() = listOf(
            accessibilityEnabled,
            notificationListenerEnabled,
            overlayEnabled,
            micEnabled
        ).count { it }
}
