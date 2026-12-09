package com.drmohammed.antiporn.core.model

import org.json.JSONObject

/**
 * A recurring daily time window during which an app is blocked (suspended).
 * Supports both same-day windows (startMinute < endMinute, e.g. 09:00..17:00)
 * and cross-midnight windows (startMinute > endMinute, e.g. 20:00..05:00).
 *
 * [daysOfWeekMask] is a 7-bit mask matching [java.time.DayOfWeek.value]:
 * bit 0 = Monday (1 shl 0) .. bit 6 = Sunday (1 shl 6). Default is [ALL_DAYS_MASK] (0x7F).
 */
data class AppScheduleWindow(
    val startMinuteOfDay: Int,
    val endMinuteOfDay: Int,
    val daysOfWeekMask: Int = ALL_DAYS_MASK,
    val isEnabled: Boolean = true
) {
    fun isValid(): Boolean =
        startMinuteOfDay in 0..MAX_MINUTE_OF_DAY &&
            endMinuteOfDay in 0..MAX_MINUTE_OF_DAY &&
            startMinuteOfDay != endMinuteOfDay &&
            (daysOfWeekMask and ALL_DAYS_MASK) != 0

    fun normalized(): AppScheduleWindow? {
        val cleanMask = daysOfWeekMask and ALL_DAYS_MASK
        if (cleanMask == 0) return null
        val s = startMinuteOfDay.coerceIn(0, MAX_MINUTE_OF_DAY)
        val e = endMinuteOfDay.coerceIn(0, MAX_MINUTE_OF_DAY)
        if (s == e) return null
        return copy(startMinuteOfDay = s, endMinuteOfDay = e, daysOfWeekMask = cleanMask)
    }

    companion object {
        const val MAX_MINUTE_OF_DAY = 1439
        const val ALL_DAYS_MASK = 0x7F
        const val DEFAULT_NIGHT_START_MIN = 20 * 60 // 20:00
        const val DEFAULT_NIGHT_END_MIN = 5 * 60    // 05:00
        const val DEFAULT_WORK_START_MIN = 9 * 60   // 09:00
        const val DEFAULT_WORK_END_MIN = 17 * 60    // 17:00
    }
}

/**
 * Policy configuration for per-app recurring block schedules ("أوقات إغلاق التطبيق").
 * Stored inside [DevicePolicyBundle] and synced between Guardian and Ward.
 */
data class AppScheduleConfig(
    val isEnabled: Boolean = true,
    val appSchedules: Map<String, List<AppScheduleWindow>> = emptyMap(),
    val guardianLockedSchedules: Map<String, List<AppScheduleWindow>> = emptyMap()
) {
    fun isEffectivelyActive(): Boolean =
        isEnabled && appSchedules.values.any { windows -> windows.any { it.isEnabled && it.isValid() } }

    fun activeWindowsFor(packageName: String): List<AppScheduleWindow> {
        if (!isEnabled) return emptyList()
        return appSchedules[packageName]
            ?.filter { it.isEnabled && it.isValid() }
            .orEmpty()
    }

    fun normalized(): AppScheduleConfig = copy(
        appSchedules = normalizeMap(appSchedules),
        guardianLockedSchedules = normalizeMap(guardianLockedSchedules)
    )

    fun toMap(): Map<String, Any?> = AppSchedulePolicyCodec.toMap(this)

    fun toJson(): JSONObject = AppSchedulePolicyCodec.toJson(this)

    companion object {
        const val MAX_WINDOWS_PER_APP = 4

        fun fromMap(raw: Any?): AppScheduleConfig = AppSchedulePolicyCodec.fromMap(raw)

        fun fromJson(json: JSONObject?): AppScheduleConfig = AppSchedulePolicyCodec.fromJson(json)

        internal fun normalizeMap(
            raw: Map<String, List<AppScheduleWindow>>
        ): Map<String, List<AppScheduleWindow>> {
            val result = linkedMapOf<String, List<AppScheduleWindow>>()
            for ((pkg, windows) in raw) {
                val trimmed = pkg.trim()
                if (trimmed.isBlank()) continue
                val clean = windows
                    .mapNotNull { it.normalized() }
                    .distinct()
                    .sortedWith(compareBy<AppScheduleWindow> { it.startMinuteOfDay }.thenBy { it.endMinuteOfDay })
                    .take(MAX_WINDOWS_PER_APP)
                if (clean.isNotEmpty()) {
                    result[trimmed] = clean
                }
            }
            return result
        }
    }
}
