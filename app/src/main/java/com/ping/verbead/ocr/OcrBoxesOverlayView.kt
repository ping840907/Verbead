package com.ping.verbead.ocr

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.ping.verbead.util.HapticUtil
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Overlay view that renders detected PP-OCR bounding boxes on top of the frozen camera snapshot.
 * Supports multi-selection with numbered order badges, select-all, finger drag-box marquee selection,
 * and double-tap quick confirm.
 */
class OcrBoxesOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class TextBoundingBox(
        val originalRect: RectF,
        var displayRect: RectF = RectF(),
        val confidence: Float = 1.0f
    )

    companion object {
        /**
         * Resolution-independent reading-order clustering for OCR bounding boxes.
         * Uses overlap ratios instead of fixed pixel buckets so high-res screenshots keep exact row/column order.
         */
        fun sortRectIndicesInReadingOrder(rects: List<RectF>, indices: Collection<Int>): List<Int> {
            if (indices.isEmpty()) return emptyList()
            val verticalCount = rects.count { (it.bottom - it.top) > (it.right - it.left) * 1.1f }
            val isMostlyVertical = verticalCount > rects.size / 2

            if (isMostlyVertical) {
                val sortedByX = indices.sortedByDescending { (rects[it].left + rects[it].right) * 0.5f }
                val columns = mutableListOf<MutableList<Int>>()
                for (idx in sortedByX) {
                    val r = rects[idx]
                    val col = columns.lastOrNull { group ->
                        val colLeft = group.minOf { rects[it].left }
                        val colRight = group.maxOf { rects[it].right }
                        val colW = (colRight - colLeft).coerceAtLeast(1f)
                        val rW = (r.right - r.left).coerceAtLeast(1f)
                        val overlap = min(colRight, r.right) - max(colLeft, r.left)
                        overlap >= 0.4f * min(colW, rW)
                    }
                    if (col != null) {
                        col.add(idx)
                    } else {
                        columns.add(mutableListOf(idx))
                    }
                }
                return columns.flatMap { col -> col.sortedBy { rects[it].top } }
            } else {
                val sortedByY = indices.sortedBy { (rects[it].top + rects[it].bottom) * 0.5f }
                val rows = mutableListOf<MutableList<Int>>()
                for (idx in sortedByY) {
                    val r = rects[idx]
                    val row = rows.lastOrNull { group ->
                        val rowTop = group.minOf { rects[it].top }
                        val rowBottom = group.maxOf { rects[it].bottom }
                        val rowH = (rowBottom - rowTop).coerceAtLeast(1f)
                        val rH = (r.bottom - r.top).coerceAtLeast(1f)
                        val overlap = min(rowBottom, r.bottom) - max(rowTop, r.top)
                        overlap >= 0.4f * min(rowH, rH)
                    }
                    if (row != null) {
                        row.add(idx)
                    } else {
                        rows.add(mutableListOf(idx))
                    }
                }
                return rows.flatMap { row -> row.sortedBy { rects[it].left } }
            }
        }
    }

    private val boxes = mutableListOf<TextBoundingBox>()
    private var sourceRects: List<RectF> = emptyList()
    private var sourceBitmapWidth: Int = 0
    private var sourceBitmapHeight: Int = 0
    // Preserves selection sequence (order of selection: 1st, 2nd, 3rd...)
    private val selectedIndices = mutableListOf<Int>()

    var onSelectionChanged: ((List<Int>) -> Unit)? = null
    var onQuickConfirm: ((TextBoundingBox, Int) -> Unit)? = null

    private var lastTapTime = 0L
    private var lastTappedIndex = -1

    private val density = resources.displayMetrics.density

    // Marquee drag-selection state
    private var startX = 0f
    private var startY = 0f
    private var isDragging = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val marqueeRect = RectF()
    private val dragCandidateIndices = mutableSetOf<Int>()

    private val boxBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = 0xFF64B5F6.toInt() // Light blue
    }

    private val boxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x2664B5F6 // Translucent light blue
    }

    private val selectedBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        color = 0xFF4CAF50.toInt() // Vivid green
    }

    private val selectedFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x4D4CAF50 // Translucent green
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF4CAF50.toInt()
    }

    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = 0xFFFFFFFF.toInt()
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 11f * density
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    private val marqueeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x264CAF50 // Translucent green fill (~15%)
    }

    private val marqueeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = 0xFF4CAF50.toInt()
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
    }

    fun setBoxes(newBoxes: List<TextBoundingBox>) {
        boxes.clear()
        boxes.addAll(newBoxes)
        selectedIndices.clear()
        dragCandidateIndices.clear()
        marqueeRect.set(0f, 0f, 0f, 0f)
        isDragging = false
        lastTappedIndex = -1
        lastTapTime = 0L
        invalidate()
        onSelectionChanged?.invoke(emptyList())
    }

    private fun computeDisplayRect(r: RectF, vw: Int, vh: Int, bitmapWidth: Int, bitmapHeight: Int): RectF {
        val scale = minOf(vw.toFloat() / bitmapWidth, vh.toFloat() / bitmapHeight)
        val dw = bitmapWidth * scale
        val dh = bitmapHeight * scale
        val dx = (vw - dw) / 2f
        val dy = (vh - dh) / 2f
        return RectF(
            dx + r.left * scale,
            dy + r.top * scale,
            dx + r.right * scale,
            dy + r.bottom * scale
        )
    }

    private fun remapDisplayRects(preserveSelection: Boolean) {
        val vw = width
        val vh = height
        if (vw <= 0 || vh <= 0 || sourceBitmapWidth <= 0 || sourceBitmapHeight <= 0) return
        if (preserveSelection && boxes.isNotEmpty()) {
            for (box in boxes) {
                box.displayRect = computeDisplayRect(box.originalRect, vw, vh, sourceBitmapWidth, sourceBitmapHeight)
            }
            invalidate()
        } else if (sourceRects.isNotEmpty()) {
            val mapped = sourceRects.map { r ->
                TextBoundingBox(r, computeDisplayRect(r, vw, vh, sourceBitmapWidth, sourceBitmapHeight))
            }
            setBoxes(mapped)
        }
    }

    fun setDetectedBoxes(rects: List<RectF>, bitmapWidth: Int, bitmapHeight: Int) {
        sourceRects = rects.map { RectF(it) }
        sourceBitmapWidth = bitmapWidth
        sourceBitmapHeight = bitmapHeight
        selectedIndices.clear()
        dragCandidateIndices.clear()
        marqueeRect.set(0f, 0f, 0f, 0f)
        isDragging = false
        lastTappedIndex = -1
        lastTapTime = 0L
        if (width > 0 && height > 0 && bitmapWidth > 0 && bitmapHeight > 0) {
            remapDisplayRects(preserveSelection = false)
        } else {
            boxes.clear()
            invalidate()
            onSelectionChanged?.invoke(emptyList())
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && sourceRects.isNotEmpty()) {
            remapDisplayRects(preserveSelection = boxes.isNotEmpty())
        }
    }

    fun clearBoxes() {
        boxes.clear()
        sourceRects = emptyList()
        sourceBitmapWidth = 0
        sourceBitmapHeight = 0
        selectedIndices.clear()
        dragCandidateIndices.clear()
        marqueeRect.set(0f, 0f, 0f, 0f)
        isDragging = false
        lastTappedIndex = -1
        lastTapTime = 0L
        invalidate()
        onSelectionChanged?.invoke(emptyList())
    }

    fun getSelectedBoxes(): List<TextBoundingBox> =
        selectedIndices.mapNotNull { boxes.getOrNull(it) }

    /**
     * Sorts a collection of box indices according to natural reading order:
     * - For predominantly vertical columns: sorted right-to-left, top-to-bottom.
     * - For horizontal lines: sorted top-to-bottom, left-to-right.
     */
    fun sortIndicesInReadingOrder(indices: Collection<Int>): List<Int> =
        sortRectIndicesInReadingOrder(boxes.map { it.originalRect }, indices)

    /**
     * Selects all detected boxes in natural reading order.
     */
    fun selectAll() {
        if (boxes.isEmpty()) return
        selectedIndices.clear()
        selectedIndices.addAll(sortIndicesInReadingOrder(boxes.indices.toList()))
        invalidate()
        onSelectionChanged?.invoke(selectedIndices.toList())
    }

    fun clearSelection() {
        selectedIndices.clear()
        dragCandidateIndices.clear()
        marqueeRect.set(0f, 0f, 0f, 0f)
        isDragging = false
        invalidate()
        onSelectionChanged?.invoke(emptyList())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val badgeRadius = 10f * density
        val textYOffset = (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f

        // Precompute candidate ordering during active drag for badge numbering
        val orderedCandidates = if (isDragging && dragCandidateIndices.isNotEmpty()) {
            sortIndicesInReadingOrder(dragCandidateIndices)
        } else {
            emptyList()
        }

        for (i in boxes.indices) {
            val box = boxes[i]
            val selectionOrder = selectedIndices.indexOf(i)
            val isPermanentlySelected = (selectionOrder >= 0)
            val candidateOrder = orderedCandidates.indexOf(i)
            val isCandidate = (candidateOrder >= 0)
            val isSelected = isPermanentlySelected || isCandidate
            val rect = box.displayRect

            val fill = if (isSelected) selectedFillPaint else boxFillPaint
            val border = if (isSelected) selectedBorderPaint else boxBorderPaint

            canvas.drawRoundRect(rect, 6f * density, 6f * density, fill)
            canvas.drawRoundRect(rect, 6f * density, 6f * density, border)

            if (isSelected) {
                val badgeNum = if (isPermanentlySelected) {
                    selectionOrder + 1
                } else {
                    selectedIndices.size + candidateOrder + 1
                }

                // Draw numbered sequence badge at top-left corner
                val badgeX = max(badgeRadius + 2f * density, min(width - badgeRadius - 2f * density, rect.left + badgeRadius))
                val badgeY = max(badgeRadius + 2f * density, min(height - badgeRadius - 2f * density, rect.top + badgeRadius))

                canvas.drawCircle(badgeX, badgeY, badgeRadius, badgeBgPaint)
                canvas.drawCircle(badgeX, badgeY, badgeRadius, badgeStrokePaint)
                canvas.drawText("$badgeNum", badgeX, badgeY - textYOffset, badgeTextPaint)
            }
        }

        // Draw active marquee selection rectangle
        if (isDragging && !marqueeRect.isEmpty) {
            canvas.drawRoundRect(marqueeRect, 4f * density, 4f * density, marqueeFillPaint)
            canvas.drawRoundRect(marqueeRect, 4f * density, 4f * density, marqueeBorderPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
                isDragging = false
                dragCandidateIndices.clear()
                marqueeRect.set(0f, 0f, 0f, 0f)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val curX = event.x
                val curY = event.y
                val dx = abs(curX - startX)
                val dy = abs(curY - startY)

                if (!isDragging && (dx > touchSlop || dy > touchSlop)) {
                    isDragging = true
                    HapticUtil.tick(context)
                }

                if (isDragging) {
                    marqueeRect.set(
                        min(startX, curX),
                        min(startY, curY),
                        max(startX, curX),
                        max(startY, curY)
                    )

                    // Find which unselected boxes intersect with the marquee rectangle
                    val newlyIntersected = mutableSetOf<Int>()
                    for (i in boxes.indices) {
                        val box = boxes[i]
                        if (!selectedIndices.contains(i)) {
                            if (RectF.intersects(box.displayRect, marqueeRect)) {
                                newlyIntersected.add(i)
                            }
                        }
                    }

                    if (newlyIntersected != dragCandidateIndices) {
                        val addedAny = (newlyIntersected - dragCandidateIndices).isNotEmpty()
                        dragCandidateIndices.clear()
                        dragCandidateIndices.addAll(newlyIntersected)
                        if (addedAny) {
                            HapticUtil.tick(context)
                        }
                        invalidate()
                    }
                    return true
                }
            }

            MotionEvent.ACTION_UP -> {
                if (isDragging) {
                    isDragging = false
                    marqueeRect.set(0f, 0f, 0f, 0f)
                    lastTappedIndex = -1
                    lastTapTime = 0L

                    if (dragCandidateIndices.isNotEmpty()) {
                        val sortedNewCandidates = sortIndicesInReadingOrder(dragCandidateIndices)
                        for (idx in sortedNewCandidates) {
                            if (!selectedIndices.contains(idx)) {
                                selectedIndices.add(idx)
                            }
                        }
                        dragCandidateIndices.clear()
                        HapticUtil.click(context)
                        invalidate()
                        onSelectionChanged?.invoke(selectedIndices.toList())
                    } else {
                        invalidate()
                    }
                    return true
                }

                // Normal tap / double-tap handling: exact containment first, then nearest padded box
                val touchX = event.x
                val touchY = event.y
                val exactHit = boxes.indexOfFirst { it.displayRect.contains(touchX, touchY) }
                val hitIndex = if (exactHit >= 0) {
                    exactHit
                } else {
                    val pad = 8f * density
                    var bestIdx = -1
                    var bestDistSq = Float.MAX_VALUE
                    for (i in boxes.indices) {
                        val r = boxes[i].displayRect
                        if (touchX >= r.left - pad && touchX <= r.right + pad &&
                            touchY >= r.top - pad && touchY <= r.bottom + pad
                        ) {
                            val dx = touchX - r.centerX()
                            val dy = touchY - r.centerY()
                            val distSq = dx * dx + dy * dy
                            if (distSq < bestDistSq) {
                                bestDistSq = distSq
                                bestIdx = i
                            }
                        }
                    }
                    bestIdx
                }

                if (hitIndex >= 0) {
                    val now = SystemClock.uptimeMillis()
                    val isDoubleTap = (hitIndex == lastTappedIndex && now - lastTapTime < 350)
                    lastTapTime = now
                    lastTappedIndex = hitIndex

                    if (isDoubleTap) {
                        // Double tap: immediately quick confirm this single box
                        HapticUtil.click(context)
                        selectedIndices.clear()
                        selectedIndices.add(hitIndex)
                        invalidate()
                        onSelectionChanged?.invoke(selectedIndices.toList())
                        onQuickConfirm?.invoke(boxes[hitIndex], hitIndex)
                        return true
                    }

                    // Single tap: toggle selection
                    HapticUtil.tick(context)
                    if (selectedIndices.contains(hitIndex)) {
                        selectedIndices.remove(hitIndex)
                    } else {
                        selectedIndices.add(hitIndex)
                    }
                    invalidate()
                    onSelectionChanged?.invoke(selectedIndices.toList())
                    return true
                } else {
                    lastTappedIndex = -1
                    lastTapTime = 0L
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    isDragging = false
                    marqueeRect.set(0f, 0f, 0f, 0f)
                    dragCandidateIndices.clear()
                    invalidate()
                }
            }
        }
        return true
    }
}
