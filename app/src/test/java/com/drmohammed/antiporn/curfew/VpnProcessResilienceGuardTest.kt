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
            nowWallMs = 1_000_000L,
            sdkInt = 33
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
            nowWallMs = 1_000_000L,
            sdkInt = 33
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
            nowWallMs = nowMs,
            sdkInt = 33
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
            nowWallMs = nowMs,
            sdkInt = 33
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
            nowWallMs = nowMs,
            sdkInt = 33
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.NONE, snapshot.reason)
        assertFalse(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_returnsAggressiveKillWhenRecentTecnoReclaimProcessAvail() {
        val nowMs = 10_000_000L
        val tenMinutesAgoMs = nowMs - (10L * 60L * 1000L)
        for (desc in listOf("reclaim_process_avail", "MEMAVAILABLE LESS THAN THRESHOLD")) {
            val snapshot = VpnProcessResilienceGuard.evaluatePure(
                isLowRamFlag = false,
                totalMemBytes = 7682L * 1024L * 1024L,
                recentExits = listOf(
                    VpnProcessResilienceGuard.ExitRecord(
                        reason = ApplicationExitInfo.REASON_OTHER,
                        importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED,
                        timestampMs = tenMinutesAgoMs,
                        description = desc
                    )
                ),
                nowWallMs = nowMs,
                sdkInt = 35,
                manufacturer = "TECNO",
                brand = "TECNO"
            )
            assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.RECENT_AGGRESSIVE_OS_KILL, snapshot.reason)
            assertTrue(snapshot.requiresForcedFgs)
        }
    }

    @Test
    fun evaluatePure_ignoresOemCleanerSignatureOnBenignExitReason() {
        val nowMs = 10_000_000L
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 7682L * 1024L * 1024L,
            recentExits = listOf(
                VpnProcessResilienceGuard.ExitRecord(
                    reason = ApplicationExitInfo.REASON_USER_REQUESTED,
                    importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED,
                    timestampMs = nowMs - 60_000L,
                    description = "reclaim_process_avail"
                )
            ),
            nowWallMs = nowMs,
            sdkInt = 35,
            manufacturer = "TECNO",
            brand = "TECNO"
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.NONE, snapshot.reason)
        assertFalse(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_ignoresStaleTecnoReclaimProcessAvailOlderThan24Hours() {
        val nowMs = 100_000_000L
        val twentyFiveHoursAgoMs = nowMs - (25L * 60L * 60L * 1000L)
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 7682L * 1024L * 1024L,
            recentExits = listOf(
                VpnProcessResilienceGuard.ExitRecord(
                    reason = ApplicationExitInfo.REASON_OTHER,
                    importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED,
                    timestampMs = twentyFiveHoursAgoMs,
                    description = "[memAvailable less than threshold] reclaim_process_avail"
                )
            ),
            nowWallMs = nowMs,
            sdkInt = 35,
            manufacturer = "TECNO",
            brand = "TECNO"
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.NONE, snapshot.reason)
        assertFalse(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_ignoresGenericCachedReasonOtherAtImp400WithoutKillerSignature() {
        val nowMs = 10_000_000L
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 7682L * 1024L * 1024L,
            recentExits = listOf(
                VpnProcessResilienceGuard.ExitRecord(
                    reason = ApplicationExitInfo.REASON_OTHER,
                    importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED,
                    timestampMs = nowMs - 60_000L,
                    description = "stop due to routine cached cleanup"
                )
            ),
            nowWallMs = nowMs,
            sdkInt = 35,
            manufacturer = "TECNO",
            brand = "TECNO"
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
            nowWallMs = 1_000_000L,
            sdkInt = 33
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.NONE, snapshot.reason)
        assertEquals(6144L, snapshot.totalRamMb)
        assertFalse(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_returnsLowRamWhenTotalMemIs3712MbOnLegacyApi_honor9xLite() {
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 3712L * 1024L * 1024L,
            recentExits = emptyList(),
            nowWallMs = 1_000_000L,
            sdkInt = 28,
            manufacturer = "HUAWEI",
            brand = "HONOR"
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.LOW_RAM_DEVICE, snapshot.reason)
        assertTrue(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_returnsNoneOnModernApi33With4GbRamAndNoRecentKills() {
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 3712L * 1024L * 1024L,
            recentExits = emptyList(),
            nowWallMs = 1_000_000L,
            sdkInt = 33,
            manufacturer = "Google",
            brand = "google"
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.NONE, snapshot.reason)
        assertFalse(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_returnsAggressiveOemLegacyApiOnHonorApi28With6GbRam() {
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 6144L * 1024L * 1024L,
            recentExits = emptyList(),
            nowWallMs = 1_000_000L,
            sdkInt = 28,
            manufacturer = "HUAWEI",
            brand = "HONOR"
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.AGGRESSIVE_OEM_LEGACY_API, snapshot.reason)
        assertTrue(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_returnsNoneOnPixelApi28With6GbRam() {
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 6144L * 1024L * 1024L,
            recentExits = emptyList(),
            nowWallMs = 1_000_000L,
            sdkInt = 28,
            manufacturer = "Google",
            brand = "google"
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.NONE, snapshot.reason)
        assertFalse(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_returnsNoneOnHonorApi31With6GbRamAndNoRecentKills() {
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 6144L * 1024L * 1024L,
            recentExits = emptyList(),
            nowWallMs = 1_000_000L,
            sdkInt = 31,
            manufacturer = "HONOR",
            brand = "HONOR"
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.NONE, snapshot.reason)
        assertFalse(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_returnsNoneOnPixelApi28With4GbRam() {
        val snapshot = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = 3712L * 1024L * 1024L,
            recentExits = emptyList(),
            nowWallMs = 1_000_000L,
            sdkInt = 28,
            manufacturer = "Google",
            brand = "google"
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.NONE, snapshot.reason)
        assertFalse(snapshot.requiresForcedFgs)
    }

    @Test
    fun evaluatePure_respects4GiBBoundaryOnAggressiveOemApi29VsApi30() {
        val fourGiB = 4096L * 1024L * 1024L
        val fourGiBPlusOneMb = 4097L * 1024L * 1024L

        val api29At4GiB = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = fourGiB,
            recentExits = emptyList(),
            nowWallMs = 1_000_000L,
            sdkInt = 29,
            manufacturer = "Xiaomi",
            brand = "Redmi"
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.LOW_RAM_DEVICE, api29At4GiB.reason)

        val api29Above4GiB = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = fourGiBPlusOneMb,
            recentExits = emptyList(),
            nowWallMs = 1_000_000L,
            sdkInt = 29,
            manufacturer = "Xiaomi",
            brand = "Redmi"
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.AGGRESSIVE_OEM_LEGACY_API, api29Above4GiB.reason)

        val api30At4GiB = VpnProcessResilienceGuard.evaluatePure(
            isLowRamFlag = false,
            totalMemBytes = fourGiB,
            recentExits = emptyList(),
            nowWallMs = 1_000_000L,
            sdkInt = 30,
            manufacturer = "Xiaomi",
            brand = "Redmi"
        )
        assertEquals(VpnProcessResilienceGuard.ForcedFgsReason.NONE, api30At4GiB.reason)
    }

    @Test
    fun isAggressiveOem_handlesTurkishLocaleAndTokenBoundaries() {
        val original = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale("tr", "TR"))
            assertTrue(VpnProcessResilienceGuard.isAggressiveOem("HUAWEI", "HONOR"))
            assertTrue(VpnProcessResilienceGuard.isAggressiveOem("XIAOMI", "REDMI"))
            assertTrue(VpnProcessResilienceGuard.isAggressiveOem("INFINIX", "ITEL"))
            assertTrue(VpnProcessResilienceGuard.isAggressiveOem("Xiaomi Inc.", "POCO"))
            assertFalse(VpnProcessResilienceGuard.isAggressiveOem("Whitelabel", "Satelite"))
        } finally {
            java.util.Locale.setDefault(original)
        }
    }
}
