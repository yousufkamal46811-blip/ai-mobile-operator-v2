package com.iqoo.aioperator.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.iqoo.aioperator.agent.SomScreenAnnotator
import com.iqoo.aioperator.core.OperatorContainer
import com.iqoo.aioperator.data.SoMElement
import com.iqoo.aioperator.data.SomAnnotatedFrame
import com.iqoo.aioperator.overlay.FloatingOrbService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

class OperatorAccessibilityService : AccessibilityService() {

    private val tagBoundsMap = ConcurrentHashMap<Int, Rect>()
    private val tagNodesMap = ConcurrentHashMap<Int, AccessibilityNodeInfo>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            _activePackage.value = pkg
        }
        if (event != null) {
            val container = OperatorContainer.getOrNull(applicationContext)
            if (container?.macroRecorder?.isRecording?.value == true) {
                val (w, h) = getScreenDimensions()
                container.macroRecorder.onAccessibilityEvent(event, w, h)
            }
        }
    }

    override fun onInterrupt() {
        // Keep service registered; active tasks respect kill-switch state.
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
        _isConnected.value = false
    }

    private fun getScreenDimensions(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            @Suppress("DEPRECATION")
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealMetrics(dm)
            val w = if (dm.widthPixels > 0) dm.widthPixels else 1080
            val h = if (dm.heightPixels > 0) dm.heightPixels else 2400
            w to h
        }
    }

    suspend fun captureSomFrame(hideOverlayBriefly: Boolean = true): SomAnnotatedFrame {
        if (hideOverlayBriefly) {
            FloatingOrbService.setTemporaryHidden(true)
            delay(120L)
        }
        val (w, h) = getScreenDimensions()
        val root = rootInActiveWindow
        val activePkg = root?.packageName?.toString().orEmpty().ifBlank { _activePackage.value }
        val elements = SomScreenAnnotator.collectElements(root, w, h)

        tagBoundsMap.clear()
        tagNodesMap.clear()
        elements.forEach { el ->
            tagBoundsMap[el.tagId] = el.bounds
        }
        if (root != null) {
            mapNodesByBounds(root, elements)
        }

        val rawBitmap = takeSafeScreenshot()
        if (hideOverlayBriefly) {
            FloatingOrbService.setTemporaryHidden(false)
        }

        val frame = SomScreenAnnotator.buildAnnotatedFrame(rawBitmap, elements, activePkg, w, h)
        _latestFrame.value = frame
        return frame
    }

    private fun mapNodesByBounds(root: AccessibilityNodeInfo, elements: List<SoMElement>) {
        val lookup = elements.associateBy { "${it.bounds.left}_${it.bounds.top}_${it.bounds.right}_${it.bounds.bottom}" }
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 24) return
            val r = Rect()
            node.getBoundsInScreen(r)
            val key = "${r.left}_${r.top}_${r.right}_${r.bottom}"
            lookup[key]?.let { el ->
                tagNodesMap.putIfAbsent(el.tagId, node)
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }
        walk(root, 0)
    }

    private suspend fun takeSafeScreenshot(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            var resumed = false
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            if (resumed) return
                            resumed = true
                            val hwBitmap = runCatching {
                                Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )
                            }.getOrNull()
                            val sw = SomScreenAnnotator.toSoftwareMutableBitmap(hwBitmap)
                            runCatching { screenshot.hardwareBuffer.close() }
                            runCatching { hwBitmap?.recycle() }
                            cont.resume(sw)
                        }

                        override fun onFailure(errorCode: Int) {
                            if (!resumed) {
                                resumed = true
                                cont.resume(null)
                            }
                        }
                    }
                )
            } catch (_: Exception) {
                if (!resumed) {
                    resumed = true
                    cont.resume(null)
                }
            }
        }
    }

    suspend fun tapElement(tagId: Int, forceGesture: Boolean = false): Boolean {
        val node = tagNodesMap[tagId]
        val rect = tagBoundsMap[tagId] ?: return false

        if (!forceGesture && node != null) {
            val clicked = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                .getOrDefault(false)
            if (clicked) return true
            // Try clickable parent node if text child isn't directly clickable.
            var parent = node.parent
            var hops = 0
            while (parent != null && hops < 3) {
                if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
                parent = parent.parent
                hops++
            }
        }
        return tapCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
    }

    suspend fun longPressElement(tagId: Int): Boolean {
        val rect = tagBoundsMap[tagId] ?: return false
        return dispatchStroke(
            x1 = rect.centerX().toFloat(),
            y1 = rect.centerY().toFloat(),
            x2 = rect.centerX().toFloat(),
            y2 = rect.centerY().toFloat(),
            durationMs = 650L
        )
    }

    suspend fun tapCoordinates(x: Float, y: Float): Boolean {
        return dispatchStroke(x, y, x, y, 80L)
    }

    suspend fun typeOrPasteIntoElement(tagId: Int, text: String): Boolean {
        val node = tagNodesMap[tagId]
        if (node == null) {
            val rect = tagBoundsMap[tagId] ?: return false
            tapCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
            delay(180L)
            return pasteTextIntoFocusedNode(text)
        }
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        delay(120L)

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val setOk = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
        if (setOk) return true

        return pasteTextIntoFocusedNode(text, node)
    }

    private fun pasteTextIntoFocusedNode(text: String, explicitNode: AccessibilityNodeInfo? = null): Boolean {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("ai_operator_input", text))
        val target = explicitNode ?: rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        return target?.performAction(AccessibilityNodeInfo.ACTION_PASTE) ?: false
    }

    suspend fun swipeScreen(direction: String): Boolean {
        val (w, h) = getScreenDimensions()
        val cx = w * 0.5f
        val cy = h * 0.52f
        return when (direction.uppercase()) {
            "UP" -> dispatchStroke(cx, h * 0.72f, cx, h * 0.25f, 360L)
            "DOWN" -> dispatchStroke(cx, h * 0.28f, cx, h * 0.76f, 360L)
            "LEFT" -> dispatchStroke(w * 0.82f, cy, w * 0.18f, cy, 320L)
            "RIGHT" -> dispatchStroke(w * 0.18f, cy, w * 0.82f, cy, 320L)
            else -> dispatchStroke(cx, h * 0.72f, cx, h * 0.25f, 360L)
        }
    }

    fun getScreenSizePublic(): Pair<Int, Int> = getScreenDimensions()

    fun getAllWindowsSafe(): List<android.view.accessibility.AccessibilityWindowInfo> {
        return runCatching { windows.orEmpty() }.getOrDefault(emptyList())
    }

    fun getRootInActiveWindowSafe(): AccessibilityNodeInfo? {
        return runCatching { rootInActiveWindow }.getOrNull()
    }

    suspend fun takeRawScreenshotForScreenCopy(): Bitmap? {
        return takeSafeScreenshot()
    }

    fun dismissNotificationShade(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) }.getOrDefault(false)
        } else {
            runCatching {
                @Suppress("DEPRECATION")
                sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS))
                true
            }.getOrDefault(false)
        }
    }

    fun pasteTextPublic(text: String): Boolean = pasteTextIntoFocusedNode(text)

    fun takeSystemScreenshot(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT) }.getOrDefault(false)
        } else {
            false
        }
    }

    fun pressGlobal(action: String): Boolean {
        return when (action.uppercase()) {
            "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "RECENTS" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "NOTIFICATIONS" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "SCREENSHOT" -> takeSystemScreenshot()
            else -> false
        }
    }

    fun launchAppByVoiceName(rawName: String): Boolean {
        val normalized = rawName.trim().lowercase()
        val known = mapOf(
            "messenger" to "com.facebook.orca",
            "মেসেঞ্জার" to "com.facebook.orca",
            "whatsapp" to "com.whatsapp",
            "হোয়াটসঅ্যাপ" to "com.whatsapp",
            "হোয়াটসঅ্যাপ" to "com.whatsapp",
            "whatsapp business" to "com.whatsapp.w4b",
            "telegram" to "org.telegram.messenger",
            "টেলিগ্রাম" to "org.telegram.messenger",
            "instagram" to "com.instagram.android",
            "ইনস্টাগ্রাম" to "com.instagram.android",
            "chrome" to "com.android.chrome",
            "ক্রোম" to "com.android.chrome",
            "youtube" to "com.google.android.youtube",
            "ইউটিউব" to "com.google.android.youtube",
            "maps" to "com.google.android.apps.maps",
            "ম্যাপস" to "com.google.android.apps.maps",
            "settings" to "com.android.settings",
            "সেটিংস" to "com.android.settings"
        )
        val pkg = known.entries.firstOrNull { normalized.contains(it.key) }?.value
            ?: findInstalledPackageByLabel(normalized)
            ?: return false

        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun findInstalledPackageByLabel(query: String): String? {
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val matches = runCatching {
            packageManager.queryIntentActivities(mainIntent, 0)
        }.getOrDefault(emptyList())
        return matches.firstOrNull {
            val label = it.loadLabel(packageManager).toString().lowercase()
            label.contains(query) || it.activityInfo.packageName.lowercase().contains(query)
        }?.activityInfo?.packageName
    }

    private suspend fun dispatchStroke(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long
    ): Boolean = suspendCancellableCoroutine { cont ->
        val path = Path().apply {
            moveTo(x1.coerceAtLeast(1f), y1.coerceAtLeast(1f))
            lineTo(x2.coerceAtLeast(1f), y2.coerceAtLeast(1f))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            },
            null
        )
        if (!accepted && cont.isActive) cont.resume(false)
    }

    companion object {
        @Volatile
        var instance: OperatorAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _activePackage = MutableStateFlow("")
        val activePackage: StateFlow<String> = _activePackage.asStateFlow()

        private val _latestFrame = MutableStateFlow<SomAnnotatedFrame?>(null)
        val latestFrame: StateFlow<SomAnnotatedFrame?> = _latestFrame.asStateFlow()
    }
}
