package com.ping.verbead.bubble

/**
 * States of the floating input bubble.
 */
enum class BubbleState {
    IDLE,
    LOADING,
    RECORDING,
    TRANSCRIBING,
    PASTED,
    SCANNING,

    /** The read-aloud player is speaking: the voice is going, the bubble shows it; nothing else is blocked by it. */
    SPEAKING
}

/**
 * Pure Kotlin state machine for managing floating bubble lifecycle transitions.
 */
class BubbleStateMachine(initialState: BubbleState = BubbleState.IDLE) {

    var state: BubbleState = initialState
        private set

    val isBusy: Boolean
        get() = state in listOf(
            BubbleState.LOADING,
            BubbleState.RECORDING,
            BubbleState.TRANSCRIBING,
            BubbleState.SCANNING
        )

    val canStartRecording: Boolean
        get() = state == BubbleState.IDLE || state == BubbleState.PASTED

    fun canTransitionTo(target: BubbleState): Boolean {
        if (state == target) return true
        return when (state) {
            BubbleState.IDLE -> true
            BubbleState.LOADING -> target in listOf(BubbleState.RECORDING, BubbleState.IDLE, BubbleState.SCANNING, BubbleState.PASTED)
            BubbleState.RECORDING -> target in listOf(BubbleState.TRANSCRIBING, BubbleState.IDLE, BubbleState.PASTED)
            BubbleState.TRANSCRIBING -> target in listOf(BubbleState.PASTED, BubbleState.IDLE)
            BubbleState.PASTED -> true
            BubbleState.SPEAKING -> true
            BubbleState.SCANNING -> target in listOf(BubbleState.IDLE, BubbleState.PASTED, BubbleState.RECORDING)
        }
    }

    fun transitionTo(target: BubbleState): Boolean {
        if (!canTransitionTo(target)) return false
        state = target
        return true
    }

    fun reset() {
        state = BubbleState.IDLE
    }
}
