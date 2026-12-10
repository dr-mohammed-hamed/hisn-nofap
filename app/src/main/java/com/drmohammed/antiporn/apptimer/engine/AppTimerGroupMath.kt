package com.drmohammed.antiporn.apptimer.engine

import android.content.Context
import com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.AppTimerGroup

internal data class GroupQuotaCheckResult(
    val exhaustedGroups: List<AppTimerGroup>,
    val tightestRemainingMs: Long,
    val tightestLimitMins: Int?,
    val tightestGroup: AppTimerGroup? = null
) {
    val exhaustedGroup: AppTimerGroup? get() = exhaustedGroups.firstOrNull()
}

internal class ContinuousSessionTracker {

    private data class SessionEntry(
        val effectiveStartElapsedMs: Long,
        val lastSeenElapsedMs: Long,
        val isActive: Boolean
    )

    private val entries = mutableMapOf<String, SessionEntry>()
    private var currentPkg: String? = null

    /**
     * Marks [packageName] as foreground and returns its effective continuous-session start timestamp
     * such that `(nowElapsedMs - effectiveStartElapsedMs)` equals ONLY accumulated foreground time
     * within the current cooldown window (excluding background/screen-off gaps < [cooldownMs]).
     */
    fun onEnter(packageName: String, nowElapsedMs: Long, cooldownMs: Long): Long {
        val prev = currentPkg
        if (prev != null && prev != packageName) {
            entries[prev]?.let {
                entries[prev] = it.copy(lastSeenElapsedMs = nowElapsedMs, isActive = false)
            }
        }
        currentPkg = packageName
        val existing = entries[packageName]
        val effectiveStart = when {
            existing == null -> nowElapsedMs
            existing.isActive && prev == packageName -> existing.effectiveStartElapsedMs
            (nowElapsedMs - existing.lastSeenElapsedMs) < cooldownMs -> {
                val awayGapMs = (nowElapsedMs - existing.lastSeenElapsedMs).coerceAtLeast(0L)
                existing.effectiveStartElapsedMs + awayGapMs
            }
            else -> nowElapsedMs
        }
        entries[packageName] = SessionEntry(
            effectiveStartElapsedMs = effectiveStart,
            lastSeenElapsedMs = nowElapsedMs,
            isActive = true
        )
        return effectiveStart
    }

    fun onLeave(packageName: String, nowElapsedMs: Long): Long {
        if (currentPkg == packageName) currentPkg = null
        val existing = entries[packageName] ?: return 0L
        val endRef = if (existing.isActive) nowElapsedMs else existing.lastSeenElapsedMs
        val activeDur = (endRef - existing.effectiveStartElapsedMs).coerceAtLeast(0L)
        entries[packageName] = existing.copy(
            lastSeenElapsedMs = endRef,
            isActive = false
        )
        return activeDur
    }

    fun clearPackage(packageName: String) {
        if (currentPkg == packageName) currentPkg = null
        entries.remove(packageName)
    }

    fun clearAll() {
        currentPkg = null
        entries.clear()
    }
}

internal object AppTimerGroupMath {

