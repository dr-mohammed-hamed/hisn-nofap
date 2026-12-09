package com.drmohammed.antiporn.appschedule.engine

import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * Pure schedule-window arithmetic using policy [ZoneId].
 * Handles same-day windows, cross-midnight windows (e.g. 20:00..05:00),
 * overlapping windows, day-of-week masks, and DST transitions.
 */
object AppScheduleWindowMath {

    fun dayBit(dayOfWeek: DayOfWeek): Int = 1 shl (dayOfWeek.value - 1)

    fun isDayEnabled(mask: Int, dayOfWeek: DayOfWeek): Boolean =
        (mask and dayBit(dayOfWeek)) != 0

    /**
     * Resolves the active block end timestamp (epoch ms) if [nowEpochMs] falls inside
     * any enabled window of [windows]. If multiple windows overlap or chain contiguously,
     * returns the merged continuous end timestamp. Returns `null` if not currently blocked.
     */
    fun activeBlockEndEpochMs(
        windows: List<AppScheduleWindow>,
        nowEpochMs: Long,
        zoneId: ZoneId
    ): Long? {
        val enabled = windows.filter { it.isEnabled && it.isValid() }
        if (enabled.isEmpty()) return null

        val nowZdt = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId)
        val today = nowZdt.toLocalDate()
        // Collect candidate intervals spanning [today - 1 day .. today + 2 days] to cover
        // cross-midnight spills from yesterday and chained intervals into tomorrow.
        val intervals = buildIntervals(enabled, today.minusDays(1), daysCount = 4, zoneId = zoneId)
        var currentEnd: Long? = null
        for ((startMs, endMs) in intervals) {
            if (currentEnd == null) {
                if (nowEpochMs in startMs until endMs) {
                    currentEnd = endMs
                }
            } else {
                // Merge overlapping or contiguous intervals (e.g., 20:00..00:00 + 00:00..05:00)
                if (startMs <= currentEnd && endMs > currentEnd) {
                    currentEnd = endMs
                }
            }
        }
        return currentEnd
    }

    /**
     * Computes the earliest future transition timestamp (epoch ms strictly > [nowEpochMs])
     * across all enabled packages in [config]. A transition is either a window start or end.
     * Scans up to 8 days ahead so weekly schedules always find their next wakeup.
     */
    fun nextTransitionEpochMs(
        config: AppScheduleConfig,
        nowEpochMs: Long,
        zoneId: ZoneId
    ): Long? {
        if (!config.isEnabled) return null
        val allWindows = config.appSchedules.values
            .flatten()
            .filter { it.isEnabled && it.isValid() }
        if (allWindows.isEmpty()) return null

        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).toLocalDate()
        val intervals = buildIntervals(allWindows, today.minusDays(1), daysCount = 9, zoneId = zoneId)
        var earliest: Long? = null
        for ((startMs, endMs) in intervals) {
            if (startMs > nowEpochMs && (earliest == null || startMs < earliest)) {
                earliest = startMs
            }
            if (endMs > nowEpochMs && (earliest == null || endMs < earliest)) {
                earliest = endMs
            }
        }
        return earliest
    }

    private fun buildIntervals(
        windows: List<AppScheduleWindow>,
        startDate: LocalDate,
        daysCount: Int,
        zoneId: ZoneId
    ): List<Pair<Long, Long>> {
        val result = ArrayList<Pair<Long, Long>>(windows.size * daysCount)
        for (offset in 0 until daysCount) {
            val date = startDate.plusDays(offset.toLong())
            val dow = date.dayOfWeek
            for (w in windows) {
                if (!isDayEnabled(w.daysOfWeekMask, dow)) continue
                val startTime = LocalTime.of(w.startMinuteOfDay / 60, w.startMinuteOfDay % 60)
                val endTime = LocalTime.of(w.endMinuteOfDay / 60, w.endMinuteOfDay % 60)
                val endDate = if (w.endMinuteOfDay > w.startMinuteOfDay) date else date.plusDays(1)
                val startMs = date.atTime(startTime).atZone(zoneId).toInstant().toEpochMilli()
                val endMs = endDate.atTime(endTime).atZone(zoneId).toInstant().toEpochMilli()
                if (endMs > startMs) {
                    result.add(startMs to endMs)
                }
            }
        }
        result.sortBy { it.first }
        return result
    }
}
