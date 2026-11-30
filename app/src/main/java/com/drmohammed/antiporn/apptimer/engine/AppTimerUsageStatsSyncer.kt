package com.drmohammed.antiporn.apptimer.engine

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import timber.log.Timber

/**
 * Event-driven UsageStats gap reconciler for transitions when Accessibility was disabled
 * (e.g. Banking Cloak or manual toggle). Never runs a background polling loop.
 */
object AppTimerUsageStatsSyncer {

    private const val TAG = "AntiPorn_AppTimerUsage"

    internal data class RawUsageEvent(
        val packageName: String,
        val eventType: Int,
        val timeStampMs: Long
    )

    internal const val TYPE_FOREGROUND = 1
    internal const val TYPE_BACKGROUND = 2
    internal const val TYPE_SCREEN_NON_INTERACTIVE = 16
    internal const val TYPE_SHUTDOWN = 26

    fun hasUsageStatsPermission(context: Context): Boolean {
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed checking OPSTR_GET_USAGE_STATS")
            false
        }
    }

    /**
     * Reads [UsageStatsManager.queryEvents] once across a bounded window `[fromEpochMs, toEpochMs]`
     * using monotonic cursor guards so intervals are never double-counted.
     */
    fun reconcileGapFromSystemIfPermitted(
        context: Context,
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        limitedPackages: Set<String>,
        fromEpochMs: Long,
        toEpochMs: Long,
        initialActivePackage: String? = null
    ): Set<String> {
        if (limitedPackages.isEmpty() || toEpochMs <= fromEpochMs) return emptySet()
        if (!hasUsageStatsPermission(context)) return emptySet()

        val cursorStart = maxOf(fromEpochMs, sessionStore.getLastUsageCursorEpochMs())
        if (toEpochMs <= cursorStart) return emptySet()

        val usageManager = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return emptySet()

        val trustedNow = AppTimerDateBoundaryHelper.currentEpochMs(context)
        val systemNow = System.currentTimeMillis()
        val offset = systemNow - trustedNow
        val sysFrom = cursorStart + offset
        val sysTo = toEpochMs + offset

        val eventsList = mutableListOf<RawUsageEvent>()
        try {
            val events = usageManager.queryEvents(sysFrom, sysTo)
            val reusable = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(reusable)
                val pkg = reusable.packageName ?: continue
                val normalizedType = normalizeEventType(reusable.eventType) ?: continue
                eventsList.add(RawUsageEvent(pkg, normalizedType, reusable.timeStamp - offset))
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "queryEvents failed during gap reconciliation")
            return emptySet()
        }

        val perPackageByDay = computeUsageByDay(
            events = eventsList,
            limitedPackages = limitedPackages,
            windowStartMs = cursorStart,
            windowEndMs = toEpochMs,
            dayKeyResolver = { epochMs -> AppTimerDateBoundaryHelper.currentDateKey(context, epochMs) },
            nextMidnightResolver = { epochMs -> AppTimerDateBoundaryHelper.nextMidnightEpochMs(context, epochMs) },
            initialActivePackage = initialActivePackage
        )

        val touchedPackages = linkedSetOf<String>()
        for ((dayKey, pkgDurations) in perPackageByDay) {
            for ((pkg, deltaMs) in pkgDurations) {
                if (deltaMs > 0L) {
                    repository.addUsedMillisBlocking(dayKey, pkg, deltaMs, toEpochMs)
                    touchedPackages.add(pkg)
                }
            }
        }
        sessionStore.setLastUsageCursorEpochMsSync(toEpochMs)
        return touchedPackages
    }

    internal fun normalizeEventType(rawEventType: Int): Int? = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && rawEventType == UsageEvents.Event.ACTIVITY_RESUMED -> TYPE_FOREGROUND
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && rawEventType == UsageEvents.Event.ACTIVITY_PAUSED -> TYPE_BACKGROUND
        rawEventType == 1 -> TYPE_FOREGROUND // MOVE_TO_FOREGROUND / ACTIVITY_RESUMED
        rawEventType == 2 -> TYPE_BACKGROUND // MOVE_TO_BACKGROUND / ACTIVITY_PAUSED
        rawEventType == TYPE_SCREEN_NON_INTERACTIVE -> TYPE_SCREEN_NON_INTERACTIVE
        rawEventType == TYPE_SHUTDOWN -> TYPE_SHUTDOWN
        else -> null
    }

    internal fun computeUsageByDay(
        events: List<RawUsageEvent>,
        limitedPackages: Set<String>,
        windowStartMs: Long,
        windowEndMs: Long,
        dayKeyResolver: (Long) -> String,
        nextMidnightResolver: (Long) -> Long,
        initialActivePackage: String? = null
    ): Map<String, Map<String, Long>> {
        if (windowEndMs <= windowStartMs || events.isEmpty() || limitedPackages.isEmpty()) {
            return emptyMap()
        }
        val activeStarts = mutableMapOf<String, Long>()
        val activeCounts = mutableMapOf<String, Int>()
        if (initialActivePackage != null && initialActivePackage in limitedPackages) {
            activeStarts[initialActivePackage] = windowStartMs
            activeCounts[initialActivePackage] = 1
        }
        val result = linkedMapOf<String, MutableMap<String, Long>>()

        fun recordSlice(pkg: String, startMs: Long, endMs: Long) {
            if (pkg !in limitedPackages || endMs <= startMs) return
            var cursor = startMs
            while (cursor < endMs) {
                val midnight = nextMidnightResolver(cursor)
                val segmentEnd = minOf(endMs, if (midnight > cursor) midnight else endMs)
                val delta = segmentEnd - cursor
                if (delta > 0L) {
                    val dayKey = dayKeyResolver(cursor)
                    val map = result.getOrPut(dayKey) { linkedMapOf() }
                    map[pkg] = (map[pkg] ?: 0L) + delta
                }
                cursor = segmentEnd
            }
        }

        val sorted = events.sortedBy { it.timeStampMs }
        for (event in sorted) {
            val clampedTime = event.timeStampMs.coerceIn(windowStartMs, windowEndMs)
            when (event.eventType) {
                TYPE_FOREGROUND -> {
                    if (event.packageName in limitedPackages) {
                        val prevCount = activeCounts[event.packageName] ?: 0
                        activeCounts[event.packageName] = prevCount + 1
                        if (prevCount == 0) {
                            activeStarts[event.packageName] = clampedTime
                        }
                    }
                }
                TYPE_BACKGROUND -> {
                    val prevCount = activeCounts[event.packageName] ?: 0
                    if (prevCount > 1) {
                        activeCounts[event.packageName] = prevCount - 1
                    } else if (prevCount == 1) {
                        activeCounts.remove(event.packageName)
                        activeStarts.remove(event.packageName)?.let { start ->
                            recordSlice(event.packageName, start, clampedTime)
                        }
                    }
                }
                TYPE_SCREEN_NON_INTERACTIVE, TYPE_SHUTDOWN -> {
                    val snapshot = activeStarts.entries.toList()
                    activeStarts.clear()
                    activeCounts.clear()
                    for ((pkg, start) in snapshot) {
                        recordSlice(pkg, start, clampedTime)
                    }
                }
            }
        }

        // Do not extrapolate open intervals to windowEndMs blindly unless closed; avoids phantom counts if missed PAUSED
        return result
    }
}
