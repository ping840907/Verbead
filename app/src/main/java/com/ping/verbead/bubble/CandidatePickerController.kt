package com.ping.verbead.bubble

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.ping.verbead.R
import com.ping.verbead.engine.AsrDiff
import com.ping.verbead.ui.GlassLinearLayout
import com.ping.verbead.ui.GlassStage
import com.ping.verbead.util.HapticUtil
import com.ping.verbead.util.allowDisplayCutout
import com.ping.verbead.util.isViewAdded
import com.ping.verbead.util.safeOverlayInsets

/**
 * Floating card anchored beside the bubble that shows the live composed sentence and lets the user
 * pick only the divergent word/phrase segments between two ASR models before submitting.
 */
class CandidatePickerController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val listener: Listener,
) {
    interface Listener {
        fun onCandidateSelected(text: String)
        fun onCandidatesDismissed()
    }

    private var rootView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var currentIsDockedOnRight: Boolean = true

    @Volatile
    var isActive: Boolean = false
        private set

    fun show(
        diff: AsrDiff.Result,
        anchorY: Int,
        isDockedOnRight: Boolean,
        screenWidth: Int,
        safeBottom: Int,
    ) {
        if (!diff.hasDifferences) return
        removeImmediate()

        val view = LayoutInflater.from(context).inflate(R.layout.layout_floating_candidates, null).also {
            GlassStage.skin(it)
        }
        val rootPanel = view.findViewById<GlassLinearLayout>(R.id.layout_candidates_root)
        rootPanel?.refreshPanelStyle()

        val density = context.resources.displayMetrics.density
        val bubbleWidthPx = (60 * density).toInt()
        val gap = (10 * density).toInt()
        val maxAvailableWidth = screenWidth - bubbleWidthPx - gap - (12 * density).toInt()
        val panelWidth = (284 * density).toInt().coerceIn((200 * density).toInt(), maxOf((200 * density).toInt(), maxAvailableWidth))
        (rootPanel?.layoutParams as? FrameLayout.LayoutParams)?.width = panelWidth

        val btnClose = view.findViewById<View>(R.id.btn_close_candidates)
        btnClose?.setOnClickListener {
            HapticUtil.click(context)
            dismiss(animated = true, notifyListener = true)
        }

        val tvComposed = view.findViewById<TextView>(R.id.tv_candidates_composed)
        val tvLegendPrimary = view.findViewById<TextView>(R.id.tv_legend_primary)
        val tvLegendSecondary = view.findViewById<TextView>(R.id.tv_legend_secondary)
        val scrollDiffs = view.findViewById<ScrollView>(R.id.scroll_candidates_diffs)
        val listContainer = view.findViewById<LinearLayout>(R.id.layout_candidates_list)
        val btnConfirm = view.findViewById<TextView>(R.id.btn_confirm_candidates)

        val diffs = diff.diffs
        val choices = IntArray(diffs.size) { 0 } // default to primary (Final) model
        val omitText = context.getString(R.string.floating_candidates_omit)
        val highlightColor = Color.parseColor("#9ECAFF")

        val rowViews = ArrayList<Pair<TextView, TextView>>(diffs.size)

        fun stylePill(tv: TextView, selected: Boolean, isEmpty: Boolean) {
            tv.setBackgroundResource(if (selected) R.drawable.bg_candidate_pill_selected else R.drawable.bg_candidate_item)
            tv.setTextColor(if (selected) 0xFFFFFFFF.toInt() else 0xCCFFFFFF.toInt())
            val style = when {
                isEmpty && selected -> Typeface.BOLD_ITALIC
                isEmpty -> Typeface.ITALIC
                selected -> Typeface.BOLD
                else -> Typeface.NORMAL
            }
            tv.setTypeface(null, style)
        }

        fun updateComposedPreview() {
            val (assembled, ranges) = diff.assembleWithHighlights(choices)
            val ssb = SpannableStringBuilder(assembled)
            for (r in ranges) {
                val start = r.first.coerceIn(0, ssb.length)
                val end = (r.last + 1).coerceIn(start, ssb.length)
                if (end > start) {
                    ssb.setSpan(ForegroundColorSpan(highlightColor), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            tvComposed.text = ssb
        }

        fun refreshAllRows() {
            for (idx in diffs.indices) {
                val (pView, sView) = rowViews[idx]
                val seg = diffs[idx]
                stylePill(pView, choices[idx] == 0, seg.primary.isEmpty())
                stylePill(sView, choices[idx] == 1, seg.secondary.isEmpty())
            }
            updateComposedPreview()
        }

        tvLegendPrimary.text = diff.primaryLabel.ifBlank { "A" }
        tvLegendSecondary.text = diff.secondaryLabel.ifBlank { "B" }
        tvLegendPrimary.setOnClickListener {
            HapticUtil.click(context)
            choices.fill(0)
            refreshAllRows()
        }
        tvLegendSecondary.setOnClickListener {
            HapticUtil.click(context)
            choices.fill(1)
            refreshAllRows()
        }

        val inflater = LayoutInflater.from(context)
        for ((idx, seg) in diffs.withIndex()) {
            val row = inflater.inflate(R.layout.item_asr_diff_row, listContainer, false)
            val tvPrimary = row.findViewById<TextView>(R.id.tv_diff_primary)
            val tvSecondary = row.findViewById<TextView>(R.id.tv_diff_secondary)
            tvPrimary.text = seg.primary.ifEmpty { omitText }
            tvSecondary.text = seg.secondary.ifEmpty { omitText }
            rowViews.add(tvPrimary to tvSecondary)

            tvPrimary.setOnClickListener {
                if (choices[idx] != 0) {
                    HapticUtil.tick(context)
                    choices[idx] = 0
                    stylePill(tvPrimary, true, seg.primary.isEmpty())
                    stylePill(tvSecondary, false, seg.secondary.isEmpty())
                    updateComposedPreview()
                }
            }
            tvSecondary.setOnClickListener {
                if (choices[idx] != 1) {
                    HapticUtil.tick(context)
                    choices[idx] = 1
                    stylePill(tvPrimary, false, seg.primary.isEmpty())
                    stylePill(tvSecondary, true, seg.secondary.isEmpty())
                    updateComposedPreview()
                }
            }
            listContainer.addView(row)
        }

        // Cap scrollable diff list height when there are many divergent chunks
        if (diffs.size > 4) {
            scrollDiffs.layoutParams = (scrollDiffs.layoutParams as LinearLayout.LayoutParams).apply {
                height = (180 * density).toInt()
            }
        }

        refreshAllRows()

        btnConfirm.setOnClickListener {
            HapticUtil.click(context)
            val composed = diff.assemble(choices)
            dismiss(animated = true, notifyListener = false)
            listener.onCandidateSelected(composed)
        }

        val estimatedRowsHeight = minOf(diffs.size, 4) * 44
        val estimatedHeight = (176 + estimatedRowsHeight) * density
        val minAllowedY = windowManager.safeOverlayInsets(context).top
        val maxAllowedY = safeBottom - estimatedHeight.toInt() - (8 * density).toInt()
        val targetY = anchorY.coerceIn(minAllowedY, maxOf(minAllowedY, maxAllowedY))

        val lp = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            allowDisplayCutout()
            gravity = if (isDockedOnRight) Gravity.TOP or Gravity.RIGHT else Gravity.TOP or Gravity.LEFT
            x = bubbleWidthPx + gap
            y = targetY
        }

        currentIsDockedOnRight = isDockedOnRight
        rootView = view
        layoutParams = lp

        view.pivotX = if (isDockedOnRight) panelWidth.toFloat() else 0f
        view.pivotY = 24f * density
        view.translationX = if (isDockedOnRight) 32f * density else -32f * density
        view.alpha = 0f
        view.scaleX = 0.82f
        view.scaleY = 0.82f

        try {
            windowManager.addView(view, lp)
            isActive = true
            view.animate()
                .alpha(1f)
                .translationX(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(200)
                .setInterpolator(DecelerateInterpolator(1.5f))
                .start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add candidate picker window", e)
            rootView = null
            layoutParams = null
            isActive = false
        }
    }

    fun updatePosition(
        anchorY: Int,
        isDockedOnRight: Boolean,
        screenWidth: Int,
        safeBottom: Int,
    ) {
        val view = rootView ?: return
        val lp = layoutParams ?: return
        if (!isActive || !view.isAttachedToWindow) return

        currentIsDockedOnRight = isDockedOnRight
        val density = context.resources.displayMetrics.density
        val bubbleWidthPx = (60 * density).toInt()
        val gap = (10 * density).toInt()
        val panelHeight = view.height.takeIf { it > 0 } ?: (240 * density).toInt()
        val minAllowedY = windowManager.safeOverlayInsets(context).top
        val maxAllowedY = safeBottom - panelHeight - (8 * density).toInt()

        lp.gravity = if (isDockedOnRight) Gravity.TOP or Gravity.RIGHT else Gravity.TOP or Gravity.LEFT
        lp.x = bubbleWidthPx + gap
        lp.y = anchorY.coerceIn(minAllowedY, maxOf(minAllowedY, maxAllowedY))
        try {
            windowManager.updateViewLayout(view, lp)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update candidate picker position", e)
        }
    }

    fun refreshStyle() {
        rootView?.findViewById<GlassLinearLayout>(R.id.layout_candidates_root)?.refreshPanelStyle()
    }

    fun dismiss(animated: Boolean = true, notifyListener: Boolean = false) {
        val view = rootView ?: return
        if (!isActive) return
        isActive = false

        if (!animated) {
            removeImmediate()
            if (notifyListener) listener.onCandidatesDismissed()
            return
        }

        val density = context.resources.displayMetrics.density
        val targetTx = if (currentIsDockedOnRight) 32f * density else -32f * density
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .translationX(targetTx)
            .scaleX(0.82f)
            .scaleY(0.82f)
            .setDuration(150)
            .withEndAction {
                if (windowManager.isViewAdded(view)) {
                    runCatching { windowManager.removeView(view) }
                }
                if (rootView === view) {
                    rootView = null
                    layoutParams = null
                }
                if (notifyListener) listener.onCandidatesDismissed()
            }
            .start()
    }

    fun destroy() {
        removeImmediate()
    }

    private fun removeImmediate() {
        isActive = false
        rootView?.let { existing ->
            existing.animate().cancel()
            if (windowManager.isViewAdded(existing)) {
                runCatching { windowManager.removeViewImmediate(existing) }
            }
        }
        rootView = null
        layoutParams = null
    }

    private companion object {
        const val TAG = "CandidatePickerCtrl"
    }
}
