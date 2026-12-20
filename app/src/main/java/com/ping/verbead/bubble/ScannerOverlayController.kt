package com.ping.verbead.bubble

import com.ping.verbead.util.isViewAdded
import android.annotation.SuppressLint
import com.ping.verbead.util.SNAPSHOT_OVERLAY_FLAGS
import com.ping.verbead.util.allowDisplayCutout
import com.ping.verbead.util.installOverlayBackHandler
import com.ping.verbead.util.releaseOverlayFocusFlags
import com.ping.verbead.util.safeOverlayInsets
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.card.MaterialCardView
import com.ping.verbead.R
import com.ping.verbead.engine.ModelConfig
import com.ping.verbead.ocr.OcrBoxesOverlayView
import com.ping.verbead.util.HapticUtil
import de.markusfisch.android.zxingcpp.ZxingCpp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Controller for the Barcode/QR Scanner overlay in FloatingBubbleService.
 * Handles scanner view inflation, window positioning, pinch/slider zoom, flash toggle,
 * CameraX lifecycle binding, and Zxing barcode image analysis.
 */
class ScannerOverlayController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val windowManager: WindowManager,
    private val scope: CoroutineScope,
    private val listener: Listener
) {

    interface Listener {
        fun onBarcodeDetected(code: String)
        fun onSnapshotBarcodeConfirmed(code: String)
        fun onScannerClosed(hideX: Boolean)
        fun onSnapshotDismissed(hideX: Boolean)
        fun onShowXButton()
        fun onHideXButton()
        fun onRequestScreenCapture()
        fun onRequestCameraPermission()
    }

    companion object {
        private const val TAG = "ScannerOverlayCtrl"
        private const val MODE_BARCODE = CapsuleMenuController.MODE_BARCODE
    }

    private data class DetectedBarcode(
        val text: String,
        val rect: RectF
    )

    private var scannerView: View? = null
    private var scannerLayoutParams: WindowManager.LayoutParams? = null
    private var snapshotView: View? = null
    private var snapshotLayoutParams: WindowManager.LayoutParams? = null
    private var currentSnapshotBitmap: Bitmap? = null
    private var snapshotDetectJob: Job? = null
    private var snapshotBackCleanup: (() -> Unit)? = null

    private var currentAnchorY: Int = 0
    private var currentIsDockedOnRight: Boolean = false
    private var currentScreenWidth: Int = 0
    private var currentSafeBottom: Int = 0

    @Volatile
    var isActive: Boolean = false
        private set

    @Volatile
    var isSnapshotActive: Boolean = false
        private set

    var isEnlarged: Boolean = false
        private set

    private var isFlashOn: Boolean = false
    // Set on the camera analyzer thread, cleared on the main thread.
    @Volatile
    private var isProcessingBarcode: Boolean = false

    private var cameraExecutor: ExecutorService? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var previewUseCase: Preview? = null

    val previewView: PreviewView?
        get() = scannerView?.findViewById(R.id.scanner_view_finder)

    private val readerOptions = ZxingCpp.ReaderOptions(
        tryHarder = true,
        tryRotate = true,
        tryInvert = true,
        tryDownscale = true,
        maxNumberOfSymbols = 1,
        textMode = ZxingCpp.TextMode.PLAIN
    )

    private val snapshotReaderOptions = ZxingCpp.ReaderOptions(
        tryHarder = true,
        tryRotate = true,
        tryInvert = true,
        tryDownscale = true,
        maxNumberOfSymbols = 0,
        textMode = ZxingCpp.TextMode.PLAIN
    )

    fun start(
        anchorY: Int,
        isDockedOnRight: Boolean,
        screenWidth: Int,
        safeBottom: Int
    ) {
        if (isActive) return

        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            listener.onRequestCameraPermission()
            return
        }

        scannerView?.let { existing ->
            existing.animate().cancel()
            if (windowManager.isViewAdded(existing)) {
                runCatching { windowManager.removeViewImmediate(existing) }
            }
            scannerView = null
        }
        scannerView = LayoutInflater.from(context).inflate(R.layout.layout_floating_scanner, null).also {
            com.ping.verbead.ui.GlassStage.skin(it)
        }
        val scanner = scannerView ?: return
        (scanner.findViewById<View>(R.id.layout_scanner_root) as? com.ping.verbead.ui.GlassLinearLayout)?.refreshPanelStyle()

        currentAnchorY = anchorY
        currentIsDockedOnRight = isDockedOnRight
        currentScreenWidth = screenWidth
        currentSafeBottom = safeBottom

        val density = context.resources.displayMetrics.density
        val bubbleWidthPx = (60 * density).toInt()
        val gap = (10 * density).toInt()

        isEnlarged = ModelConfig.isCameraEnlarged(context, MODE_BARCODE)
        val maxAvailableWidth = screenWidth - bubbleWidthPx - gap - (12 * density).toInt()
        val maxWindowWidth = (340 * density).toInt().coerceIn((200 * density).toInt(), maxAvailableWidth)
        val scannerWidth = if (isEnlarged) {
            maxWindowWidth
        } else {
            (250 * density).toInt().coerceAtMost(maxAvailableWidth)
        }
        val cardSize = scannerWidth - (16 * density).toInt()

        val maxCardSize = maxWindowWidth - (16 * density).toInt()
        val estimatedHeight = maxCardSize + (120 * density).toInt()
        val minAllowedY = windowManager.safeOverlayInsets(context).top
        val maxAllowedY = safeBottom - estimatedHeight - (8 * density).toInt()
        // top edge level with the bubble's top edge, like the quick phrases drawer
        val targetY = anchorY.coerceIn(minAllowedY, maxOf(minAllowedY, maxAllowedY))

        scannerLayoutParams = WindowManager.LayoutParams(
            scannerWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            allowDisplayCutout()
            gravity = if (isDockedOnRight) Gravity.TOP or Gravity.RIGHT else Gravity.TOP or Gravity.LEFT
            x = bubbleWidthPx + gap
            y = targetY
        }

        val rootPanel = scanner.findViewById<View>(R.id.layout_scanner_root)
        val btnClose = scanner.findViewById<android.widget.ImageView>(R.id.btn_close_scanner)
        val btnScale = scanner.findViewById<android.widget.ImageView>(R.id.btn_scanner_scale)
        val btnFlash = scanner.findViewById<android.widget.ImageView>(R.id.btn_scanner_flash)
        val btnAutoEnter = scanner.findViewById<android.widget.ImageView>(R.id.btn_scanner_auto_enter)
        val btnScreen = scanner.findViewById<android.widget.ImageView>(R.id.btn_scanner_screen)
        val sliderZoom = scanner.findViewById<SeekBar>(R.id.slider_scanner_zoom)
        val viewFinder = scanner.findViewById<PreviewView>(R.id.scanner_view_finder)
        val cardPreview = scanner.findViewById<MaterialCardView>(R.id.card_scanner_preview)

        rootPanel?.layoutParams = (rootPanel?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            width = scannerWidth
        }
        btnScale?.setImageResource(if (isEnlarged) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        cardPreview?.layoutParams = cardPreview?.layoutParams?.apply {
            width = cardSize
            height = cardSize
        }

        btnClose.setOnClickListener {
            HapticUtil.click(context)
            stop(isDockedOnRight = currentIsDockedOnRight)
        }

        btnScale?.setOnClickListener {
            HapticUtil.click(context)
            setEnlarged(!isEnlarged, currentAnchorY, currentIsDockedOnRight, currentScreenWidth, currentSafeBottom)
        }

        btnFlash.setOnClickListener {
            HapticUtil.click(context)
            isFlashOn = !isFlashOn
            camera?.cameraControl?.enableTorch(isFlashOn)
            btnFlash.setImageResource(if (isFlashOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off)
        }

        val isAutoEnter = ModelConfig.isOcrAutoEnterEnabled(context)
        btnAutoEnter.setImageResource(if (isAutoEnter) R.drawable.ic_auto_enter_on else R.drawable.ic_auto_enter_off)
        btnAutoEnter.setOnClickListener {
            HapticUtil.click(context)
            val nextState = !ModelConfig.isOcrAutoEnterEnabled(context)
            ModelConfig.setOcrAutoEnterEnabled(context, nextState)
            btnAutoEnter.setImageResource(if (nextState) R.drawable.ic_auto_enter_on else R.drawable.ic_auto_enter_off)
        }

        btnScreen?.setOnClickListener {
            HapticUtil.heavyClick(context)
            listener.onRequestScreenCapture()
        }

        val savedZoom = ModelConfig.getCameraZoom(context, MODE_BARCODE)
        sliderZoom.progress = (savedZoom * 100f).roundToInt().coerceIn(0, 100)

        sliderZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val zoom = progress / 100f
                    camera?.cameraControl?.setLinearZoom(zoom)
                    ModelConfig.setCameraZoom(context, MODE_BARCODE, zoom)
                    HapticUtil.tick(context)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Float out smoothly from the side of the bubble
        if (isDockedOnRight) {
            scanner.pivotX = scannerWidth.toFloat()
            scanner.translationX = (40 * density)
        } else {
            scanner.pivotX = 0f
            scanner.translationX = -(40 * density)
        }
        scanner.pivotY = (30 * density) // the bubble's centre now sits 30dp below the window's top
        scanner.alpha = 0f
        scanner.scaleX = 0.7f
        scanner.scaleY = 0.7f

        try {
            windowManager.addView(scanner, scannerLayoutParams)
            isActive = true
            listener.onShowXButton()

            scanner.animate()
                .alpha(1f)
                .translationX(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(240)
                .setInterpolator(DecelerateInterpolator(1.5f))
                .start()

            startCameraForScanner(viewFinder)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add scannerView", e)
        }
    }

    fun stop(
        hideX: Boolean = true,
        isDockedOnRight: Boolean = false
    ) {
        val scanner = scannerView ?: return
        if (!isActive) return
        isActive = false
        isFlashOn = false

        if (hideX) {
            listener.onHideXButton()
        }

        try {
            cameraProvider?.unbindAll()
            camera = null
            previewUseCase = null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unbind cameraProvider in stop", e)
        }

        val density = context.resources.displayMetrics.density
        val targetTranslationX = if (isDockedOnRight) (40 * density) else -(40 * density)
        scanner.animate().cancel()
        scanner.animate()
            .alpha(0f)
            .translationX(targetTranslationX)
            .scaleX(0.7f)
            .scaleY(0.7f)
            .setDuration(180)
            .withEndAction {
                if (windowManager.isViewAdded(scanner)) {
                    try {
                        windowManager.removeView(scanner)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to remove scannerView", e)
                    }
                }
                if (scannerView === scanner) {
                    scannerView = null
                }
                listener.onScannerClosed(hideX)
            }
            .start()
    }

    fun toggle(
        anchorY: Int,
        isDockedOnRight: Boolean,
        screenWidth: Int,
        safeBottom: Int
    ) {
        if (isActive) {
            stop(hideX = true, isDockedOnRight = isDockedOnRight)
        } else {
            start(anchorY, isDockedOnRight, screenWidth, safeBottom)
        }
    }

    fun setEnlarged(
        enlarged: Boolean,
        anchorY: Int,
        isDockedOnRight: Boolean,
        screenWidth: Int,
        safeBottom: Int
    ) {
        currentAnchorY = anchorY
        currentIsDockedOnRight = isDockedOnRight
        currentScreenWidth = screenWidth
        currentSafeBottom = safeBottom

        isEnlarged = enlarged
        ModelConfig.setCameraEnlarged(context, MODE_BARCODE, enlarged)
        val scanner = scannerView ?: return
        val lp = scannerLayoutParams ?: return
        val density = context.resources.displayMetrics.density
        val bubbleWidthPx = (60 * density).toInt()
        val gap = (10 * density).toInt()

        val maxAvailableWidth = screenWidth - bubbleWidthPx - gap - (12 * density).toInt()
        val maxWindowWidth = (340 * density).toInt().coerceIn((200 * density).toInt(), maxAvailableWidth)
        val smallWidth = (250 * density).toInt().coerceAtMost(maxAvailableWidth)
        val targetWidth = if (enlarged) maxWindowWidth else smallWidth

        val rootPanel = scanner.findViewById<View>(R.id.layout_scanner_root) ?: return
        val cardSize = targetWidth - (16 * density).toInt()
        val cardPreview = scanner.findViewById<MaterialCardView>(R.id.card_scanner_preview)
        val btnScale = scanner.findViewById<android.widget.ImageView>(R.id.btn_scanner_scale)

        val maxCardSize = maxWindowWidth - (16 * density).toInt()
        val estimatedHeight = maxCardSize + (120 * density).toInt()
        val minAllowedY = windowManager.safeOverlayInsets(context).top
        val maxAllowedY = safeBottom - estimatedHeight - (8 * density).toInt()
        // top edge level with the bubble's top edge, like the quick phrases drawer
        val targetY = anchorY.coerceIn(minAllowedY, maxOf(minAllowedY, maxAllowedY))
        val targetGravity = if (isDockedOnRight) (Gravity.TOP or Gravity.RIGHT) else (Gravity.TOP or Gravity.LEFT)
        val targetX = bubbleWidthPx + gap

        if (isDockedOnRight && lp.width != targetWidth && windowManager.isViewAdded(scanner)) {
            btnScale?.setImageResource(if (enlarged) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
            (rootPanel.layoutParams as? FrameLayout.LayoutParams)?.apply {
                width = targetWidth
            }
            cardPreview?.layoutParams?.apply {
                width = cardSize
                height = cardSize
            }

            val newLp = WindowManager.LayoutParams(
                targetWidth,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                allowDisplayCutout()
                gravity = targetGravity
                x = targetX
                y = targetY
            }
            val swapped = OverlayWindowSwap.swap(
                context, windowManager, scanner, rootPanel,
                scanner.findViewById<PreviewView>(R.id.scanner_view_finder), cardPreview, newLp
            )
            if (swapped != null) {
                scannerView = swapped
                scannerLayoutParams = newLp
                swapped.findViewById<PreviewView>(R.id.scanner_view_finder)?.let {
                    previewUseCase?.setSurfaceProvider(it.surfaceProvider)
                }
                return
            }
        }

        btnScale?.setImageResource(if (enlarged) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        (rootPanel.layoutParams as? FrameLayout.LayoutParams)?.apply {
            width = targetWidth
        }
        cardPreview?.layoutParams?.apply {
            width = cardSize
            height = cardSize
        }
        rootPanel.requestLayout()
        cardPreview?.requestLayout()

        if (lp.width != targetWidth || lp.y != targetY || lp.gravity != targetGravity || lp.x != targetX) {
            lp.width = targetWidth
            lp.y = targetY
            lp.gravity = targetGravity
            lp.x = targetX
            if (windowManager.isViewAdded(scanner)) {
                try {
                    windowManager.updateViewLayout(scanner, lp)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to update scanner layout on setEnlarged", e)
                }
            }
        }
    }

    fun updatePosition(
        anchorY: Int,
        isDockedOnRight: Boolean,
        screenWidth: Int,
        safeBottom: Int
    ) {
        currentAnchorY = anchorY
        currentIsDockedOnRight = isDockedOnRight
        currentScreenWidth = screenWidth
        currentSafeBottom = safeBottom

        val scanner = scannerView ?: return
        val lp = scannerLayoutParams ?: return
        if (!isActive || !scanner.isAttachedToWindow) return
        val density = context.resources.displayMetrics.density
        val bubbleWidthPx = (60 * density).toInt()
        val gap = (10 * density).toInt()

        val maxAvailableWidth = screenWidth - bubbleWidthPx - gap - (12 * density).toInt()
        val maxWindowWidth = (340 * density).toInt().coerceIn((200 * density).toInt(), maxAvailableWidth)
        val maxCardSize = maxWindowWidth - (16 * density).toInt()
        val estimatedHeight = maxCardSize + (120 * density).toInt()
        val maxAllowedY = safeBottom - estimatedHeight - (8 * density).toInt()
        val minAllowedY = windowManager.safeOverlayInsets(context).top
        lp.y = anchorY.coerceIn(minAllowedY, maxOf(minAllowedY, maxAllowedY))
        lp.gravity = if (isDockedOnRight) (Gravity.TOP or Gravity.RIGHT) else (Gravity.TOP or Gravity.LEFT)
        lp.x = bubbleWidthPx + gap
        try {
            windowManager.updateViewLayout(scanner, lp)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update scanner window layout", e)
        }
    }

    fun destroy() {
        try {
            cameraProvider?.unbindAll()
            camera = null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unbind camera in destroy", e)
        }
        cameraExecutor?.shutdown()
        cameraExecutor = null

        dismissSnapshot(hideX = false, immediate = true)

        val scanner = scannerView
        if (scanner != null && windowManager.isViewAdded(scanner)) {
            try {
                windowManager.removeView(scanner)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to remove scannerView in destroy", e)
            }
        }
        scannerView = null
        isActive = false
    }

    /** 以螢幕截圖（已不含懸浮畫面）進入條碼框選讀取流程。 */
    fun showScreenSnapshot(rawBitmap: Bitmap) {
        val maxDim = 2560
        val bitmap = if (rawBitmap.width > maxDim || rawBitmap.height > maxDim) {
            val scale = maxDim.toFloat() / maxOf(rawBitmap.width, rawBitmap.height)
            val scaled = Bitmap.createScaledBitmap(
                rawBitmap,
                (rawBitmap.width * scale).toInt(),
                (rawBitmap.height * scale).toInt(),
                true
            )
            if (scaled !== rawBitmap) rawBitmap.recycle()
            scaled
        } else {
            rawBitmap
        }
        showSnapshotView(bitmap)
    }

    private fun positionToRectF(pos: ZxingCpp.Position, maxW: Int, maxH: Int): RectF {
        val xs = intArrayOf(pos.topLeft.x, pos.topRight.x, pos.bottomRight.x, pos.bottomLeft.x)
        val ys = intArrayOf(pos.topLeft.y, pos.topRight.y, pos.bottomRight.y, pos.bottomLeft.y)
        val pad = 10f
        var left = (xs.min().toFloat() - pad).coerceAtLeast(0f)
        var top = (ys.min().toFloat() - pad).coerceAtLeast(0f)
        var right = (xs.max().toFloat() + pad).coerceAtMost(maxW.toFloat())
        var bottom = (ys.max().toFloat() + pad).coerceAtMost(maxH.toFloat())
        // Ensure thin 1D barcodes remain easy to tap
        val minSpan = 40f
        if (right - left < minSpan) {
            val cx = (left + right) / 2f
            left = (cx - minSpan / 2f).coerceAtLeast(0f)
            right = (cx + minSpan / 2f).coerceAtMost(maxW.toFloat())
        }
        if (bottom - top < minSpan) {
            val cy = (top + bottom) / 2f
            top = (cy - minSpan / 2f).coerceAtLeast(0f)
            bottom = (cy + minSpan / 2f).coerceAtMost(maxH.toFloat())
        }
        return RectF(left, top, right, bottom)
    }

    fun updateSnapshotInsets() {
        val view = snapshotView ?: return
        if (!isSnapshotActive) return
        val safeInsets = windowManager.safeOverlayInsets(context)
        view.setPadding(safeInsets.left, safeInsets.top, safeInsets.right, safeInsets.bottom)
    }

    private fun showSnapshotView(bitmap: Bitmap) {
        snapshotDetectJob?.cancel()
        currentSnapshotBitmap = bitmap

        if (snapshotView == null) {
            snapshotView = LayoutInflater.from(context).inflate(R.layout.layout_ocr_snapshot, null)
            snapshotView?.let { com.ping.verbead.ui.GlassStage.skin(it) }
        }
        val view = snapshotView ?: return
        val safeInsets = windowManager.safeOverlayInsets(context)
        view.setPadding(safeInsets.left, safeInsets.top, safeInsets.right, safeInsets.bottom)

        snapshotLayoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            SNAPSHOT_OVERLAY_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            allowDisplayCutout()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
        }

        view.alpha = 1f
        snapshotBackCleanup?.invoke()
        snapshotBackCleanup = view.installOverlayBackHandler {
            HapticUtil.click(context)
            dismissSnapshot(hideX = !isActive)
        }

        val ivSnapshot = view.findViewById<ImageView>(R.id.iv_ocr_snapshot)
        val boxesOverlay = view.findViewById<OcrBoxesOverlayView>(R.id.view_ocr_boxes)
        val btnClose = view.findViewById<ImageView>(R.id.btn_close_ocr)
        val btnRotate = view.findViewById<ImageView>(R.id.btn_rotate_ocr)
        val tvStatus = view.findViewById<TextView>(R.id.tv_ocr_status)
        val progress = view.findViewById<ProgressBar>(R.id.progress_ocr)
        val frameContainer = view.findViewById<View>(R.id.container_snapshot_frame)
        val bottomBar = view.findViewById<LinearLayout>(R.id.layout_ocr_bottom_bar)
        val btnSelectAll = view.findViewById<TextView>(R.id.btn_ocr_select_all)
        val btnClear = view.findViewById<TextView>(R.id.btn_ocr_clear)
        val btnConfirm = view.findViewById<TextView>(R.id.btn_ocr_confirm)

        var detectedBarcodes: List<DetectedBarcode> = emptyList()

        fun confirmCodes(codes: List<String>) {
            val joined = codes.filter { it.isNotBlank() }.joinToString("\n")
            if (joined.isBlank()) return
            listener.onSnapshotBarcodeConfirmed(joined)
        }

        ivSnapshot.setImageBitmap(bitmap)
        boxesOverlay.clearBoxes()
        bottomBar.visibility = View.GONE
        tvStatus.text = context.getString(R.string.scanner_snapshot_detecting)
        progress.visibility = View.VISIBLE

        btnClose.setOnClickListener {
            HapticUtil.click(context)
            dismissSnapshot(hideX = !isActive)
        }

        boxesOverlay.onSelectionChanged = { selectedIndices ->
            val count = selectedIndices.size
            if (count > 0) {
                bottomBar.animate().cancel()
                if (bottomBar.visibility != View.VISIBLE) {
                    bottomBar.visibility = View.VISIBLE
                    bottomBar.alpha = 0f
                    bottomBar.translationY = 30f
                }
                bottomBar.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(160)
                    .start()
                if (count == 1) {
                    val text = detectedBarcodes.getOrNull(selectedIndices[0])?.text.orEmpty()
                    val preview = if (text.length > 36) text.take(36) + "…" else text
                    tvStatus.text = context.getString(R.string.scanner_overlay_selected_preview, preview)
                    btnConfirm.text = context.getString(R.string.scanner_snapshot_confirm_one)
                } else {
                    tvStatus.text = context.getString(R.string.scanner_overlay_selected_count, count)
                    btnConfirm.text = context.getString(R.string.scanner_snapshot_confirm_many, count)
                }
            } else {
                bottomBar.animate().cancel()
                if (bottomBar.visibility == View.VISIBLE) {
                    bottomBar.animate()
                        .alpha(0f)
                        .translationY(30f)
                        .setDuration(140)
                        .withEndAction { bottomBar.visibility = View.GONE }
                        .start()
                }
                tvStatus.text = if (detectedBarcodes.isEmpty()) {
                    context.getString(R.string.scanner_overlay_no_barcode_found)
                } else {
                    context.getString(R.string.scanner_overlay_hint_select)
                }
            }
        }

        boxesOverlay.onQuickConfirm = { _, index ->
            detectedBarcodes.getOrNull(index)?.let { confirmCodes(listOf(it.text)) }
        }

        btnSelectAll.setOnClickListener {
            HapticUtil.click(context)
            boxesOverlay.selectAll()
        }

        btnClear.setOnClickListener {
            HapticUtil.click(context)
            boxesOverlay.clearSelection()
        }

        btnConfirm.setOnClickListener {
            HapticUtil.click(context)
            val selectedRects = boxesOverlay.getSelectedBoxes().map { it.originalRect }
            val codes = selectedRects.mapNotNull { rect ->
                detectedBarcodes.firstOrNull { it.rect == rect }?.text
            }
            confirmCodes(codes)
        }

        fun startDetection(targetBitmap: Bitmap, statusPrefix: String = context.getString(R.string.scanner_snapshot_detecting)) {
            snapshotDetectJob?.cancel()
            detectedBarcodes = emptyList()
            boxesOverlay.clearBoxes()
            bottomBar.visibility = View.GONE
            tvStatus.text = statusPrefix
            progress.visibility = View.VISIBLE

            snapshotDetectJob = scope.launch {
                try {
                    val found = withContext(Dispatchers.Default) {
                        val results = ZxingCpp.readBitmap(
                            targetBitmap,
                            Rect(0, 0, targetBitmap.width, targetBitmap.height),
                            0,
                            snapshotReaderOptions
                        ).orEmpty()
                        results.mapNotNull { res ->
                            val txt = res.text.trim()
                            if (txt.isEmpty()) return@mapNotNull null
                            DetectedBarcode(
                                text = txt,
                                rect = positionToRectF(res.position, targetBitmap.width, targetBitmap.height)
                            )
                        }
                    }

                    progress.visibility = View.GONE
                    if (!isSnapshotActive || currentSnapshotBitmap !== targetBitmap) return@launch
                    detectedBarcodes = found
                    if (found.isEmpty()) {
                        tvStatus.text = context.getString(R.string.scanner_overlay_no_barcode_found)
                    } else {
                        tvStatus.text = context.getString(R.string.scanner_overlay_hint_select_count, found.size)
                        boxesOverlay.setDetectedBoxes(
                            found.map { it.rect },
                            targetBitmap.width,
                            targetBitmap.height
                        )
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "Barcode snapshot detection error: ${e.message}", e)
                    progress.visibility = View.GONE
                    tvStatus.text = context.getString(R.string.scanner_overlay_no_barcode_found)
                }
            }
        }

        btnRotate?.setOnClickListener {
            HapticUtil.click(context)
            val current = currentSnapshotBitmap ?: return@setOnClickListener
            if (current.isRecycled) return@setOnClickListener

            val matrix = Matrix().apply { postRotate(90f) }
            val rotated = Bitmap.createBitmap(current, 0, 0, current.width, current.height, matrix, true)
            currentSnapshotBitmap = rotated

            ivSnapshot.setImageBitmap(rotated)
            startDetection(rotated, context.getString(R.string.scanner_overlay_rotated_redetecting))
        }

        frameContainer.alpha = 0f
        frameContainer.scaleX = 0.6f
        frameContainer.scaleY = 0.6f

        try {
            if (!windowManager.isViewAdded(view)) {
                windowManager.addView(view, snapshotLayoutParams)
            }
            isSnapshotActive = true
            listener.onShowXButton()

            frameContainer.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(240)
                .setInterpolator(DecelerateInterpolator())
                .start()

            startDetection(bitmap)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add barcode snapshotView", e)
        }
    }

    fun dismissSnapshot(hideX: Boolean = true, immediate: Boolean = false): View? {
        snapshotDetectJob?.cancel()
        snapshotDetectJob = null
        snapshotBackCleanup?.invoke()
        snapshotBackCleanup = null
        val view = snapshotView ?: return null
        if (!isSnapshotActive) return null
        isSnapshotActive = false
        snapshotView = null

        view.animate().cancel()
        view.clearFocus()
        view.isFocusable = false
        view.isFocusableInTouchMode = false

        // 立即釋放焦點與觸控，避免淡出動畫期間擋住底下應用的焦點欄位
        snapshotLayoutParams?.let { lp ->
            lp.flags = releaseOverlayFocusFlags(lp.flags)
            if (windowManager.isViewAdded(view)) {
                runCatching { windowManager.updateViewLayout(view, lp) }
            }
        }

        if (hideX) {
            listener.onHideXButton()
        }

        val ivSnapshot = view.findViewById<ImageView>(R.id.iv_ocr_snapshot)
        ivSnapshot?.setImageBitmap(null)
        currentSnapshotBitmap = null

        if (immediate) {
            if (windowManager.isViewAdded(view)) {
                try {
                    windowManager.removeView(view)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to remove barcode snapshotView immediately", e)
                }
            }
            listener.onSnapshotDismissed(hideX)
        } else {
            view.animate()
                .alpha(0f)
                .setDuration(160)
                .withEndAction {
                    if (windowManager.isViewAdded(view)) {
                        try {
                            windowManager.removeView(view)
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to remove barcode snapshotView", e)
                        }
                    }
                    listener.onSnapshotDismissed(hideX)
                }
                .start()
        }
        return view
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPinchToZoom(viewFinder: PreviewView, sliderZoom: SeekBar) {
        val scaleGestureDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val currentZoom = camera?.cameraInfo?.zoomState?.value?.linearZoom
                        ?: (sliderZoom.progress / 100f)
                    val delta = (detector.scaleFactor - 1.0f) * 1.5f
                    val newZoom = (currentZoom + delta).coerceIn(0f, 1f)
                    camera?.cameraControl?.setLinearZoom(newZoom)
                    sliderZoom.progress = (newZoom * 100f).roundToInt().coerceIn(0, 100)
                    ModelConfig.setCameraZoom(context, MODE_BARCODE, newZoom)
                    return true
                }
            }
        )
        viewFinder.setOnTouchListener { _, event ->
            scaleGestureDetector.onTouchEvent(event)
            true
        }
    }

    private fun startCameraForScanner(viewFinder: PreviewView) {
        val executor = cameraExecutor?.takeUnless { it.isShutdown }
            ?: Executors.newSingleThreadExecutor().also { cameraExecutor = it }

        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            if (!isActive || scannerView?.findViewById<PreviewView>(R.id.scanner_view_finder) !== viewFinder || executor.isShutdown) {
                return@addListener
            }
            try {
                cameraProvider = cameraProviderFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(viewFinder.surfaceProvider)
                }
                previewUseCase = preview

                val resolutionSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            android.util.Size(1280, 720),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                val imageAnalysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                imageAnalysis.setAnalyzer(executor) { imageProxy ->
                    analyzeBarcodeImage(imageProxy)
                }

                val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
                cameraProvider?.unbindAll()
                camera = cameraProvider?.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    preview,
                    imageAnalysis
                )
                val savedZoom = ModelConfig.getCameraZoom(context, MODE_BARCODE)
                camera?.cameraControl?.setLinearZoom(savedZoom)
                if (isFlashOn) camera?.cameraControl?.enableTorch(true)
                val sliderZoom = scannerView?.findViewById<SeekBar>(R.id.slider_scanner_zoom)
                if (sliderZoom != null) {
                    setupPinchToZoom(viewFinder, sliderZoom)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Camera initialization failed: ${e.message}", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun analyzeBarcodeImage(imageProxy: ImageProxy) {
        if (isProcessingBarcode || !isActive || isSnapshotActive) {
            imageProxy.close()
            return
        }

        try {
            val yPlane = imageProxy.planes[0]
            val yBuffer = yPlane.buffer
            val rowStride = yPlane.rowStride
            val rotation = imageProxy.imageInfo.rotationDegrees
            val cropRect = Rect(0, 0, imageProxy.width, imageProxy.height)

            val results = ZxingCpp.readYBuffer(yBuffer, rowStride, cropRect, rotation, readerOptions)
            val result = results?.firstOrNull()
            if (result != null && result.text.isNotBlank()) {
                isProcessingBarcode = true
                Handler(Looper.getMainLooper()).post {
                    if (isActive && !isSnapshotActive) {
                        listener.onBarcodeDetected(result.text)
                    }
                }
                Handler(Looper.getMainLooper()).postDelayed({
                    isProcessingBarcode = false
                }, 800)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Barcode decode error: ${e.message}", e)
        } finally {
            imageProxy.close()
        }
    }
}
