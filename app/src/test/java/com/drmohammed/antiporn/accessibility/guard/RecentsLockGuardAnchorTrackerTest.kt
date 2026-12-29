package com.drmohammed.antiporn.accessibility.guard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentsLockGuardAnchorTrackerTest {

    @Test
    fun recordHisnAnchor_armsUntilTtlExpires() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 10_000L,
            otherCardSuppressWindowMs = 2_000L
        )
        val t0 = 5_000L
        assertFalse(tracker.hasRecentHisnAnchor(t0))
        assertFalse(tracker.isEffectiveRecentAnchorActive(t0))

        tracker.recordHisnAnchor(t0)
        assertTrue(tracker.hasRecentHisnAnchor(t0))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t0 + 10_000L))
        assertFalse(tracker.hasRecentHisnAnchor(t0 + 10_001L))
        assertFalse(tracker.isEffectiveRecentAnchorActive(t0 + 10_001L))
    }

    @Test
    fun recordOtherCardTouched_suppressesStaleAnchorWithoutWipingIt() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 2_000L
        )
        val t = 10_000L
        tracker.recordHisnAnchor(t)
        tracker.recordOtherCardTouched(t)

        assertFalse(tracker.isEffectiveRecentAnchorActive(t + 500L))
        assertTrue(tracker.hasRecentHisnAnchor(t + 500L))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t + 2_500L))
    }

    @Test
    fun recordHisnAnchor_immediatelyClearsOtherCardSuppression() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 2_000L
        )
        val t = 10_000L
        tracker.recordOtherCardTouched(t)
        assertTrue(tracker.isOtherCardTouchSuppressed(t + 200L))

        tracker.recordHisnAnchor(t + 300L)
        assertFalse(tracker.isOtherCardTouchSuppressed(t + 300L))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t + 300L))
    }

    @Test
    fun clearHisnAnchor_disarmsUntilReArmed() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 2_000L
        )
        val t = 10_000L
        tracker.recordHisnAnchor(t)
        assertTrue(tracker.hasRecentHisnAnchor(t + 100L))

        tracker.clearHisnAnchor()
        assertFalse(tracker.hasRecentHisnAnchor(t + 100L))
        assertFalse(tracker.isEffectiveRecentAnchorActive(t + 100L))

        tracker.recordHisnAnchor(t + 200L)
        assertTrue(tracker.hasRecentHisnAnchor(t + 200L))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t + 200L))
    }

    @Test
    fun recordHisnAnchorFromScan_doesNotWipeActiveOtherCardSuppression() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 2_000L
        )
        val t = 10_000L
        tracker.recordHisnAnchor(t)
        tracker.recordOtherCardTouched(t + 100L)
        tracker.recordHisnAnchorFromScan(t + 150L)

        assertTrue(tracker.isOtherCardTouchSuppressed(t + 200L))
        assertFalse(tracker.isEffectiveRecentAnchorActive(t + 200L))
        assertTrue(tracker.isOtherCardTouchSuppressed(t + 2_100L))
        assertFalse(tracker.isOtherCardTouchSuppressed(t + 2_101L))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t + 2_101L))
    }

    @Test
    fun clearHisnAnchorIfOlderThan_ignoresStaleWorkerScanAndClearAllResetsBoth() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 2_000L
        )
        val t = 20_000L
        tracker.recordHisnAnchor(t + 500L)
        tracker.clearHisnAnchorIfOlderThan(t + 499L)
        assertTrue(tracker.hasRecentHisnAnchor(t + 600L))

        tracker.clearHisnAnchorIfOlderThan(t + 600L)
        assertFalse(tracker.hasRecentHisnAnchor(t + 600L))

        tracker.recordHisnAnchor(t + 700L)
        tracker.recordOtherCardTouched(t + 750L)
        tracker.clearAll()
        assertFalse(tracker.hasRecentHisnAnchor(t + 800L))
        assertFalse(tracker.isOtherCardTouchSuppressed(t + 800L))
        // Negative clock delta must not activate stale anchor
        tracker.recordHisnAnchor(t + 1_000L)
        assertFalse(tracker.hasRecentHisnAnchor(t + 999L))
    }
}
