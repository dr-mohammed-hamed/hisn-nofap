package com.drmohammed.antiporn.apptimer.engine

import android.content.Context
import com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.core.model.DevicePolicyBundle

/**
 * Handles active session delta flushing (with boot-count protection), next milestone selection,
 * and cross-midnight day rollover slicing on behalf of [AppTimerCoordinator].
 */
internal object AppTimerSessionFlusher {

    private const val MAX_SINGLE_SESSION_DELTA_MS = 12L * 60 * 60 * 1000L

    fun flushDelta(
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        session: AppTimerActiveSessionStore.ActiveTimerSession,
        nowEpoch: Long,
        nowElapsed: Long,
        keepSessionOpen: Boolean
    ): Long {
        val curBoot = sessionStore.resolveCurrentBootCount()
        val sameBoot = session.bootCount == -1 || curBoot == -1 || session.bootCount == curBoot
        val rawDelta = if (sameBoot && nowElapsed >= session.startElapsedMs) {
            nowElapsed - session.startElapsedMs
        } else {
            0L
        }
        val clampedDelta = rawDelta.coerceIn(0L, MAX_SINGLE_SESSION_DELTA_MS)
        val total = repository.addUsedMillisBlocking(session.dayKey, session.packageName, clampedDelta, nowEpoch).usedMillis
        if (keepSessionOpen) {
            sessionStore.saveActiveSessionSync(
                session.copy(startElapsedMs = nowElapsed, startEpochMs = nowEpoch)
            )
        } else {
            sessionStore.clearActiveSessionSync()
        }
        return total
    }

    fun recoverInterruptedSessionIfRebooted(
        context: Context,
        sessionStore: AppTimerActiveSessionStore,
        policy: DevicePolicyBundle,
        nowEpoch: Long,
        nowElapsed: Long,
        gapSyncer: (Set<String>, Long, Long, String?) -> Unit
    ) {
        val active = sessionStore.getActiveSession() ?: return
        val curBoot = sessionStore.resolveCurrentBootCount()
        val rebooted = (active.bootCount != -1 && curBoot != -1 && active.bootCount != curBoot) ||
            nowElapsed < active.startElapsedMs
        if (rebooted) {
            AppTimerAlarmScheduler.cancelMilestoneAlarm(context)
            sessionStore.clearActiveSessionSync()
            gapSyncer(policy.appTimerConfig.dailyLimitsMinutes.keys, active.startEpochMs, nowEpoch, active.packageName)
        }
    }

    /**
     * Checks whether the trusted day changed since `lastTrackedDayKey` (or active session day)
     * and returns `true` if a day rollover was executed.
     */
    fun performDayRolloverIfNeeded(
        context: Context,
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        nowEpoch: Long,
        nowElapsed: Long,
        onReleaseExpiredTimers: () -> Unit
    ): Boolean {
        val currentDay = AppTimerDateBoundaryHelper.currentDateKey(context, nowEpoch)
        val lastDay = sessionStore.getLastTrackedDayKey()
        if (lastDay == null) {
            sessionStore.setLastTrackedDayKeySync(currentDay)
            return false
        }
        if (lastDay == currentDay) return false

        val active = sessionStore.getActiveSession()
        if (active != null && active.dayKey != currentDay) {
            val curBoot = sessionStore.resolveCurrentBootCount()
            val sameBoot = active.bootCount == -1 || curBoot == -1 || active.bootCount == curBoot
            val elapsedTotal = if (sameBoot && nowElapsed >= active.startElapsedMs) {
                nowElapsed - active.startElapsedMs
            } else {
                0L
            }
            var remainingElapsed = elapsedTotal
            var cursorEpoch = active.startEpochMs
            while (remainingElapsed > 0L) {
                val sliceDayKey = AppTimerDateBoundaryHelper.currentDateKey(context, cursorEpoch)
                val nextMidnight = AppTimerDateBoundaryHelper.nextMidnightEpochMs(context, cursorEpoch)
                val spanToMidnight = maxOf(0L, nextMidnight - cursorEpoch)
                val slice = minOf(remainingElapsed, spanToMidnight).coerceAtMost(MAX_SINGLE_SESSION_DELTA_MS)
                if (slice > 0L) {
                    repository.addUsedMillisBlocking(sliceDayKey, active.packageName, slice, nowEpoch)
                }
                remainingElapsed -= minOf(remainingElapsed, spanToMidnight)
                if (sliceDayKey == currentDay || nextMidnight <= cursorEpoch) {
                    if (remainingElapsed > 0L && sliceDayKey == currentDay) {
                        val extra = remainingElapsed.coerceAtMost(MAX_SINGLE_SESSION_DELTA_MS)
                        if (extra > 0L) {
                            repository.addUsedMillisBlocking(currentDay, active.packageName, extra, nowEpoch)
                        }
                    }
                    break
                }
                cursorEpoch = nextMidnight
            }
            sessionStore.saveActiveSessionSync(
                active.copy(dayKey = currentDay, startElapsedMs = nowElapsed, startEpochMs = nowEpoch)
            )
        }

        onReleaseExpiredTimers()
        val cutoff = AppTimerDateBoundaryHelper.retentionCutoffDateKey(context, daysToKeep = 14L, epochMs = nowEpoch)
        repository.pruneOldUsageBlocking(cutoff)
        sessionStore.setLastTrackedDayKeySync(currentDay)
        return true
    }

    fun selectNextMilestone(
        remainingMs: Long,
        warnAt5m: Boolean,
        warnAt1m: Boolean,
        warned5m: Boolean,
        warned1m: Boolean
    ): Pair<String, Long> {
        val fiveMinMs = 5 * 60_000L
        val oneMinMs = 60_000L
        return when {
            warnAt5m && !warned5m && remainingMs > fiveMinMs ->
                AppTimerAlarmScheduler.MILESTONE_WARN_5M to (remainingMs - fiveMinMs)
            warnAt1m && !warned1m && remainingMs > oneMinMs ->
                AppTimerAlarmScheduler.MILESTONE_WARN_1M to (remainingMs - oneMinMs)
            else ->
                AppTimerAlarmScheduler.MILESTONE_EXHAUSTED to remainingMs
        }
    }
}
