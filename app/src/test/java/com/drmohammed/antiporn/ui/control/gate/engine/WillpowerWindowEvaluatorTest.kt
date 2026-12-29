package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class WillpowerWindowEvaluatorTest {

    private val evaluator = WillpowerWindowEvaluator()
    private val utc = TimeZone.getTimeZone("UTC")

    private fun utcTime(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        return Calendar.getInstance(utc).apply {
            set(year, month, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Test
    fun normalWindowIsOpenInsideRangeAndClosedOutside() {
        val config = WillpowerWindowConfig(
            allowedDays = setOf(Calendar.MONDAY, Calendar.WEDNESDAY),
            startMinuteOfDay = 8 * 60,
            endMinuteOfDay = 9 * 60
        )

        // Monday 2026-12-14 08:30 UTC
        val mondayInside = utcTime(2026, Calendar.DECEMBER, 14, 8, 30)
        assertTrue(evaluator.evaluate(config, mondayInside, utc).isOpenNow)

        // Monday 2026-12-14 07:45 UTC -> opens in 15 mins
        val mondayBefore = utcTime(2026, Calendar.DECEMBER, 14, 7, 45)
        val beforeStatus = evaluator.evaluate(config, mondayBefore, utc)
        assertFalse(beforeStatus.isOpenNow)
        assertEquals(15 * 60_000L, beforeStatus.nextOpenInMs)

        // Tuesday 2026-12-15 08:30 UTC -> not an allowed day, next is Wednesday 08:00 (23h 30m)
        val tuesday = utcTime(2026, Calendar.DECEMBER, 15, 8, 30)
        val tuesdayStatus = evaluator.evaluate(config, tuesday, utc)
        assertFalse(tuesdayStatus.isOpenNow)
        assertEquals((23 * 60 + 30) * 60_000L, tuesdayStatus.nextOpenInMs)
    }

    @Test
    fun midnightCrossingWindowRespectsPreviousAllowedDay() {
        val config = WillpowerWindowConfig(
            allowedDays = setOf(Calendar.MONDAY),
            startMinuteOfDay = 23 * 60,
            endMinuteOfDay = 1 * 60
        )

        // Monday 23:30 -> open
        val mondayNight = utcTime(2026, Calendar.DECEMBER, 14, 23, 30)
        assertTrue(evaluator.evaluate(config, mondayNight, utc).isOpenNow)

        // Tuesday 00:30 -> still open because Monday crossed midnight
        val tuesdayEarly = utcTime(2026, Calendar.DECEMBER, 15, 0, 30)
        assertTrue(evaluator.evaluate(config, tuesdayEarly, utc).isOpenNow)

        // Tuesday 01:00 -> closed
        val tuesdayAfter = utcTime(2026, Calendar.DECEMBER, 15, 1, 0)
        assertFalse(evaluator.evaluate(config, tuesdayAfter, utc).isOpenNow)
    }

    @Test
    fun emptyDaysAndZeroWidthWindowStayClosed() {
        val now = utcTime(2026, Calendar.DECEMBER, 14, 8, 30)
        assertFalse(evaluator.evaluate(WillpowerWindowConfig(allowedDays = emptySet()), now, utc).isOpenNow)
        assertFalse(evaluator.evaluate(WillpowerWindowConfig(startMinuteOfDay = 480, endMinuteOfDay = 480), now, utc).isOpenNow)
    }

    @Test
    fun willpowerWindowConfig_defaultsToNoon12To13() {
        val defaults = WillpowerWindowConfig()
        assertEquals(12 * 60, defaults.startMinuteOfDay)
        assertEquals(13 * 60, defaults.endMinuteOfDay)
        assertEquals(WillpowerWindowConfig.ALL_DAYS, defaults.allowedDays)
    }
}
