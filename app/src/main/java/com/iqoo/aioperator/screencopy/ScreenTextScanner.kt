package com.iqoo.aioperator.screencopy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.iqoo.aioperator.ai.GeminiRestClient
import com.iqoo.aioperator.data.OperatorPreferences
import com.iqoo.aioperator.service.OperatorAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

data class DetectedTextBlock(
    val id: Int,
    val text: String,
    val bounds: Rect,
    val source: Source
) {
    enum class Source { NODE, OCR }
}

data class ScreenScanResult(
    val blocks: List<DetectedTextBlock>,
    val errorMessage: String? = null
)

/**
 * Dual-mode Bangla (বাংলা যুক্তাক্ষর) & English screen text detector:
 * - Mode 1: Instant offline Accessibility Node traversal (<50ms) across interactive windows.
 * - Mode 2: Live AccessibilityService.takeScreenshot() (API 30+) -> Gemini Vision JSON OCR
 *   with normalized [ymin, xmin, ymax, xmax] (0..1000) coordinates mapped to exact screen pixels.
 */
object ScreenTextScanner {

    private const val MAX_NODE_DEPTH = 30
    private const val MIN_BOX_SIDE_PX = 8
    private const val MAX_OCR_LONG_EDGE = 1280
    private const val OCR_JPEG_QUALITY = 82

