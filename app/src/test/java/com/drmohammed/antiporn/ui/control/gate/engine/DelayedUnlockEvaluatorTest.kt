package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockBounds
import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class DelayedUnlockEvaluatorTest {

    private val evaluator = DelayedUnlockEvaluator()

    @Test
    fun nullConfigReturnsDisabled() {
        val status = evaluator.evaluate(null, nowTrustedMs = 1000L, isTrusted = true, nowElapsedMs = 1000L)
        assertEquals(DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled, status)
    }

    @Test
    fun unrequestedConfigReturnsIdle() {
        val status = evaluator.evaluate(
            DelayedUnlockConfig(delayHours = 12),
            nowTrustedMs = 1_000_000L,
            isTrusted = true,
            nowElapsedMs = 5_000L
        )
        assertEquals(DelayedUnlockEvaluator.DelayedUnlockStatus.Idle(12), status)
    }

    @Test
    fun onlineRequestTransitionsPendingToPersistentReady() {
        val reqAt = 1_000_000_000L
        val delayMs = TimeUnit.HOURS.toMillis(6)
        val cfg = DelayedUnlockConfig(
            delayHours = 6,
            requestedAtTrustedMs = reqAt,
            requestedAtElapsedMs = 10_000L,
            isOfflineMonotonic = false
        )

        val pending = evaluator.evaluate(cfg, nowTrustedMs = reqAt + TimeUnit.HOURS.toMillis(2), isTrusted = true, nowElapsedMs = 10_000L)
        assertEquals(DelayedUnlockEvaluator.DelayedUnlockStatus.Pending(TimeUnit.HOURS.toMillis(4), 6), pending)

        val ready = evaluator.evaluate(cfg, nowTrustedMs = reqAt + delayMs + TimeUnit.MINUTES.toMillis(30), isTrusted = true, nowElapsedMs = 10_000L)
        assertEquals(DelayedUnlockEvaluator.DelayedUnlockStatus.Ready(Long.MAX_VALUE), ready)

        val stillReadyAfterWeek = evaluator.evaluate(
            cfg,
            nowTrustedMs = reqAt + delayMs + TimeUnit.DAYS.toMillis(7),
            isTrusted = true,
            nowElapsedMs = 10_000L
        )
        assertEquals(DelayedUnlockEvaluator.DelayedUnlockStatus.Ready(Long.MAX_VALUE), stillReadyAfterWeek)
    }

    @Test
    fun legacyPersistedReadyWindowRemainsPersistentReady() {
        val cfg = DelayedUnlockConfig(
            delayHours = 6,
            requestedAtTrustedMs = 1_000_000L,
            readyWindowExpiresAtTrustedMs = 2_000_000L,
            isOfflineMonotonic = false
        )
        val status = evaluator.evaluate(
            cfg,
            nowTrustedMs = 2_000_000L + TimeUnit.DAYS.toMillis(3),
            isTrusted = true,
            nowElapsedMs = 50_000L
        )
        assertEquals(DelayedUnlockEvaluator.DelayedUnlockStatus.Ready(Long.MAX_VALUE), status)
    }

    @Test
    fun offlineMonotonicIgnoresTrustedClockJump() {
        val cfg = DelayedUnlockConfig(
            delayHours = 12,
            requestedAtTrustedMs = 0L,
            requestedAtElapsedMs = 100_000L,
            accumulatedElapsedMs = 0L,
            isOfflineMonotonic = true
        )
        // Jump wall clock way forward — offline timer must remain pending based on monotonic elapsed
        val status = evaluator.evaluate(
            cfg,
            nowTrustedMs = 999_999_999_999L,
            isTrusted = true,
            nowElapsedMs = 100_000L + TimeUnit.HOURS.toMillis(3)
        )
        assertEquals(DelayedUnlockEvaluator.DelayedUnlockStatus.Pending(TimeUnit.HOURS.toMillis(9), 12), status)

        // Advance past 12h monotonic -> Ready
        val ready = evaluator.evaluate(
            cfg,
            nowTrustedMs = 999_999_999_999L,
            isTrusted = true,
            nowElapsedMs = 100_000L + TimeUnit.HOURS.toMillis(12) + 5_000L
        )
        assertTrue(ready is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready)
    }
}
