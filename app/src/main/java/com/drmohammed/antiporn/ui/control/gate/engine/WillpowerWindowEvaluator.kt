package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import java.util.Calendar
import java.util.TimeZone

class WillpowerWindowEvaluator {

    data class WindowStatus(
        val isOpenNow: Boolean,
        val nextOpenInMs: Long
    )

    fun evaluate(
        config: WillpowerWindowConfig,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): WindowStatus {
        if (config.allowedDays.isEmpty() || config.startMinuteOfDay == config.endMinuteOfDay) {
            return WindowStatus(isOpenNow = false, nextOpenInMs = 0L)
        }

        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        val currentDay = cal.get(Calendar.DAY_OF_WEEK)
        val currentMinute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val start = config.startMinuteOfDay
        val end = config.endMinuteOfDay

        val isOpen = if (start < end) {
            currentDay in config.allowedDays && currentMinute in start until end
        } else {
            val prevDay = previousDayOfWeek(currentDay)
            (currentDay in config.allowedDays && currentMinute >= start) ||
                (prevDay in config.allowedDays && currentMinute < end)
        }

        if (isOpen) {
            return WindowStatus(isOpenNow = true, nextOpenInMs = 0L)
        }

        val nextOpenInMs = computeNextOpenInMs(config, nowMs, timeZone)
        return WindowStatus(isOpenNow = false, nextOpenInMs = nextOpenInMs)
    }

    private fun computeNextOpenInMs(
        config: WillpowerWindowConfig,
        nowMs: Long,
        timeZone: TimeZone
    ): Long {
        val base = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val startHour = config.startMinuteOfDay / 60
        val startMinute = config.startMinuteOfDay % 60

        for (dayOffset in 0..7) {
            val candidate = (base.clone() as Calendar).apply {
                add(Calendar.DAY_OF_YEAR, dayOffset)
                set(Calendar.HOUR_OF_DAY, startHour)
                set(Calendar.MINUTE, startMinute)
            }
            val day = candidate.get(Calendar.DAY_OF_WEEK)
            if (day in config.allowedDays && candidate.timeInMillis > nowMs) {
                return candidate.timeInMillis - nowMs
            }
        }
        return 0L
    }

    private fun previousDayOfWeek(day: Int): Int = when (day) {
        Calendar.SUNDAY -> Calendar.SATURDAY
        else -> day - 1
    }
}
