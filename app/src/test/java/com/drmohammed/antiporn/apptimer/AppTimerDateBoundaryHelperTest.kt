package com.drmohammed.antiporn.apptimer

import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class AppTimerDateBoundaryHelperTest {

    private lateinit var context: FakeTestApplicationContext

    @Before
    fun setUp() {
        context = FakeTestApplicationContext()
    }

    @After
    fun tearDown() {
        AppTimerDateBoundaryHelper.nowEpochOverride = null
        AppTimerDateBoundaryHelper.zoneIdOverride = null
    }

    @Test
    fun dateKeyAndNextMidnight_respectConfiguredPolicyZone() {
        val cairo = ZoneId.of("Africa/Cairo")
        AppTimerDateBoundaryHelper.zoneIdOverride = { cairo }

        val eveningCairo = ZonedDateTime.of(2026, 11, 29, 23, 45, 0, 0, cairo).toInstant().toEpochMilli()
        assertEquals("2026-11-29", AppTimerDateBoundaryHelper.currentDateKey(context, eveningCairo))

        val midnight = AppTimerDateBoundaryHelper.nextMidnightEpochMs(context, eveningCairo)
        val expectedMidnight = ZonedDateTime.of(2026, 11, 30, 0, 0, 0, 0, cairo).toInstant().toEpochMilli()
        assertEquals(expectedMidnight, midnight)
        assertEquals(15 * 60_000L, midnight - eveningCairo)
    }

    @Test
    fun nextMidnight_handlesDstSpringForwardDayLengthCorrectly() {
        val newYork = ZoneId.of("America/New_York")
        AppTimerDateBoundaryHelper.zoneIdOverride = { newYork }

        // 2026-03-08 is US Spring Forward (23-hour day in America/New_York)
        val morning = ZonedDateTime.of(2026, 3, 8, 1, 0, 0, 0, newYork).toInstant().toEpochMilli()
        val midnight = AppTimerDateBoundaryHelper.nextMidnightEpochMs(context, morning)
        val hoursBetween = (midnight - morning) / 3_600_000L
        assertEquals(22L, hoursBetween)
        assertEquals("2026-03-09", Instant.ofEpochMilli(midnight).atZone(newYork).toLocalDate().toString())
    }

    @Test
    fun retentionCutoffDateKey_subtractsDaysCleanly() {
        AppTimerDateBoundaryHelper.zoneIdOverride = { ZoneId.of("UTC") }
        val nov29 = ZonedDateTime.of(2026, 11, 29, 12, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        assertEquals("2026-11-15", AppTimerDateBoundaryHelper.retentionCutoffDateKey(context, 14L, nov29))
        assertTrue(AppTimerDateBoundaryHelper.retentionCutoffDateKey(context, 14L, nov29) < "2026-11-29")
    }
}
