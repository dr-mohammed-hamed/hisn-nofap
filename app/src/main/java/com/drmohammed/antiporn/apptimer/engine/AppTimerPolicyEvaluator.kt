package com.drmohammed.antiporn.apptimer.engine

import com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.core.model.DevicePolicyBundle

/**
 * Policy update and gap-reconciliation evaluator extracted from [AppTimerCoordinator]
 * to keep the coordinator concise and under the 400-line ceiling.
 */
internal object AppTimerPolicyEvaluator {

    fun resolveTrackedPackage(
        fgPkg: String,
        visiblePkgs: Set<String>,
        limitedKeys: Set<String>,
        immunePackageChecker: (String) -> Boolean
    ): String? {
        if (fgPkg in limitedKeys && !immunePackageChecker(fgPkg)) return fgPkg
        return visiblePkgs.firstOrNull { it in limitedKeys && !immunePackageChecker(it) }
    }

    fun applyPolicyUpdate(
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        policy: DevicePolicyBundle,
        dayKey: String,
        nowEpoch: Long,
        nowElapsed: Long,
        lastObservedForeground: String?,
        lastObservedVisible: Set<String>,
        isInteractiveUnlocked: Boolean,
        immunePackageChecker: (String) -> Boolean,
        activeTimerFrozenQuery: () -> List<String>,
        freezeReleaseProvider: (String) -> Boolean,
        cancelMilestoneAlarm: () -> Unit,
        freezeAtQuota: (String, Int) -> Unit,
        evaluateOrStartSession: (String, Int, Boolean, Boolean) -> Unit
    ) {
        val config = policy.appTimerConfig

        for (frozenPkg in activeTimerFrozenQuery()) {
            val newLimitMins = config.limitMinutesFor(frozenPkg)
            val usedMs = repository.getUsageForPackageBlocking(dayKey, frozenPkg)?.usedMillis ?: 0L
            if (newLimitMins == null || (newLimitMins * 60_000L > usedMs)) {
                freezeReleaseProvider(frozenPkg)
            }
        }

        if (!config.isEnabled) {
            sessionStore.getActiveSession()?.let { session ->
                cancelMilestoneAlarm()
                AppTimerSessionFlusher.flushDelta(repository, sessionStore, session, nowEpoch, nowElapsed, keepSessionOpen = false)
            }
            return
        }

        // #07: Close active session if its package is no longer limited or became immune.
        sessionStore.getActiveSession()?.let { active ->
            val activeLimit = config.limitMinutesFor(active.packageName)
            if (activeLimit == null || activeLimit <= 0 || immunePackageChecker(active.packageName)) {
                cancelMilestoneAlarm()
                AppTimerSessionFlusher.flushDelta(repository, sessionStore, active, nowEpoch, nowElapsed, keepSessionOpen = false)
            }
        }

        val usageMap = repository.getUsageForDateBlocking(dayKey)
        for ((pkg, limitMins) in config.dailyLimitsMinutes) {
            if (limitMins <= 0 || immunePackageChecker(pkg)) continue
            val active = sessionStore.getActiveSession()
            val currentUsedMs = if (active?.packageName == pkg && active.dayKey == dayKey) {
                AppTimerSessionFlusher.flushDelta(repository, sessionStore, active, nowEpoch, nowElapsed, keepSessionOpen = true)
            } else {
                usageMap[pkg]?.usedMillis ?: 0L
            }
            val limitMs = limitMins * 60_000L
            if (currentUsedMs >= limitMs) {
                freezeAtQuota(pkg, limitMins)
            } else {
                // #15: Reset stale alert/frozen flags if limit was raised above consumed usage.
                val remainingMs = limitMs - currentUsedMs
                val record = repository.getUsageForPackageBlocking(dayKey, pkg)
                if (record != null && (record.warned5m || record.warned1m || record.limitFrozenNotified)) {
                    repository.resetAlertFlagsBlocking(
                        dateKey = dayKey,
                        packageName = pkg,
                        clearWarn5m = remainingMs > 5 * 60_000L,
                        clearWarn1m = remainingMs > 60_000L,
                        clearFrozen = true,
                        nowEpochMs = nowEpoch
                    )
                }
                if (active?.packageName == pkg) {
                    evaluateOrStartSession(pkg, limitMins, config.warnAt5Minutes, config.warnAt1Minute)
                }
            }
        }

        // #07: Start tracking immediately if no session is active and current foreground/visible app is now limited.
        if (sessionStore.getActiveSession() == null && isInteractiveUnlocked) {
            val trackedPkg = resolveTrackedPackage(
                lastObservedForeground.orEmpty(),
                lastObservedVisible,
                config.dailyLimitsMinutes.keys,
                immunePackageChecker
            ) ?: return
            val limitMins = config.limitMinutesFor(trackedPkg) ?: return
            if (limitMins > 0) {
                val usedMs = repository.getUsageForPackageBlocking(dayKey, trackedPkg)?.usedMillis ?: 0L
                if (usedMs < limitMins * 60_000L) {
                    evaluateOrStartSession(trackedPkg, limitMins, config.warnAt5Minutes, config.warnAt1Minute)
                }
            }
        }
    }

