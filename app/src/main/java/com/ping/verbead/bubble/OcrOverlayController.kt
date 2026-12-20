package com.ping.verbead.bubble

import com.ping.verbead.util.isViewAdded
import android.annotation.SuppressLint
import com.ping.verbead.util.SNAPSHOT_OVERLAY_FLAGS
import com.ping.verbead.util.allowDisplayCutout
import com.ping.verbead.util.installOverlayBackHandler
import com.ping.verbead.util.releaseOverlayFocusFlags
import com.ping.verbead.util.safeOverlayInsets
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.provider.Settings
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
import android.widget.Toast
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.card.MaterialCardView
import com.ping.verbead.ImeSettingsActivity
import com.ping.verbead.R
import com.ping.verbead.engine.ModelConfig
import com.ping.verbead.util.ToastUtil
import com.ping.verbead.engine.lang.ZhTwRules
import com.ping.verbead.ocr.OcrBlock
import com.ping.verbead.ocr.OcrBoxesOverlayView
import com.ping.verbead.ocr.PpOcrEngine
import com.ping.verbead.ocr.TextStitcher
import com.ping.verbead.util.HapticUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Controller for the PP-OCR live viewfinder window and snapshot analysis overlay in FloatingBubbleService.
 * Handles OCR camera preview, pinch/slider zoom, flash toggle, snapshot freezing,
 * PP-OCR text block detection/recognition, multi-select box stitching, and text confirmation callbacks.
 */
