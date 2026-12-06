package com.drmohammed.antiporn.curfew

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnProcessResilienceGuardTest {

    @After
    fun tearDown() {
        VpnProcessResilienceGuard.clearCacheForTest()
    }

    @Test
    fun evaluatePure_returnsLowRamWhenFlagTrue() {
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = true,
            totalMemBytes = 6L * 1024L * 1024L * 1024L,
            recentExits = emptyList(),
            nowWallMs = 1_000_000L
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.LOW_RAM_DEVICE, snapshot.reason)
        assertTrue(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_returnsLowRamWhenTotalMemAtOrBelow3GiB() {
        val totalMem1831Mb = 1831L * 1024L * 1024L
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = totalMem1831Mb,
            recentExits = emptyList(),
            nowWallMs = 1_000_000L
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.LOW_RAM_DEVICE, snapshot.reason)
        assertEquals(1831L, snapshot.totalRamMb)
        assertTrue(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_returnsAggressiveKillWhenRecentPeriodicCleanerPresent() {
        val nowMs = 10_000_000L
        val tenMinutesAgoMs = nowMs - (10L * 60L * 1000L)
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 6L * 1024L * 1024L * 1024L,
            recentExits = listOf(
                VpnProcessResilienceGuard.ExitRecord(
                    reason = ApplicationExitInfo.REASON_OTHER,
                    importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED,
                    timestampMs = tenMinutesAgoMs,
                    description = "PeriodicCleaner(3/-1/cycle)"
                )
            ),
            nowWallMs = nowMs
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.RECENT_AGGRESSIVE_OS_KILL, snapshot.reason)
        assertEquals("PeriodicCleaner(3/-1/cycle)", snapshot.matchedExitDescription)
        assertTrue(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_ignoresStalePeriodicCleanerOlderThan24Hours() {
        val nowMs = 100_000_000L
        val twentyFiveHoursAgoMs = nowMs - (25L * 60L * 60L * 1000L)
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 6L * 1024L * 1024L * 1024L,
            recentExits = listOf(
                VpnProcessResilienceGuard.ExitRecord(
                    reason = ApplicationExitInfo.REASON_OTHER,
                    importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED,
                    timestampMs = twentyFiveHoursAgoMs,
                    description = "PeriodicCleaner(3/-1/cycle)"
                )
            ),
            nowWallMs = nowMs
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.NONE, snapshot.reason)
        assertFalse(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_ignoresZeroImportanceReasonOtherWithoutOemDescription() {
        val nowMs = 10_000_000L
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 6144L * 1024L * 1024L,
            recentExits = listOf(
                VpnProcessResilienceGuard.ExitRecord(
                    reason = ApplicationExitInfo.REASON_OTHER,
                    importance = 0,
                    timestampMs = nowMs - 60_000L,
                    description = null
                )
            ),
            nowWallMs = nowMs
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.NONE, snapshot.reason)
        assertFalse(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_returnsNoneOnHealthyHighRamDevice() {
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 6144L * 1024L * 1024L,
            recentExits = emptyList(),
            nowWallMs = 1_000_000L
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.NONE, snapshot.reason)
        assertEquals(6144L, snapshot.totalRamMb)
        assertFalse(snapshot.requiresForcedFgs)
    }
}
