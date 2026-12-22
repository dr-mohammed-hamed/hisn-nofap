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
    fun wallClockRollbackCannotExtendReadyWindow() {
        val approved = GuardianApprovalGrantStore.TargetApprovalState(
            requestStatus = UnlockRequestStatus.APPROVED,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = "nonce_rollback_001",
            grantDurationMs = twoHoursMs,
            readyWindowExpiresAtTrustedMs = baseTrustedMs + twoHoursMs,
            readyWindowExpiresAtElapsedMs = baseElapsedMs + twoHoursMs,
            isOfflineMonotonic = false
        )

        // Advance real monotonic time by 90 minutes, roll wall clock backward by 30 minutes
        val status = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
            hasLocalGuardianApprovalLock = false,
            state = approved,
            isSupervised = true,
            nowTrustedMs = baseTrustedMs - 30 * 60_000L,
            isTrusted = true,
            nowElapsedMs = baseElapsedMs + 90 * 60_000L
        )
        // Wall-clock delta exceeds maxDuration so fails closed to Idle
        assertEquals(GuardianApprovalEvaluator.GuardianApprovalStatus.Idle, status)

        // Smaller rollback within 2h still clamped by monotonic remaining (30m)
        val statusSmallRollback = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
            hasLocalGuardianApprovalLock = false,
            state = approved,
            isSupervised = true,
            nowTrustedMs = baseTrustedMs + 20 * 60_000L,
            isTrusted = true,
            nowElapsedMs = baseElapsedMs + 90 * 60_000L
        )
        assertTrue(statusSmallRollback is GuardianApprovalEvaluator.GuardianApprovalStatus.Ready)
        assertEquals(
            30 * 60_000L,
            (statusSmallRollback as GuardianApprovalEvaluator.GuardianApprovalStatus.Ready).expiresInMs
        )
    }

    @Test
    fun onlineGrantSurvivesRebootUsingTrustedTimeAndExpiresAfterWindow() {
        val approved = GuardianApprovalGrantStore.TargetApprovalState(
            requestStatus = UnlockRequestStatus.APPROVED,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = "nonce_reboot_001",
            grantDurationMs = twoHoursMs,
            readyWindowExpiresAtTrustedMs = baseTrustedMs + twoHoursMs,
            readyWindowExpiresAtElapsedMs = baseElapsedMs + twoHoursMs,
            isOfflineMonotonic = false
        )

        // Rebooted: elapsed reset to 5s (delta > 2h), trusted clock advanced 45m
        val validAfterReboot = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
            hasLocalGuardianApprovalLock = false,
            state = approved,
            isSupervised = true,
            nowTrustedMs = baseTrustedMs + 45 * 60_000L,
            isTrusted = true,
            nowElapsedMs = 5_000L
        )
        assertTrue(validAfterReboot is GuardianApprovalEvaluator.GuardianApprovalStatus.Ready)
        assertEquals(
            75 * 60_000L,
            (validAfterReboot as GuardianApprovalEvaluator.GuardianApprovalStatus.Ready).expiresInMs
        )

        // Expired after 2h + 1ms
        val expired = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
            hasLocalGuardianApprovalLock = false,
            state = approved,
            isSupervised = true,
            nowTrustedMs = baseTrustedMs + twoHoursMs + 1L,
            isTrusted = true,
            nowElapsedMs = 5_000L
        )
        assertEquals(GuardianApprovalEvaluator.GuardianApprovalStatus.Idle, expired)
    }

    @Test
    fun offlineMonotonicGrantExpiresAndRejectsRebootWrap() {
        val approved = GuardianApprovalGrantStore.TargetApprovalState(
            requestStatus = UnlockRequestStatus.APPROVED,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = "nonce_offline_001",
            grantDurationMs = twoHoursMs,
            readyWindowExpiresAtTrustedMs = 0L,
            readyWindowExpiresAtElapsedMs = baseElapsedMs + twoHoursMs,
            isOfflineMonotonic = true
        )

        val valid = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
            hasLocalGuardianApprovalLock = false,
            state = approved,
            isSupervised = true,
            nowTrustedMs = 0L,
            isTrusted = false,
            nowElapsedMs = baseElapsedMs + 10 * 60_000L
        )
        assertTrue(valid is GuardianApprovalEvaluator.GuardianApprovalStatus.Ready)
        assertEquals(
            110 * 60_000L,
            (valid as GuardianApprovalEvaluator.GuardianApprovalStatus.Ready).expiresInMs
        )

        // Reboot wrapped elapsed back to 10s -> delta > twoHoursMs -> fails closed
        val wrapped = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
            hasLocalGuardianApprovalLock = false,
            state = approved,
            isSupervised = true,
            nowTrustedMs = 0L,
            isTrusted = false,
            nowElapsedMs = 10_000L
        )
        assertEquals(GuardianApprovalEvaluator.GuardianApprovalStatus.Idle, wrapped)
    }

    @Test
    fun expiredMonotonicWindowFailsClosedEvenWhenTrustedClockLags() {
        val approved = GuardianApprovalGrantStore.TargetApprovalState(
            requestStatus = UnlockRequestStatus.APPROVED,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = "nonce_ntp_lag_001",
            grantDurationMs = twoHoursMs,
            readyWindowExpiresAtTrustedMs = baseTrustedMs + twoHoursMs,
            readyWindowExpiresAtElapsedMs = baseElapsedMs + twoHoursMs,
            isOfflineMonotonic = false
        )

        // Monotonic clock has expired (+2h + 1ms), while trusted NTP clock lags 5s behind.
        val status = evaluator.evaluate(
            guardianMode = GuardianTargetLockMode.APPROVAL_REQUIRED,
            hasLocalGuardianApprovalLock = false,
            state = approved,
            isSupervised = true,
            nowTrustedMs = baseTrustedMs + twoHoursMs - 5_000L,
            isTrusted = true,
            nowElapsedMs = baseElapsedMs + twoHoursMs + 1L
        )
        assertEquals(GuardianApprovalEvaluator.GuardianApprovalStatus.Idle, status)
    }
}
