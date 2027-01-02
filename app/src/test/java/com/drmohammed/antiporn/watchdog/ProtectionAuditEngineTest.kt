package com.drmohammed.antiporn.watchdog

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProtectionAuditEngineTest {

    @Before
    fun setUp() {
        ProtectionAuditEngine.resetZombieRebindTrackingForTesting()
    }

    @After
    fun tearDown() {
        ProtectionAuditEngine.resetZombieRebindTrackingForTesting()
    }

    @Test
    fun shouldTriggerZombieRebind_waitsForGracePeriodRespectsCooldownAndResetsWhenBound() {
        var now = 100_000L

        // First observation records timestamp, returns SCHEDULE_FOLLOWUP and defers.
        assertEquals(
            ProtectionAuditEngine.ZombieRebindDecision.SCHEDULE_FOLLOWUP,
            ProtectionAuditEngine.evaluateZombieRebind(
                isBound = false,
                isEnabledInSettings = true,
                isStandbyOrWakePending = false,
                isRebindToggleActive = false,
                hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false,
                canWriteSecureSettings = true,
                nowMonoMs = now
            )
        )

        // Just before grace window completes -> still deferred.
        now += ProtectionAuditEngine.ZOMBIE_REBIND_GRACE_MS - 1L
        assertEquals(
            ProtectionAuditEngine.ZombieRebindDecision.SKIP,
            ProtectionAuditEngine.evaluateZombieRebind(
                isBound = false,
                isEnabledInSettings = true,
                isStandbyOrWakePending = false,
                isRebindToggleActive = false,
                hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false,
                canWriteSecureSettings = true,
                nowMonoMs = now
            )
        )

        // At grace boundary -> triggers zombie rebind.
        now += 1L
        assertTrue(
            ProtectionAuditEngine.shouldTriggerZombieRebind(
                isBound = false,
                isEnabledInSettings = true,
                isStandbyOrWakePending = false,
                isRebindToggleActive = false,
                hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false,
                canWriteSecureSettings = true,
                nowMonoMs = now
            )
        )
        // Record successful rebind -> enters 15m cooldown.
        ProtectionAuditEngine.recordZombieRebindOutcome(now, succeeded = true)

        // Immediate retry inside 15m cooldown -> SKIP (no follow-up scheduled inside cooldown).
        now += 1_000L
        assertEquals(
            ProtectionAuditEngine.ZombieRebindDecision.SKIP,
            ProtectionAuditEngine.evaluateZombieRebind(
                isBound = false,
                isEnabledInSettings = true,
                isStandbyOrWakePending = false,
                isRebindToggleActive = false,
                hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false,
                canWriteSecureSettings = true,
                nowMonoMs = now
            )
        )
        now += ProtectionAuditEngine.ZOMBIE_REBIND_GRACE_MS
        assertFalse(
            ProtectionAuditEngine.shouldTriggerZombieRebind(
                isBound = false,
                isEnabledInSettings = true,
                isStandbyOrWakePending = false,
                isRebindToggleActive = false,
                hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false,
                canWriteSecureSettings = true,
                nowMonoMs = now
            )
        )

        // Service binds -> resets first-observed timer.
        assertFalse(
            ProtectionAuditEngine.shouldTriggerZombieRebind(
                isBound = true,
                isEnabledInSettings = true,
                isStandbyOrWakePending = false,
                isRebindToggleActive = false,
                hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false,
                canWriteSecureSettings = true,
                nowMonoMs = now
            )
        )

        // After full 15m cooldown, must again observe persistence for full grace before firing.
        now += ProtectionAuditEngine.ZOMBIE_REBIND_COOLDOWN_MS
        assertEquals(
            ProtectionAuditEngine.ZombieRebindDecision.SCHEDULE_FOLLOWUP,
            ProtectionAuditEngine.evaluateZombieRebind(
                isBound = false,
                isEnabledInSettings = true,
                isStandbyOrWakePending = false,
                isRebindToggleActive = false,
                hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false,
                canWriteSecureSettings = true,
                nowMonoMs = now
            )
        )
        now += ProtectionAuditEngine.ZOMBIE_REBIND_GRACE_MS
        assertTrue(
            ProtectionAuditEngine.shouldTriggerZombieRebind(
                isBound = false,
                isEnabledInSettings = true,
                isStandbyOrWakePending = false,
                isRebindToggleActive = false,
                hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false,
                canWriteSecureSettings = true,
                nowMonoMs = now
            )
        )
    }

    @Test
    fun shouldTriggerZombieRebind_failedRebindDoesNotLockCooldown_andReconnectResetsObservation() {
        var now = 300_000L
        assertEquals(
            ProtectionAuditEngine.ZombieRebindDecision.SCHEDULE_FOLLOWUP,
            ProtectionAuditEngine.evaluateZombieRebind(
                isBound = false, isEnabledInSettings = true, isStandbyOrWakePending = false,
                isRebindToggleActive = false, hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false, canWriteSecureSettings = true, nowMonoMs = now
            )
        )
        now += ProtectionAuditEngine.ZOMBIE_REBIND_GRACE_MS
        assertTrue(
            ProtectionAuditEngine.shouldTriggerZombieRebind(
                isBound = false, isEnabledInSettings = true, isStandbyOrWakePending = false,
                isRebindToggleActive = false, hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false, canWriteSecureSettings = true, nowMonoMs = now
            )
        )
        // Rebind failed -> must NOT lock out 15m cooldown.
        ProtectionAuditEngine.recordZombieRebindOutcome(now, succeeded = false)
        now += 1_000L
        assertEquals(
            ProtectionAuditEngine.ZombieRebindDecision.SCHEDULE_FOLLOWUP,
            ProtectionAuditEngine.evaluateZombieRebind(
                isBound = false, isEnabledInSettings = true, isStandbyOrWakePending = false,
                isRebindToggleActive = false, hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false, canWriteSecureSettings = true, nowMonoMs = now
            )
        )
        // Service reconnected after firstObserved -> resets observation to fresh follow-up.
        val reconnectAt = now + 500L
        now += ProtectionAuditEngine.ZOMBIE_REBIND_GRACE_MS
        assertEquals(
            ProtectionAuditEngine.ZombieRebindDecision.SCHEDULE_FOLLOWUP,
            ProtectionAuditEngine.evaluateZombieRebind(
                isBound = false, isEnabledInSettings = true, isStandbyOrWakePending = false,
                isRebindToggleActive = false, hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false, canWriteSecureSettings = true,
                nowMonoMs = now, lastConnectedMonoMs = reconnectAt
            )
        )
    }

    @Test
    fun shouldTriggerZombieRebind_skipsAndResetsWhenAnySafetyGuardIsActive() {
        val t0 = 200_000L
        val t1 = t0 + ProtectionAuditEngine.ZOMBIE_REBIND_GRACE_MS
        val guards = listOf(
            listOf(true, false, false, false, true),
            listOf(false, true, false, false, true),
            listOf(false, false, true, false, true),
            listOf(false, false, false, true, true),
            listOf(false, false, false, false, false)
        )
        for (g in guards) {
            ProtectionAuditEngine.resetZombieRebindTrackingForTesting()
            // Prime at t0
            assertEquals(
                ProtectionAuditEngine.ZombieRebindDecision.SCHEDULE_FOLLOWUP,
                ProtectionAuditEngine.evaluateZombieRebind(
                    isBound = false, isEnabledInSettings = true, isStandbyOrWakePending = false,
                    isRebindToggleActive = false, hasRecentSilentEnable = false,
                    isWithinDirectEnableGrace = false, canWriteSecureSettings = true, nowMonoMs = t0
                )
            )
            // Guard active at t1 -> SKIP and reset
            assertFalse(
                ProtectionAuditEngine.shouldTriggerZombieRebind(
                    isBound = false, isEnabledInSettings = true,
                    isStandbyOrWakePending = g[0], isRebindToggleActive = g[1],
                    hasRecentSilentEnable = g[2], isWithinDirectEnableGrace = g[3],
                    canWriteSecureSettings = g[4], nowMonoMs = t1
                )
            )
            // Removing guard immediately after must re-prime (not trigger immediately)
            assertEquals(
                ProtectionAuditEngine.ZombieRebindDecision.SCHEDULE_FOLLOWUP,
                ProtectionAuditEngine.evaluateZombieRebind(
                    isBound = false, isEnabledInSettings = true, isStandbyOrWakePending = false,
                    isRebindToggleActive = false, hasRecentSilentEnable = false,
                    isWithinDirectEnableGrace = false, canWriteSecureSettings = true, nowMonoMs = t1 + 1L
                )
            )
        }

        // Control: unguarded primed check at t1 MUST trigger true.
        ProtectionAuditEngine.resetZombieRebindTrackingForTesting()
        assertFalse(
            ProtectionAuditEngine.shouldTriggerZombieRebind(
                isBound = false, isEnabledInSettings = true, isStandbyOrWakePending = false,
                isRebindToggleActive = false, hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false, canWriteSecureSettings = true, nowMonoMs = t0
            )
        )
        assertTrue(
            ProtectionAuditEngine.shouldTriggerZombieRebind(
                isBound = false, isEnabledInSettings = true, isStandbyOrWakePending = false,
                isRebindToggleActive = false, hasRecentSilentEnable = false,
                isWithinDirectEnableGrace = false, canWriteSecureSettings = true, nowMonoMs = t1
            )
        )
    }
}
