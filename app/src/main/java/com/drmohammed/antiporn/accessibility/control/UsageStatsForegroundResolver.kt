package com.drmohammed.antiporn.accessibility.control

import android.annotation.SuppressLint
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import timber.log.Timber

/**
 * Tiered, read-only resolver for the most recently resumed Activity package from
 * [UsageStatsManager]. Used to detect non-launcher system/OEM overlays that temporarily
 * mask a targeted Activity before entering OnDemand Accessibility standby.
 */
internal object UsageStatsForegroundResolver {

    private const val TAG = "AntiPorn_UsageFgRes"
    internal const val SHORT_LOOKBACK_MS = 30_000L
    internal const val MEDIUM_LOOKBACK_MS = 5L * 60_000L
    internal const val STATS_FALLBACK_LOOKBACK_MS = 30L * 60_000L

    internal data class UsageStatEntry(
        val packageName: String?,
        val lastTimeUsed: Long
    )

    fun resolveLatestForegroundPackage(context: Context): String? = try {
        val appContext = context.applicationContext ?: context
        val usm = appContext.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null
        val now = System.currentTimeMillis()
        resolveInternal(
            nowMs = now,
            queryEventsFn = { startMs, endMs -> queryLatestResumedFromEvents(usm, startMs, endMs) },
            queryStatsFn = { startMs, endMs -> queryStatsFallback(usm, startMs, endMs) }
        )
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed resolving latest foreground package from UsageStats")
        null
    }

    internal fun resolveInternal(
        nowMs: Long,
        queryEventsFn: (startMs: Long, endMs: Long) -> String?,
        queryStatsFn: (startMs: Long, endMs: Long) -> String?
    ): String? = try {
        val shortStart = (nowMs - SHORT_LOOKBACK_MS).coerceAtLeast(0L)
        val mediumStart = (nowMs - MEDIUM_LOOKBACK_MS).coerceAtLeast(0L)
        val statsStart = (nowMs - STATS_FALLBACK_LOOKBACK_MS).coerceAtLeast(0L)
        queryEventsFn(shortStart, nowMs)
            ?: queryEventsFn(mediumStart, nowMs)
            ?: queryStatsFn(statsStart, nowMs)
    } catch (e: SecurityException) {
        Timber.tag(TAG).d(e, "UsageStats permission missing; failing fast")
        null
    }

    internal fun selectLatestFromStats(stats: List<UsageStatEntry>): String? =
        stats.asSequence()
            .filter { !it.packageName.isNullOrBlank() && it.lastTimeUsed > 0L }
            .maxByOrNull { it.lastTimeUsed }
            ?.packageName

    private fun queryLatestResumedFromEvents(
        usm: UsageStatsManager,
        startMs: Long,
        endMs: Long
    ): String? {
        val events = try {
            usm.queryEvents(startMs, endMs)
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "queryEvents failed for window [%d..%d]", startMs, endMs)
            null
        } ?: return null

        val event = UsageEvents.Event()
        var latestPkg: String? = null
        var latestTimeMs = Long.MIN_VALUE
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (!isForegroundEventType(event.eventType)) continue
            val pkg = event.packageName
            if (!pkg.isNullOrBlank() && event.timeStamp >= latestTimeMs) {
                latestTimeMs = event.timeStamp
                latestPkg = pkg
            }
        }
        return latestPkg
    }

    private fun queryStatsFallback(
        usm: UsageStatsManager,
        startMs: Long,
        endMs: Long
    ): String? {
        val stats = try {
            usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, startMs, endMs)
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "queryUsageStats fallback failed for window [%d..%d]", startMs, endMs)
            null
        } ?: return null

        return selectLatestFromStats(
            stats.map { UsageStatEntry(it.packageName, it.lastTimeUsed) }
        )
    }

    @SuppressLint("InlinedApi")
    @Suppress("DEPRECATION")
    private fun isForegroundEventType(eventType: Int): Boolean =
        eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
            eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
}