    fun evaluateGroupQuotas(
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        config: AppTimerConfig,
        packageName: String,
        dayKey: String,
        nowElapsedMs: Long
    ): GroupQuotaCheckResult {
        val groups = config.activeGroupsFor(packageName)
        if (groups.isEmpty()) return GroupQuotaCheckResult(emptyList(), Long.MAX_VALUE, null)

        val usageByPkg = repository.getUsageForDateBlocking(dayKey)
        val active = sessionStore.getActiveSession()
        val curBoot = sessionStore.resolveCurrentBootCount()
        val sameBoot = active != null && (active.bootCount == -1 || curBoot == -1 || active.bootCount == curBoot)
        val liveDelta = if (active != null && active.dayKey == dayKey && sameBoot) {
            (nowElapsedMs - active.startElapsedMs).coerceAtLeast(0L)
        } else {
            0L
        }

        var tightestRemaining = Long.MAX_VALUE
        var tightestLimitMins: Int? = null
        var tightestGroup: AppTimerGroup? = null
        val exhaustedGroups = mutableListOf<AppTimerGroup>()

        for (group in groups) {
            var sumMs = 0L
            for (memberPkg in group.packages) {
                sumMs += usageByPkg[memberPkg]?.usedMillis ?: 0L
                if (active != null && active.dayKey == dayKey && sameBoot && active.packageName == memberPkg) {
                    sumMs += liveDelta
                }
            }
            val limitMs = group.dailyLimitMinutes * 60_000L
            val rem = limitMs - sumMs
            if (rem <= 0L) exhaustedGroups.add(group)
            if (rem < tightestRemaining) {
                tightestRemaining = rem
                tightestLimitMins = group.dailyLimitMinutes
                tightestGroup = group
            }
        }
        return GroupQuotaCheckResult(exhaustedGroups, tightestRemaining, tightestLimitMins, tightestGroup)
    }

    fun selectUnifiedMilestone(
        perAppRemainingMs: Long,
        groupRemainingMs: Long,
        sessionRemainingMs: Long,
        warn5m: Boolean,
        warn1m: Boolean,
        warned5m: Boolean,
        warned1m: Boolean
    ): Pair<String, Long> {
        val minQuotaRemaining = minOf(perAppRemainingMs, groupRemainingMs)
        if (sessionRemainingMs <= minQuotaRemaining) {
            return AppTimerAlarmScheduler.MILESTONE_EXHAUSTED to maxOf(1_000L, sessionRemainingMs)
        }
        return AppTimerSessionFlusher.selectNextMilestone(
            remainingMs = minQuotaRemaining,
            warnAt5m = warn5m,
            warnAt1m = warn1m,
            warned5m = warned5m,
            warned1m = warned1m
        )
    }

    fun isSpecificGroupExhausted(
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        group: AppTimerGroup,
        dayKey: String,
        nowElapsedMs: Long
    ): Boolean {
        if (!group.isEnabled || group.packages.isEmpty() || group.dailyLimitMinutes <= 0) return false
        val usageByPkg = repository.getUsageForDateBlocking(dayKey)
        val active = sessionStore.getActiveSession()
        val curBoot = sessionStore.resolveCurrentBootCount()
        val sameBoot = active != null && (active.bootCount == -1 || curBoot == -1 || active.bootCount == curBoot)
        val liveDelta = if (active != null && active.dayKey == dayKey && sameBoot) {
            (nowElapsedMs - active.startElapsedMs).coerceAtLeast(0L)
        } else {
            0L
        }
        var sumMs = 0L
        for (memberPkg in group.packages) {
            sumMs += usageByPkg[memberPkg]?.usedMillis ?: 0L
            if (active != null && active.dayKey == dayKey && sameBoot && active.packageName == memberPkg) {
                sumMs += liveDelta
            }
        }
        return sumMs >= group.dailyLimitMinutes * 60_000L
    }

    fun isGroupExhaustedForPackage(
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        config: AppTimerConfig,
        packageName: String,
        dayKey: String,
        nowElapsedMs: Long
    ): Boolean = evaluateGroupQuotas(repository, sessionStore, config, packageName, dayKey, nowElapsedMs).exhaustedGroup != null

