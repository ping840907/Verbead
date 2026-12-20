package com.ping.verbead.util

import android.text.InputType
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputFocusPolicyTest {

    private val ownPkg = "com.ping.verbead.debug"
    private val otherPkg = "com.example.notes"

    @Test
    fun snapshotOverlayFlagsKeepAltFocusableImAndAreFocusable() {
        assertTrue((SNAPSHOT_OVERLAY_FLAGS and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM) != 0)
        assertEquals(0, SNAPSHOT_OVERLAY_FLAGS and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
    }

    @Test
    fun releaseOverlayFocusFlagsClearsAltFocusableImAndBlocksFocusAndTouch() {
        val released = releaseOverlayFocusFlags(SNAPSHOT_OVERLAY_FLAGS)
        assertEquals(0, released and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        assertTrue((released and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0)
        assertTrue((released and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0)
    }

    @Test
    fun isUsableImeEditorInfoRejectsOwnPackageTypeNull() {
        assertFalse(
            InputFocusPolicy.isUsableImeEditorInfo(
                editorPackageName = ownPkg,
                inputType = InputType.TYPE_NULL,
                ownPackageName = ownPkg,
                isPassword = false
            )
        )
    }

    @Test
    fun isUsableImeEditorInfoAllowsOwnPackageRealTextEditor() {
        assertTrue(
            InputFocusPolicy.isUsableImeEditorInfo(
                editorPackageName = ownPkg,
                inputType = InputType.TYPE_CLASS_TEXT,
                ownPackageName = ownPkg,
                isPassword = false
            )
        )
    }

    @Test
    fun isUsableImeEditorInfoAllowsExternalTypeNull() {
        assertTrue(
            InputFocusPolicy.isUsableImeEditorInfo(
                editorPackageName = otherPkg,
                inputType = InputType.TYPE_NULL,
                ownPackageName = ownPkg,
                isPassword = false
            )
        )
    }

    @Test
    fun isUsableImeEditorInfoRejectsPasswordFields() {
        assertFalse(
            InputFocusPolicy.isUsableImeEditorInfo(
                editorPackageName = otherPkg,
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                ownPackageName = ownPkg,
                isPassword = true
            )
        )
    }

    @Test
    fun isUsableImeEditorInfoAllowsNormalExternalEditor() {
        assertTrue(
            InputFocusPolicy.isUsableImeEditorInfo(
                editorPackageName = otherPkg,
                inputType = InputType.TYPE_CLASS_TEXT,
                ownPackageName = ownPkg,
                isPassword = false
            )
        )
    }

    @Test
    fun evaluateReadinessWaitsWhileOverlayStillFocused() {
        val decision = InputFocusPolicy.evaluateReadiness(
            overlayStillFocused = true,
            preferIme = true,
            hasUsableIme = true,
            hasLiveFocusedEditableNode = true,
            elapsedMs = 100L
        )
        assertEquals(InputFocusPolicy.Decision.WAIT, decision)
    }

    @Test
    fun evaluateReadinessReturnsReadyWhenPreferredImeIsUsable() {
        val decision = InputFocusPolicy.evaluateReadiness(
            overlayStillFocused = false,
            preferIme = true,
            hasUsableIme = true,
            hasLiveFocusedEditableNode = false,
            elapsedMs = 40L
        )
        assertEquals(InputFocusPolicy.Decision.READY_NOW, decision)
    }

    @Test
    fun evaluateReadinessWaitsForImeGraceEvenIfEditableNodeExists() {
        assertEquals(
            InputFocusPolicy.Decision.WAIT,
            InputFocusPolicy.evaluateReadiness(
                overlayStillFocused = false,
                preferIme = true,
                hasUsableIme = false,
                hasLiveFocusedEditableNode = true,
                elapsedMs = 200L,
                imeGraceMs = 280L,
                timeoutMs = 600L
            )
        )
        assertEquals(
            InputFocusPolicy.Decision.READY_NOW,
            InputFocusPolicy.evaluateReadiness(
                overlayStillFocused = false,
                preferIme = true,
                hasUsableIme = false,
                hasLiveFocusedEditableNode = true,
                elapsedMs = 280L,
                imeGraceMs = 280L,
                timeoutMs = 600L
            )
        )
    }

    @Test
    fun evaluateReadinessUsesEditableNodeImmediatelyWhenNotPreferringIme() {
        assertEquals(
            InputFocusPolicy.Decision.READY_NOW,
            InputFocusPolicy.evaluateReadiness(
                overlayStillFocused = false,
                preferIme = false,
                hasUsableIme = false,
                hasLiveFocusedEditableNode = true,
                elapsedMs = 35L
            )
        )
        assertEquals(
            InputFocusPolicy.Decision.WAIT,
            InputFocusPolicy.evaluateReadiness(
                overlayStillFocused = false,
                preferIme = false,
                hasUsableIme = false,
                hasLiveFocusedEditableNode = false,
                elapsedMs = 35L
            )
        )
    }

    @Test
    fun evaluateReadinessTimesOutAtDeadline() {
        val decision = InputFocusPolicy.evaluateReadiness(
            overlayStillFocused = true,
            preferIme = true,
            hasUsableIme = false,
            hasLiveFocusedEditableNode = false,
            elapsedMs = 600L,
            timeoutMs = 600L
        )
        assertEquals(InputFocusPolicy.Decision.TIMED_OUT, decision)
    }
}
