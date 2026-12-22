package com.drmohammed.antiporn.core.engine

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeactivationSafetyPolicyTest {

    private val baseNowMs = 1_700_000_000_000L
    private val sixHoursMs = DeactivationSafetyPolicy.EXECUTION_WINDOW_MS

    @Test
    fun evaluateWindow_returnsIdleForNonPendingOrMissingUnlockAt() {
        assertEquals(
            DeactivationWindowPhase.IDLE,
            DeactivationSafetyPolicy.evaluateWindow(null, baseNowMs, baseNowMs).phase
        )
        assertEquals(
            DeactivationWindowPhase.IDLE,
            DeactivationSafetyPolicy.evaluateWindow(
                DevicePolicyBundle.DEACTIVATION_STATUS_CANCELLED,
                baseNowMs + 10_000L,
                baseNowMs
            ).phase
        )
        assertEquals(
            DeactivationWindowPhase.IDLE,
            DeactivationSafetyPolicy.evaluateWindow(
                DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                null,
                baseNowMs
            ).phase
        )
        assertEquals(
            DeactivationWindowPhase.IDLE,
            DeactivationSafetyPolicy.evaluateWindow(
                DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                0L,
                baseNowMs
            ).phase
        )
    }

    @Test
    fun evaluateWindow_returnsCoolingDownBeforeUnlockAt() {
        val unlockAt = baseNowMs + 3_600_000L
        val snapshot = DeactivationSafetyPolicy.evaluateWindow(
            status = DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
            unlockAt = unlockAt,
            nowMs = baseNowMs
        )
        assertEquals(DeactivationWindowPhase.COOLING_DOWN, snapshot.phase)
        assertEquals(3_600_000L, snapshot.remainingCooldownMs)
        assertEquals(sixHoursMs, snapshot.remainingExecutionWindowMs)
        assertEquals(unlockAt + sixHoursMs, snapshot.expiresAt)
        assertFalse(
            DeactivationSafetyPolicy.isExecutionWindowValid(
                DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                unlockAt,
                baseNowMs
            )
        )
    }

    @Test
    fun evaluateWindow_returnsReadyToExecuteWithinSixHourWindow() {
        val unlockAt = baseNowMs

        val atStart = DeactivationSafetyPolicy.evaluateWindow(
            DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
            unlockAt,
            unlockAt
        )
        assertEquals(DeactivationWindowPhase.READY_TO_EXECUTE, atStart.phase)
        assertEquals(0L, atStart.remainingCooldownMs)
        assertEquals(sixHoursMs, atStart.remainingExecutionWindowMs)
        assertTrue(
            DeactivationSafetyPolicy.isExecutionWindowValid(
                DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                unlockAt,
                unlockAt
            )
        )

        val midpoint = unlockAt + (sixHoursMs / 2L)
        val atMid = DeactivationSafetyPolicy.evaluateWindow(
            DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
            unlockAt,
            midpoint
        )
        assertEquals(DeactivationWindowPhase.READY_TO_EXECUTE, atMid.phase)
        assertEquals(sixHoursMs / 2L, atMid.remainingExecutionWindowMs)

        val exactEnd = unlockAt + sixHoursMs
        val atEnd = DeactivationSafetyPolicy.evaluateWindow(
            DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
            unlockAt,
            exactEnd
        )
        assertEquals(DeactivationWindowPhase.READY_TO_EXECUTE, atEnd.phase)
        assertEquals(0L, atEnd.remainingExecutionWindowMs)
        assertTrue(
            DeactivationSafetyPolicy.isExecutionWindowValid(
                DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                unlockAt,
                exactEnd
            )
        )
    }

    @Test
    fun evaluateWindow_returnsExpiredAfterSixHourWindow() {
        val unlockAt = baseNowMs
        val afterExpiry = unlockAt + sixHoursMs + 1L
        val snapshot = DeactivationSafetyPolicy.evaluateWindow(
            DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
            unlockAt,
            afterExpiry
        )
        assertEquals(DeactivationWindowPhase.EXPIRED, snapshot.phase)
        assertEquals(0L, snapshot.remainingCooldownMs)
        assertEquals(0L, snapshot.remainingExecutionWindowMs)
        assertEquals(unlockAt + sixHoursMs, snapshot.expiresAt)
        assertFalse(
            DeactivationSafetyPolicy.isExecutionWindowValid(
                DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                unlockAt,
                afterExpiry
            )
        )
    }

    @Test
    fun evaluateWindow_clampsExpiresAtWithoutOverflowWhenUnlockAtIsMaxValue() {
        val snapshot = DeactivationSafetyPolicy.evaluateWindow(
            status = DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
            unlockAt = Long.MAX_VALUE,
            nowMs = baseNowMs
        )
        assertEquals(DeactivationWindowPhase.COOLING_DOWN, snapshot.phase)
        assertEquals(Long.MAX_VALUE, snapshot.expiresAt)
    }

    @Test
    fun evaluateTierChange_appliesImmediatelyWhenExtendingDelay() {
        val decision48To7 = DeactivationSafetyPolicy.evaluateTierChange(
            currentTier = DeactivationDelayTier.STANDARD_48H,
            targetTier = DeactivationDelayTier.EXTENDED_7D,
            nowMs = baseNowMs
        )
        assertEquals(
            TierChangeDecision.AppliedImmediately(DeactivationDelayTier.EXTENDED_7D),
            decision48To7
        )

        val decision7To14 = DeactivationSafetyPolicy.evaluateTierChange(
            currentTier = DeactivationDelayTier.EXTENDED_7D,
            targetTier = DeactivationDelayTier.EXTENDED_14D,
            nowMs = baseNowMs
        )
        assertEquals(
            TierChangeDecision.AppliedImmediately(DeactivationDelayTier.EXTENDED_14D),
            decision7To14
        )
    }

    @Test
    fun evaluateTierChange_schedulesReductionWhenShorteningDelay() {
        val decision = DeactivationSafetyPolicy.evaluateTierChange(
            currentTier = DeactivationDelayTier.EXTENDED_14D,
            targetTier = DeactivationDelayTier.STANDARD_48H,
            nowMs = baseNowMs
        )
        assertEquals(
            TierChangeDecision.ScheduledReduction(
                currentTier = DeactivationDelayTier.EXTENDED_14D,
                targetTier = DeactivationDelayTier.STANDARD_48H,
                effectiveAt = baseNowMs + DeactivationDelayTier.EXTENDED_14D.delayMs
            ),
            decision
        )
    }

    @Test
    fun resolveConfig_commitsMaturedReductionWhenNowReachesPendingAt() {
        val pendingAt = baseNowMs + DeactivationDelayTier.EXTENDED_7D.delayMs

        val beforeMature = DeactivationSafetyPolicy.resolveConfig(
            savedTier = DeactivationDelayTier.EXTENDED_7D,
            pendingReductionTier = DeactivationDelayTier.STANDARD_48H,
            pendingReductionAt = pendingAt,
            nowMs = pendingAt - 1L
        )
        assertEquals(DeactivationDelayTier.EXTENDED_7D, beforeMature.effectiveTier)
        assertEquals(DeactivationDelayTier.STANDARD_48H, beforeMature.pendingReductionTier)
        assertEquals(pendingAt, beforeMature.pendingReductionAt)

        val atMature = DeactivationSafetyPolicy.resolveConfig(
            savedTier = DeactivationDelayTier.EXTENDED_7D,
            pendingReductionTier = DeactivationDelayTier.STANDARD_48H,
            pendingReductionAt = pendingAt,
            nowMs = pendingAt
        )
        assertEquals(DeactivationDelayTier.STANDARD_48H, atMature.effectiveTier)
        assertNull(atMature.pendingReductionTier)
        assertNull(atMature.pendingReductionAt)
    }
}
