package com.iqoo.aioperator.screencopy

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.iqoo.aioperator.core.OperatorContainer
import com.iqoo.aioperator.overlay.FloatingOrbService
import com.iqoo.aioperator.service.OperatorAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Full-screen interactive text selection overlay modeled after OriginOS BlueLM / Universal Copy:
 * - Rounded highlight boxes for every detected Bangla & English text block
 * - Single-tap toggle, drag/swipe lasso multi-selection, long-press partial word editor
 * - Clean English floating toolbar ([Select All] | [Scan Image] | [Edit Text] | [Copy] | [Close])
 *   with top/bottom flip toggle
 * - Back key (hardware/gesture) cleanly dismisses overlay with zero window leaks
 */
object ScreenCopyOverlayManager {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var windowManager: WindowManager? = null
    private var rootLayout: BackAwareFrameLayout? = null
    private var rootParams: WindowManager.LayoutParams? = null
    private var canvasView: SelectionCanvasView? = null
    private var toolbarContainer: LinearLayout? = null
    private var statusBadge: TextView? = null
    private var selectAllBtn: Button? = null
    private var loadingRow: LinearLayout? = null
    private var loadingLabel: TextView? = null
    private var editModal: FrameLayout? = null

    private var blocks: List<DetectedTextBlock> = emptyList()
    private val selectedOrder = LinkedHashSet<Int>() // preserves selection order
    private var toolbarAtBottom = true
    private var isShowing = false
    private var isOcrRunning = false

    fun isOverlayVisible(): Boolean = isShowing

    /**
     * Triggered by Floating Bubble, Quick Settings Tile, or In-App "Scan Screen Now" button.
     * Hides floating overlays briefly so they are never captured, runs instant offline node scan,
     * and opens the full-screen selection overlay.
     */
    fun showAndScan(context: Context, startWithImageOcr: Boolean = false) {
        val appCtx = context.applicationContext
        if (!Settings.canDrawOverlays(appCtx)) {
            showToast(appCtx, "Please grant Display Over Other Apps permission first.")
            return
        }
        val service = OperatorAccessibilityService.instance
        if (service == null) {
            showToast(appCtx, "Please enable Accessibility Service first.")
            return
        }

        scope.launch {
            // Hide own overlays for 120ms so their labels are never scanned/captured
            dismissInternal(appCtx)
            FloatingOrbService.setTemporaryHidden(true)
            ScreenCopyFloatingBubble.setTemporaryHidden(true)
            delay(120L)

            val scannedNodes = ScreenTextScanner.scanAccessibilityNodes(service, appCtx.packageName)

            FloatingOrbService.setTemporaryHidden(false)
            ScreenCopyFloatingBubble.setTemporaryHidden(false)

            showOverlay(appCtx, scannedNodes)

            if (startWithImageOcr || scannedNodes.isEmpty()) {
                runImageOcrScan(appCtx)
            }
        }
    }

    fun dismiss(context: Context? = null) {
        mainHandler.post {
            dismissInternal(context?.applicationContext)
        }
    }

