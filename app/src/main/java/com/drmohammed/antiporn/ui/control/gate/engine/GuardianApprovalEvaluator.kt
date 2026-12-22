package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.model.GuardianApprovalBounds
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus

/**
 * Pure stateless evaluator for per-target Guardian Approval and Hard Lock modes.
 * Enforces supervision-end auto-disable (Rule A5), hard-lock override, and resistance
 * against both wall-clock rollback and reboot clock wraps.
 */
class GuardianApprovalEvaluator {

    sealed interface GuardianApprovalStatus {
        data object Disabled : GuardianApprovalStatus
        data object HardLocked : GuardianApprovalStatus
        data object Idle : GuardianApprovalStatus
        data class Pending(val requestedAtMs: Long) : GuardianApprovalStatus
        data class Rejected(val decidedAtMs: Long) : GuardianApprovalStatus
        data class Ready(val expiresInMs: Long, val grantNonce: String) : GuardianApprovalStatus
    }

    fun evaluate(
        guardianMode: GuardianTargetLockMode?,
        hasLocalGuardianApprovalLock: Boolean,
        state: GuardianApprovalGrantStore.TargetApprovalState?,
        isSupervised: Boolean,
        nowTrustedMs: Long,
        isTrusted: Boolean,
        nowElapsedMs: Long
    ): GuardianApprovalStatus {
        if (!isSupervised) {
            return GuardianApprovalStatus.Disabled
        }
        if (guardianMode == GuardianTargetLockMode.HARD_LOCKED) {
            return GuardianApprovalStatus.HardLocked
        }
        if (guardianMode != GuardianTargetLockMode.APPROVAL_REQUIRED && !hasLocalGuardianApprovalLock) {
            return GuardianApprovalStatus.Disabled
        }
        if (state == null) {
            return GuardianApprovalStatus.Idle
        }
        return when (state.requestStatus) {
            UnlockRequestStatus.APPROVED -> {
                val nonce = state.grantNonce?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return GuardianApprovalStatus.Idle
                val remaining = evaluateReadyWindowRemainingMs(
                    state = state,
                    nowTrustedMs = nowTrustedMs,
                    isTrusted = isTrusted,
                    nowElapsedMs = nowElapsedMs
                )
                if (remaining > 0L) {
                    GuardianApprovalStatus.Ready(expiresInMs = remaining, grantNonce = nonce)
                } else {
                    GuardianApprovalStatus.Idle
                }
            }
            UnlockRequestStatus.PENDING -> GuardianApprovalStatus.Pending(state.requestedAtMs)
            UnlockRequestStatus.REJECTED -> GuardianApprovalStatus.Rejected(state.decidedAtMs)
            UnlockRequestStatus.CONSUMED,
            UnlockRequestStatus.CANCELLED -> GuardianApprovalStatus.Idle
        }
    }

    internal fun evaluateReadyWindowRemainingMs(
        state: GuardianApprovalGrantStore.TargetApprovalState,
        nowTrustedMs: Long,
        isTrusted: Boolean,
        nowElapsedMs: Long
    ): Long {
        if (state.requestStatus != UnlockRequestStatus.APPROVED) return 0L
        val maxDuration = state.grantDurationMs
            .takeIf { it > 0L }
            ?.coerceAtMost(GuardianApprovalBounds.READY_WINDOW_MS)
            ?: GuardianApprovalBounds.READY_WINDOW_MS

        val elapsedRemaining = if (state.readyWindowExpiresAtElapsedMs > 0L && nowElapsedMs > 0L) {
            val rem = state.readyWindowExpiresAtElapsedMs - nowElapsedMs
            when {
                rem <= 0L -> 0L
                rem <= maxDuration -> rem
                else -> -1L
            }
        } else {
            -1L
        }

        val trustedRemaining = if (
            !state.isOfflineMonotonic &&
            isTrusted &&
            nowTrustedMs > 0L &&
            state.readyWindowExpiresAtTrustedMs > 0L
        ) {
            val rem = state.readyWindowExpiresAtTrustedMs - nowTrustedMs
            if (rem in 1..maxDuration) rem else 0L
        } else {
            -1L
        }

        return when {
            elapsedRemaining == 0L -> 0L
            state.isOfflineMonotonic -> if (elapsedRemaining > 0L) elapsedRemaining else 0L
            elapsedRemaining > 0L && trustedRemaining >= 0L -> minOf(elapsedRemaining, trustedRemaining)
            trustedRemaining >= 0L -> trustedRemaining
            elapsedRemaining > 0L && (!isTrusted || state.readyWindowExpiresAtTrustedMs <= 0L) -> elapsedRemaining
            else -> 0L
        }
    }
}
