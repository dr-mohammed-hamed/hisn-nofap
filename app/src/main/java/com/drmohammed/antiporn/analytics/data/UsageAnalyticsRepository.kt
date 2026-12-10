package com.drmohammed.antiporn.analytics.data

import android.content.Context
import com.drmohammed.antiporn.analytics.model.AppUsageItem
import com.drmohammed.antiporn.analytics.model.DailyTotalPoint
import com.drmohammed.antiporn.analytics.model.ScreenTimeDashboardData
import com.drmohammed.antiporn.apptimer.data.AppDailyUsageDao
import com.drmohammed.antiporn.apptimer.engine.AppTimerUsageStatsSyncer
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.data.repository.PolicyRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

internal object UsageAnalyticsMath {
    fun computeDeltaPercent(todayMillis: Long, yesterdayMillis: Long): Int? {
        if (yesterdayMillis <= 0L) return null
        return (((todayMillis - yesterdayMillis) * 100L) / yesterdayMillis).toInt()
    }

    fun computeWeeklyAverage(points: List<DailyTotalPoint>): Long {
        if (points.isEmpty()) return 0L
        return points.sumOf { it.totalMillis } / points.size
    }
}

/**
 * Aggregates daily and 7-day Screen Time, unlock counts, and per-app breakdowns
 * strictly on [Dispatchers.IO] by merging Room usage records with on-demand [UsageStatsManager].
 */
class UsageAnalyticsRepository(
    private val context: Context,
    private val appDailyUsageDao: AppDailyUsageDao,
    private val deviceDailyMetricsDao: DeviceDailyMetricsDao,
    private val policyRepository: PolicyRepository
) {
    private val appContext = context.applicationContext ?: context

    suspend fun loadDashboard(
        selectedDateKey: String? = null,
        excludeIslamicApps: Boolean = false,
        extraExcludedPackages: Set<String> = emptySet()
    ): ScreenTimeDashboardData = withContext(Dispatchers.IO) {
        val nowEpochMs = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
        val zoneId: ZoneId = AppTimerDateBoundaryHelper.resolveZoneId(appContext)
        val todayDate = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).toLocalDate()
        val dateKeys = (6L downTo 0L).map { offset -> todayDate.minusDays(offset) }
        val startKey = dateKeys.first().format(DateTimeFormatter.ISO_LOCAL_DATE)
        val todayKey = todayDate.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val yesterdayKey = todayDate.minusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE)

        val policy = policyRepository.getCurrentPolicy()
        val combinedExcluded = extraExcludedPackages + policy.appTimerConfig.excludedAnalyticsPackages
        val pm = appContext.packageManager
        val defaultLauncher = UsageStatsDailyReader.resolveDefaultLauncherPackage(pm)
        val launcherApps = UsageStatsDailyReader.resolveLauncherPackagesAndLabels(pm)
        val hasPermission = AppTimerUsageStatsSyncer.hasUsageStatsPermission(appContext)

        val roomUsageByDay = appDailyUsageDao.getUsageInRange(startKey, todayKey).groupBy { it.dateKey }
        val metricsByDay = deviceDailyMetricsDao.getInRange(startKey, todayKey).associateBy { it.dateKey }

        val targetKey = selectedDateKey?.takeIf { key ->
            dateKeys.any { it.format(DateTimeFormatter.ISO_LOCAL_DATE) == key }
        } ?: todayKey

        val weeklyPoints = mutableListOf<DailyTotalPoint>()
        var selectedDayMerged: Map<String, Pair<Long, Int>> = emptyMap()

        for (day in dateKeys) {
            val key = day.format(DateTimeFormatter.ISO_LOCAL_DATE)
            val dayStartMs = day.atStartOfDay(zoneId).toInstant().toEpochMilli()
            val dayEndMs = if (key == todayKey) {
                nowEpochMs
            } else {
                day.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
            }

            val sysMap = if (hasPermission) {
                UsageStatsDailyReader.queryDailySystemUsage(appContext, dayStartMs, dayEndMs)
            } else {
                emptyMap()
            }
            val roomRows = roomUsageByDay[key].orEmpty().associateBy { it.packageName }
            val mergedPackages = sysMap.keys + roomRows.keys
            val filteredDayMap = linkedMapOf<String, Pair<Long, Int>>()

            for (pkg in mergedPackages) {
                val hasLauncher = launcherApps.containsKey(pkg)
                if (UsageStatsDailyReader.shouldExcludePackage(
                        packageName = pkg,
                        defaultLauncherPackage = defaultLauncher,
                        excludedPackages = combinedExcluded,
                        hasLauncherIntent = hasLauncher,
                        excludeIslamicApps = excludeIslamicApps
                    )
                ) {
                    continue
                }
                val roomRow = roomRows[pkg]
                val sysRow = sysMap[pkg]
                val mergedMs = maxOf(roomRow?.usedMillis ?: 0L, sysRow?.usedMillis ?: 0L)
                val mergedLaunches = maxOf(roomRow?.launchCount ?: 0, sysRow?.launchCount ?: 0)
                if (mergedMs > 0L || mergedLaunches > 0) {
                    filteredDayMap[pkg] = mergedMs to mergedLaunches
                }
            }

            if (key == targetKey) {
                selectedDayMerged = filteredDayMap
            }
            val totalDayMs = filteredDayMap.values.sumOf { it.first }
            val unlocks = metricsByDay[key]?.unlockCount ?: 0
            val activeLocale = appContext.withAppLocale().resources.configuration.locales[0] ?: Locale.getDefault()
            val shortLabel = day.dayOfWeek.getDisplayName(TextStyle.SHORT, activeLocale)
            weeklyPoints.add(
                DailyTotalPoint(
                    dateKey = key,
                    dayShortLabel = shortLabel,
                    totalMillis = totalDayMs,
                    unlockCount = unlocks
                )
            )
        }

        val todayTotalMs = weeklyPoints.firstOrNull { it.dateKey == todayKey }?.totalMillis ?: 0L
        val yesterdayTotalMs = weeklyPoints.firstOrNull { it.dateKey == yesterdayKey }?.totalMillis ?: 0L
        val todayUnlocks = metricsByDay[todayKey]?.unlockCount ?: 0
        val weeklyAvg = UsageAnalyticsMath.computeWeeklyAverage(weeklyPoints)

        val topApps = selectedDayMerged.entries
            .map { (pkg, pair) ->
                val (usedMs, launches) = pair
                AppUsageItem(
                    packageName = pkg,
                    appLabel = launcherApps[pkg] ?: pkg,
                    usedMillis = usedMs,
                    launchCount = launches,
                    dailyLimitMinutes = policy.appTimerConfig.limitMinutesFor(pkg),
                    hasActiveSchedule = policy.appScheduleConfig.activeWindowsFor(pkg).isNotEmpty(),
                    hasPageShield = policy.pageShieldConfig.hasActiveRulesForPackage(pkg)
                )
            }
            .sortedByDescending { it.usedMillis }

        ScreenTimeDashboardData(
            todayTotalMillis = todayTotalMs,
            yesterdayTotalMillis = yesterdayTotalMs,
            deltaPercentVsYesterday = UsageAnalyticsMath.computeDeltaPercent(todayTotalMs, yesterdayTotalMs),
            todayUnlockCount = todayUnlocks,
            weeklyPoints = weeklyPoints,
            weeklyAverageMillis = weeklyAvg,
            topApps = topApps,
            hasUsageStatsPermission = hasPermission,
            selectedDateKey = targetKey
        )
    }
}
