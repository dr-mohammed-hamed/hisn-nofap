package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.model.GuardianApprovalBounds
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.drmohammed.antiporn.ui.control.gate.model.UnlockResolutionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardianApprovalEvaluatorTest {

    private val evaluator = GuardianApprovalEvaluator()
    private val baseTrustedMs = 1_766_400_000_000L
    private val baseElapsedMs = 500_000L
    private val twoHoursMs = GuardianApprovalBounds.READY_WINDOW_MS

    @Test
    fun unsupervisedReturnsDisabledEvenWithHardLockOrLocalLock() {
        val status = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.HARD_LOCKED,
            hasLocalGuardianApprovalLock = true,
            state = GuardianApprovalGrantStore.TargetApprovalState(
                requestStatus = UnlockRequestStatus.PENDING,
                requestedAtMs = baseTrustedMs
            ),
            isSupervised = false,
            nowTrustedMs = baseTrustedMs,
            isTrusted = true,
            nowElapsedMs = baseElapsedMs
        )
        assertEquals(GuardianApprovalEvaluator.GuardianApprovalStatus.Disabled, status)
    }

    @Test
    fun hardLockOverridesLocalLockAndActiveGrant() {
        val approved = GuardianApprovalGrantStore.TargetApprovalState(
            requestStatus = UnlockRequestStatus.APPROVED,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = "0123456789abcdef",
            grantDurationMs = twoHoursMs,
            readyWindowExpiresAtTrustedMs = baseTrustedMs + twoHoursMs,
            readyWindowExpiresAtElapsedMs = baseElapsedMs + twoHoursMs,
            isOfflineMonotonic = false
        )
        val status = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.HARD_LOCKED,
            hasLocalGuardianApprovalLock = true,
            state = approved,
            isSupervised = true,
            nowTrustedMs = baseTrustedMs + 1_000L,
            isTrusted = true,
            nowElapsedMs = baseElapsedMs + 1_000L
        )
        assertEquals(GuardianApprovalEvaluator.GuardianApprovalStatus.HardLocked, status)
    }

    @Test
    fun noGuardianModeAndNoLocalLockReturnsDisabled() {
        val status = evaluator.evaluate(
            guardianMode = null,
            hasLocalGuardianApprovalLock = false,
            state = null,
            isSupervised = true,
            nowTrustedMs = baseTrustedMs,
            isTrusted = true,
            nowElapsedMs = baseElapsedMs
        )
        assertEquals(GuardianApprovalEvaluator.GuardianApprovalStatus.Disabled, status)
    }

    @Test
    fun nullCancelledAndConsumedStatesReturnIdle() {
        for (state in listOf(
            null,
            GuardianApprovalGrantStore.TargetApprovalState(UnlockRequestStatus.CANCELLED),
            GuardianApprovalGrantStore.TargetApprovalState(UnlockRequestStatus.CONSUMED)
        )) {
            val status = evaluator.evaluate(
                guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
                hasLocalGuardianApprovalLock = false,
                state = state,
                isSupervised = true,
                nowTrustedMs = baseTrustedMs,
                isTrusted = true,
                nowElapsedMs = baseElapsedMs
            )
            assertEquals(GuardianApprovalEvaluator.GuardianApprovalStatus.Idle, status)
        }
    }

    @Test
    fun pendingAndRejectedStatesReflectTimestamps() {
        val pending = evaluator.evaluate(
            guardianMode = null,
            hasLocalGuardianApprovalLock = true,
            state = GuardianApprovalGrantStore.TargetApprovalState(
                requestStatus = UnlockRequestStatus.PENDING,
                requestedAtMs = 1234L
            ),
            isSupervised = true,
            nowTrustedMs = baseTrustedMs,
            isTrusted = true,
            nowElapsedMs = baseElapsedMs
        )
        assertEquals(GuardianApprovalEvaluator.GuardianApprovalStatus.Pending(1234L), pending)

        val rejected = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
            hasLocalGuardianApprovalLock = false,
            state = GuardianApprovalGrantStore.TargetApprovalState(
                requestStatus = UnlockRequestStatus.REJECTED,
                decidedAtMs = 5678L
            ),
            isSupervised = true,
            nowTrustedMs = baseTrustedMs,
            isTrusted = true,
            nowElapsedMs = baseElapsedMs
        )
        assertEquals(GuardianApprovalEvaluator.GuardianApprovalStatus.Rejected(5678L), rejected)
    }

    @Test
    fun approvedGrantStaysReadyPersistentlyRegardlessOfClockRollbackOrTimeElapsed() {
        val approved = GuardianApprovalGrantStore.TargetApprovalState(
            requestStatus = UnlockRequestStatus.APPROVED,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = "nonce_persistent_001",
            grantDurationMs = twoHoursMs,
            readyWindowExpiresAtTrustedMs = baseTrustedMs + twoHoursMs,
            readyWindowExpiresAtElapsedMs = baseElapsedMs + twoHoursMs,
            isOfflineMonotonic = false
        )

        // Even 7 days later or with rolled-back wall clock, Ready remains persistent
        val statusAfterWeek = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
            hasLocalGuardianApprovalLock = false,
            state = approved,
            isSupervised = true,
            nowTrustedMs = baseTrustedMs + 7 * 24 * 60 * 60_000L,
            isTrusted = true,
            nowElapsedMs = baseElapsedMs + 7 * 24 * 60 * 60_000L
        )
        assertEquals(
            GuardianApprovalEvaluator.GuardianApprovalStatus.Ready(
                expiresInMs = Long.MAX_VALUE,
                grantNonce = "nonce_persistent_001"
            ),
            statusAfterWeek
        )

        val statusAfterRollback = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
            hasLocalGuardianApprovalLock = false,
            state = approved,
            isSupervised = true,
            nowTrustedMs = baseTrustedMs - 30 * 60_000L,
            isTrusted = true,
            nowElapsedMs = baseElapsedMs + 90 * 60_000L
        )
        assertTrue(statusAfterRollback is GuardianApprovalEvaluator.GuardianApprovalStatus.Ready)
        assertEquals(
            Long.MAX_VALUE,
            (statusAfterRollback as GuardianApprovalEvaluator.GuardianApprovalStatus.Ready).expiresInMs
        )
    }

    @Test
    fun onlineAndOfflineGrantsRemainReadyAfterRebootOrLag() {
        val online = GuardianApprovalGrantStore.TargetApprovalState(
            requestStatus = UnlockRequestStatus.APPROVED,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = "nonce_reboot_001",
            grantDurationMs = twoHoursMs,
            readyWindowExpiresAtTrustedMs = baseTrustedMs + twoHoursMs,
            readyWindowExpiresAtElapsedMs = baseElapsedMs + twoHoursMs,
            isOfflineMonotonic = false
        )
        val offline = GuardianApprovalGrantStore.TargetApprovalState(
            requestStatus = UnlockRequestStatus.APPROVED,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = "nonce_offline_001",
            grantDurationMs = twoHoursMs,
            readyWindowExpiresAtTrustedMs = 0L,
            readyWindowExpiresAtElapsedMs = baseElapsedMs + twoHoursMs,
            isOfflineMonotonic = true
        )

        val onlineAfterReboot = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
            hasLocalGuardianApprovalLock = false,
            state = online,
            isSupervised = true,
            nowTrustedMs = baseTrustedMs + twoHoursMs + 86_400_000L,
            isTrusted = true,
            nowElapsedMs = 5_000L
        )
        assertEquals(
            GuardianApprovalEvaluator.GuardianApprovalStatus.Ready(
                expiresInMs = Long.MAX_VALUE,
                grantNonce = "nonce_reboot_001"
            ),
            onlineAfterReboot
        )

        val offlineAfterReboot = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
            hasLocalGuardianApprovalLock = false,
            state = offline,
            isSupervised = true,
            nowTrustedMs = 0L,
            isTrusted = false,
            nowElapsedMs = 10_000L
        )
        assertEquals(
            GuardianApprovalEvaluator.GuardianApprovalStatus.Ready(
                expiresInMs = Long.MAX_VALUE,
                grantNonce = "nonce_offline_001"
            ),
            offlineAfterReboot
        )
    }

    @Test
    fun approvedGrantWithBlankNonceReturnsIdleAndZeroRemaining() {
        val blankNonce = GuardianApprovalGrantStore.TargetApprovalState(
            requestStatus = UnlockRequestStatus.APPROVED,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = "   ",
            grantDurationMs = twoHoursMs
        )
        assertEquals(
            GuardianApprovalEvaluator.GuardianApprovalStatus.Idle,
            evaluator.evaluate(
                guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
                hasLocalGuardianApprovalLock = false,
                state = blankNonce,
                isSupervised = true,
                nowTrustedMs = baseTrustedMs,
                isTrusted = true,
                nowElapsedMs = baseElapsedMs
            )
        )
        assertEquals(
            0L,
            evaluator.evaluateReadyWindowRemainingMs(
                state = blankNonce,
                nowTrustedMs = baseTrustedMs,
                isTrusted = true,
                nowElapsedMs = baseElapsedMs
            )
        )
    }
}
