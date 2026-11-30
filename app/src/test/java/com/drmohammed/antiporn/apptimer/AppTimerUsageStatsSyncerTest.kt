package com.drmohammed.antiporn.apptimer

import com.drmohammed.antiporn.apptimer.engine.AppTimerUsageStatsSyncer
import com.drmohammed.antiporn.apptimer.engine.AppTimerUsageStatsSyncer.RawUsageEvent
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class AppTimerUsageStatsSyncerTest {

    private lateinit var context: FakeTestApplicationContext
    private val utc = ZoneId.of("UTC")

    @Before
    fun setUp() {
        context = FakeTestApplicationContext()
        AppTimerDateBoundaryHelper.zoneIdOverride = { utc }
    }

    @After
    fun tearDown() {
        AppTimerDateBoundaryHelper.zoneIdOverride = null
    }

    @Test
    fun computeUsageByDay_countsMultipleSessionsAndSplitsAcrossMidnight() {
        val pkg = "com.google.android.youtube"
        val start = ZonedDateTime.of(2026, 11, 29, 23, 50, 0, 0, utc).toInstant().toEpochMilli()
        val end = ZonedDateTime.of(2026, 11, 30, 0, 15, 0, 0, utc).toInstant().toEpochMilli()

        val events = listOf(
            RawUsageEvent(pkg, AppTimerUsageStatsSyncer.TYPE_FOREGROUND, start + 2 * 60_000L), // 23:52
            RawUsageEvent(pkg, AppTimerUsageStatsSyncer.TYPE_SCREEN_NON_INTERACTIVE, end - 5 * 60_000L) // 00:10
        )

        val result = AppTimerUsageStatsSyncer.computeUsageByDay(
            events = events,
            limitedPackages = setOf(pkg),
            windowStartMs = start,
            windowEndMs = end,
            dayKeyResolver = { AppTimerDateBoundaryHelper.currentDateKey(context, it) },
            nextMidnightResolver = { AppTimerDateBoundaryHelper.nextMidnightEpochMs(context, it) }
        )

        // Nov 29: 23:52 -> 00:00 = 8m; Nov 30: 00:00 -> 00:10 = 10m
        assertEquals(8 * 60_000L, result["2026-11-29"]?.get(pkg))
        assertEquals(10 * 60_000L, result["2026-11-30"]?.get(pkg))
    }

    @Test
    fun computeUsageByDay_ignoresUnpairedOrNonTargetEvents() {
        val t0 = 1_790_000_000_000L
        val events = listOf(
            RawUsageEvent("com.other.app", AppTimerUsageStatsSyncer.TYPE_FOREGROUND, t0 + 1_000L),
            RawUsageEvent("com.other.app", AppTimerUsageStatsSyncer.TYPE_BACKGROUND, t0 + 60_000L),
            RawUsageEvent("com.target.app", AppTimerUsageStatsSyncer.TYPE_FOREGROUND, t0 + 5_000L)
        )
        val result = AppTimerUsageStatsSyncer.computeUsageByDay(
            events = events,
            limitedPackages = setOf("com.target.app"),
            windowStartMs = t0,
            windowEndMs = t0 + 120_000L,
            dayKeyResolver = { "2026-11-29" },
            nextMidnightResolver = { t0 + 86_400_000L }
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun computeUsageByDay_seedsInitialActivePackageAndHandlesNestedActivities() {
        val pkg = "com.google.android.youtube"
        val start = ZonedDateTime.of(2026, 11, 29, 12, 0, 0, 0, utc).toInstant().toEpochMilli()
        val end = start + 10 * 60_000L

        // Initial active package closes at +3m; later nested RESUMED(A) -> RESUMED(A) -> PAUSED(A) -> PAUSED(A)
        val events = listOf(
            RawUsageEvent(pkg, AppTimerUsageStatsSyncer.TYPE_BACKGROUND, start + 3 * 60_000L),
            RawUsageEvent(pkg, AppTimerUsageStatsSyncer.TYPE_FOREGROUND, start + 4 * 60_000L),
            RawUsageEvent(pkg, AppTimerUsageStatsSyncer.TYPE_FOREGROUND, start + 5 * 60_000L),
            RawUsageEvent(pkg, AppTimerUsageStatsSyncer.TYPE_BACKGROUND, start + 6 * 60_000L),
            RawUsageEvent(pkg, AppTimerUsageStatsSyncer.TYPE_BACKGROUND, start + 8 * 60_000L)
        )

        val result = AppTimerUsageStatsSyncer.computeUsageByDay(
            events = events,
            limitedPackages = setOf(pkg),
            windowStartMs = start,
            windowEndMs = end,
            dayKeyResolver = { AppTimerDateBoundaryHelper.currentDateKey(context, it) },
            nextMidnightResolver = { AppTimerDateBoundaryHelper.nextMidnightEpochMs(context, it) },
            initialActivePackage = pkg
        )

        // 3m initial + 4m nested (4m -> 8m) = 7m
        assertEquals(7 * 60_000L, result["2026-11-29"]?.get(pkg))
    }
}
