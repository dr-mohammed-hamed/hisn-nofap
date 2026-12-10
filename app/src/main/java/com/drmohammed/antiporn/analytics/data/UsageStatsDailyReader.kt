package com.drmohammed.antiporn.analytics.data

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.drmohammed.antiporn.apptimer.engine.AppTimerUsageStatsSyncer
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.core.policy.AppClassification
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import timber.log.Timber

internal data class SystemDayPackageUsage(
    val usedMillis: Long,
    val launchCount: Int
)

/**
 * Queries Android [UsageStatsManager] on-demand (strictly off the main thread) and resolves
 * launcher-visible package metadata for [UsageAnalyticsRepository].
 */
internal object UsageStatsDailyReader {

    private const val TAG = "Hisn_UsageReader"
    private const val HISN_PACKAGE = "com.drmohammed.antiporn"

    fun queryDailySystemUsage(
        context: Context,
        startEpochMs: Long,
        endEpochMs: Long
    ): Map<String, SystemDayPackageUsage> {
        if (endEpochMs <= startEpochMs) return emptyMap()
        if (!AppTimerUsageStatsSyncer.hasUsageStatsPermission(context)) return emptyMap()
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return emptyMap()

        val trustedNowMs = AppTimerDateBoundaryHelper.currentEpochMs(context)
        val wallOffsetMs = System.currentTimeMillis() - trustedNowMs
        val queryStartMs = startEpochMs + wallOffsetMs
        val queryEndMs = endEpochMs + wallOffsetMs

        val byPkg = linkedMapOf<String, Long>()
        val launchesByPkg = linkedMapOf<String, Int>()
        val activeStartByPkg = linkedMapOf<String, Long>()
        val activeCounts = linkedMapOf<String, Int>()
        val lastBackgroundByPkg = linkedMapOf<String, Long>()

        try {
            // Seed sessions opened before local midnight (up to 2 hours prior) that are still foreground at startEpochMs.
            val preEvents = usm.queryEvents(queryStartMs - 2 * 60 * 60_000L, queryStartMs)
            if (preEvents != null) {
                val preEv = UsageEvents.Event()
                while (preEvents.hasNextEvent()) {
                    preEvents.getNextEvent(preEv)
                    val pkg = preEv.packageName ?: continue
                    when (normalizeEventType(preEv.eventType)) {
                        EVENT_FOREGROUND -> {
                            val prev = activeCounts[pkg] ?: 0
                            activeCounts[pkg] = prev + 1
                            if (prev == 0) activeStartByPkg[pkg] = startEpochMs
                        }
                        EVENT_BACKGROUND -> {
                            val prev = activeCounts[pkg] ?: 0
                            if (prev > 1) activeCounts[pkg] = prev - 1 else {
                                activeCounts.remove(pkg)
                                activeStartByPkg.remove(pkg)
                            }
                        }
                        EVENT_SCREEN_OFF -> {
                            activeCounts.clear()
                            activeStartByPkg.clear()
                        }
                    }
                }
            }

            val events = usm.queryEvents(queryStartMs, queryEndMs)
            if (events != null) {
                val ev = UsageEvents.Event()
                while (events.hasNextEvent()) {
                    events.getNextEvent(ev)
                    val pkg = ev.packageName ?: continue
                    val ts = (ev.timeStamp - wallOffsetMs).coerceIn(startEpochMs, endEpochMs)
                    when (normalizeEventType(ev.eventType)) {
                        EVENT_FOREGROUND -> {
                            val prevCount = activeCounts[pkg] ?: 0
                            activeCounts[pkg] = prevCount + 1
                            if (prevCount == 0) {
                                activeStartByPkg[pkg] = ts
                                if (shouldCountAsNewLaunch(lastBackgroundByPkg[pkg], ts)) {
                                    launchesByPkg[pkg] = (launchesByPkg[pkg] ?: 0) + 1
                                }
                            }
                        }
                        EVENT_BACKGROUND -> {
                            val prevCount = activeCounts[pkg] ?: 0
                            if (prevCount > 1) {
                                activeCounts[pkg] = prevCount - 1
                            } else {
                                activeCounts.remove(pkg)
                                lastBackgroundByPkg[pkg] = ts
                                val started = activeStartByPkg.remove(pkg)
                                if (started != null && ts > started) {
                                    byPkg[pkg] = (byPkg[pkg] ?: 0L) + (ts - started)
                                }
                            }
                        }
                        EVENT_SCREEN_OFF -> {
                            for ((openPkg, started) in activeStartByPkg) {
                                lastBackgroundByPkg[openPkg] = ts
                                if (ts > started) {
                                    byPkg[openPkg] = (byPkg[openPkg] ?: 0L) + (ts - started)
                                }
                            }
                            activeStartByPkg.clear()
                            activeCounts.clear()
                        }
                    }
                }
                for ((openPkg, started) in activeStartByPkg) {
                    if (endEpochMs > started) {
                        byPkg[openPkg] = (byPkg[openPkg] ?: 0L) + (endEpochMs - started)
                    }
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "queryEvents failed in UsageStatsDailyReader")
        }

        if (byPkg.isEmpty()) {
            try {
                val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, queryStartMs, queryEndMs)
                for (stat in stats.orEmpty()) {
                    if (!isBucketInDayWindow(stat.firstTimeStamp, stat.lastTimeStamp, queryStartMs, queryEndMs)) continue
                    val pkg = stat.packageName ?: continue
                    val fg = stat.totalTimeInForeground
                    if (fg > 0L) {
                        byPkg[pkg] = maxOf(byPkg[pkg] ?: 0L, fg)
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "queryUsageStats fallback failed")
            }
        }

        val allPkgs = byPkg.keys + launchesByPkg.keys
        val result = linkedMapOf<String, SystemDayPackageUsage>()
        for (pkg in allPkgs) {
            val ms = byPkg[pkg] ?: 0L
            val launches = launchesByPkg[pkg] ?: 0
            if (ms > 0L || launches > 0) {
                result[pkg] = SystemDayPackageUsage(usedMillis = ms, launchCount = launches)
            }
        }
        return result
    }

    fun resolveDefaultLauncherPackage(pm: PackageManager): String? {
        return try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            resolved?.activityInfo?.packageName
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving default launcher package")
            null
        }
    }

