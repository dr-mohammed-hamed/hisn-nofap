package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeLockVaultEvaluatorTest {

    private val evaluator = TimeLockVaultEvaluator()

    @Test
    fun unconfiguredVaultIsUnlocked() {
        val status = evaluator.evaluate(TimeLockVaultConfig(), 1_000_000L, true, 50_000L)
        assertFalse(status.isLocked)
        assertEquals(0L, status.remainingMs)
    }

    @Test
    fun onlineTrustedVaultCountsDownAndUnlocksAtTarget() {
        val config = TimeLockVaultConfig(
            unlockAtTrustedMs = 2_000_000L,
            startedAtElapsedMs = 10_000L,
            durationMs = 1_000_000L,
            isOfflineMonotonic = false
        )

        val locked = evaluator.evaluate(config, 1_400_000L, true, 50_000L)
        assertTrue(locked.isLocked)
        assertEquals(600_000L, locked.remainingMs)

        val unlocked = evaluator.evaluate(config, 2_000_000L, true, 50_000L)
        assertFalse(unlocked.isLocked)
        assertEquals(0L, unlocked.remainingMs)
    }

    @Test
    fun offlineMonotonicVaultFailsClosedOnRebootClockReset() {
        val config = TimeLockVaultConfig(
            unlockAtTrustedMs = 2_000_000L,
            startedAtElapsedMs = 100_000L,
            durationMs = 3_600_000L,
            isOfflineMonotonic = true
        )

        // Even if trusted time is far in the future, offline-monotonic vault uses elapsedRealtime
        val afterReboot = evaluator.evaluate(config, 9_999_999_999L, true, 5_000L)
        assertTrue(afterReboot.isLocked)
        assertEquals(3_600_000L, afterReboot.remainingMs)

        val halfway = evaluator.evaluate(config, 0L, false, 1_900_000L)
        assertTrue(halfway.isLocked)
        assertEquals(1_800_000L, halfway.remainingMs)

        val done = evaluator.evaluate(config, 0L, false, 3_700_000L)
        assertFalse(done.isLocked)
        assertEquals(0L, done.remainingMs)
    }

    @Test
    fun offlineMonotonicVaultPreservesCheckpointedElapsedAcrossReboot() {
        val config = TimeLockVaultConfig(
            unlockAtTrustedMs = 0L,
            startedAtElapsedMs = 500_000L,
            durationMs = 3_600_000L,
            isOfflineMonotonic = true,
            accumulatedElapsedMs = 1_800_000L
        )
        val afterReboot = evaluator.evaluate(config, 0L, false, 10_000L)
        assertTrue(afterReboot.isLocked)
        assertEquals(1_800_000L, afterReboot.remainingMs)
    }
}
