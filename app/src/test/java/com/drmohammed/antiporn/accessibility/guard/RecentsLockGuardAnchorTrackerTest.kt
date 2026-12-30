package com.drmohammed.antiporn.accessibility.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentsLockGuardAnchorTrackerTest {

    @Test
    fun defaultSuppressWindow_isTightPreMenuWindow() {
        assertEquals(900L, RecentsLockGuardAnchorTracker.DEFAULT_OTHER_CARD_SUPPRESS_WINDOW_MS)
        assertEquals(15_000L, RecentsLockGuardAnchorTracker.DEFAULT_MENU_STALE_CEILING_MS)
    }

    @Test
    fun recordHisnAnchor_armsUntilTtlExpires() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 10_000L,
            otherCardSuppressWindowMs = 900L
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
    fun recordOtherCardTouched_suppressesStaleAnchorWithinPreMenuWindowWithoutWipingIt() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 900L
        )
        val t = 10_000L
        tracker.recordHisnAnchor(t)
        tracker.recordOtherCardTouched(t)

        assertFalse(tracker.isEffectiveRecentAnchorActive(t + 500L))
        assertTrue(tracker.hasRecentHisnAnchor(t + 500L))
        assertFalse(tracker.isEffectiveRecentAnchorActive(t + 900L))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t + 901L))
    }

    @Test
    fun recordHisnAnchor_immediatelyClearsOtherCardTouchAndMenuSuppression() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 900L,
            menuStaleCeilingMs = 15_000L
        )
        val t = 10_000L
        tracker.recordOtherCardTouched(t)
        assertTrue(tracker.markOtherCardMenuObserved(t + 150L))
        assertTrue(tracker.isOtherCardTouchSuppressed(t + 3_000L))

        tracker.recordHisnAnchor(t + 3_100L)
        assertFalse(tracker.isOtherCardTouchSuppressed(t + 3_100L))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t + 3_100L))
    }

    @Test
    fun markOtherCardMenuObserved_scopesSuppressionToMenuLifecycleWithSafetyCap() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 900L,
            menuStaleCeilingMs = 15_000L
        )
        val t = 10_000L
        tracker.recordHisnAnchor(t)

        assertFalse(tracker.markOtherCardMenuObserved(t + 100L))

        tracker.recordOtherCardTouched(t + 200L)
        assertTrue(tracker.markOtherCardMenuObserved(t + 350L))
        assertTrue(tracker.isOtherCardTouchSuppressed(t + 5_000L))
        assertFalse(tracker.isEffectiveRecentAnchorActive(t + 5_000L))

        assertTrue(tracker.markOtherCardMenuObserved(t + 12_000L))
        assertTrue(tracker.isOtherCardTouchSuppressed(t + 27_000L))
        assertFalse(tracker.isOtherCardTouchSuppressed(t + 27_001L))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t + 27_001L))
        assertFalse(tracker.markOtherCardMenuObserved(t + 27_002L))
    }

    @Test
    fun markOtherCardMenuObserved_doesNotPromoteAfterTouchWindowExpired() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 900L
        )
        val t = 10_000L
        tracker.recordHisnAnchor(t)
        tracker.recordOtherCardTouched(t)

        assertFalse(tracker.markOtherCardMenuObserved(t + 901L))
        assertFalse(tracker.isOtherCardTouchSuppressed(t + 901L))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t + 901L))
    }

    @Test
    fun clearOtherCardSuppressionOnMenuClosed_preservesPreMenuWindowAndIgnoresStaleScans() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 900L,
            menuStaleCeilingMs = 15_000L
        )
        val t = 10_000L
        tracker.recordHisnAnchor(t)
        tracker.recordOtherCardTouched(t + 100L)

        // Menu not observed yet -> clearing must preserve the 900ms pre-menu touch window
        tracker.clearOtherCardSuppressionOnMenuClosed(t + 250L)
        assertTrue(tracker.isOtherCardTouchSuppressed(t + 300L))
        assertFalse(tracker.isEffectiveRecentAnchorActive(t + 300L))

        // Menu observed -> stale scan started before menu observation must NOT clear suppression
        assertTrue(tracker.markOtherCardMenuObserved(t + 400L))
        tracker.clearOtherCardSuppressionOnMenuClosed(t + 399L)
        assertTrue(tracker.isOtherCardTouchSuppressed(t + 1_000L))

        // Fresh menu-closed scan clears suppression immediately
        tracker.clearOtherCardSuppressionOnMenuClosed(t + 1_000L)
        assertFalse(tracker.isOtherCardTouchSuppressed(t + 1_050L))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t + 1_050L))
    }

    @Test
    fun clearOtherCardSuppressionOnMenuClosed_respectsContentChangeSettleAge() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 900L,
            menuStaleCeilingMs = 15_000L
        )
        val t = 10_000L
        val settleMs = RecentsLockGuardAnchorTracker.DEFAULT_MENU_CLOSE_CONTENT_SETTLE_MS
        tracker.recordHisnAnchor(t)
        tracker.recordOtherCardTouched(t + 100L)
        assertTrue(tracker.markOtherCardMenuObserved(t + 200L))

        // Mid-animation content-change scan before settle age must keep suppression alive
        tracker.clearOtherCardSuppressionOnMenuClosed(t + 200L + settleMs - 1L, minMenuOpenAgeMs = settleMs)
        assertTrue(tracker.isOtherCardTouchSuppressed(t + 200L + settleMs - 1L))

        // Settled Recents content-change scan after menu dismissal clears suppression immediately
        tracker.clearOtherCardSuppressionOnMenuClosed(t + 200L + settleMs, minMenuOpenAgeMs = settleMs)
        assertFalse(tracker.isOtherCardTouchSuppressed(t + 200L + settleMs))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t + 200L + settleMs))
    }

    @Test
    fun markOtherCardMenuObserved_allowRefreshFalseCapsAtInitialCeiling() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 900L,
            menuStaleCeilingMs = 15_000L
        )
        val t = 10_000L
        tracker.recordOtherCardTouched(t)
        assertTrue(tracker.markOtherCardMenuObserved(t + 200L, allowRefresh = false))
        assertTrue(tracker.markOtherCardMenuObserved(t + 12_000L, allowRefresh = false))
        // Still capped at (t + 200L) + 15_000L = t + 15_200L
        assertTrue(tracker.isOtherCardTouchSuppressed(t + 15_200L))
        assertFalse(tracker.isOtherCardTouchSuppressed(t + 15_201L))
    }

    @Test
    fun clearOtherCardSuppressionOnMenuClosed_allowsImmediateHisnGuardAtPlus100Ms() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 900L,
            menuStaleCeilingMs = 15_000L
        )
        val t = 10_000L
        tracker.recordHisnAnchor(t)
        tracker.recordOtherCardTouched(t + 100L)
        assertTrue(tracker.markOtherCardMenuObserved(t + 200L))
        assertTrue(tracker.isOtherCardTouchSuppressed(t + 3_000L))

        tracker.clearOtherCardSuppressionOnMenuClosed()
        assertFalse(tracker.isOtherCardTouchSuppressed(t + 3_100L))
        assertTrue(tracker.hasRecentHisnAnchor(t + 3_100L))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t + 3_100L))
    }

    @Test
    fun clearHisnAnchor_disarmsUntilReArmed() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 900L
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
            otherCardSuppressWindowMs = 900L
        )
        val t = 10_000L
        tracker.recordHisnAnchor(t)
        tracker.recordOtherCardTouched(t + 100L)
        tracker.recordHisnAnchorFromScan(t + 150L)

        assertTrue(tracker.isOtherCardTouchSuppressed(t + 200L))
        assertFalse(tracker.isEffectiveRecentAnchorActive(t + 200L))
        assertTrue(tracker.isOtherCardTouchSuppressed(t + 1_000L))
        assertFalse(tracker.isOtherCardTouchSuppressed(t + 1_001L))
        assertTrue(tracker.isEffectiveRecentAnchorActive(t + 1_001L))
    }

    @Test
    fun clearHisnAnchorIfOlderThan_ignoresStaleWorkerScanAndClearAllResetsBoth() {
        val tracker = RecentsLockGuardAnchorTracker(
            anchorTtlMs = 60_000L,
            otherCardSuppressWindowMs = 900L
        )
        val t = 20_000L
        tracker.recordHisnAnchor(t + 500L)
        tracker.clearHisnAnchorIfOlderThan(t + 499L)
        assertTrue(tracker.hasRecentHisnAnchor(t + 600L))

        tracker.clearHisnAnchorIfOlderThan(t + 600L)
        assertFalse(tracker.hasRecentHisnAnchor(t + 600L))

        tracker.recordHisnAnchor(t + 700L)
        tracker.recordOtherCardTouched(t + 750L)
        assertTrue(tracker.markOtherCardMenuObserved(t + 800L))
        tracker.clearAll()
        assertFalse(tracker.hasRecentHisnAnchor(t + 850L))
        assertFalse(tracker.isOtherCardTouchSuppressed(t + 850L))
        tracker.recordHisnAnchor(t + 1_000L)
        assertFalse(tracker.hasRecentHisnAnchor(t + 999L))
    }
}
