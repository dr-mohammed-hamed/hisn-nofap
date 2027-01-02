package com.drmohammed.antiporn.accessibility.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsageStatsForegroundResolverTest {

    @Test
    fun resolveInternal_fallsBackFromTier1ToTier2ToTier3AndClampsWindows() {
        val eventWindows = mutableListOf<Pair<Long, Long>>()
        var statsCalls = 0

        // Tier 1 hits immediately -> Tier 2 & Tier 3 skipped.
        val tier1 = UsageStatsForegroundResolver.resolveInternal(
            nowMs = 1_000_000L,
            queryEventsFn = { s, e ->
                eventWindows.add(s to e)
                "com.tier1.app"
            },
            queryStatsFn = { _, _ ->
                statsCalls++
                "com.tier3.app"
            }
        )
        assertEquals("com.tier1.app", tier1)
        assertEquals(listOf(970_000L to 1_000_000L), eventWindows)
        assertEquals(0, statsCalls)

        // Tier 1 null -> Tier 2 hits.
        eventWindows.clear()
        val tier2 = UsageStatsForegroundResolver.resolveInternal(
            nowMs = 1_000_000L,
            queryEventsFn = { s, e ->
                eventWindows.add(s to e)
                if (eventWindows.size == 1) null else "com.tier2.app"
            },
            queryStatsFn = { _, _ ->
                statsCalls++
                "com.tier3.app"
            }
        )
        assertEquals("com.tier2.app", tier2)
        assertEquals(listOf(970_000L to 1_000_000L, 700_000L to 1_000_000L), eventWindows)
        assertEquals(0, statsCalls)

        // Tier 1 & Tier 2 null -> Tier 3 hits with exact 30m lookback.
        eventWindows.clear()
        val statsWindows = mutableListOf<Pair<Long, Long>>()
        val tier3Exact = UsageStatsForegroundResolver.resolveInternal(
            nowMs = 2_000_000L,
            queryEventsFn = { s, e ->
                eventWindows.add(s to e)
                null
            },
            queryStatsFn = { s, e ->
                statsWindows.add(s to e)
                "com.tier3.app"
            }
        )
        assertEquals("com.tier3.app", tier3Exact)
        assertEquals(listOf(1_970_000L to 2_000_000L, 1_700_000L to 2_000_000L), eventWindows)
        assertEquals(listOf(200_000L to 2_000_000L), statsWindows)

        // Negative startMs clamped to 0L.
        eventWindows.clear()
        statsWindows.clear()
        val tier3 = UsageStatsForegroundResolver.resolveInternal(
            nowMs = 5_000L,
            queryEventsFn = { s, e ->
                eventWindows.add(s to e)
                null
            },
            queryStatsFn = { s, e ->
                statsWindows.add(s to e)
                "com.tier3.app"
            }
        )
        assertEquals("com.tier3.app", tier3)
        assertEquals(listOf(0L to 5_000L, 0L to 5_000L), eventWindows)
        assertEquals(listOf(0L to 5_000L), statsWindows)
    }

    @Test
    fun selectLatestFromStats_ignoresBlankPackagesAndZeroLastTimeUsed() {
        val selected = UsageStatsForegroundResolver.selectLatestFromStats(
            listOf(
                UsageStatsForegroundResolver.UsageStatEntry("  ", 9_999L),
                UsageStatsForegroundResolver.UsageStatEntry(null, 9_999L),
                UsageStatsForegroundResolver.UsageStatEntry("com.zero.used", 0L),
                UsageStatsForegroundResolver.UsageStatEntry("com.older.app", 1_000L),
                UsageStatsForegroundResolver.UsageStatEntry("com.latest.app", 2_500L)
            )
        )
        assertEquals("com.latest.app", selected)

        assertNull(
            UsageStatsForegroundResolver.selectLatestFromStats(
                listOf(
                    UsageStatsForegroundResolver.UsageStatEntry("com.zero.used", 0L),
                    UsageStatsForegroundResolver.UsageStatEntry("", 500L)
                )
            )
        )
    }

    @Test
    fun resolveInternal_securityExceptionFailsFastOnFirstCall() {
        var eventCalls = 0
        var statsCalls = 0

        val result = UsageStatsForegroundResolver.resolveInternal(
            nowMs = 1_000_000L,
            queryEventsFn = { _, _ ->
                eventCalls++
                throw SecurityException("PACKAGE_USAGE_STATS denied")
            },
            queryStatsFn = { _, _ ->
                statsCalls++
                "com.should.not.run"
            }
        )

        assertNull(result)
        assertEquals(1, eventCalls)
        assertEquals(0, statsCalls)
    }
}