    fun evaluateUnifiedSession(
        appContext: Context,
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        continuousTracker: ContinuousSessionTracker,
        config: AppTimerConfig,
        packageName: String,
        dayKey: String,
        nowEpoch: Long,
        nowElapsed: Long,
        activeSignature: AppTimerPolicyEvaluator.MilestoneSignature?,
        cancelMilestoneAlarm: () -> Unit = {},
        onPerAppFreeze: (Int) -> Unit,
        onGroupFreeze: (AppTimerGroup) -> Unit,
        onSessionFreeze: (Int, Long) -> Unit
    ): AppTimerPolicyEvaluator.MilestoneSignature? {
        val contStart = continuousTracker.onEnter(packageName, nowElapsed, config.sessionCooldownMinutes * 60_000L)
        val maxSessionMins = config.maxSessionMinutesFor(packageName) ?: 0
        val contElapsed = (nowElapsed - contStart).coerceAtLeast(0L)
        val sessionRemainingMs = if (maxSessionMins > 0) (maxSessionMins * 60_000L) - contElapsed else Long.MAX_VALUE
        if (maxSessionMins > 0 && sessionRemainingMs <= 0L) {
            cancelMilestoneAlarm()
            sessionStore.getActiveSession()?.takeIf { it.packageName == packageName && it.dayKey == dayKey }?.let {
                AppTimerSessionFlusher.flushDelta(repository, sessionStore, it, nowEpoch, nowElapsed, keepSessionOpen = false)
            }
            onSessionFreeze(config.sessionCooldownMinutes, contElapsed)
            return null
        }

        val groupRes = evaluateGroupQuotas(repository, sessionStore, config, packageName, dayKey, nowElapsed)
        if (groupRes.exhaustedGroups.isNotEmpty()) {
            cancelMilestoneAlarm()
            sessionStore.getActiveSession()?.takeIf { it.packageName == packageName && it.dayKey == dayKey }?.let {
                AppTimerSessionFlusher.flushDelta(repository, sessionStore, it, nowEpoch, nowElapsed, keepSessionOpen = false)
            }
            for (group in groupRes.exhaustedGroups) {
                onGroupFreeze(group)
            }
            return null
        }

        val existing = repository.getUsageForPackageBlocking(dayKey, packageName)
        val active = sessionStore.getActiveSession()
        val curBoot = sessionStore.resolveCurrentBootCount()
        val sameBoot = active != null && (active.bootCount == -1 || curBoot == -1 || active.bootCount == curBoot)
        val sameActive = active?.takeIf { it.packageName == packageName && it.dayKey == dayKey && sameBoot }
        val liveDelta = if (sameActive != null) (nowElapsed - sameActive.startElapsedMs).coerceAtLeast(0L) else 0L

        val perAppLimit = config.limitMinutesFor(packageName) ?: 0
        val perAppRem = if (perAppLimit > 0) (perAppLimit * 60_000L) - ((existing?.usedMillis ?: 0L) + liveDelta) else Long.MAX_VALUE
        if (perAppLimit > 0 && perAppRem <= 0L) {
            cancelMilestoneAlarm()
            sameActive?.let {
                AppTimerSessionFlusher.flushDelta(repository, sessionStore, it, nowEpoch, nowElapsed, keepSessionOpen = false)
            }
            onPerAppFreeze(perAppLimit)
            return null
        }

        val currentSession = sameActive ?: AppTimerActiveSessionStore.ActiveTimerSession(
            packageName, dayKey, nowElapsed, nowEpoch, curBoot
        ).also { sessionStore.saveActiveSessionSync(it) }

        val warned5m = existing?.warned5m == true
        val warned1m = existing?.warned1m == true
        val activeGroups = config.activeGroupsFor(packageName)
        val groupConfigHash = activeGroups.map { Triple(it.id, it.dailyLimitMinutes, it.packages) }.hashCode()
        val sig = AppTimerPolicyEvaluator.MilestoneSignature(
            packageName, dayKey, perAppLimit, config.warnAt5Minutes, config.warnAt1Minute,
            warned5m, warned1m, currentSession.bootCount,
            groupLimitMins = groupRes.tightestLimitMins ?: 0,
            maxSessionMins = maxSessionMins,
            sessionCooldownMins = config.sessionCooldownMinutes,
            groupConfigHash = groupConfigHash
        )
        if (sameActive != null && activeSignature == sig) return sig

        val (milestone, delay) = selectUnifiedMilestone(
            perAppRem, groupRes.tightestRemainingMs, sessionRemainingMs,
            config.warnAt5Minutes, config.warnAt1Minute, warned5m, warned1m
        )
        AppTimerAlarmScheduler.scheduleMilestoneAfterDelay(appContext, packageName, dayKey, milestone, delay)
        return sig
    }

