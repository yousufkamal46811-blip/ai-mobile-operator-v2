package com.iqoo.aioperator.memory

import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.iqoo.aioperator.agent.LocalActionRouter
import com.iqoo.aioperator.service.OperatorAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class RecordedMacroStep(
    val actionType: String, // "CLICK", "TEXT", "SCROLL", "APP_SWITCH"
    val packageName: String = "",
    val viewIdResourceName: String = "",
    val text: String = "",
    val contentDescription: String = "",
    val className: String = "",
    val xPercent: Float = 0.5f,
    val yPercent: Float = 0.5f,
    val waitMs: Long = 900L
) {
    fun shortLabel(): String {
        val target = when {
            text.isNotBlank() -> "\"${text.take(22)}\""
            contentDescription.isNotBlank() -> contentDescription.take(22)
            viewIdResourceName.isNotBlank() -> viewIdResourceName.substringAfterLast('/')
            else -> "(${(xPercent * 100).toInt()}%, ${(yPercent * 100).toInt()}%)"
        }
        return when (actionType) {
            "CLICK" -> "ট্যাপ: $target"
            "TEXT" -> "টাইপ: \"${text.take(22)}\""
            "SCROLL" -> "স্ক্রল: $packageName"
            "APP_SWITCH" -> "অ্যাপ: ${packageName.substringAfterLast('.')}"
            else -> "$actionType: $target"
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("actionType", actionType)
        put("packageName", packageName)
        put("viewIdResourceName", viewIdResourceName)
        put("text", text)
        put("contentDescription", contentDescription)
        put("className", className)
        put("xPercent", xPercent.toDouble())
        put("yPercent", yPercent.toDouble())
        put("waitMs", waitMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): RecordedMacroStep = RecordedMacroStep(
            actionType = obj.optString("actionType", "CLICK"),
            packageName = obj.optString("packageName"),
            viewIdResourceName = obj.optString("viewIdResourceName"),
            text = obj.optString("text"),
            contentDescription = obj.optString("contentDescription"),
            className = obj.optString("className"),
            xPercent = obj.optDouble("xPercent", 0.5).toFloat(),
            yPercent = obj.optDouble("yPercent", 0.5).toFloat(),
            waitMs = obj.optLong("waitMs", 900L)
        )

        fun listToJson(steps: List<RecordedMacroStep>): JSONArray {
            val arr = JSONArray()
            steps.forEach { arr.put(it.toJson()) }
            return arr
        }

        fun listFromJson(arr: JSONArray?): List<RecordedMacroStep> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(fromJson(it)) }
                }
            }
        }
    }
}

/**
 * Watch & Learn Demonstration Macro Recorder.
 * Records real user clicks, text entries, scrolls, and app switches across apps.
 */
