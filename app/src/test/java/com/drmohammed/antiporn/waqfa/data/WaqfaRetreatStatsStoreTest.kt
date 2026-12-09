package com.drmohammed.antiporn.waqfa.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WaqfaRetreatStatsStoreTest {

    @Test
    fun `parseAndPruneTimestamps drops entries older than 7 days and ignores malformed tokens`() {
        val now = 1_700_000_000_000L
        val eightDaysAgo = now - WaqfaRetreatStatsStore.SEVEN_DAYS_MS - 1_000L
        val twoDaysAgo = now - 2 * 24 * 60 * 60 * 1000L
        val raw = "$eightDaysAgo,bad_token,,$twoDaysAgo,$now"

        val result = WaqfaRetreatStatsStore.parseAndPruneTimestamps(raw, now)

        assertEquals(listOf(twoDaysAgo, now), result)
    }

    @Test
    fun `parseAndPruneTimestamps preserves recent retreats within 7 days`() {
        val now = 1_700_000_000_000L
        val exactlySevenDaysAgo = now - WaqfaRetreatStatsStore.SEVEN_DAYS_MS
        val oneHourAgo = now - 3_600_000L
        val raw = "$exactlySevenDaysAgo,$oneHourAgo"

        val result = WaqfaRetreatStatsStore.parseAndPruneTimestamps(raw, now)

        assertEquals(listOf(exactlySevenDaysAgo, oneHourAgo), result)
    }

    @Test
    fun `parseAndPruneTimestamps handles null or blank input`() {
        val now = 1_700_000_000_000L
        assertTrue(WaqfaRetreatStatsStore.parseAndPruneTimestamps(null, now).isEmpty())
        assertTrue(WaqfaRetreatStatsStore.parseAndPruneTimestamps("   ", now).isEmpty())
    }
}
