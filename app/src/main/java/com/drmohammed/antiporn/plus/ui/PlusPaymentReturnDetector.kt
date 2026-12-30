package com.drmohammed.antiporn.plus.ui

import android.os.SystemClock

/**
 * Pure, unit-testable detector that recognizes when a user left [HisnPlusActivity]
 * to make a payment transfer (copying a wallet/InstaPay address or opening a payment app)
 * and returned within the eligible confirmation window.
 */
class PlusPaymentReturnDetector(
    private val elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private var pendingChannelId: String? = null
    private var startedAtMs: Long = 0L
    private var leftActivity: Boolean = false

    fun markPaymentActionStarted(channelId: String) {
        pendingChannelId = channelId
        startedAtMs = elapsedRealtimeProvider()
        leftActivity = false
    }

    fun onActivityStopped() {
        if (pendingChannelId != null) {
            leftActivity = true
        }
    }

    fun consumeReturnChannelIfEligible(): String? {
        val channelId = pendingChannelId ?: return null
        if (!leftActivity) return null
        val elapsed = elapsedRealtimeProvider() - startedAtMs
        clear()
        return if (elapsed in MIN_RETURN_DELAY_MS..MAX_RETURN_WINDOW_MS) channelId else null
    }

    fun peekReturnChannelIfEligible(): String? {
        val channelId = pendingChannelId ?: return null
        if (!leftActivity) return null
        val elapsed = elapsedRealtimeProvider() - startedAtMs
        return if (elapsed in MIN_RETURN_DELAY_MS..MAX_RETURN_WINDOW_MS) channelId else null
    }

    fun exportState(): SavedState? {
        val channelId = pendingChannelId ?: return null
        return SavedState(channelId, startedAtMs, leftActivity)
    }

    fun restoreState(state: SavedState?) {
        if (state == null) {
            clear()
            return
        }
        pendingChannelId = state.channelId
        startedAtMs = state.startedAtMs
        leftActivity = state.leftActivity
    }

    data class SavedState(
        val channelId: String,
        val startedAtMs: Long,
        val leftActivity: Boolean
    )

    fun clear() {
        pendingChannelId = null
        startedAtMs = 0L
        leftActivity = false
    }

    companion object {
        const val MIN_RETURN_DELAY_MS = 12_000L
        const val MAX_RETURN_WINDOW_MS = 20 * 60_000L
    }
}
