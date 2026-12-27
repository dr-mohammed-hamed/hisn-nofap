package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus

/**
 * Pure stateless evaluator for per-target Guardian Approval and Hard Lock modes.
 * Enforces supervision-end auto-disable (Rule A5), hard-lock override, and persistent
 * single-use Ready grants (matching Delayed Unlock semantics without a 2-hour expiry trap).
 */
class GuardianApprovalEvaluator {

    sealed interface GuardianApprovalStatus {
        data object Disabled : GuardianApprovalStatus
        data object HardLocked : GuardianApprovalStatus
        data object Idle : GuardianApprovalStatus
        data class Pending(val requestedAtMs: Long) : GuardianApprovalStatus
        data class Rejected(val decidedAtMs: Long) : GuardianApprovalStatus
        data class Ready(val expiresInMs: Long = Long.MAX_VALUE, val grantNonce: String) : GuardianApprovalStatus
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
                GuardianApprovalStatus.Ready(expiresInMs = Long.MAX_VALUE, grantNonce = nonce)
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
        val hasNonce = !state.grantNonce.isNullOrBlank()
        return if (hasNonce) Long.MAX_VALUE else 0L
    }
}
