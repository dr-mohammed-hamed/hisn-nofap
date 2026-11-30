package com.drmohammed.antiporn.apptimer.model

/**
 * Snapshot of daily quota state and consumption for a single package on a given [dateKey].
 */
data class AppDailyUsageSummary(
    val packageName: String,
    val dateKey: String,
    val usedMillis: Long,
    val limitMinutes: Int?,
    val remainingMillis: Long?,
    val isExhausted: Boolean,
    val isFrozenByTimer: Boolean
) {
    val usedMinutesFloor: Int get() = (usedMillis / 60_000L).toInt()
    val usedSecondsTotal: Int get() = (usedMillis / 1_000L).toInt()
    val remainingMinutesCeil: Int?
        get() = remainingMillis?.let { if (it <= 0L) 0 else ((it + 59_999L) / 60_000L).toInt() }
}

/**
 * Decoupled read bridge so external packages (e.g. `waqfa`) can query remaining daily
 * time without importing `apptimer` engine internals.
 */
interface AppTimerRemainingProvider {
    fun getRemainingSummaryBlocking(packageName: String): AppDailyUsageSummary?
}
