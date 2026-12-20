package com.ping.verbead.util

import android.text.InputType

/**
 * Pure policy helpers for deciding whether the accessibility IME channel is usable
 * and whether the underlying editor has regained focus after dismissing a focusable overlay.
 */
object InputFocusPolicy {

    enum class Decision {
        WAIT,
        READY_NOW,
        TIMED_OUT
    }

    fun isUsableImeEditorInfo(
        editorPackageName: String?,
        inputType: Int,
        ownPackageName: String,
        isPassword: Boolean
    ): Boolean {
        if (isPassword) return false
        if (editorPackageName == ownPackageName && inputType == InputType.TYPE_NULL) {
            return false
        }
        return true
    }

    fun evaluateReadiness(
        overlayStillFocused: Boolean,
        preferIme: Boolean,
        hasUsableIme: Boolean,
        hasLiveFocusedEditableNode: Boolean,
        elapsedMs: Long,
        imeGraceMs: Long = 280L,
        timeoutMs: Long = 600L
    ): Decision {
        if (elapsedMs >= timeoutMs) return Decision.TIMED_OUT
        if (overlayStillFocused) return Decision.WAIT
        return if (preferIme) {
            when {
                hasUsableIme -> Decision.READY_NOW
                elapsedMs >= imeGraceMs && hasLiveFocusedEditableNode -> Decision.READY_NOW
                else -> Decision.WAIT
            }
        } else {
            if (hasLiveFocusedEditableNode) Decision.READY_NOW else Decision.WAIT
        }
    }
}
