package com.drmohammed.antiporn.ui.control.gate.ui

/**
 * Pure state machine backing [HoldToConfirmButton] for unit-testable hold/cancel semantics.
 */
class HoldToConfirmController(
    val holdDurationMs: Long = DEFAULT_HOLD_DURATION_MS,
    private val onConfirm: () -> Unit = {}
) {
    enum class State {
        IDLE,
        HOLDING,
        CONFIRMED,
        DISABLED
    }

    var state: State = State.IDLE
        private set

    var progress: Float = 0f
        private set

    fun setEnabled(enabled: Boolean) {
        if (!enabled) {
            state = State.DISABLED
            progress = 0f
        } else if (state == State.DISABLED) {
            state = State.IDLE
            progress = 0f
        }
    }

    fun onPressStart(): Boolean {
        if (state != State.IDLE) return false
        state = State.HOLDING
        progress = 0f
        return true
    }

    fun onTick(fraction: Float) {
        if (state != State.HOLDING) return
        progress = fraction.coerceIn(0f, 1f)
    }

    fun onCancelBeforeComplete(): Boolean {
        if (state != State.HOLDING) return false
        state = State.IDLE
        progress = 0f
        return true
    }

    fun onComplete(): Boolean {
        if (state != State.HOLDING) return false
        state = State.CONFIRMED
        progress = 1f
        onConfirm()
        return true
    }

    fun resetAfterConfirm() {
        if (state == State.CONFIRMED) {
            state = State.IDLE
            progress = 0f
        }
    }

    companion object {
        const val DEFAULT_HOLD_DURATION_MS = 1_200L
    }
}