    /**
     * Mode 1: Instant offline Accessibility node scan preserving exact Unicode Bangla & English text.
     */
    fun scanAccessibilityNodes(
        service: OperatorAccessibilityService,
        ownPackageName: String
    ): List<DetectedTextBlock> {
        val (screenW, screenH) = service.getScreenSizePublic()
        val screenRect = Rect(0, 0, screenW, screenH)
        val rawBlocks = mutableListOf<DetectedTextBlock>()
        var nextId = 1

        val visitedRoots = mutableSetOf<Int>()
        val windows = service.getAllWindowsSafe()

        // Prefer application & non-system windows, skipping our own overlay windows
        for (win in windows) {
            if (win.type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                val rootPkg = runCatching { win.root?.packageName?.toString() }.getOrNull()
                if (rootPkg == "com.android.systemui") continue
            }
            val root = runCatching { win.root }.getOrNull() ?: continue
            val rootPkg = runCatching { root.packageName?.toString() }.getOrNull()
            if (rootPkg == ownPackageName && win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            if (rootPkg == ownPackageName && win.type == AccessibilityWindowInfo.TYPE_APPLICATION && windows.size > 1) {
                // Skip our floating bubble or hidden helper windows when another app is active
                val winBounds = Rect()
                win.getBoundsInScreen(winBounds)
                if (winBounds.width() < screenW / 2 || winBounds.height() < screenH / 2) continue
            }
            if (visitedRoots.add(System.identityHashCode(root))) {
                collectFromNode(root, screenRect, ownPackageName, rawBlocks, 0) { nextId++ }
            }
        }

        // Also traverse rootInActiveWindow in case ROM omitted it from windows list
        val activeRoot = service.getRootInActiveWindowSafe()
        if (activeRoot != null && visitedRoots.add(System.identityHashCode(activeRoot))) {
            collectFromNode(activeRoot, screenRect, ownPackageName, rawBlocks, 0) { nextId++ }
        }

        val deduped = deduplicateAndSort(rawBlocks)
        return deduped.mapIndexed { idx, block -> block.copy(id = idx + 1) }
    }

    private fun collectFromNode(
        node: AccessibilityNodeInfo?,
        screenRect: Rect,
        ownPackageName: String,
        out: MutableList<DetectedTextBlock>,
        depth: Int,
        idGen: () -> Int
    ) {
        if (node == null || depth > MAX_NODE_DEPTH) return
        val pkg = runCatching { node.packageName?.toString() }.getOrNull()
        val isVisible = runCatching { node.isVisibleToUser }.getOrDefault(true)
        if (!isVisible) return

        val rawText = node.text?.toString()?.trim().orEmpty()
        val descText = node.contentDescription?.toString()?.trim().orEmpty()
        val candidateText = rawText.ifBlank { descText }

        if (candidateText.isNotBlank() && !isNoiseLabel(candidateText, pkg, ownPackageName)) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.intersect(screenRect) &&
                rect.width() >= MIN_BOX_SIDE_PX &&
                rect.height() >= MIN_BOX_SIDE_PX
            ) {
                out.add(
                    DetectedTextBlock(
                        id = idGen(),
                        text = candidateText,
                        bounds = rect,
                        source = DetectedTextBlock.Source.NODE
                    )
                )
            }
        }

        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until count) {
            val child = runCatching { node.getChild(i) }.getOrNull()
            if (child != null) {
                collectFromNode(child, screenRect, ownPackageName, out, depth + 1, idGen)
            }
        }
    }

    private fun isNoiseLabel(text: String, nodePkg: String?, ownPkg: String): Boolean {
        if (text.length == 1 && text[0].isWhitespace()) return true
        // Skip our own floating button micro-label
        if (nodePkg == ownPkg && (text == "TXT" || text == "AI")) return true
        return false
    }

    /**
     * Mode 2: Image / Canvas OCR via silent AccessibilityService.takeScreenshot() (API 30+)
     * and Gemini Vision JSON bounding-box OCR (handles Bangla + English inside images & videos).
     */
    suspend fun scanScreenImageOcr(
        context: Context,
        service: OperatorAccessibilityService,
        restClient: GeminiRestClient,
        preferences: OperatorPreferences,
        existingNodeBlocks: List<DetectedTextBlock>
    ): ScreenScanResult = withContext(Dispatchers.IO) {
        val (screenW, screenH) = service.getScreenSizePublic()
        val bitmap = service.takeRawScreenshotForScreenCopy()
            ?: return@withContext ScreenScanResult(
                blocks = existingNodeBlocks,
                errorMessage = "Screenshot capture unavailable on this Android version or screen."
            )

        val jpegBytes = try {
            compressBitmapForOcr(bitmap)
        } finally {
            runCatching { bitmap.recycle() }
        } ?: return@withContext ScreenScanResult(
            blocks = existingNodeBlocks,
            errorMessage = "Failed to compress screenshot for OCR."
        )

        val ocrResp = restClient.detectScreenTextBoxes(
            model = preferences.settings.value.plannerModel,
            jpegBytes = jpegBytes,
            fallbackModel = preferences.settings.value.plannerFallbackModel
        )

        if (ocrResp.errorMessage != null && ocrResp.boxes.isEmpty()) {
            return@withContext ScreenScanResult(
                blocks = existingNodeBlocks,
                errorMessage = ocrResp.errorMessage
            )
        }

        val ocrBlocks = ocrResp.boxes.mapIndexedNotNull { idx, b ->
            val left = ((b.xmin / 1000f) * screenW).toInt().coerceIn(0, screenW)
            val top = ((b.ymin / 1000f) * screenH).toInt().coerceIn(0, screenH)
            val right = ((b.xmax / 1000f) * screenW).toInt().coerceIn(0, screenW)
            val bottom = ((b.ymax / 1000f) * screenH).toInt().coerceIn(0, screenH)
            val rect = Rect(left, top, right, bottom)
            if (rect.width() < MIN_BOX_SIDE_PX || rect.height() < MIN_BOX_SIDE_PX) return@mapIndexedNotNull null
            DetectedTextBlock(
                id = idx + 1,
                text = b.text.trim(),
                bounds = rect,
                source = DetectedTextBlock.Source.OCR
            )
        }

        // Merge: OCR blocks take precedence over overlapping node blocks so image/banner text is crisp
        val merged = mergeOcrWithNodes(ocrBlocks, existingNodeBlocks)
        ScreenScanResult(
            blocks = merged.mapIndexed { idx, block -> block.copy(id = idx + 1) },
            errorMessage = if (merged.isEmpty()) "No readable text found on this screen." else null
        )
    }

    private fun compressBitmapForOcr(src: Bitmap): ByteArray? {
        return runCatching {
            val maxSide = maxOf(src.width, src.height)
            val scale = if (maxSide > MAX_OCR_LONG_EDGE) MAX_OCR_LONG_EDGE.toFloat() / maxSide else 1f
            val target = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    src,
                    (src.width * scale).toInt().coerceAtLeast(1),
                    (src.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else src

            val bytes = ByteArrayOutputStream().use { out ->
                target.compress(Bitmap.CompressFormat.JPEG, OCR_JPEG_QUALITY, out)
                out.toByteArray()
            }
            if (target !== src) {
                runCatching { target.recycle() }
            }
            bytes
        }.getOrNull()
    }

    private fun mergeOcrWithNodes(
        ocrBlocks: List<DetectedTextBlock>,
        nodeBlocks: List<DetectedTextBlock>
    ): List<DetectedTextBlock> {
        if (ocrBlocks.isEmpty()) return deduplicateAndSort(nodeBlocks)
        val combined = mutableListOf<DetectedTextBlock>()
        combined.addAll(ocrBlocks)
        for (n in nodeBlocks) {
            val overlapsOcr = ocrBlocks.any { o ->
                val sameText = o.text.equals(n.text, ignoreCase = true)
                val iou = intersectionOverSmaller(o.bounds, n.bounds)
                sameText && iou > 0.35f || iou > 0.7f
            }
            if (!overlapsOcr) {
                combined.add(n)
            }
        }
        return deduplicateAndSort(combined)
    }

    private fun deduplicateAndSort(blocks: List<DetectedTextBlock>): List<DetectedTextBlock> {
        val kept = mutableListOf<DetectedTextBlock>()
        for (b in blocks) {
            val duplicate = kept.any { existing ->
                val same = existing.text.equals(b.text, ignoreCase = true)
                val overlap = intersectionOverSmaller(existing.bounds, b.bounds)
                (same && overlap > 0.45f) || (same && kotlin.math.abs(existing.bounds.top - b.bounds.top) < 20 && kotlin.math.abs(existing.bounds.left - b.bounds.left) < 20)
            }
            if (!duplicate) {
                kept.add(b)
            }
        }
        // Sort cleanly in natural top-to-bottom (row-bucketed 24px), left-to-right reading order
        return kept.sortedWith(
            compareBy<DetectedTextBlock> { it.bounds.top / 24 }
                .thenBy { it.bounds.left }
        )
    }

    private fun intersectionOverSmaller(a: Rect, b: Rect): Float {
        val left = maxOf(a.left, b.left)
        val top = maxOf(a.top, b.top)
        val right = minOf(a.right, b.right)
        val bottom = minOf(a.bottom, b.bottom)
        if (right <= left || bottom <= top) return 0f
        val interArea = (right - left).toFloat() * (bottom - top).toFloat()
        val areaA = a.width().toFloat() * a.height().toFloat()
        val areaB = b.width().toFloat() * b.height().toFloat()
        val minArea = minOf(areaA, areaB).coerceAtLeast(1f)
        return interArea / minArea
    }
}
