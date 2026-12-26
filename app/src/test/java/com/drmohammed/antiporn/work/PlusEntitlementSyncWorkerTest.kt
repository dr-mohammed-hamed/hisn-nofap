package com.drmohammed.antiporn.work

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlusEntitlementSyncWorkerTest {

    @Test
    fun `isPendingPollExpired treats missing timestamp as expired`() {
        assertTrue(PlusEntitlementSyncWorker.isPendingPollExpired(submittedAtMs = 0L, nowMs = 1_000_000L))
        assertTrue(PlusEntitlementSyncWorker.isPendingPollExpired(submittedAtMs = -10L, nowMs = 1_000_000L))
    }

    @Test
    fun `isPendingPollExpired respects 48h window and extreme negative skew`() {
        val start = 10_000_000_000L
        val maxAge = PlusEntitlementSyncWorker.MAX_PENDING_POLL_AGE_MS

        assertFalse(PlusEntitlementSyncWorker.isPendingPollExpired(start, start))
        assertFalse(PlusEntitlementSyncWorker.isPendingPollExpired(start, start + maxAge))
        assertTrue(PlusEntitlementSyncWorker.isPendingPollExpired(start, start + maxAge + 1L))

        // Small SNTP rollback stays active; extreme rollback (>48h) expires instead of polling forever
        assertFalse(PlusEntitlementSyncWorker.isPendingPollExpired(start, start - 60_000L))
        assertTrue(PlusEntitlementSyncWorker.isPendingPollExpired(start, start - maxAge - 1L))
    }
}