    private fun dismissInternal(appCtx: Context?) {
        editModal = null
        rootLayout?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        rootLayout = null
        rootParams = null
        canvasView = null
        toolbarContainer = null
        statusBadge = null
        selectAllBtn = null
        loadingRow = null
        loadingLabel = null
        blocks = emptyList()
        selectedOrder.clear()
        isShowing = false
        isOcrRunning = false
        FloatingOrbService.setTemporaryHidden(false)
        ScreenCopyFloatingBubble.setTemporaryHidden(false)
        if (appCtx != null) {
            windowManager = null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlay(appCtx: Context, initialBlocks: List<DetectedTextBlock>) {
        windowManager = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val wm = windowManager ?: return
        val density = appCtx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        blocks = initialBlocks
        selectedOrder.clear()
        toolbarAtBottom = true

        val root = BackAwareFrameLayout(appCtx) {
            if (editModal != null) {
                closeEditModal()
            } else {
                dismissInternal(appCtx)
            }
        }.apply {
            isFocusableInTouchMode = true
            isFocusable = true
        }

        val selectionView = SelectionCanvasView(
            context = appCtx,
            getBlocks = { blocks },
            getSelected = { selectedOrder },
            onToggleBlock = { block ->
                if (!selectedOrder.remove(block.id)) {
                    selectedOrder.add(block.id)
                }
                refreshStatusAndButtons()
                canvasView?.invalidate()
            },
            onLassoSelect = { intersectedIds ->
                if (intersectedIds.isNotEmpty()) {
                    intersectedIds.forEach { selectedOrder.add(it) }
                    refreshStatusAndButtons()
                    canvasView?.invalidate()
                }
            },
            onLongPressBlock = { block ->
                if (selectedOrder.isEmpty() || block.id !in selectedOrder) {
                    selectedOrder.add(block.id)
                    refreshStatusAndButtons()
                    canvasView?.invalidate()
                }
                openWordEditModal(appCtx, block.text)
            }
        )
        canvasView = selectionView
        root.addView(
            selectionView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // Status pill at top center
        val badge = TextView(appCtx).apply {
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#F0F6FC"))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#E60D1420"))
                setStroke(dp(1), Color.parseColor("#8000E5FF"))
            }
        }
        statusBadge = badge
        root.addView(
            badge,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(42)
            }
        )

        // Loading indicator row (for Mode 2 OCR)
        val loaderRow = LinearLayout(appCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#F00A101B"))
                setStroke(dp(1), Color.parseColor("#AA00E5FF"))
            }
            val spinner = ProgressBar(appCtx).apply {
                isIndeterminate = true
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                    marginEnd = dp(10)
                }
            }
            val tv = TextView(appCtx).apply {
                text = "Scanning image text..."
                textSize = 13f
                setTextColor(Color.parseColor("#F0F6FC"))
            }
            loadingLabel = tv
            addView(spinner)
            addView(tv)
        }
        loadingRow = loaderRow
        root.addView(
            loaderRow,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        // Floating English Action Toolbar
        val toolbar = buildToolbar(appCtx, ::dp)
        toolbarContainer = toolbar
        root.addView(
            toolbar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                leftMargin = dp(10)
                rightMargin = dp(10)
                bottomMargin = dp(24)
            }
        )

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        rootLayout = root
        rootParams = params
        runCatching {
            wm.addView(root, params)
            root.requestFocus()
            isShowing = true
            refreshStatusAndButtons()
        }.onFailure {
            dismissInternal(appCtx)
            showToast(appCtx, "Unable to show screen selection overlay.")
        }
    }

    private fun buildToolbar(appCtx: Context, dp: (Int) -> Int): LinearLayout {
        val bar = LinearLayout(appCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(Color.parseColor("#F20B121E"))
                setStroke(dp(1), Color.parseColor("#9900E5FF"))
            }
        }

        fun makeBtn(
            label: String,
            bgHex: String,
            textHex: String = "#F0F6FC",
            weight: Float = 1f,
            onClick: () -> Unit
        ): Button {
            return Button(appCtx).apply {
                text = label
                textSize = 11f
                isAllCaps = false
                setTextColor(Color.parseColor(textHex))
                setPadding(dp(4), 0, dp(4), 0)
                minWidth = 0
                minimumWidth = 0
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor(bgHex))
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(48), weight).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
                setOnClickListener { onClick() }
            }
        }

        val btnSelectAll = makeBtn("Select All", "#1A2638") {
            if (blocks.isEmpty()) return@makeBtn
            if (selectedOrder.size == blocks.size) {
                selectedOrder.clear()
            } else {
                selectedOrder.clear()
                blocks.forEach { selectedOrder.add(it.id) }
            }
            refreshStatusAndButtons()
            canvasView?.invalidate()
        }
        selectAllBtn = btnSelectAll

        val btnScanImage = makeBtn("Scan Image", "#1A2638", "#00E5FF") {
            runImageOcrScan(appCtx)
        }

        val btnEdit = makeBtn("Edit Text", "#1A2638") {
            val text = buildSelectedText().ifBlank {
                blocks.joinToString("\n") { it.text }
            }
            if (text.isBlank()) {
                showToast(appCtx, "No text selected yet.")
            } else {
                openWordEditModal(appCtx, text)
            }
        }

        val btnCopy = makeBtn("Copy", "#00E5FF", "#05070A") {
            val text = buildSelectedText()
            if (text.isBlank()) {
                showToast(appCtx, "Tap or swipe across text boxes first.")
            } else {
                copyTextAndClose(appCtx, text)
            }
        }

        val btnFlip = makeBtn("⇅", "#1A2638", "#A6B5C8", weight = 0.55f) {
            flipToolbarPosition(dp)
        }

        val btnClose = makeBtn("X", "#FF3B5C", "#FFFFFF", weight = 0.55f) {
            dismissInternal(appCtx)
        }

        bar.addView(btnSelectAll)
        bar.addView(btnScanImage)
        bar.addView(btnEdit)
        bar.addView(btnCopy)
        bar.addView(btnFlip)
        bar.addView(btnClose)
        return bar
    }

    private fun flipToolbarPosition(dp: (Int) -> Int) {
        val bar = toolbarContainer ?: return
        toolbarAtBottom = !toolbarAtBottom
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            if (toolbarAtBottom) Gravity.BOTTOM else Gravity.TOP
        ).apply {
            leftMargin = dp(10)
            rightMargin = dp(10)
            if (toolbarAtBottom) bottomMargin = dp(24) else topMargin = dp(86)
        }
        bar.layoutParams = lp
    }

    private fun refreshStatusAndButtons() {
        val total = blocks.size
        val sel = selectedOrder.size
        statusBadge?.text = when {
            isOcrRunning -> "Scanning image text..."
            total == 0 -> "No text found — tap Scan Image"
            sel == 0 -> "$total text blocks • Tap or swipe to select"
            else -> "$total blocks • $sel selected"
        }
        selectAllBtn?.text = if (total > 0 && sel == total) "Clear" else "Select All"
    }

    private fun buildSelectedText(): String {
        if (selectedOrder.isEmpty()) return ""
        val selectedIds = selectedOrder.toSet()
        // Always copy in natural top-to-bottom, left-to-right reading order
        return blocks
            .filter { it.id in selectedIds }
            .joinToString("\n") { it.text }
            .trim()
    }

    private fun copyTextAndClose(appCtx: Context, text: String) {
        val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Screen Copy", text))
        val container = OperatorContainer.getOrNull(appCtx)
        if (container != null) {
            scope.launch(Dispatchers.IO) {
                runCatching { container.database.addClipboardItem(text, label = "Screen Copy") }
            }
        }
        showToast(appCtx, "Copied!")
        dismissInternal(appCtx)
    }

    private fun runImageOcrScan(appCtx: Context) {
        if (isOcrRunning) return
        val service = OperatorAccessibilityService.instance
        if (service == null) {
            showToast(appCtx, "Enable Accessibility Service to scan images.")
            return
        }
        val container = OperatorContainer.getOrNull(appCtx) ?: return
        isOcrRunning = true
        refreshStatusAndButtons()

        scope.launch {
            // Temporarily hide overlay for 100ms so screenshot captures clean underlying screen
            rootLayout?.visibility = View.INVISIBLE
            FloatingOrbService.setTemporaryHidden(true)
            ScreenCopyFloatingBubble.setTemporaryHidden(true)
            delay(100L)

            val prevNodes = blocks.filter { it.source == DetectedTextBlock.Source.NODE }
            val resultFuture = async(Dispatchers.IO) {
                ScreenTextScanner.scanScreenImageOcr(
                    context = appCtx,
                    service = service,
                    restClient = container.restClient,
                    preferences = container.preferences,
                    existingNodeBlocks = prevNodes
                )
            }

            // Re-show overlay promptly with "Scanning image text..." indicator
            delay(260L)
            FloatingOrbService.setTemporaryHidden(false)
            ScreenCopyFloatingBubble.setTemporaryHidden(false)
            if (isShowing) {
                rootLayout?.visibility = View.VISIBLE
                loadingLabel?.text = "Scanning image text..."
                loadingRow?.visibility = View.VISIBLE
            }

            val scanResult = resultFuture.await()
            isOcrRunning = false
            loadingRow?.visibility = View.GONE

            if (!isShowing) return@launch
            blocks = scanResult.blocks
            selectedOrder.clear()
            refreshStatusAndButtons()
            canvasView?.invalidate()

            if (!scanResult.errorMessage.isNullOrBlank()) {
                showToast(appCtx, scanResult.errorMessage)
            } else {
                showToast(appCtx, "Found ${blocks.size} text blocks.")
            }
        }
    }

    private fun openWordEditModal(appCtx: Context, initialText: String) {
        val root = rootLayout ?: return
        closeEditModal()
        val density = appCtx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val scrim = FrameLayout(appCtx).apply {
            setBackgroundColor(Color.parseColor("#B305070A"))
            setOnClickListener { closeEditModal() }
        }

        val card = LinearLayout(appCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(Color.parseColor("#FF0F1724"))
                setStroke(dp(1), Color.parseColor("#AA00E5FF"))
            }
        }

        val title = TextView(appCtx).apply {
            text = "Edit / Select Words"
            textSize = 16f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#F0F6FC"))
            setPadding(0, 0, 0, dp(4))
        }

        val hint = TextView(appCtx).apply {
            text = "Drag handles to highlight specific Bangla or English words, phone numbers, or IDs."
            textSize = 12f
            setTextColor(Color.parseColor("#9FB0C4"))
            setPadding(0, 0, 0, dp(10))
        }

        val editBox = EditText(appCtx).apply {
            setText(initialText)
            setTextIsSelectable(true)
            isSingleLine = false
            minLines = 3
            maxLines = 10
            textSize = 15f
            setTextColor(Color.parseColor("#F0F6FC"))
            setHintTextColor(Color.parseColor("#6E8096"))
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#FF070C14"))
                setStroke(dp(1), Color.parseColor("#5500E5FF"))
            }
        }

        val btnRow = LinearLayout(appCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }

        fun modalBtn(text: String, bgHex: String, fgHex: String, onClick: () -> Unit): Button {
            return Button(appCtx).apply {
                this.text = text
                isAllCaps = false
                textSize = 11f
                setTextColor(Color.parseColor(fgHex))
                setPadding(dp(8), 0, dp(8), 0)
                minWidth = 0
                minimumWidth = 0
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor(bgHex))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(48)
                ).apply {
                    marginStart = dp(6)
                }
                setOnClickListener { onClick() }
            }
        }

        btnRow.addView(modalBtn("Cancel", "#1C283A", "#C4D1E0") {
            closeEditModal()
        })
        btnRow.addView(modalBtn("Copy All in Box", "#1C283A", "#00E5FF") {
            val all = editBox.text?.toString().orEmpty().trim()
            if (all.isNotBlank()) copyTextAndClose(appCtx, all)
        })
        btnRow.addView(modalBtn("Copy Selected", "#00E5FF", "#05070A") {
            val start = editBox.selectionStart.coerceAtLeast(0)
            val end = editBox.selectionEnd.coerceAtLeast(0)
            val chosen = if (end > start && start < editBox.text.length) {
                editBox.text.substring(minOf(start, end), maxOf(start, end).coerceAtMost(editBox.text.length))
            } else {
                editBox.text?.toString().orEmpty()
            }.trim()
            if (chosen.isNotBlank()) {
                copyTextAndClose(appCtx, chosen)
            } else {
                showToast(appCtx, "Highlight text to copy first.")
            }
        })

        card.addView(title)
        card.addView(hint)
        card.addView(
            editBox,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        card.addView(btnRow)

        scrim.addView(
            card,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                leftMargin = dp(20)
                rightMargin = dp(20)
            }
        )

        editModal = scrim
        rootParams?.let { params ->
            @Suppress("DEPRECATION")
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            runCatching { windowManager?.updateViewLayout(root, params) }
        }
        root.addView(
            scrim,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        editBox.requestFocus()
    }

    private fun closeEditModal() {
        val modal = editModal ?: return
        rootLayout?.removeView(modal)
        editModal = null
        rootParams?.let { params ->
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            rootLayout?.let { root -> runCatching { windowManager?.updateViewLayout(root, params) } }
        }
        rootLayout?.requestFocus()
    }

    private fun showToast(appCtx: Context, message: String) {
        mainHandler.post {
            Toast.makeText(appCtx, message, Toast.LENGTH_SHORT).show()
        }
    }

    private class BackAwareFrameLayout(
        context: Context,
        private val onBackPressed: () -> Unit
    ) : FrameLayout(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                onBackPressed()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    private class SelectionCanvasView(
        context: Context,
        private val getBlocks: () -> List<DetectedTextBlock>,
        private val getSelected: () -> Set<Int>,
        private val onToggleBlock: (DetectedTextBlock) -> Unit,
        private val onLassoSelect: (List<Int>) -> Unit,
        private val onLongPressBlock: (DetectedTextBlock) -> Unit
    ) : View(context) {

        private val density = context.resources.displayMetrics.density
        private val cornerPx = 8f * density
        private val badgeRadius = 10f * density
        private val handler = Handler(Looper.getMainLooper())

        private val scrimPaint = Paint().apply {
            color = Color.parseColor("#8805070A")
            style = Paint.Style.FILL
        }
        private val unselectedFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#18FFFFFF")
            style = Paint.Style.FILL
        }
        private val unselectedStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#99AEEBFF")
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * density
        }
        private val ocrStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * density
        }
        private val selectedFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#5500E5FF")
            style = Paint.Style.FILL
        }
        private val selectedStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * density
        }
        private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF00E5FF")
            style = Paint.Style.FILL
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF05070A")
            textSize = 10f * density
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        private val lassoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#3300E5FF")
            style = Paint.Style.FILL
        }
        private val lassoStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
        }

        private var downX = 0f
        private var downY = 0f
        private var isDragging = false
        private var longPressFired = false
        private var lassoRect: RectF? = null

        private val longPressRunnable = Runnable {
            if (!isDragging) {
                val hit = findHitBlock(downX, downY)
                if (hit != null) {
                    longPressFired = true
                    onLongPressBlock(hit)
                }
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)

            val currentBlocks = getBlocks()
            val selectedIds = getSelected()
            val orderLookup = selectedIds.withIndex().associate { it.value to (it.index + 1) }

            for (block in currentBlocks) {
                val rf = RectF(
                    block.bounds.left.toFloat(),
                    block.bounds.top.toFloat(),
                    block.bounds.right.toFloat(),
                    block.bounds.bottom.toFloat()
                )
                val orderNum = orderLookup[block.id]
                if (orderNum != null) {
                    canvas.drawRoundRect(rf, cornerPx, cornerPx, selectedFillPaint)
                    canvas.drawRoundRect(rf, cornerPx, cornerPx, selectedStrokePaint)
                    val cx = (rf.right - badgeRadius * 0.4f).coerceAtMost(width - badgeRadius)
                    val cy = (rf.top + badgeRadius * 0.4f).coerceAtLeast(badgeRadius)
                    canvas.drawCircle(cx, cy, badgeRadius, badgePaint)
                    val yOffset = (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f
                    canvas.drawText("✓$orderNum", cx, cy - yOffset, badgeTextPaint)
                } else {
                    canvas.drawRoundRect(rf, cornerPx, cornerPx, unselectedFillPaint)
                    val stroke = if (block.source == DetectedTextBlock.Source.OCR) ocrStrokePaint else unselectedStrokePaint
                    canvas.drawRoundRect(rf, cornerPx, cornerPx, stroke)
                }
            }

            lassoRect?.let { lr ->
                canvas.drawRoundRect(lr, cornerPx, cornerPx, lassoPaint)
                canvas.drawRoundRect(lr, cornerPx, cornerPx, lassoStrokePaint)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    isDragging = false
                    longPressFired = false
                    lassoRect = null
                    handler.removeCallbacks(longPressRunnable)
                    handler.postDelayed(longPressRunnable, 500L)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    if (!isDragging && (dx > 16f || dy > 16f)) {
                        isDragging = true
                        handler.removeCallbacks(longPressRunnable)
                    }
                    if (isDragging) {
                        val lr = RectF(
                            minOf(downX, event.x),
                            minOf(downY, event.y),
                            maxOf(downX, event.x),
                            maxOf(downY, event.y)
                        )
                        lassoRect = lr
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPressRunnable)
                    if (longPressFired) return true
                    if (isDragging) {
                        val lr = lassoRect
                        lassoRect = null
                        if (lr != null) {
                            val hitIds = getBlocks().filter { b ->
                                RectF.intersects(
                                    lr,
                                    RectF(
                                        b.bounds.left.toFloat(),
                                        b.bounds.top.toFloat(),
                                        b.bounds.right.toFloat(),
                                        b.bounds.bottom.toFloat()
                                    )
                                )
                            }.map { it.id }
                            onLassoSelect(hitIds)
                        }
                        invalidate()
                    } else {
                        val hit = findHitBlock(event.x, event.y)
                        if (hit != null) {
                            onToggleBlock(hit)
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    lassoRect = null
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun findHitBlock(x: Float, y: Float): DetectedTextBlock? {
            // Prefer smallest enclosing rect so nested child text wins over giant containers
            val pad = (6f * density).toInt()
            return getBlocks()
                .filter { b ->
                    val expanded = Rect(b.bounds.left - pad, b.bounds.top - pad, b.bounds.right + pad, b.bounds.bottom + pad)
                    expanded.contains(x.toInt(), y.toInt())
                }
                .minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
        }
    }
}