class OcrOverlayController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val windowManager: WindowManager,
    private val scope: CoroutineScope,
    private val fallbackPreviewProvider: () -> PreviewView?,
    private val listener: Listener
) {

    interface Listener {
        fun onOcrTextConfirmed(text: String)
        fun onOcrClosed(hideX: Boolean)
        fun onSnapshotDismissed(hideX: Boolean)
        fun onShowXButton()
        fun onHideXButton()
        fun onRequestCameraPermission()
        /** 使用者按下「螢幕 OCR」：由服務隱藏懸浮畫面、截圖後呼叫 showScreenSnapshot。 */
        fun onRequestScreenCapture()
    }

    companion object {
        private const val TAG = "OcrOverlayController"
        private const val MODE_OCR = CapsuleMenuController.MODE_OCR
    }

    private var ppOcrEngine: PpOcrEngine? = null
    private fun getOcrEngine(): PpOcrEngine =
        ppOcrEngine ?: PpOcrEngine(context).also { ppOcrEngine = it }

    private var ocrWindowView: View? = null
    private var ocrWindowLayoutParams: WindowManager.LayoutParams? = null

    private var ocrSnapshotView: View? = null
    private var ocrSnapshotLayoutParams: WindowManager.LayoutParams? = null
    private var currentSnapshotBitmap: Bitmap? = null
    private var snapshotBackCleanup: (() -> Unit)? = null
    private var detectJob: Job? = null
    private var recognizeJob: Job? = null

    @Volatile
    var isModeActive: Boolean = false
        private set

    @Volatile
    var isSnapshotActive: Boolean = false
        private set

    var isEnlarged: Boolean = false
        private set

    private var currentAnchorY: Int = 0
    private var currentIsDockedOnRight: Boolean = false
    private var currentScreenWidth: Int = 0
    private var currentSafeBottom: Int = 0

    private var isFlashOn: Boolean = false

    private var cameraExecutor: ExecutorService? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var previewUseCase: Preview? = null

    fun start(
        anchorY: Int,
        isDockedOnRight: Boolean,
        screenWidth: Int,
        safeBottom: Int
    ) {
        if (isModeActive) return

        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            listener.onRequestCameraPermission()
            return
        }

        // Start loading the recognizer now: building the GPU models is slow, and the user takes a while to frame a shot.
        if (ModelConfig.isOcrReady(context)) {
            scope.launch(Dispatchers.Default) {
                try {
                    getOcrEngine().warmUp()
                } catch (e: Throwable) {
                    Log.w(TAG, "OCR warm-up failed: ${e.message}")
                }
            }
        }

        ocrWindowView?.let { existing ->
            existing.animate().cancel()
            if (windowManager.isViewAdded(existing)) {
                runCatching { windowManager.removeViewImmediate(existing) }
            }
            ocrWindowView = null
        }
        ocrWindowView = LayoutInflater.from(context).inflate(R.layout.layout_floating_ocr, null)
        val ocr = ocrWindowView ?: return
        (ocr.findViewById<View>(R.id.layout_ocr_root) as? com.ping.verbead.ui.GlassLinearLayout)?.refreshPanelStyle()
        if (com.ping.verbead.util.AppTheme.isExpressive(context)) {
            com.ping.verbead.ui.GlassStage.skin(ocr)
        } else {
            ocr.findViewById<View>(R.id.btn_ocr_shutter)?.setBackgroundResource(R.drawable.bg_shutter_btn)
        }

        currentAnchorY = anchorY
        currentIsDockedOnRight = isDockedOnRight
        currentScreenWidth = screenWidth
        currentSafeBottom = safeBottom

        val density = context.resources.displayMetrics.density
        val bubbleWidthPx = (60 * density).toInt()
        val gap = (10 * density).toInt()

        isEnlarged = ModelConfig.isCameraEnlarged(context, MODE_OCR)
        val maxAvailableWidth = screenWidth - bubbleWidthPx - gap - (12 * density).toInt()
        val maxWindowWidth = (340 * density).toInt().coerceIn((200 * density).toInt(), maxAvailableWidth)
        val ocrWidth = if (isEnlarged) {
            maxWindowWidth
        } else {
            (250 * density).toInt().coerceAtMost(maxAvailableWidth)
        }

        val cardSize = ocrWidth - (16 * density).toInt()
        val maxCardSize = maxWindowWidth - (16 * density).toInt()
        val estimatedHeight = maxCardSize + (120 * density).toInt()
        val minAllowedY = windowManager.safeOverlayInsets(context).top
        val maxAllowedY = safeBottom - estimatedHeight - (8 * density).toInt()
        // top edge level with the bubble's top edge, like the quick phrases drawer
        val targetY = anchorY.coerceIn(minAllowedY, maxOf(minAllowedY, maxAllowedY))

        ocrWindowLayoutParams = WindowManager.LayoutParams(
            ocrWidth,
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

        val rootPanel = ocr.findViewById<View>(R.id.layout_ocr_root)
        val btnClose = ocr.findViewById<android.widget.ImageView>(R.id.btn_close_ocr)
        val btnScale = ocr.findViewById<android.widget.ImageView>(R.id.btn_ocr_scale)
        val btnFlash = ocr.findViewById<android.widget.ImageView>(R.id.btn_ocr_flash)
        val btnAutoEnter = ocr.findViewById<android.widget.ImageView>(R.id.btn_ocr_auto_enter)
        val btnShutter = ocr.findViewById<FrameLayout>(R.id.btn_ocr_shutter)
        val btnScreen = ocr.findViewById<android.widget.ImageView>(R.id.btn_ocr_screen)
        val sliderZoom = ocr.findViewById<SeekBar>(R.id.slider_ocr_zoom)
        val viewFinder = ocr.findViewById<PreviewView>(R.id.ocr_view_finder)
        val cardPreview = ocr.findViewById<MaterialCardView>(R.id.card_ocr_preview)

        rootPanel?.layoutParams = (rootPanel?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            width = ocrWidth
        }
        btnScale.setImageResource(if (isEnlarged) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        cardPreview.layoutParams = cardPreview.layoutParams.apply {
            width = cardSize
            height = cardSize
        }

        btnClose.setOnClickListener {
            HapticUtil.click(context)
            stop(isDockedOnRight = currentIsDockedOnRight)
        }

        btnScreen.setOnClickListener {
            HapticUtil.heavyClick(context)
            if (!ModelConfig.isOcrReady(context)) {
                triggerSnapshot()
                return@setOnClickListener
            }
            listener.onRequestScreenCapture()
        }

        btnScale.setOnClickListener {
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

        val savedZoom = ModelConfig.getCameraZoom(context, MODE_OCR)
        sliderZoom.progress = (savedZoom * 100f).roundToInt().coerceIn(0, 100)

        sliderZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val zoom = progress / 100f
                    camera?.cameraControl?.setLinearZoom(zoom)
                    ModelConfig.setCameraZoom(context, MODE_OCR, zoom)
                    HapticUtil.tick(context)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        btnShutter.setOnClickListener {
            HapticUtil.heavyClick(context)
            triggerSnapshot()
        }

        if (isDockedOnRight) {
            ocr.pivotX = ocrWidth.toFloat()
            ocr.translationX = (40 * density)
        } else {
            ocr.pivotX = 0f
            ocr.translationX = -(40 * density)
        }
        ocr.pivotY = (30 * density) // the bubble's centre now sits 30dp below the window's top
        ocr.alpha = 0f
        ocr.scaleX = 0.7f
        ocr.scaleY = 0.7f

        try {
            windowManager.addView(ocr, ocrWindowLayoutParams)
            isModeActive = true
            listener.onShowXButton()

            ocr.animate()
                .alpha(1f)
                .translationX(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(240)
                .setInterpolator(DecelerateInterpolator(1.5f))
                .start()

            startCameraForOcr(viewFinder)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add ocrWindowView", e)
        }
    }

    fun stop(
        hideX: Boolean = true,
        isDockedOnRight: Boolean = false
    ) {
        val ocr = ocrWindowView ?: return
        if (!isModeActive) return
        isModeActive = false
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
        ocr.animate().cancel()
        ocr.animate()
            .alpha(0f)
            .translationX(targetTranslationX)
            .scaleX(0.7f)
            .scaleY(0.7f)
            .setDuration(180)
            .withEndAction {
                if (windowManager.isViewAdded(ocr)) {
                    try {
                        windowManager.removeView(ocr)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to remove ocrWindowView", e)
                    }
                }
                if (ocrWindowView === ocr) {
                    ocrWindowView = null
                }
                listener.onOcrClosed(hideX)
            }
            .start()
    }

    fun toggle(
        anchorY: Int,
        isDockedOnRight: Boolean,
        screenWidth: Int,
        safeBottom: Int
    ) {
        if (isModeActive) {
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
        ModelConfig.setCameraEnlarged(context, MODE_OCR, enlarged)
        val ocr = ocrWindowView ?: return
        val lp = ocrWindowLayoutParams ?: return
        val density = context.resources.displayMetrics.density
        val bubbleWidthPx = (60 * density).toInt()
        val gap = (10 * density).toInt()

        val maxAvailableWidth = screenWidth - bubbleWidthPx - gap - (12 * density).toInt()
        val maxWindowWidth = (340 * density).toInt().coerceIn((200 * density).toInt(), maxAvailableWidth)
        val smallWidth = (250 * density).toInt().coerceAtMost(maxAvailableWidth)
        val targetWidth = if (enlarged) maxWindowWidth else smallWidth

        val rootPanel = ocr.findViewById<View>(R.id.layout_ocr_root) ?: return
        val cardSize = targetWidth - (16 * density).toInt()
        val cardPreview = ocr.findViewById<MaterialCardView>(R.id.card_ocr_preview)
        val btnScale = ocr.findViewById<android.widget.ImageView>(R.id.btn_ocr_scale)

        val maxCardSize = maxWindowWidth - (16 * density).toInt()
        val estimatedHeight = maxCardSize + (120 * density).toInt()
        val minAllowedY = windowManager.safeOverlayInsets(context).top
        val maxAllowedY = safeBottom - estimatedHeight - (8 * density).toInt()
        // top edge level with the bubble's top edge, like the quick phrases drawer
        val targetY = anchorY.coerceIn(minAllowedY, maxOf(minAllowedY, maxAllowedY))
        val targetGravity = if (isDockedOnRight) (Gravity.TOP or Gravity.RIGHT) else (Gravity.TOP or Gravity.LEFT)
        val targetX = bubbleWidthPx + gap

        if (isDockedOnRight && lp.width != targetWidth && windowManager.isViewAdded(ocr)) {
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
                context, windowManager, ocr, rootPanel,
                ocr.findViewById<PreviewView>(R.id.ocr_view_finder), cardPreview, newLp
            )
            if (swapped != null) {
                ocrWindowView = swapped
                ocrWindowLayoutParams = newLp
                swapped.findViewById<PreviewView>(R.id.ocr_view_finder)?.let {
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
            if (windowManager.isViewAdded(ocr)) {
                try {
                    windowManager.updateViewLayout(ocr, lp)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to update OCR window layout on setEnlarged", e)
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

        val ocr = ocrWindowView ?: return
        val lp = ocrWindowLayoutParams ?: return
        if (!isModeActive || !ocr.isAttachedToWindow) return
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
            windowManager.updateViewLayout(ocr, lp)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update OCR window layout", e)
        }
    }

    fun triggerSnapshot() {
        if (!ModelConfig.isOcrReady(context)) {
            ToastUtil.show(context, R.string.toast_ocr_model_not_downloaded)
            val intent = Intent(context, ImeSettingsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
            return
        }

        val viewFinder = ocrWindowView?.findViewById<PreviewView>(R.id.ocr_view_finder)
            ?: fallbackPreviewProvider()
            ?: return

        val rawBitmap = viewFinder.bitmap ?: run {
            ToastUtil.show(context, R.string.toast_camera_capture_failed)
            return
        }

        val maxDim = 1280
        val bitmap = if (rawBitmap.width > maxDim || rawBitmap.height > maxDim) {
            val scale = maxDim.toFloat() / maxOf(rawBitmap.width, rawBitmap.height)
            val newW = (rawBitmap.width * scale).toInt()
            val newH = (rawBitmap.height * scale).toInt()
            val scaled = Bitmap.createScaledBitmap(rawBitmap, newW, newH, true)
            if (scaled !== rawBitmap) {
                rawBitmap.recycle()
            }
            scaled
        } else {
            rawBitmap
        }

        showSnapshotView(bitmap)
    }

    /** 以螢幕截圖（已不含懸浮畫面）進入框選辨識流程。 */
    fun showScreenSnapshot(rawBitmap: Bitmap) {
        val maxDim = 2560
        val bitmap = if (rawBitmap.width > maxDim || rawBitmap.height > maxDim) {
            val scale = maxDim.toFloat() / maxOf(rawBitmap.width, rawBitmap.height)
            val scaled = Bitmap.createScaledBitmap(rawBitmap, (rawBitmap.width * scale).toInt(), (rawBitmap.height * scale).toInt(), true)
            if (scaled !== rawBitmap) rawBitmap.recycle()
            scaled
        } else rawBitmap
        showSnapshotView(bitmap)
    }

    fun updateSnapshotInsets() {
        val ocrView = ocrSnapshotView ?: return
        if (!isSnapshotActive) return
        val safeInsets = windowManager.safeOverlayInsets(context)
        ocrView.setPadding(safeInsets.left, safeInsets.top, safeInsets.right, safeInsets.bottom)
    }

    private fun showSnapshotView(bitmap: Bitmap) {
        detectJob?.cancel()
        detectJob = null
        recognizeJob?.cancel()
        recognizeJob = null
        currentSnapshotBitmap = bitmap

        if (ocrSnapshotView == null) {
            ocrSnapshotView = LayoutInflater.from(context).inflate(R.layout.layout_ocr_snapshot, null)
            ocrSnapshotView?.let { com.ping.verbead.ui.GlassStage.skin(it) }
        }
        val ocrView = ocrSnapshotView ?: return
        val safeInsets = windowManager.safeOverlayInsets(context)
        ocrView.setPadding(safeInsets.left, safeInsets.top, safeInsets.right, safeInsets.bottom)

        ocrSnapshotLayoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            SNAPSHOT_OVERLAY_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            allowDisplayCutout()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
        }

        ocrView.alpha = 1f
        snapshotBackCleanup?.invoke()
        snapshotBackCleanup = ocrView.installOverlayBackHandler {
            HapticUtil.click(context)
            dismissSnapshot(hideX = !isModeActive)
        }

        val ivSnapshot = ocrView.findViewById<ImageView>(R.id.iv_ocr_snapshot)
        val boxesOverlay = ocrView.findViewById<OcrBoxesOverlayView>(R.id.view_ocr_boxes)
        val btnCloseOcr = ocrView.findViewById<android.widget.ImageView>(R.id.btn_close_ocr)
        val btnRotateOcr = ocrView.findViewById<android.widget.ImageView>(R.id.btn_rotate_ocr)
        val tvStatus = ocrView.findViewById<TextView>(R.id.tv_ocr_status)
        val progress = ocrView.findViewById<ProgressBar>(R.id.progress_ocr)
        val frameContainer = ocrView.findViewById<View>(R.id.container_snapshot_frame)
        val bottomBar = ocrView.findViewById<LinearLayout>(R.id.layout_ocr_bottom_bar)
        val btnSelectAll = ocrView.findViewById<TextView>(R.id.btn_ocr_select_all)
        val btnClear = ocrView.findViewById<TextView>(R.id.btn_ocr_clear)
        val btnConfirm = ocrView.findViewById<TextView>(R.id.btn_ocr_confirm)

        ivSnapshot.setImageBitmap(bitmap)
        boxesOverlay.clearBoxes()
        bottomBar.visibility = View.GONE
        tvStatus.text = context.getString(R.string.ocr_snapshot_detecting)
        progress.visibility = View.VISIBLE

        btnCloseOcr.setOnClickListener {
            HapticUtil.click(context)
            dismissSnapshot(hideX = !isModeActive)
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
                tvStatus.text = context.getString(R.string.ocr_overlay_selected_count, count)
                btnConfirm.text = if (count == 1) context.getString(R.string.ocr_snapshot_recognize_and_input) else context.getString(R.string.ocr_overlay_confirm_with_count, count)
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
                tvStatus.text = context.getString(R.string.ocr_overlay_hint_select)
            }
        }

        boxesOverlay.onQuickConfirm = { selectedBox, _ ->
            HapticUtil.click(context)
            val currentBitmap = currentSnapshotBitmap ?: bitmap
            onOcrBoxesSelected(currentBitmap, listOf(selectedBox), tvStatus, progress)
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
            val selectedBoxes = boxesOverlay.getSelectedBoxes()
            if (selectedBoxes.isNotEmpty()) {
                val currentBitmap = currentSnapshotBitmap ?: bitmap
                onOcrBoxesSelected(currentBitmap, selectedBoxes, tvStatus, progress)
            }
        }

        fun startDetection(targetBitmap: Bitmap, statusPrefix: String = context.getString(R.string.ocr_snapshot_detecting)) {
            detectJob?.cancel()
            recognizeJob?.cancel()
            recognizeJob = null
            boxesOverlay.clearBoxes()
            bottomBar.animate().cancel()
            bottomBar.visibility = View.GONE
            tvStatus.text = statusPrefix
            progress.visibility = View.VISIBLE

            detectJob = scope.launch {
                try {
                    val engine = getOcrEngine()
                    val loaded = engine.load()
                    if (!loaded) {
                        if (!isSnapshotActive || currentSnapshotBitmap !== targetBitmap) return@launch
                        progress.visibility = View.GONE
                        val reason = engine.lastLoadError ?: context.getString(R.string.ocr_overlay_model_check_files)
                        tvStatus.text = context.getString(R.string.ocr_overlay_model_load_failed, reason)
                        return@launch
                    }

                    val detectedRects = withContext(Dispatchers.Default) {
                        engine.detectText(targetBitmap)
                    }

                    if (!isSnapshotActive || currentSnapshotBitmap !== targetBitmap) return@launch
                    progress.visibility = View.GONE
                    if (detectedRects.isEmpty()) {
                        tvStatus.text = context.getString(R.string.ocr_overlay_no_text_found)
                    } else {
                        tvStatus.text = context.getString(R.string.ocr_overlay_hint_select_count, detectedRects.size)
                        boxesOverlay.setDetectedBoxes(detectedRects, targetBitmap.width, targetBitmap.height)
                    }
                } catch (e: Throwable) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.e(TAG, "OCR detection error: ${e.message}", e)
                    if (!isSnapshotActive || currentSnapshotBitmap !== targetBitmap) return@launch
                    progress.visibility = View.GONE
                    tvStatus.text = context.getString(R.string.ocr_overlay_process_error, e.javaClass.simpleName, e.localizedMessage ?: e.message ?: context.getString(R.string.common_unknown_error))
                }
            }
        }

        btnRotateOcr?.setOnClickListener {
            HapticUtil.click(context)
            val current = currentSnapshotBitmap ?: return@setOnClickListener
            if (current.isRecycled) return@setOnClickListener

            val matrix = Matrix().apply { postRotate(180f) }
            val rotated = Bitmap.createBitmap(current, 0, 0, current.width, current.height, matrix, true)
            currentSnapshotBitmap = rotated

            ivSnapshot.setImageBitmap(rotated)
            startDetection(rotated, context.getString(R.string.ocr_overlay_rotated_redetecting))
        }

        frameContainer.alpha = 0f
        frameContainer.scaleX = 0.6f
        frameContainer.scaleY = 0.6f

        try {
            if (!windowManager.isViewAdded(ocrView)) {
                windowManager.addView(ocrView, ocrSnapshotLayoutParams)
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
            Log.e(TAG, "Failed to add ocrSnapshotView", e)
        }
    }

    private fun onOcrBoxesSelected(
        bitmap: Bitmap,
        boxes: List<OcrBoxesOverlayView.TextBoundingBox>,
        tvStatus: TextView,
        progress: ProgressBar
    ) {
        if (boxes.isEmpty() || recognizeJob?.isActive == true) return

        tvStatus.text = if (boxes.size == 1) context.getString(R.string.ocr_overlay_recognizing_one) else context.getString(R.string.ocr_overlay_recognizing_many, boxes.size)
        progress.visibility = View.VISIBLE

        recognizeJob = scope.launch {
            try {
                val engine = getOcrEngine()
                val recognizedBlocks = mutableListOf<OcrBlock>()
                withContext(Dispatchers.Default) {
                    for (box in boxes) {
                        val text = engine.recognizeBox(bitmap, box.originalRect)
                        if (text.isNotBlank()) {
                            recognizedBlocks.add(OcrBlock(text = text.trim(), rect = box.originalRect))
                        }
                    }
                }

                if (!isSnapshotActive || currentSnapshotBitmap !== bitmap) return@launch
                progress.visibility = View.GONE
                if (recognizedBlocks.isNotEmpty()) {
                    val sep = ModelConfig.ocrSeparator(context)
                    val pangu = ModelConfig.isOcrPanguSpacingEnabled(context)
                    val toTrad = ModelConfig.isOcrToTraditionalEnabled(context)
                    val processed = if (ModelConfig.isOcrSmartStitchEnabled(context)) {
                        // stitch() already applies CJK-Latin spacing and Traditional conversion itself
                        TextStitcher.stitch(
                            recognizedBlocks,
                            fallbackSep = sep,
                            panguSpacing = pangu,
                            toTraditional = toTrad
                        )
                    } else {
                        var joined = recognizedBlocks.joinToString(sep) { it.text }
                        if (pangu) joined = TextStitcher.applyPanguSpacing(joined)
                        if (toTrad) joined = ZhTwRules.toTaiwanTraditional(joined)
                        joined
                    }
                    HapticUtil.heavyClick(context)
                    listener.onOcrTextConfirmed(processed)
                } else {
                    tvStatus.text = context.getString(R.string.ocr_overlay_recognize_failed_retry)
                }
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e(TAG, "OCR recognition error: ${e.message}", e)
                if (!isSnapshotActive || currentSnapshotBitmap !== bitmap) return@launch
                progress.visibility = View.GONE
                tvStatus.text = context.getString(R.string.ocr_overlay_recognize_error, e.javaClass.simpleName, e.localizedMessage ?: e.message ?: context.getString(R.string.common_unknown_error))
            } finally {
                recognizeJob = null
            }
        }
    }

    fun dismissSnapshot(hideX: Boolean = true, immediate: Boolean = false): View? {
        detectJob?.cancel()
        detectJob = null
        recognizeJob?.cancel()
        recognizeJob = null
        snapshotBackCleanup?.invoke()
        snapshotBackCleanup = null
        val ocrView = ocrSnapshotView ?: return null
        if (!isSnapshotActive) return null
        isSnapshotActive = false
        ocrSnapshotView = null

        ocrView.animate().cancel()
        ocrView.clearFocus()
        ocrView.isFocusable = false
        ocrView.isFocusableInTouchMode = false

        // 立即釋放焦點與觸控，避免淡出動畫期間擋住底下應用的焦點欄位
        ocrSnapshotLayoutParams?.let { lp ->
            lp.flags = releaseOverlayFocusFlags(lp.flags)
            if (windowManager.isViewAdded(ocrView)) {
                runCatching { windowManager.updateViewLayout(ocrView, lp) }
            }
        }

        if (hideX) {
            listener.onHideXButton()
        }

        val ivSnapshot = ocrView.findViewById<ImageView>(R.id.iv_ocr_snapshot)
        ivSnapshot?.setImageBitmap(null)
        currentSnapshotBitmap = null

        if (immediate) {
            if (windowManager.isViewAdded(ocrView)) {
                try {
                    windowManager.removeView(ocrView)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to remove ocrSnapshotView immediately", e)
                }
            }
            listener.onSnapshotDismissed(hideX)
        } else {
            ocrView.animate()
                .alpha(0f)
                .setDuration(160)
                .withEndAction {
                    if (windowManager.isViewAdded(ocrView)) {
                        try {
                            windowManager.removeView(ocrView)
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to remove ocrSnapshotView", e)
                        }
                    }
                    listener.onSnapshotDismissed(hideX)
                }
                .start()
        }
        return ocrView
    }

    fun destroy() {
        detectJob?.cancel()
        detectJob = null
        recognizeJob?.cancel()
        recognizeJob = null
        try {
            cameraProvider?.unbindAll()
            camera = null
            previewUseCase = null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unbind camera in destroy", e)
        }
        cameraExecutor?.shutdown()
        cameraExecutor = null

        ppOcrEngine?.let { eng ->
            ppOcrEngine = null
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                runCatching { eng.releaseAsync() }
                    .onFailure { Log.w(TAG, "Failed to release ppOcrEngine in destroy", it) }
            }
        }

        dismissSnapshot(hideX = false, immediate = true)

        val ocr = ocrWindowView
        if (ocr != null && windowManager.isViewAdded(ocr)) {
            try {
                windowManager.removeView(ocr)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to remove ocrWindowView in destroy", e)
            }
        }
        ocrWindowView = null
        isModeActive = false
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
                    ModelConfig.setCameraZoom(context, MODE_OCR, newZoom)
                    return true
                }
            }
        )
        viewFinder.setOnTouchListener { _, event ->
            scaleGestureDetector.onTouchEvent(event)
            true
        }
    }

    private fun startCameraForOcr(viewFinder: PreviewView) {
        if (cameraExecutor == null || cameraExecutor?.isShutdown == true) {
            cameraExecutor = Executors.newSingleThreadExecutor()
        }

        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            if (!isModeActive || ocrWindowView?.findViewById<PreviewView>(R.id.ocr_view_finder) !== viewFinder) {
                return@addListener
            }
            try {
                cameraProvider = cameraProviderFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(viewFinder.surfaceProvider)
                }
                previewUseCase = preview

                val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
                cameraProvider?.unbindAll()
                camera = cameraProvider?.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    preview
                )
                val savedZoom = ModelConfig.getCameraZoom(context, MODE_OCR)
                camera?.cameraControl?.setLinearZoom(savedZoom)
                if (isFlashOn) camera?.cameraControl?.enableTorch(true)
                val sliderZoom = ocrWindowView?.findViewById<SeekBar>(R.id.slider_ocr_zoom)
                if (sliderZoom != null) {
                    setupPinchToZoom(viewFinder, sliderZoom)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Camera initialization for OCR failed: ${e.message}", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }
}