    fun handleUnifiedMilestone(
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        continuousTracker: ContinuousSessionTracker,
        config: AppTimerConfig,
        packageName: String,
        dayKey: String,
        milestone: String,
        nowEpoch: Long,
        nowElapsed: Long,
        isInteractiveUnlocked: Boolean,
        appLabelProvider: (String) -> String,
        notifyWarningProvider: (String, String, Int, String) -> Unit,
        cancelMilestoneAlarm: () -> Unit,
        onPerAppFreeze: (Int) -> Unit,
        onGroupFreeze: (AppTimerGroup) -> Unit,
        onSessionFreeze: (Int, Long) -> Unit,
        reschedule: () -> Unit
    ) {
        val active = sessionStore.getActiveSession() ?: return
        if (active.packageName != packageName || active.dayKey != dayKey) return
        if (!config.isEnabled || !isInteractiveUnlocked) {
            cancelMilestoneAlarm()
            AppTimerSessionFlusher.flushDelta(repository, sessionStore, active, nowEpoch, nowElapsed, keepSessionOpen = false)
            return
        }

        val usedMs = AppTimerSessionFlusher.flushDelta(repository, sessionStore, active, nowEpoch, nowElapsed, keepSessionOpen = true)
        val groupRes = evaluateGroupQuotas(repository, sessionStore, config, packageName, dayKey, nowElapsed)
        val perAppLimit = config.limitMinutesFor(packageName)
        val perAppRem = if (perAppLimit != null) (perAppLimit * 60_000L) - usedMs else Long.MAX_VALUE
        if (perAppLimit != null && (perAppRem <= 0L || (milestone == AppTimerAlarmScheduler.MILESTONE_EXHAUSTED && perAppRem <= 1_000L))) {
            onPerAppFreeze(perAppLimit)
            for (group in groupRes.exhaustedGroups) {
                onGroupFreeze(group)
            }
            return
        }

        if (groupRes.exhaustedGroups.isNotEmpty()) {
            for (group in groupRes.exhaustedGroups) {
                onGroupFreeze(group)
            }
            return
        }
        if (milestone == AppTimerAlarmScheduler.MILESTONE_EXHAUSTED && groupRes.tightestRemainingMs <= 1_000L) {
            groupRes.tightestGroup?.let(onGroupFreeze)
            return
        }

        val maxSessionMins = config.maxSessionMinutesFor(packageName)
        if (maxSessionMins != null) {
            val contStart = continuousTracker.onEnter(packageName, nowElapsed, config.sessionCooldownMinutes * 60_000L)
            val contElapsed = (nowElapsed - contStart).coerceAtLeast(0L)
            if ((maxSessionMins * 60_000L) - contElapsed <= 1_000L) {
                onSessionFreeze(config.sessionCooldownMinutes, contElapsed)
                return
            }
        }

        val minQuotaRem = minOf(perAppRem, groupRes.tightestRemainingMs)
        val record = repository.getUsageForPackageBlocking(dayKey, packageName)
        val appName = appLabelProvider(packageName)
        if (config.warnAt5Minutes && minQuotaRem in 60_001L..305_000L && record?.warned5m != true) {
            repository.markWarned5mBlocking(dayKey, packageName, nowEpoch)
            notifyWarningProvider(packageName, appName, 5, dayKey)
        } else if (config.warnAt1Minute && minQuotaRem <= 65_000L && record?.warned1m != true) {
            repository.markWarned1mBlocking(dayKey, packageName, nowEpoch)
            notifyWarningProvider(packageName, appName, 1, dayKey)
        }
        reschedule()
    }
}
