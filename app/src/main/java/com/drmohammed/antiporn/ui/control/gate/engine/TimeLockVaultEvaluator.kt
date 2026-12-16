package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig

class TimeLockVaultEvaluator {

    data class VaultStatus(
        val isLocked: Boolean,
        val remainingMs: Long
    )

    fun evaluate(
        config: TimeLockVaultConfig,
        nowTrustedMs: Long,
        isTrusted: Boolean,
        nowElapsedMs: Long
    ): VaultStatus {
        if (!config.isConfigured) {
            return VaultStatus(isLocked = false, remainingMs = 0L)
        }

        val remaining = if (!config.isOfflineMonotonic && isTrusted && nowTrustedMs > 0L) {
            (config.unlockAtTrustedMs - nowTrustedMs).coerceAtLeast(0L)
        } else if (config.startedAtElapsedMs > 0L && nowElapsedMs >= config.startedAtElapsedMs) {
            val totalElapsed = (config.accumulatedElapsedMs + (nowElapsedMs - config.startedAtElapsedMs))
                .coerceAtLeast(0L)
            (config.durationMs - totalElapsed).coerceAtLeast(0L)
        } else {
            (config.durationMs - config.accumulatedElapsedMs.coerceAtLeast(0L)).coerceAtLeast(0L)
        }

        return VaultStatus(
            isLocked = remaining > 0L,
            remainingMs = remaining
        )
    }
}
