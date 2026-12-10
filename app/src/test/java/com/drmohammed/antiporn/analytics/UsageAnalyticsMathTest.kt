package com.drmohammed.antiporn.analytics

import com.drmohammed.antiporn.analytics.data.UsageAnalyticsMath
import com.drmohammed.antiporn.analytics.data.UsageStatsDailyReader
import com.drmohammed.antiporn.analytics.model.DailyTotalPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageAnalyticsMathTest {

    @Test
    fun `computeDeltaPercent handles decrease, increase, and zero yesterday`() {
        assertEquals(-20, UsageAnalyticsMath.computeDeltaPercent(todayMillis = 80_000L, yesterdayMillis = 100_000L))
        assertEquals(25, UsageAnalyticsMath.computeDeltaPercent(todayMillis = 125_000L, yesterdayMillis = 100_000L))
        assertEquals(0, UsageAnalyticsMath.computeDeltaPercent(todayMillis = 100_000L, yesterdayMillis = 100_000L))
        assertNull(UsageAnalyticsMath.computeDeltaPercent(todayMillis = 50_000L, yesterdayMillis = 0L))
    }

    @Test
    fun `computeWeeklyAverage averages all daily points safely`() {
        assertEquals(0L, UsageAnalyticsMath.computeWeeklyAverage(emptyList()))
        val points = listOf(
            DailyTotalPoint("2026-12-04", "Fri", 60_000L, 10),
            DailyTotalPoint("2026-12-05", "Sat", 120_000L, 20),
            DailyTotalPoint("2026-12-06", "Sun", 90_000L, 15)
        )
        assertEquals(90_000L, UsageAnalyticsMath.computeWeeklyAverage(points))
    }

    @Test
    fun `shouldExcludePackage filters hisn, default launcher, custom excluded, non-launcher, and islamic apps`() {
        assertTrue(
            UsageStatsDailyReader.shouldExcludePackage(
                packageName = "com.drmohammed.antiporn",
                defaultLauncherPackage = "com.sec.android.app.launcher",
                excludedPackages = emptySet(),
                hasLauncherIntent = true,
                excludeIslamicApps = false
            )
        )
        assertTrue(
            UsageStatsDailyReader.shouldExcludePackage(
                packageName = "com.sec.android.app.launcher",
                defaultLauncherPackage = "com.sec.android.app.launcher",
                excludedPackages = emptySet(),
                hasLauncherIntent = true,
                excludeIslamicApps = false
            )
        )
        assertTrue(
            UsageStatsDailyReader.shouldExcludePackage(
                packageName = "com.whatsapp",
                defaultLauncherPackage = "com.sec.android.app.launcher",
                excludedPackages = setOf("com.whatsapp"),
                hasLauncherIntent = true,
                excludeIslamicApps = false
            )
        )
        assertTrue(
            UsageStatsDailyReader.shouldExcludePackage(
                packageName = "com.android.systemui",
                defaultLauncherPackage = "com.sec.android.app.launcher",
                excludedPackages = emptySet(),
                hasLauncherIntent = false,
                excludeIslamicApps = false
            )
        )
        assertTrue(
            UsageStatsDailyReader.shouldExcludePackage(
                packageName = "com.quran.labs.androidquran",
                defaultLauncherPackage = "com.sec.android.app.launcher",
                excludedPackages = emptySet(),
                hasLauncherIntent = true,
                excludeIslamicApps = true
            )
        )
        assertFalse(
            UsageStatsDailyReader.shouldExcludePackage(
                packageName = "com.instagram.android",
                defaultLauncherPackage = "com.sec.android.app.launcher",
                excludedPackages = emptySet(),
                hasLauncherIntent = true,
                excludeIslamicApps = true
            )
        )
    }
}