    fun resolveLauncherPackagesAndLabels(pm: PackageManager): Map<String, String> {
        return try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val activities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
            val map = linkedMapOf<String, String>()
            for (info in activities) {
                val pkg = info.activityInfo?.packageName ?: continue
                if (!map.containsKey(pkg)) {
                    val label = runCatching { info.loadLabel(pm)?.toString() }.getOrNull()
                    map[pkg] = label?.ifBlank { pkg } ?: pkg
                }
            }
            map
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed querying launcher packages")
            emptyMap()
        }
    }

    fun shouldExcludePackage(
        packageName: String,
        defaultLauncherPackage: String?,
        excludedPackages: Set<String>,
        hasLauncherIntent: Boolean,
        excludeIslamicApps: Boolean
    ): Boolean {
        if (packageName == HISN_PACKAGE) return true
        if (!defaultLauncherPackage.isNullOrBlank() && packageName == defaultLauncherPackage) return true
        if (packageName in excludedPackages) return true
        if (!hasLauncherIntent) return true
        if (excludeIslamicApps && AppPolicyRegistry.classify(packageName) == AppClassification.CURFEW_EXEMPT_ISLAMIC) {
            return true
        }
        return false
    }

    internal fun isBucketInDayWindow(firstTs: Long, lastTs: Long, dayStart: Long, dayEnd: Long): Boolean {
        if (lastTs < firstTs) return false
        val midpoint = firstTs + (lastTs - firstTs) / 2L
        return midpoint in dayStart..dayEnd
    }

    internal fun shouldCountAsNewLaunch(lastBgTs: Long?, currentTs: Long): Boolean =
        lastBgTs == null || (currentTs - lastBgTs) >= LAUNCH_DEBOUNCE_MS

    private const val LAUNCH_DEBOUNCE_MS = 3_000L
    private const val EVENT_FOREGROUND = 1
    private const val EVENT_BACKGROUND = 2
    private const val EVENT_SCREEN_OFF = 3

    @Suppress("DEPRECATION")
    private fun normalizeEventType(eventType: Int): Int? = when (eventType) {
        UsageEvents.Event.ACTIVITY_RESUMED -> EVENT_FOREGROUND
        UsageEvents.Event.ACTIVITY_PAUSED,
        UsageEvents.Event.MOVE_TO_BACKGROUND -> EVENT_BACKGROUND
        UsageEvents.Event.SCREEN_NON_INTERACTIVE,
        UsageEvents.Event.DEVICE_SHUTDOWN -> EVENT_SCREEN_OFF
        else -> null
    }
}
