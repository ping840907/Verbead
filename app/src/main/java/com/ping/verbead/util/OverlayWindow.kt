package com.ping.verbead.util

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

/**
 * 讓懸浮視窗的座標以「完整螢幕」為準，包含畫面缺口（瀏海、挖孔）那一側。
 *
 * 沒設定時，橫屏且缺口在左右短邊的手機會把視窗框往內縮一個缺口寬度，
 * 結果貼左的球離螢幕邊緣空了一截，而懸浮球與預覽、選單、抽屜等視窗又都是用同一組座標推算，
 * 位置就全部對不齊。所有懸浮視窗都要套用，才會共用同一個座標原點。
 */
fun WindowManager.LayoutParams.allowDisplayCutout(): WindowManager.LayoutParams {
    when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }
    return this
}

/** 取得避開狀態列、導航列與螢幕挖孔的安全邊距（不受全螢幕隱藏狀態列影響）。 */
fun WindowManager.safeOverlayInsets(context: Context): Rect {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val insets = currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.statusBars() or
                WindowInsets.Type.navigationBars() or
                WindowInsets.Type.displayCutout()
        )
        return Rect(insets.left, insets.top, insets.right, insets.bottom)
    }
    val res = context.resources
    val statusId = res.getIdentifier("status_bar_height", "dimen", "android")
    val navId = res.getIdentifier("navigation_bar_height", "dimen", "android")
    val top = if (statusId > 0) res.getDimensionPixelSize(statusId) else (24 * res.displayMetrics.density).toInt()
    val bottom = if (navId > 0) res.getDimensionPixelSize(navId) else 0
    return Rect(0, top, 0, bottom)
}

/**
 * Full-screen snapshot overlay flags: focusable so Back key / gesture can dismiss it,
 * while FLAG_ALT_FOCUSABLE_IM keeps it from disturbing the underlying app's IME session.
 */
const val SNAPSHOT_OVERLAY_FLAGS: Int =
    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
        WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM

/**
 * Releases window focus and touch from a snapshot overlay.
 * Clears FLAG_ALT_FOCUSABLE_IM when adding FLAG_NOT_FOCUSABLE, because the combined
 * pair inverts WindowManager.LayoutParams.mayUseInputMethod() back to true.
 */
fun releaseOverlayFocusFlags(flags: Int): Int =
    (flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()) or
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

/**
 * 讓全螢幕懸浮視窗可攔截系統返回手勢 / 返回鍵（支援 Android 13+ OnBackInvokedCallback 與舊版 KEYCODE_BACK）。
 * 回傳清理函式，請於視窗關閉前呼叫以取消註冊。
 */
fun View.installOverlayBackHandler(onBack: () -> Unit): () -> Unit {
    isFocusable = true
    isFocusableInTouchMode = true

    setOnKeyListener { _, keyCode, event ->
        if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            onBack()
            true
        } else {
            false
        }
    }

    var backCallback: OnBackInvokedCallback? = null
    var attachListener: View.OnAttachStateChangeListener? = null

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val cb = OnBackInvokedCallback { onBack() }
        backCallback = cb
        fun register() {
            runCatching {
                findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    cb
                )
            }
        }
        if (isAttachedToWindow) {
            register()
            requestFocus()
        } else {
            val l = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    register()
                    v.requestFocus()
                }
                override fun onViewDetachedFromWindow(v: View) {
                    runCatching { v.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb) }
                }
            }
            attachListener = l
            addOnAttachStateChangeListener(l)
        }
    } else {
        post { requestFocus() }
    }

    return {
        setOnKeyListener(null)
        clearFocus()
        isFocusable = false
        isFocusableInTouchMode = false
        attachListener?.let { removeOnAttachStateChangeListener(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backCallback?.let { cb ->
                runCatching { findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb) }
            }
        }
    }
}
