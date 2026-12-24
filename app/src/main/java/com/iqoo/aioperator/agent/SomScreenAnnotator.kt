package com.iqoo.aioperator.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import com.iqoo.aioperator.data.SoMElement
import com.iqoo.aioperator.data.SomAnnotatedFrame
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

object SomScreenAnnotator {
    private const val MAX_ELEMENTS = 60
    private const val MAX_IMAGE_DIM = 1080

    fun collectElements(root: AccessibilityNodeInfo?, screenW: Int, screenH: Int): List<SoMElement> {
        if (root == null) return emptyList()
        val result = mutableListOf<SoMElement>()
        val seenKeys = mutableSetOf<String>()

        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 24 || result.size >= MAX_ELEMENTS) return
            if (!node.isVisibleToUser) return

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val validBounds = rect.width() >= 18 && rect.height() >= 18 &&
                rect.left < screenW && rect.top < screenH &&
                rect.right > 0 && rect.bottom > 0

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName.orEmpty()
            val isInteractive = node.isClickable || node.isEditable || node.isScrollable ||
                node.isCheckable || node.isLongClickable
            val hasInfo = text.isNotBlank() || desc.isNotBlank()

            if (validBounds && (isInteractive || hasInfo)) {
                val clamped = Rect(
                    max(0, rect.left),
                    max(0, rect.top),
                    min(screenW, rect.right),
                    min(screenH, rect.bottom)
                )
                val dedupeKey = "${clamped.left / 16}_${clamped.top / 16}_${clamped.width() / 24}_${text.take(12)}"
                if (seenKeys.add(dedupeKey)) {
                    result.add(
                        SoMElement(
                            tagId = result.size + 1,
                            bounds = clamped,
                            className = node.className?.toString().orEmpty(),
                            text = text.take(80),
                            contentDescription = desc.take(80),
                            viewId = viewId,
                            clickable = node.isClickable || node.isLongClickable,
                            editable = node.isEditable,
                            scrollable = node.isScrollable,
                            password = node.isPassword
                        )
                    )
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                if (result.size >= MAX_ELEMENTS) break
                val child = node.getChild(i)
                traverse(child, depth + 1)
            }
        }

        traverse(root, 0)
        return result
    }

    fun toSoftwareMutableBitmap(source: Bitmap?): Bitmap? {
        if (source == null) return null
        return runCatching {
            val software = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                source.config == Bitmap.Config.HARDWARE
            ) {
                source.copy(Bitmap.Config.ARGB_8888, true)
            } else if (!source.isMutable || source.config != Bitmap.Config.ARGB_8888) {
                source.copy(Bitmap.Config.ARGB_8888, true)
            } else {
                source
            }
            software
        }.getOrNull()
    }

    fun buildAnnotatedFrame(
        rawScreenshot: Bitmap?,
        elements: List<SoMElement>,
        activePackage: String,
        screenW: Int,
        screenH: Int
    ): SomAnnotatedFrame {
        val baseBitmap = toSoftwareMutableBitmap(rawScreenshot)
        val annotated = if (baseBitmap != null) {
            drawSomOverlay(baseBitmap, elements, screenW, screenH)
        } else {
            // Create a lightweight schematic dark canvas when API < 30 or screenshot unavailable.
            val w = 540
            val h = max(720, (540f * screenH / max(1, screenW)).toInt().coerceAtMost(1120))
            val fallback = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(fallback)
            canvas.drawColor(Color.parseColor("#05070A"))
            drawSomOverlay(fallback, elements, screenW, screenH)
        }

        val jpegBytes = runCatching {
            ByteArrayOutputStream().use { out ->
                annotated.compress(Bitmap.CompressFormat.JPEG, 78, out)
                out.toByteArray()
            }
        }.getOrNull()

        val hash = computeUiHash(activePackage, elements)
        return SomAnnotatedFrame(
            annotatedBitmap = annotated,
            jpegBytes = jpegBytes,
            elements = elements,
            activePackage = activePackage,
            screenWidth = screenW,
            screenHeight = screenH,
            uiHash = hash
        )
    }

    private fun drawSomOverlay(
        bitmap: Bitmap,
        elements: List<SoMElement>,
        screenW: Int,
        screenH: Int
    ): Bitmap {
        val maxSide = max(bitmap.width, bitmap.height)
        val scale = if (maxSide > MAX_IMAGE_DIM) MAX_IMAGE_DIM.toFloat() / maxSide else 1f
        val targetW = max(1, (bitmap.width * scale).toInt())
        val targetH = max(1, (bitmap.height * scale).toInt())

        val out = if (scale < 1f) {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
                .copy(Bitmap.Config.ARGB_8888, true)
        } else if (bitmap.isMutable) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, true)
        }

        val canvas = Canvas(out)
        val sx = out.width.toFloat() / max(1, screenW)
        val sy = out.height.toFloat() / max(1, screenH)

        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(2f, out.width / 320f)
        }
        val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#05070A")
            textSize = max(16f, out.width / 38f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }

        elements.forEach { el ->
            val left = el.bounds.left * sx
            val top = el.bounds.top * sy
            val right = el.bounds.right * sx
            val bottom = el.bounds.bottom * sy
            if (right - left < 8f || bottom - top < 8f) return@forEach

            val accentColor = when {
                el.password -> Color.parseColor("#FF3B5C")
                el.editable -> Color.parseColor("#FFB300")
                el.clickable -> Color.parseColor("#00E5FF")
                else -> Color.parseColor("#3D7EFF")
            }
            boxPaint.color = accentColor
            badgeBgPaint.color = accentColor

            canvas.drawRoundRect(RectF(left, top, right, bottom), 6f, 6f, boxPaint)

            val label = "${el.tagId}"
            val padX = textPaint.textSize * 0.45f
            val badgeW = max(textPaint.textSize * 1.2f, textPaint.measureText(label) + padX * 2f)
            val badgeH = textPaint.textSize * 1.28f
            val bx = left.coerceIn(0f, max(0f, out.width - badgeW))
            val by = (top - badgeH * 0.4f).coerceIn(0f, max(0f, out.height - badgeH))

            canvas.drawRoundRect(RectF(bx, by, bx + badgeW, by + badgeH), 5f, 5f, badgeBgPaint)
            val baseline = by + badgeH * 0.5f - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(label, bx + badgeW / 2f, baseline, textPaint)
        }
        return out
    }

    fun buildCompactElementJson(elements: List<SoMElement>): String {
        val array = JSONArray()
        elements.take(MAX_ELEMENTS).forEach { el ->
            array.put(
                JSONObject().apply {
                    put("id", el.tagId)
                    put("type", el.className.substringAfterLast('.'))
                    if (el.text.isNotBlank()) put("text", el.text)
                    if (el.contentDescription.isNotBlank()) put("desc", el.contentDescription)
                    if (el.viewId.isNotBlank()) put("rid", el.viewId.substringAfterLast('/'))
                    if (el.clickable) put("click", true)
                    if (el.editable) put("edit", true)
                    if (el.scrollable) put("scroll", true)
                    if (el.password) put("pwd", true)
                    put("rect", "${el.bounds.left},${el.bounds.top},${el.bounds.right},${el.bounds.bottom}")
                }
            )
        }
        return array.toString()
    }

    fun computeUiHash(activePackage: String, elements: List<SoMElement>): Int {
        var h = activePackage.hashCode()
        elements.take(30).forEach {
            h = 31 * h + it.labelSummary.hashCode()
            h = 31 * h + it.bounds.centerX() / 20
            h = 31 * h + it.bounds.centerY() / 20
        }
        return h
    }
}
