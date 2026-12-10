package com.drmohammed.antiporn.analytics.model

data class AppUsageItem(
    val packageName: String,
    val appLabel: String,
    val usedMillis: Long,
    val launchCount: Int,
    val dailyLimitMinutes: Int?,
    val hasActiveSchedule: Boolean,
    val hasPageShield: Boolean
)

data class DailyTotalPoint(
    val dateKey: String,
    val dayShortLabel: String,
    val totalMillis: Long,
    val unlockCount: Int
)

data class ScreenTimeDashboardData(
    val todayTotalMillis: Long,
    val yesterdayTotalMillis: Long,
    val deltaPercentVsYesterday: Int?,
    val todayUnlockCount: Int,
    val weeklyPoints: List<DailyTotalPoint>,
    val weeklyAverageMillis: Long,
    val topApps: List<AppUsageItem>,
    val hasUsageStatsPermission: Boolean,
    val selectedDateKey: String = ""
)
