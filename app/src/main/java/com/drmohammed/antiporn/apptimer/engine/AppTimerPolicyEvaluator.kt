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
        activeSessionFrozenQuery: () -> List<String> = { emptyList() },
        sessionFreezeReleaseProvider: (String) -> Boolean = { true },
        cancelMilestoneAlarm: () -> Unit,
        freezeAtQuota: (String, Int) -> Unit,
        evaluateOrStartSession: (String, Int, Boolean, Boolean) -> Unit
    ) {
        val config = policy.appTimerConfig

        for (frozenPkg in activeTimerFrozenQuery()) {
            val newLimitMins = config.limitMinutesFor(frozenPkg)
            val usedMs = repository.getUsageForPackageBlocking(dayKey, frozenPkg)?.usedMillis ?: 0L
            val perAppOk = !config.isEnabled || newLimitMins == null || (newLimitMins * 60_000L > usedMs)
            val groupExhausted = config.isEnabled && AppTimerGroupMath.isGroupExhaustedForPackage(
                repository, sessionStore, config, frozenPkg, dayKey, nowElapsed
            )
            if (perAppOk && !groupExhausted) {
                freezeReleaseProvider(frozenPkg)
                val groupRemMs = if (config.isEnabled) {
                    AppTimerGroupMath.evaluateGroupQuotas(
                        repository, sessionStore, config, frozenPkg, dayKey, nowElapsed
                    ).tightestRemainingMs
                } else {
                    Long.MAX_VALUE
                }
                val perAppRemMs = if (config.isEnabled && newLimitMins != null) {
                    (newLimitMins * 60_000L) - usedMs
                } else {
                    Long.MAX_VALUE
                }
                val effectiveRemMs = minOf(perAppRemMs, groupRemMs)
                val record = repository.getUsageForPackageBlocking(dayKey, frozenPkg)
                if (record != null && (record.warned5m || record.warned1m || record.limitFrozenNotified)) {
                    repository.resetAlertFlagsBlocking(
                        dateKey = dayKey,
                        packageName = frozenPkg,
                        clearWarn5m = effectiveRemMs > 5 * 60_000L,
                        clearWarn1m = effectiveRemMs > 60_000L,
                        clearFrozen = true,
                        nowEpochMs = nowEpoch
                    )
                }
            }
        }

        for (sessionFrozenPkg in activeSessionFrozenQuery()) {
            if (!config.isEnabled || config.maxSessionMinutesFor(sessionFrozenPkg) == null) {
                sessionFreezeReleaseProvider(sessionFrozenPkg)
            }
        }

        if (!config.isEnabled) {
            sessionStore.getActiveSession()?.let { session ->
                cancelMilestoneAlarm()
                AppTimerSessionFlusher.flushDelta(repository, sessionStore, session, nowEpoch, nowElapsed, keepSessionOpen = false)
            }
            return
        }

        // #07: Close active session if its package is no longer tracked or became immune.
        val trackedSet = config.trackedPackages()
        sessionStore.getActiveSession()?.let { active ->
            if (active.packageName !in trackedSet || immunePackageChecker(active.packageName)) {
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

        // Re-evaluate active foreground session when tracked solely via appGroups or maxSessionMinutes
        val remainingActive = sessionStore.getActiveSession()
        if (remainingActive != null &&
            remainingActive.dayKey == dayKey &&
            remainingActive.packageName in trackedSet &&
            !config.dailyLimitsMinutes.containsKey(remainingActive.packageName) &&
            !immunePackageChecker(remainingActive.packageName)
        ) {
            evaluateOrStartSession(remainingActive.packageName, 0, config.warnAt5Minutes, config.warnAt1Minute)
        }

        // #07: Start tracking immediately if no session is active and current foreground/visible app is now limited.
        if (sessionStore.getActiveSession() == null && isInteractiveUnlocked) {
            val trackedPkg = resolveTrackedPackage(
                lastObservedForeground.orEmpty(),
                lastObservedVisible,
                trackedSet,
                immunePackageChecker
            ) ?: return
            val limitMins = config.limitMinutesFor(trackedPkg) ?: 0
            val usedMs = repository.getUsageForPackageBlocking(dayKey, trackedPkg)?.usedMillis ?: 0L
            if (limitMins <= 0 || usedMs < limitMins * 60_000L) {
                evaluateOrStartSession(trackedPkg, limitMins, config.warnAt5Minutes, config.warnAt1Minute)
            }
        }
    }

    fun reconcilePendingGap(
        repository: AppTimerRepository,
        sessionStore: AppTimerActiveSessionStore,
        policy: DevicePolicyBundle,
        dayKey: String,
        nowEpoch: Long,
        nowElapsed: Long,
        gapSyncProvider: (Set<String>, Long, Long, String?) -> Set<String>,
        freezeAtQuota: (String, Int) -> Unit,
        freezeGroupAtQuota: (com.drmohammed.antiporn.core.model.AppTimerGroup) -> Unit = {}
    ) {
        val droppedAt = sessionStore.getAccessibilityDroppedAtEpochMs()
        if (droppedAt <= 0L) return
        val limitedKeys = policy.appTimerConfig.trackedPackages()
        if (limitedKeys.isNotEmpty() && policy.appTimerConfig.isEnabled) {
            val touched = gapSyncProvider(limitedKeys, droppedAt, nowEpoch, null)
            val frozenGroups = mutableSetOf<String>()
            for (pkg in touched) {
                val limitMins = policy.appTimerConfig.limitMinutesFor(pkg)
                if (limitMins != null &&
                    (repository.getUsageForPackageBlocking(dayKey, pkg)?.usedMillis ?: 0L) >= limitMins * 60_000L
                ) {
                    freezeAtQuota(pkg, limitMins)
                }
                val exhaustedGroups = AppTimerGroupMath.evaluateGroupQuotas(
                    repository, sessionStore, policy.appTimerConfig, pkg, dayKey, nowElapsed
                ).exhaustedGroups
                for (exhaustedGroup in exhaustedGroups) {
                    if (frozenGroups.add(exhaustedGroup.id)) {
                        freezeGroupAtQuota(exhaustedGroup)
                    }
                }
            }
        }
        sessionStore.setAccessibilityDroppedAtEpochMsSync(0L)
    }

    data class MilestoneSignature(
        val packageName: String,
        val dayKey: String,
        val limitMins: Int,
        val warn5m: Boolean,
        val warn1m: Boolean,
        val warned5m: Boolean,
        val warned1m: Boolean,
        val bootCount: Int,
        val groupLimitMins: Int = 0,
        val maxSessionMins: Int = 0,
        val sessionCooldownMins: Int = 0,
        val groupConfigHash: Int = 0
    )
}
