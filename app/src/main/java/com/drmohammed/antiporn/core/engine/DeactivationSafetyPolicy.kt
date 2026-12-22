package com.drmohammed.antiporn.core.engine

import com.drmohammed.antiporn.core.model.DevicePolicyBundle

enum class DeactivationDelayTier(
    val storageKey: String,
    val delayMs: Long,
    val hours: Int
) {
    STANDARD_48H(
        storageKey = "48h",
        delayMs = DevicePolicyBundle.DEACTIVATION_DEFAULT_DELAY_MS,
        hours = 48
    ),
    EXTENDED_7D(
        storageKey = "7d",
        delayMs = 7L * 24L * 60L * 60L * 1000L,
        hours = 168
    ),
    EXTENDED_14D(
        storageKey = "14d",
        delayMs = 14L * 24L * 60L * 60L * 1000L,
        hours = 336
    );

    companion object {
        fun fromKey(raw: String?): DeactivationDelayTier =
            entries.firstOrNull { it.storageKey.equals(raw, ignoreCase = true) } ?: STANDARD_48H
    }
}

enum class DeactivationWindowPhase {
    IDLE,
    COOLING_DOWN,
    READY_TO_EXECUTE,
    EXPIRED
}

data class DeactivationWindowSnapshot(
    val phase: DeactivationWindowPhase,
    val remainingCooldownMs: Long = 0L,
    val remainingExecutionWindowMs: Long = 0L,
    val expiresAt: Long? = null
)

data class DeactivationSafetyConfigSnapshot(
    val effectiveTier: DeactivationDelayTier = DeactivationDelayTier.STANDARD_48H,
    val pendingReductionTier: DeactivationDelayTier? = null,
    val pendingReductionAt: Long? = null
)

sealed class TierChangeDecision {
    data class AppliedImmediately(val newTier: DeactivationDelayTier) : TierChangeDecision()
    data class ScheduledReduction(
        val currentTier: DeactivationDelayTier,
        val targetTier: DeactivationDelayTier,
        val effectiveAt: Long
    ) : TierChangeDecision()
    data class Unchanged(val currentTier: DeactivationDelayTier) : TierChangeDecision()
}

/**
 * Pure, deterministic evaluator for Device Owner deactivation execution windows
 * and one-way delay tightening (ratchet) rules.
 */
object DeactivationSafetyPolicy {

    /** Execution window after cooldown elapses before the request auto-cancels (6 hours). */
    const val EXECUTION_WINDOW_MS: Long = 6L * 60L * 60L * 1000L

    fun evaluateWindow(
        status: String?,
        unlockAt: Long?,
        nowMs: Long
    ): DeactivationWindowSnapshot {
        if (status != DevicePolicyBundle.DEACTIVATION_STATUS_PENDING || unlockAt == null || unlockAt <= 0L) {
            return DeactivationWindowSnapshot(phase = DeactivationWindowPhase.IDLE)
        }
        val expiresAt = if (unlockAt > Long.MAX_VALUE - EXECUTION_WINDOW_MS) {
            Long.MAX_VALUE
        } else {
            unlockAt + EXECUTION_WINDOW_MS
        }
        return when {
            nowMs < unlockAt -> DeactivationWindowSnapshot(
                phase = DeactivationWindowPhase.COOLING_DOWN,
                remainingCooldownMs = (unlockAt - nowMs).coerceAtLeast(0L),
                remainingExecutionWindowMs = EXECUTION_WINDOW_MS,
                expiresAt = expiresAt
            )
            nowMs <= expiresAt -> DeactivationWindowSnapshot(
                phase = DeactivationWindowPhase.READY_TO_EXECUTE,
                remainingCooldownMs = 0L,
                remainingExecutionWindowMs = (expiresAt - nowMs).coerceAtLeast(0L),
                expiresAt = expiresAt
            )
            else -> DeactivationWindowSnapshot(
                phase = DeactivationWindowPhase.EXPIRED,
                remainingCooldownMs = 0L,
                remainingExecutionWindowMs = 0L,
                expiresAt = expiresAt
            )
        }
    }

    fun isExecutionWindowValid(
        status: String?,
        unlockAt: Long?,
        nowMs: Long
    ): Boolean = evaluateWindow(status, unlockAt, nowMs).phase == DeactivationWindowPhase.READY_TO_EXECUTE

    fun resolveConfig(
        savedTier: DeactivationDelayTier,
        pendingReductionTier: DeactivationDelayTier?,
        pendingReductionAt: Long?,
        nowMs: Long
    ): DeactivationSafetyConfigSnapshot {
        if (pendingReductionTier != null && pendingReductionAt != null && pendingReductionAt > 0L) {
            if (nowMs >= pendingReductionAt) {
                return DeactivationSafetyConfigSnapshot(
                    effectiveTier = pendingReductionTier,
                    pendingReductionTier = null,
                    pendingReductionAt = null
                )
            }
            return DeactivationSafetyConfigSnapshot(
                effectiveTier = savedTier,
                pendingReductionTier = pendingReductionTier,
                pendingReductionAt = pendingReductionAt
            )
        }
        return DeactivationSafetyConfigSnapshot(effectiveTier = savedTier)
    }

    fun evaluateTierChange(
        currentTier: DeactivationDelayTier,
        targetTier: DeactivationDelayTier,
        nowMs: Long
    ): TierChangeDecision {
        return when {
            targetTier.delayMs > currentTier.delayMs -> TierChangeDecision.AppliedImmediately(targetTier)
            targetTier.delayMs < currentTier.delayMs -> TierChangeDecision.ScheduledReduction(
                currentTier = currentTier,
                targetTier = targetTier,
                effectiveAt = nowMs + currentTier.delayMs
            )
            else -> TierChangeDecision.Unchanged(currentTier)
        }
    }
}