class MacroRecorderManager(
    context: Context
) {
    private val appContext = context.applicationContext
    private val selfPkg = appContext.packageName

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _recordedSteps = MutableStateFlow<List<RecordedMacroStep>>(emptyList())
    val recordedSteps: StateFlow<List<RecordedMacroStep>> = _recordedSteps.asStateFlow()

    private val _pendingSaveDialog = MutableStateFlow(false)
    val pendingSaveDialog: StateFlow<Boolean> = _pendingSaveDialog.asStateFlow()

    @Volatile
    private var lastEventTimeMs = 0L

    @Volatile
    private var lastRecordedPkg = ""

    @Volatile
    private var lastScrollTimeMs = 0L

    fun startRecording() {
        _recordedSteps.value = emptyList()
        _pendingSaveDialog.value = false
        lastEventTimeMs = 0L
        lastRecordedPkg = ""
        lastScrollTimeMs = 0L
        _isRecording.value = true
    }

    fun stopRecording(openSaveDialog: Boolean = true) {
        _isRecording.value = false
        if (openSaveDialog && _recordedSteps.value.isNotEmpty()) {
            _pendingSaveDialog.value = true
        }
    }

    fun dismissSaveDialog() {
        _pendingSaveDialog.value = false
    }

    fun clearDraft() {
        _isRecording.value = false
        _recordedSteps.value = emptyList()
        _pendingSaveDialog.value = false
    }

    fun updateStep(index: Int, updated: RecordedMacroStep) {
        val current = _recordedSteps.value.toMutableList()
        if (index in current.indices) {
            current[index] = updated
            _recordedSteps.value = current
        }
    }

    fun deleteStep(index: Int) {
        val current = _recordedSteps.value.toMutableList()
        if (index in current.indices) {
            current.removeAt(index)
            _recordedSteps.value = current
        }
    }

    fun onAccessibilityEvent(event: AccessibilityEvent?, screenW: Int, screenH: Int) {
        if (!_isRecording.value || event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank() || pkg == selfPkg || pkg == "com.android.systemui") return

        val now = System.currentTimeMillis()
        val deltaWait = if (lastEventTimeMs == 0L) 900L else (now - lastEventTimeMs).coerceIn(450L, 2800L)

        val step = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (pkg == lastRecordedPkg) return
                lastRecordedPkg = pkg
                RecordedMacroStep(
                    actionType = "APP_SWITCH",
                    packageName = pkg,
                    waitMs = 1500L
                )
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val src = event.source
                val bounds = Rect()
                if (src != null) runCatching { src.getBoundsInScreen(bounds) }
                val xPct = if (!bounds.isEmpty && screenW > 0) (bounds.centerX().toFloat() / screenW).coerceIn(0.01f, 0.99f) else 0.5f
                val yPct = if (!bounds.isEmpty && screenH > 0) (bounds.centerY().toFloat() / screenH).coerceIn(0.01f, 0.99f) else 0.5f
                val text = src?.text?.toString().orEmpty()
                    .ifBlank { event.text?.joinToString(" ").orEmpty() }
                    .trim()
                val desc = src?.contentDescription?.toString().orEmpty()
                    .ifBlank { event.contentDescription?.toString().orEmpty() }
                    .trim()
                val viewId = runCatching { src?.viewIdResourceName.orEmpty() }.getOrDefault("")
                val cls = src?.className?.toString().orEmpty().ifBlank { event.className?.toString().orEmpty() }
                RecordedMacroStep(
                    actionType = "CLICK",
                    packageName = pkg,
                    viewIdResourceName = viewId,
                    text = text.take(80),
                    contentDescription = desc.take(80),
                    className = cls.substringAfterLast('.'),
                    xPercent = xPct,
                    yPercent = yPct,
                    waitMs = deltaWait
                )
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val typed = event.text?.joinToString(" ")?.trim().orEmpty()
                if (typed.isBlank()) return
                val src = event.source
                val bounds = Rect()
                if (src != null) runCatching { src.getBoundsInScreen(bounds) }
                val xPct = if (!bounds.isEmpty && screenW > 0) (bounds.centerX().toFloat() / screenW).coerceIn(0.01f, 0.99f) else 0.5f
                val yPct = if (!bounds.isEmpty && screenH > 0) (bounds.centerY().toFloat() / screenH).coerceIn(0.01f, 0.99f) else 0.5f
                val viewId = runCatching { src?.viewIdResourceName.orEmpty() }.getOrDefault("")
                val existing = _recordedSteps.value.lastOrNull()
                val newStep = RecordedMacroStep(
                    actionType = "TEXT",
                    packageName = pkg,
                    viewIdResourceName = viewId,
                    text = typed.take(200),
                    className = event.className?.toString().orEmpty().substringAfterLast('.'),
                    xPercent = xPct,
                    yPercent = yPct,
                    waitMs = 700L
                )
                // Coalesce consecutive typing in the same field instead of saving 1 step per letter.
                if (existing != null && existing.actionType == "TEXT" && existing.packageName == pkg &&
                    existing.viewIdResourceName == viewId
                ) {
                    val mut = _recordedSteps.value.toMutableList()
                    mut[mut.lastIndex] = newStep
                    _recordedSteps.value = mut
                    lastEventTimeMs = now
                    return
                }
                newStep
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (now - lastScrollTimeMs < 1400L) return
                lastScrollTimeMs = now
                RecordedMacroStep(
                    actionType = "SCROLL",
                    packageName = pkg,
                    text = "UP",
                    waitMs = 900L
                )
            }
            else -> return
        }

        lastEventTimeMs = now
        val next = _recordedSteps.value + step
        _recordedSteps.value = if (next.size > 60) next.takeLast(60) else next
    }

    fun saveAsWorkflow(
        memoryRepository: AgentMemoryRepository,
        title: String,
        triggerPhrase: String,
        fallbackInstructions: String = ""
    ): AgentMemoryItem? {
        val steps = _recordedSteps.value
        if (steps.isEmpty()) return null
        val summary = fallbackInstructions.ifBlank {
            steps.joinToString(" → ") { it.shortLabel() }
        }
        val saved = memoryRepository.addMemory(
            category = MemoryCategory.CUSTOM_WORKFLOW,
            title = title.ifBlank { triggerPhrase.ifBlank { "রেকর্ডেড ম্যাক্রো" } },
            triggerPhrase = triggerPhrase,
            content = summary,
            macroSteps = steps
        )
        clearDraft()
        return saved
    }

    suspend fun replaySteps(
        steps: List<RecordedMacroStep>,
        onProgress: (String) -> Unit
    ): Boolean {
        val svc = OperatorAccessibilityService.instance ?: run {
            onProgress("রিপ্লের জন্য Accessibility চালু করুন।")
            return false
        }
        if (steps.isEmpty()) return false

        val (w, h) = svc.getScreenSizePublic()
        for ((idx, step) in steps.withIndex()) {
            onProgress("ধাপ ${idx + 1}/${steps.size}: ${step.shortLabel()}")
            when (step.actionType) {
                "APP_SWITCH" -> {
                    if (step.packageName.isNotBlank()) {
                        LocalActionRouter.launchFirstAvailablePackage(appContext, listOf(step.packageName))
                    }
                    delay(maxOf(step.waitMs, 1400L))
                }
                "SCROLL" -> {
                    svc.swipeScreen(step.text.ifBlank { "UP" })
                    delay(step.waitMs)
                }
                "TEXT" -> {
                    val root = svc.rootInActiveWindow
                    val target = findBestNode(root, step)
                    if (target != null) {
                        val args = Bundle().apply {
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, step.text)
                        }
                        val ok = runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
                        if (!ok) {
                            svc.tapCoordinates(step.xPercent * w, step.yPercent * h)
                            delay(250L)
                            svc.pasteTextPublic(step.text)
                        }
                    } else {
                        svc.tapCoordinates(step.xPercent * w, step.yPercent * h)
                        delay(250L)
                        svc.pasteTextPublic(step.text)
                    }
                    delay(step.waitMs)
                }
                else -> { // CLICK
                    val root = svc.rootInActiveWindow
                    val target = findBestNode(root, step)
                    val clicked = target?.let { node ->
                        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false) ||
                            runCatching { node.parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false }.getOrDefault(false)
                    } ?: false
                    if (!clicked) {
                        svc.tapCoordinates(step.xPercent * w, step.yPercent * h)
                    }
                    delay(step.waitMs)
                }
            }
        }
        onProgress("ম্যাক্রো রিপ্লে সম্পন্ন হয়েছে।")
        return true
    }

    private fun findBestNode(root: AccessibilityNodeInfo?, step: RecordedMacroStep): AccessibilityNodeInfo? {
        if (root == null) return null
        if (step.viewIdResourceName.isNotBlank()) {
            val byId = runCatching { root.findAccessibilityNodeInfosByViewId(step.viewIdResourceName) }
                .getOrNull()?.firstOrNull()
            if (byId != null) return byId
        }
        if (step.text.isNotBlank()) {
            val byText = runCatching { root.findAccessibilityNodeInfosByText(step.text) }
                .getOrNull()?.firstOrNull()
            if (byText != null) return byText
        }
        if (step.contentDescription.isNotBlank()) {
            fun walkDesc(n: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
                if (n == null || depth > 22) return null
                if (n.contentDescription?.toString()?.equals(step.contentDescription, ignoreCase = true) == true) {
                    return n
                }
                for (i in 0 until n.childCount) {
                    walkDesc(n.getChild(i), depth + 1)?.let { return it }
                }
                return null
            }
            walkDesc(root, 0)?.let { return it }
        }
        return null
    }
}
