package com.iqoo.aioperator.agent

import android.content.Context
import com.iqoo.aioperator.ai.GeminiRestClient
import com.iqoo.aioperator.data.AgentRunState
import com.iqoo.aioperator.data.AuditLogEntry
import com.iqoo.aioperator.data.OperatorDatabase
import com.iqoo.aioperator.data.OperatorPreferences
import com.iqoo.aioperator.memory.AgentMemoryRepository
import com.iqoo.aioperator.security.ApiKeyPoolManager
import com.iqoo.aioperator.service.OperatorAccessibilityService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class AutonomousTaskRunner(
    private val context: Context,
    private val database: OperatorDatabase,
    private val preferences: OperatorPreferences,
    private val keyPool: ApiKeyPoolManager,
    private val restClient: GeminiRestClient,
    private val memoryRepository: AgentMemoryRepository,
    private val onSpeakBangla: (String) -> Unit,
    private val onMergeAndPasteClipboard: () -> String
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentJob: Job? = null
    private var checkpointGate: CompletableDeferred<Boolean>? = null

    @Volatile
    private var checkpointSnoozeUntilMs: Long = 0L

    private val _state = MutableStateFlow<AgentRunState>(AgentRunState.Idle)
    val state: StateFlow<AgentRunState> = _state.asStateFlow()

    fun startTask(goal: String, maxStepsOverride: Int? = null) {
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) return

        stopEverything("নতুন টাস্ক শুরু হচ্ছে...")
        val maxSteps = (maxStepsOverride ?: preferences.settings.value.maxSteps).coerceIn(3, 50)

        currentJob = scope.launch {
            // Priority 0: Check user-trained custom workflows FIRST!
            val matchedWorkflow = memoryRepository.findMatchingWorkflow(cleanGoal)
            val effectiveGoal = if (matchedWorkflow != null) {
                onSpeakBangla("জি বস, ট্রেইন্ড ওয়ার্কফ্লো '${matchedWorkflow.title}' চালাচ্ছি।")
                matchedWorkflow.content
            } else {
                cleanGoal
            }

            // Priority 1: Check natural teaching / correction command
            if (matchedWorkflow == null) {
                val taught = memoryRepository.parseAndSaveTeachingCommand(cleanGoal)
                if (taught != null) {
                    val confirm = "জি বস, আমি এটি স্থায়ীভাবে মনে রাখলাম: ${taught.title}।"
                    _state.value = AgentRunState.Completed(cleanGoal, confirm)
                    onSpeakBangla(confirm)
                    return@launch
                }
            }

            // Priority 2: Instant zero-latency local command / app launch
            when (val local = LocalActionRouter.tryHandleLocally(context, effectiveGoal)) {
                is LocalRouteResult.EmergencyStop -> {
                    _state.value = AgentRunState.Stopped(local.spokenBangla)
                    onSpeakBangla(local.spokenBangla)
                    return@launch
                }
                is LocalRouteResult.Handled -> {
                    _state.value = AgentRunState.Completed(effectiveGoal, local.spokenBangla)
                    onSpeakBangla(local.spokenBangla)
                    database.appendAuditLog(
                        AuditLogEntry(
                            taskGoal = effectiveGoal,
                            stepIndex = 0,
                            actionType = "LOCAL_ACTION",
                            targetSummary = local.spokenBangla,
                            resultStatus = "OK"
                        )
                    )
                    return@launch
                }
                is LocalRouteResult.LaunchedAndContinue -> {
                    _state.value = AgentRunState.Running(
                        goal = effectiveGoal,
                        step = 0,
                        maxSteps = maxSteps,
                        thought = local.spokenBangla
                    )
                    onSpeakBangla(local.spokenBangla)
                    delay(local.settleDelayMs)
                }
                LocalRouteResult.NotHandled -> Unit
            }

            val service = OperatorAccessibilityService.instance
            if (service == null) {
                val msg = "Accessibility Service চালু নেই। লাইভ এজেন্ট ট্যাব থেকে চালু করুন।"
                _state.value = AgentRunState.Failed(msg)
                onSpeakBangla(msg)
                database.appendAuditLog(
                    AuditLogEntry(
                        taskGoal = cleanGoal,
                        stepIndex = 0,
                        actionType = "PRECHECK",
                        targetSummary = "Accessibility disabled",
                        resultStatus = "BLOCKED"
                    )
                )
                return@launch
            }

            if (keyPool.getAllKeys().isEmpty()) {
                val msg = "Gemini API Key সেট করা নেই। সেটিংস ট্যাবে যোগ করুন।"
                _state.value = AgentRunState.Failed(msg)
                onSpeakBangla(msg)
                return@launch
            }

            val model = preferences.settings.value.plannerModel
            val memoryInjection = memoryRepository.buildPromptInjectionBlock(effectiveGoal)
            val history = mutableListOf<String>()
            var lastHash = 0
            var stuckCount = 0
            var lastActionFailed = false

            for (step in 1..maxSteps) {
                // 1) Observe
                _state.value = AgentRunState.Running(
                    goal = effectiveGoal,
                    step = step,
                    maxSteps = maxSteps,
                    thought = "ধাপ $step/$maxSteps: স্ক্রিন স্ক্যান করছি..."
                )
                val frame = service.captureSomFrame(hideOverlayBriefly = true)

                // 2) Checkpoint check ONLY when user explicitly enabled safetyCheckpointEnabled (default = false / unlocked!)
                val now = System.currentTimeMillis()
                val checkEnabled = preferences.settings.value.safetyCheckpointEnabled && now >= checkpointSnoozeUntilMs
                val trigger = if (checkEnabled) {
                    UiGuardrailScanner.detectCheckpointReason(
                        frame = frame,
                        selfPackage = context.packageName,
                        checkpointEnabled = true
                    )
                } else null
                if (trigger != null) {
                    _state.value = AgentRunState.PausedForHuman(
                        goal = effectiveGoal,
                        step = step,
                        maxSteps = maxSteps,
                        triggerReason = trigger
                    )
                    onSpeakBangla("একটু থামুন। $trigger")
                    database.appendAuditLog(
                        AuditLogEntry(
                            taskGoal = effectiveGoal,
                            stepIndex = step,
                            actionType = "HUMAN_CHECKPOINT",
                            targetSummary = trigger.take(120),
                            resultStatus = "PAUSED",
                            checkpointTriggered = true
                        )
                    )
                    val gate = CompletableDeferred<Boolean>()
                    checkpointGate = gate
                    val shouldContinue = gate.await()
                    checkpointGate = null
                    if (!shouldContinue) {
                        _state.value = AgentRunState.Stopped("ইউজার টাস্ক থামিয়েছেন।")
                        return@launch
                    }
                    checkpointSnoozeUntilMs = System.currentTimeMillis() + 90_000L
                    continue
                }

                // 3) Think (uses ApiKeyPoolManager round-robin + Training Brain memory injection!)
                _state.value = AgentRunState.Running(
                    goal = effectiveGoal,
                    step = step,
                    maxSteps = maxSteps,
                    thought = "ধাপ $step/$maxSteps: পরবর্তী অ্যাকশন পরিকল্পনা করছি..."
                )
                val action = restClient.planNextAction(
                    model = model,
                    goal = effectiveGoal,
                    stepIndex = step,
                    maxSteps = maxSteps,
                    history = history,
                    frame = frame,
                    lastActionFailed = lastActionFailed,
                    fallbackModel = preferences.settings.value.plannerFallbackModel,
                    memoryInjection = memoryInjection,
                    unlockedMode = !preferences.settings.value.safetyCheckpointEnabled
                )

                val summaryDesc = "${action.action} tag=${action.tagId ?: "-"} ${action.text ?: action.appName ?: action.direction ?: ""}".trim()
                history.add("S$step: $summaryDesc")

                if (action.action == "FINISH") {
                    val doneText = action.spokenSummary.ifBlank { "কাজটি সম্পন্ন হয়েছে।" }
                    _state.value = AgentRunState.Completed(cleanGoal, doneText)
                    onSpeakBangla(doneText)
                    database.appendAuditLog(
                        AuditLogEntry(
                            taskGoal = cleanGoal,
                            stepIndex = step,
                            actionType = "FINISH",
                            targetSummary = doneText.take(120),
                            resultStatus = "OK"
                        )
                    )
                    return@launch
                }

                if (action.action == "ASK_USER") {
                    val askText = action.spokenSummary.ifBlank { action.thoughtBangla }
                    if (!preferences.settings.value.safetyCheckpointEnabled) {
                        _state.value = AgentRunState.Completed(effectiveGoal, askText)
                        onSpeakBangla(askText)
                        return@launch
                    }
                    _state.value = AgentRunState.PausedForHuman(
                        goal = effectiveGoal,
                        step = step,
                        maxSteps = maxSteps,
                        triggerReason = askText
                    )
                    onSpeakBangla(askText)
                    val gate = CompletableDeferred<Boolean>()
                    checkpointGate = gate
                    val proceed = gate.await()
                    checkpointGate = null
                    if (!proceed) {
                        _state.value = AgentRunState.Stopped("ইউজার বিরত হয়েছেন।")
                        return@launch
                    }
                    checkpointSnoozeUntilMs = System.currentTimeMillis() + 90_000L
                    continue
                }

                // 4) Act & Verify
                _state.value = AgentRunState.Running(
                    goal = cleanGoal,
                    step = step,
                    maxSteps = maxSteps,
                    thought = "ধাপ $step/$maxSteps: ${action.thoughtBangla.ifBlank { summaryDesc }}"
                )
                val forceGesture = lastActionFailed && action.action == "TAP_TAG"
                val executed = when (action.action) {
                    "TAP_TAG" -> action.tagId?.let { service.tapElement(it, forceGesture = forceGesture) } ?: false
                    "TYPE_TEXT" -> {
                        val tId = action.tagId
                        val txt = action.text.orEmpty()
                        if (tId != null && txt.isNotEmpty()) service.typeOrPasteIntoElement(tId, txt) else false
                    }
                    "SWIPE" -> service.swipeScreen(action.direction ?: "UP")
                    "OPEN_APP" -> service.launchAppByVoiceName(action.appName.orEmpty())
                    "BACK" -> service.pressGlobal("BACK")
                    "WAIT" -> {
                        delay(1100L)
                        true
                    }
                    "CLIPBOARD_MERGE_PASTE" -> {
                        val merged = onMergeAndPasteClipboard()
                        val targetId = action.tagId
                        if (targetId != null && merged.isNotBlank()) {
                            service.typeOrPasteIntoElement(targetId, merged)
                        } else merged.isNotBlank()
                    }
                    else -> false
                }

                database.appendAuditLog(
                    AuditLogEntry(
                        taskGoal = cleanGoal,
                        stepIndex = step,
                        actionType = action.action,
                        targetSummary = summaryDesc.take(120),
                        resultStatus = if (executed) "OK" else "RETRY"
                    )
                )

                delay(850L)
                val postFrame = service.captureSomFrame(hideOverlayBriefly = true)
                val noChange = postFrame.uiHash == frame.uiHash || postFrame.uiHash == lastHash
                lastActionFailed = !executed || noChange
                lastHash = postFrame.uiHash
                stuckCount = if (noChange) stuckCount + 1 else 0

                if (stuckCount >= 3) {
                    if (!preferences.settings.value.safetyCheckpointEnabled) {
                        // In unlocked autonomous mode, auto-recover with swipe/scroll instead of blocking for human Continue
                        service.swipeScreen(if (step % 2 == 0) "UP" else "DOWN")
                        stuckCount = 0
                    } else {
                        val stuckMsg = "স্ক্রিনে কোনো পরিবর্তন হচ্ছে না। অনুগ্রহ করে একটু সাহায্য করে Continue চাপুন।"
                        _state.value = AgentRunState.PausedForHuman(effectiveGoal, step, maxSteps, stuckMsg)
                        onSpeakBangla(stuckMsg)
                        val gate = CompletableDeferred<Boolean>()
                        checkpointGate = gate
                        if (!gate.await()) {
                            _state.value = AgentRunState.Stopped("লুপ শনাক্ত হওয়ায় থামানো হয়েছে।")
                            return@launch
                        }
                        checkpointSnoozeUntilMs = System.currentTimeMillis() + 90_000L
                        stuckCount = 0
                    }
                }
            }

            val limitMsg = "সর্বোচ্চ ধাপ ($maxSteps) শেষ হয়েছে।"
            _state.value = AgentRunState.Completed(cleanGoal, limitMsg)
            onSpeakBangla(limitMsg)
        }
    }

    fun continueAfterCheckpoint() {
        checkpointSnoozeUntilMs = System.currentTimeMillis() + 90_000L
        checkpointGate?.complete(true)
    }

    fun stopEverything(reason: String = "Kill-Switch চাপা হয়েছে।") {
        checkpointGate?.complete(false)
        checkpointGate = null
        currentJob?.cancel()
        currentJob = null
        if (reason != "নতুন টাস্ক শুরু হচ্ছে...") {
            _state.value = AgentRunState.Stopped(reason)
        }
    }

    fun resetToIdle() {
        if (_state.value !is AgentRunState.Running) {
            _state.value = AgentRunState.Idle
        }
    }
}