    fun reconcilePendingGap(
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        policy: DevicePolicyBundle,
        dayKey: String,
        nowEpoch: Long,
        gapSyncProvider: (Set<String>, Long, Long, String?) -> Set<String>,
        freezeAtQuota: (String, Int) -> Unit
    ) {
        val droppedAt = sessionStore.getAccessibilityDroppedAtEpochMs()
        if (droppedAt <= 0L) return
        val limitedKeys = policy.appTimerConfig.dailyLimitsMinutes.keys
        if (limitedKeys.isNotEmpty() && policy.appTimerConfig.isEnabled) {
            val touched = gapSyncProvider(limitedKeys, droppedAt, nowEpoch, null)
            for (pkg in touched) {
                val limitMins = policy.appTimerConfig.limitMinutesFor(pkg) ?: continue
                if ((repository.getUsageForPackageBlocking(dayKey, pkg)?.usedMillis ?: 0L) >= limitMins * 60_000L) {
                    freezeAtQuota(pkg, limitMins)
                }
            }
        }
        sessionStore.setAccessibilityDroppedAtEpochMsSync(0L)
    }

    fun handleAlarmMilestone(
        appContext: android.content.Context,
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        policy: DevicePolicyBundle,
        packageName: String,
        dayKey: String,
        milestone: String,
        nowEpoch: Long,
        nowElapsed: Long,
        isInteractiveUnlocked: Boolean,
        appLabelProvider: (String) -> String,
        notifyWarningProvider: (String, String, Int, String) -> Unit,
        cancelMilestoneAlarm: () -> Unit,
        freezeAtQuota: (String, Int) -> Unit
    ): Boolean {
        val active = sessionStore.getActiveSession() ?: return false
        if (active.packageName != packageName || active.dayKey != dayKey) return false

        val limitMins = policy.appTimerConfig.limitMinutesFor(packageName)
        if (limitMins == null || !isInteractiveUnlocked) {
            cancelMilestoneAlarm()
            AppTimerSessionFlusher.flushDelta(repository, sessionStore, active, nowEpoch, nowElapsed, keepSessionOpen = false)
            return false
        }

        val usedMs = AppTimerSessionFlusher.flushDelta(repository, sessionStore, active, nowEpoch, nowElapsed, keepSessionOpen = true)
        val remainingMs = (limitMins * 60_000L) - usedMs
        if (remainingMs <= 0L || (milestone == AppTimerAlarmScheduler.MILESTONE_EXHAUSTED && remainingMs <= 1_000L)) {
            freezeAtQuota(packageName, limitMins)
            return false
        }

        val record = repository.getUsageForPackageBlocking(dayKey, packageName)
        val appName = appLabelProvider(packageName)
        if (policy.appTimerConfig.warnAt5Minutes && remainingMs in 60_001L..305_000L && record?.warned5m != true) {
            repository.markWarned5mBlocking(dayKey, packageName, nowEpoch)
            notifyWarningProvider(packageName, appName, 5, dayKey)
        } else if (policy.appTimerConfig.warnAt1Minute && remainingMs <= 65_000L && record?.warned1m != true) {
            repository.markWarned1mBlocking(dayKey, packageName, nowEpoch)
            notifyWarningProvider(packageName, appName, 1, dayKey)
        }

        val refreshed = repository.getUsageForPackageBlocking(dayKey, packageName)
        val (nextMilestone, delay) = AppTimerSessionFlusher.selectNextMilestone(
            remainingMs, policy.appTimerConfig.warnAt5Minutes, policy.appTimerConfig.warnAt1Minute,
            refreshed?.warned5m == true, refreshed?.warned1m == true
        )
        AppTimerAlarmScheduler.scheduleMilestoneAfterDelay(appContext, packageName, dayKey, nextMilestone, delay)
        return true
    }

    data class MilestoneSignature(
        val packageName: String,
        val dayKey: String,
        val limitMins: Int,
        val warn5m: Boolean,
        val warn1m: Boolean,
        val warned5m: Boolean,
        val warned1m: Boolean,
        val bootCount: Int
    )

    fun evaluateOrStartSession(
        appContext: android.content.Context,
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        packageName: String,
        limitMins: Int,
        warn5m: Boolean,
        warn1m: Boolean,
        dayKey: String,
        nowEpoch: Long,
        nowElapsed: Long,
        currentSignature: MilestoneSignature?,
        freezeAtQuota: () -> Unit
    ): MilestoneSignature? {
        val existing = repository.getUsageForPackageBlocking(dayKey, packageName)
        val active = sessionStore.getActiveSession()
        val curBoot = sessionStore.resolveCurrentBootCount()
        val sameBoot = active != null && (active.bootCount == -1 || curBoot == -1 || active.bootCount == curBoot)
        val sameActiveSession = active?.takeIf {
            it.packageName == packageName && it.dayKey == dayKey && sameBoot
        }
        val isSameActive = sameActiveSession != null

        val liveDelta = if (sameActiveSession != null) {
            (nowElapsed - sameActiveSession.startElapsedMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val remainingMs = (limitMins * 60_000L) - ((existing?.usedMillis ?: 0L) + liveDelta)
        if (remainingMs <= 0L) {
            freezeAtQuota()
            return null
        }

        val currentSession = sameActiveSession ?: AppTimerActiveSessionStore.ActiveTimerSession(
            packageName, dayKey, nowElapsed, nowEpoch, curBoot
        ).also { sessionStore.saveActiveSessionSync(it) }

        val warned5m = existing?.warned5m == true
        val warned1m = existing?.warned1m == true
        val signature = MilestoneSignature(
            packageName, dayKey, limitMins, warn5m, warn1m, warned5m, warned1m, currentSession.bootCount
        )
        if (isSameActive && currentSignature == signature) {
            return signature
        }

        val (milestone, delay) = AppTimerSessionFlusher.selectNextMilestone(
            remainingMs, warn5m, warn1m, warned5m, warned1m
        )
        AppTimerAlarmScheduler.scheduleMilestoneAfterDelay(appContext, packageName, dayKey, milestone, delay)
        return signature
    }
}
