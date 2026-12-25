package com.iqoo.aioperator.core

import android.content.Context
import com.iqoo.aioperator.agent.AutonomousTaskRunner
import com.iqoo.aioperator.ai.GeminiLiveSessionManager
import com.iqoo.aioperator.ai.GeminiRestClient
import com.iqoo.aioperator.clipboard.MultiClipboardTracker
import com.iqoo.aioperator.crm.CustomerReplyManager
import com.iqoo.aioperator.data.CustomerOrder
import com.iqoo.aioperator.data.OperatorDatabase
import com.iqoo.aioperator.data.OperatorPreferences
import com.iqoo.aioperator.hardware.HardwareActionController
import com.iqoo.aioperator.memory.AgentMemoryRepository
import com.iqoo.aioperator.memory.MacroRecorderManager
import com.iqoo.aioperator.security.ApiKeyPoolManager
import com.iqoo.aioperator.reflex.InstantReflexRouter
import com.iqoo.aioperator.service.AccessibilityWatchdog
import com.iqoo.aioperator.service.OperatorAccessibilityService
import com.iqoo.aioperator.voice.BulletproofBanglaVoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

class OperatorContainer private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val preferences = OperatorPreferences(appContext)
    val keyPool = ApiKeyPoolManager(preferences.getAllApiKeys())
    val memoryRepository = AgentMemoryRepository(appContext)
    val database = OperatorDatabase.getInstance(appContext)
    val restClient = GeminiRestClient(keyPool)
    val clipboardTracker = MultiClipboardTracker(appContext, database, preferences, restClient)
    val customerReplyManager = CustomerReplyManager(appContext, database, preferences, restClient, memoryRepository)
    val hardwareController = HardwareActionController(appContext, preferences, restClient)
    val macroRecorder = MacroRecorderManager(appContext)

    private val _requestCallPermissionsEvent = MutableStateFlow(false)
    val requestCallPermissionsEvent: StateFlow<Boolean> = _requestCallPermissionsEvent.asStateFlow()

    fun consumeCallPermissionsRequest() {
        _requestCallPermissionsEvent.value = false
    }

    val instantReflexRouter = InstantReflexRouter(
        context = appContext,
        onRequestCallPermissions = {
            _requestCallPermissionsEvent.value = true
        }
    )

    lateinit var taskRunner: AutonomousTaskRunner
        private set
    lateinit var accessibilityWatchdog: AccessibilityWatchdog
        private set
    lateinit var voiceEngine: BulletproofBanglaVoiceEngine
        private set
    lateinit var liveSessionManager: GeminiLiveSessionManager
        private set

    init {
        taskRunner = AutonomousTaskRunner(
            context = appContext,
            database = database,
            preferences = preferences,
            keyPool = keyPool,
            restClient = restClient,
            memoryRepository = memoryRepository,
            onSpeakBangla = { text ->
                if (preferences.settings.value.useHybridVoiceMode || voiceEngine.isAlwaysAwake.value) {
                    voiceEngine.speakLoud(text)
                } else {
                    liveSessionManager.speakLocalTts(text)
                }
            },
            onMergeAndPasteClipboard = {
                val merged = clipboardTracker.mergeItemsSync(database.clipboardItems.value.take(5))
                if (merged.isNotBlank()) clipboardTracker.copyToSystemClipboard(merged, "Merged")
                merged
            }
        )

        voiceEngine = BulletproofBanglaVoiceEngine(
            context = appContext,
            preferences = preferences,
            memoryRepository = memoryRepository,
            restClient = restClient,
            onStartTaskGoal = { goal -> taskRunner.startTask(goal) },
            onEmergencyStop = { reason ->
                taskRunner.stopEverything(reason)
                liveSessionManager.stopLiveCall()
            },
            hardwareController = hardwareController,
            customerReplyManager = customerReplyManager,
            macroRecorder = macroRecorder,
            instantReflexRouter = instantReflexRouter
        )

        customerReplyManager.onSpeakAnnouncement = { announcement ->
            voiceEngine.speakLoud(announcement)
        }

        accessibilityWatchdog = AccessibilityWatchdog(
            context = appContext,
            preferences = preferences,
            onSpeakNotice = { notice ->
                if (preferences.settings.value.alwaysAwakeEnabled) {
                    voiceEngine.speakLoud(notice)
                }
            }
        )
        if (preferences.settings.value.accessibilityWatchdogEnabled) {
            accessibilityWatchdog.startMonitoring()
        }

        liveSessionManager = GeminiLiveSessionManager(
            context = appContext,
            preferences = preferences,
            keyPool = keyPool,
            restClient = restClient,
            memoryRepository = memoryRepository,
            onStartTaskGoal = { goal -> taskRunner.startTask(goal) },
            onToolCall = ::handleLiveToolCall,
            instantReflexRouter = instantReflexRouter
        )
        clipboardTracker.startTracking()
    }

    private fun handleLiveToolCall(name: String, args: JSONObject): String {
        return when (name) {
            "run_autonomous_screen_task" -> {
                val goal = args.optString("goal")
                taskRunner.startTask(goal)
                "Started autonomous task: $goal"
            }

            "translate_current_screen" -> {
                ioScope.launch {
                    val svc = OperatorAccessibilityService.instance
                    if (svc != null) {
                        val frame = svc.captureSomFrame(hideOverlayBriefly = true)
                        val bytes = frame.jpegBytes
                        if (bytes != null) {
                            val ocr = restClient.analyzeImageOcr(
                                model = preferences.settings.value.plannerModel,
                                jpegBytes = bytes,
                                targetLang = "Bangla",
                                fallbackModel = preferences.settings.value.plannerFallbackModel
                            )
                            liveSessionManager.speakLocalTts(ocr.summary.ifBlank { ocr.translation })
                        }
                    } else {
                        liveSessionManager.speakLocalTts("স্ক্রিন অনুবাদের জন্য Accessibility চালু করুন।")
                    }
                }
                "Screen translation started."
            }

            "send_customer_reply" -> {
                val messageId = args.optString("messageId")
                val replyText = args.optString("replyText")
                val confirmed = args.optBoolean("userConfirmed", false)
                if (!confirmed) {
                    if (messageId.isNotBlank()) {
                        customerReplyManager.updateDraft(messageId, replyText)
                    }
                    "Confirmation required before sending customer reply. Draft staged."
                } else {
                    val targetId = messageId.ifBlank {
                        customerReplyManager.pendingMessages.value.firstOrNull()?.id.orEmpty()
                    }
                    val ok = if (targetId.isNotBlank()) {
                        customerReplyManager.sendConfirmedReply(targetId, replyText)
                    } else false
                    if (ok) "Reply sent." else "Copied reply to clipboard (RemoteInput unavailable)."
                }
            }

            "merge_and_paste_clipboard" -> {
                val items = database.clipboardItems.value.take(5)
                val merged = clipboardTracker.mergeItemsSync(items)
                if (merged.isNotBlank()) {
                    clipboardTracker.copyToSystemClipboard(merged, "Voice Merge")
                    "Merged ${items.size} clipboard items."
                } else {
                    "Clipboard is empty."
                }
            }

            "save_order_to_crm" -> {
                val phone = args.optString("phone")
                val order = CustomerOrder(
                    customerName = args.optString("customerName", "Customer"),
                    phone = phone,
                    address = args.optString("address", ""),
                    product = args.optString("product", "Pending"),
                    note = args.optString("note", "Saved via Live Voice"),
                    sourceApp = "Voice Live"
                )
                ioScope.launch { database.saveOrder(order) }
                "Saved order for $phone."
            }

            "run_playbook" -> {
                val query = args.optString("name").lowercase()
                val match = database.playbooks.value.firstOrNull {
                    it.title.lowercase().contains(query) ||
                        it.voiceTrigger.lowercase().contains(query)
                }
                if (match != null) {
                    ioScope.launch { database.markPlaybookRun(match.id) }
                    taskRunner.startTask(match.promptTemplate, match.maxSteps)
                    "Running playbook: ${match.title}"
                } else {
                    "Playbook not found: $query"
                }
            }

            "stop_everything" -> {
                taskRunner.stopEverything("ভয়েস কমান্ডে থামানো হয়েছে।")
                liveSessionManager.interruptPlayback()
                "All active tasks stopped."
            }

            else -> "Unknown tool: $name"
        }
    }

    companion object {
        @Volatile
        private var INSTANCE: OperatorContainer? = null

        fun getInstance(context: Context): OperatorContainer {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: OperatorContainer(context).also { INSTANCE = it }
            }
        }

        fun getOrNull(context: Context): OperatorContainer? {
            return INSTANCE ?: runCatching { getInstance(context) }.getOrNull()
        }
    }
}
