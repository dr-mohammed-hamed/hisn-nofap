package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockBounds
import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig
import java.util.concurrent.TimeUnit

/**
 * Pure stateless evaluator for per-target [DelayedUnlockConfig] ("التأخير الزمني").
 * Handles trusted online time, offline monotonic elapsed time, reboot checkpoints,
 * and persistent Ready state until explicitly consumed or cancelled.
 */
class DelayedUnlockEvaluator {

    sealed interface DelayedUnlockStatus {
        data object Disabled : DelayedUnlockStatus
        data class Idle(val delayHours: Int) : DelayedUnlockStatus
        data class Pending(val remainingMs: Long, val delayHours: Int) : DelayedUnlockStatus
        data class Ready(val expiresInMs: Long = Long.MAX_VALUE) : DelayedUnlockStatus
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

        // Preserve previously persisted ready state persistently (no 2-hour expiry trap)
        if (config.readyWindowExpiresAtTrustedMs > 0L || config.readyWindowExpiresAtElapsedMs > 0L) {
            return DelayedUnlockStatus.Ready(expiresInMs = Long.MAX_VALUE)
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

        // Countdown completed -> remains Ready persistently until explicitly consumed or cancelled
        return DelayedUnlockStatus.Ready(expiresInMs = Long.MAX_VALUE)
    }
}

internal fun safeAdd(a: Long, b: Long): Long {
    if (b > 0L && a > Long.MAX_VALUE - b) return Long.MAX_VALUE
    if (b < 0L && a < Long.MIN_VALUE - b) return Long.MIN_VALUE
    return a + b
}
