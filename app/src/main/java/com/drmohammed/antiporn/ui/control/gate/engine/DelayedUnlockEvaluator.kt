package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockBounds
import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig
import java.util.concurrent.TimeUnit

/**
 * Pure stateless evaluator for per-target [DelayedUnlockConfig] ("التأخير الزمني").
 * Handles trusted online time, offline monotonic elapsed time, reboot checkpoints,
 * and the finite 2-hour Ready window after the countdown finishes.
 */
class DelayedUnlockEvaluator {

    sealed interface DelayedUnlockStatus {
        data object Disabled : DelayedUnlockStatus
        data class Idle(val delayHours: Int) : DelayedUnlockStatus
        data class Pending(val remainingMs: Long, val delayHours: Int) : DelayedUnlockStatus
        data class Ready(val expiresInMs: Long) : DelayedUnlockStatus
    }

    fun evaluate(
        config: DelayedUnlockConfig?,
        nowTrustedMs: Long,
        isTrusted: Boolean,
        nowElapsedMs: Long
    ): DelayedUnlockStatus {
        if (config == null || !config.isConfigured) {
            return DelayedUnlockStatus.Disabled
        }

        val boundedHours = config.delayHours.coerceIn(
            DelayedUnlockBounds.MIN_HOURS,
            DelayedUnlockBounds.MAX_HOURS
        )

        // Check if an explicit ready window was persisted previously
        if (config.readyWindowExpiresAtTrustedMs > 0L || config.readyWindowExpiresAtElapsedMs > 0L) {
            val readyRemaining = evaluatePersistedReadyWindow(config, nowTrustedMs, isTrusted, nowElapsedMs)
            return if (readyRemaining > 0L) {
                DelayedUnlockStatus.Ready(readyRemaining.coerceAtMost(DelayedUnlockBounds.READY_WINDOW_MS))
            } else {
                DelayedUnlockStatus.Idle(boundedHours)
            }
        }

        if (!config.isPending) {
            return DelayedUnlockStatus.Idle(boundedHours)
        }

        val totalDelayMs = TimeUnit.HOURS.toMillis(boundedHours.toLong())
        val monotonicElapsed = if (config.requestedAtElapsedMs > 0L && nowElapsedMs >= config.requestedAtElapsedMs) {
            safeAdd(config.accumulatedElapsedMs.coerceAtLeast(0L), nowElapsedMs - config.requestedAtElapsedMs)
                .coerceAtLeast(0L)
        } else {
            config.accumulatedElapsedMs.coerceAtLeast(0L)
        }

        val elapsedMs = if (!config.isOfflineMonotonic && isTrusted && nowTrustedMs > 0L && config.requestedAtTrustedMs > 0L) {
            (nowTrustedMs - config.requestedAtTrustedMs).coerceAtLeast(0L)
        } else {
            monotonicElapsed
        }

        val remainingMs = (totalDelayMs - elapsedMs).coerceAtLeast(0L)
        if (remainingMs > 0L) {
            return DelayedUnlockStatus.Pending(remainingMs = remainingMs, delayHours = boundedHours)
        }

        // Countdown completed -> check whether we are still inside the 2-hour Ready window
        val overtimeMs = (elapsedMs - totalDelayMs).coerceAtLeast(0L)
        val readyRemainingMs = DelayedUnlockBounds.READY_WINDOW_MS - overtimeMs
        return if (readyRemainingMs > 0L) {
            DelayedUnlockStatus.Ready(readyRemainingMs.coerceAtMost(DelayedUnlockBounds.READY_WINDOW_MS))
        } else {
            DelayedUnlockStatus.Idle(boundedHours)
        }
    }

    private fun evaluatePersistedReadyWindow(
        config: DelayedUnlockConfig,
        nowTrustedMs: Long,
        isTrusted: Boolean,
        nowElapsedMs: Long
    ): Long {
        if (!config.isOfflineMonotonic && isTrusted && nowTrustedMs > 0L && config.readyWindowExpiresAtTrustedMs > 0L) {
            return (config.readyWindowExpiresAtTrustedMs - nowTrustedMs).coerceAtLeast(0L)
        }
        if (config.readyWindowExpiresAtElapsedMs > 0L && nowElapsedMs > 0L) {
            val remaining = config.readyWindowExpiresAtElapsedMs - nowElapsedMs
            // Guard against reboot clock wrap producing an inflated or negative delta
            return if (remaining in 1..DelayedUnlockBounds.READY_WINDOW_MS) remaining else 0L
        }
        return 0L
    }
}

internal fun safeAdd(a: Long, b: Long): Long {
    if (b > 0L && a > Long.MAX_VALUE - b) return Long.MAX_VALUE
    if (b < 0L && a < Long.MIN_VALUE - b) return Long.MIN_VALUE
    return a + b
}
