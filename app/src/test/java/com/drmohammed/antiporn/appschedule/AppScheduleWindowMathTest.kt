package com.drmohammed.antiporn.appschedule

import com.drmohammed.antiporn.appschedule.engine.AppScheduleWindowMath
import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.ZoneId

class AppScheduleWindowMathTest {

    private val utc = ZoneId.of("UTC")

    private fun epoch(year: Int, month: Int, day: Int, hour: Int, min: Int): Long =
        LocalDateTime.of(year, month, day, hour, min).atZone(utc).toInstant().toEpochMilli()

    @Test
    fun `same-day window 09-00 to 17-00 blocks inside and allows outside`() {
        val windows = listOf(AppScheduleWindow(9 * 60, 17 * 60))
        val expectedEnd = epoch(2026, 6, 15, 17, 0)

        assertNull(AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 15, 8, 59), utc))
        assertEquals(expectedEnd, AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 15, 9, 0), utc))
        assertEquals(expectedEnd, AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 15, 16, 59), utc))
        assertNull(AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 15, 17, 0), utc))
    }

    @Test
    fun `cross-midnight window 20-00 to 05-00 blocks across midnight and allows at 05-00`() {
        val windows = listOf(AppScheduleWindow(20 * 60, 5 * 60))
        val expectedEndNextDay = epoch(2026, 6, 16, 5, 0)

        assertNull(AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 15, 19, 59), utc))
        assertEquals(expectedEndNextDay, AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 15, 20, 0), utc))
        assertEquals(expectedEndNextDay, AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 15, 23, 59), utc))
        assertEquals(expectedEndNextDay, AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 16, 0, 0), utc))
        assertEquals(expectedEndNextDay, AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 16, 4, 59), utc))
        assertNull(AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 16, 5, 0), utc))
    }

    @Test
    fun `cross-midnight window on Monday spills into Tuesday 00-00 to 05-00 even if Tuesday bit is off`() {
        // 2026-06-15 is Monday
        val mondayOnlyMask = AppScheduleWindowMath.dayBit(DayOfWeek.MONDAY)
        val windows = listOf(AppScheduleWindow(20 * 60, 5 * 60, daysOfWeekMask = mondayOnlyMask))

        val expectedEnd = epoch(2026, 6, 16, 5, 0)
        assertEquals(expectedEnd, AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 16, 2, 30), utc))
        assertNull(AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 16, 21, 0), utc))
    }

    @Test
    fun `overlapping windows merge end timestamp continuously`() {
        val windows = listOf(
            AppScheduleWindow(20 * 60, 23 * 60),
            AppScheduleWindow(22 * 60, 5 * 60)
        )
        val expectedEnd = epoch(2026, 6, 16, 5, 0)
        assertEquals(expectedEnd, AppScheduleWindowMath.activeBlockEndEpochMs(windows, epoch(2026, 6, 15, 21, 0), utc))
    }

    @Test
    fun `nextTransitionEpochMs returns earliest start or end across multiple apps`() {
        val cfg = AppScheduleConfig(
            isEnabled = true,
            appSchedules = mapOf(
                "com.app.a" to listOf(AppScheduleWindow(20 * 60, 5 * 60)),
                "com.app.b" to listOf(AppScheduleWindow(18 * 60, 21 * 60))
            )
        )
        val now = epoch(2026, 6, 15, 19, 0) // inside b (ends 21:00), before a (starts 20:00)
        val next = AppScheduleWindowMath.nextTransitionEpochMs(cfg, now, utc)
        assertNotNull(next)
        assertEquals(epoch(2026, 6, 15, 20, 0), next)
    }

    @Test
    fun `disabled config or empty windows returns null transition`() {
        val disabled = AppScheduleConfig(
            isEnabled = false,
            appSchedules = mapOf("com.app.a" to listOf(AppScheduleWindow(20 * 60, 5 * 60)))
        )
        assertNull(AppScheduleWindowMath.nextTransitionEpochMs(disabled, epoch(2026, 6, 15, 12, 0), utc))
        assertNull(AppScheduleWindowMath.nextTransitionEpochMs(AppScheduleConfig(), epoch(2026, 6, 15, 12, 0), utc))
    }
}
