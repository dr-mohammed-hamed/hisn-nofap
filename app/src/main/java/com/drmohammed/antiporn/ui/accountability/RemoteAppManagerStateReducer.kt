package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.ai.core.policy.AiExemptionRegistry
import com.drmohammed.antiporn.appmanager.domain.ManagedAppAggregationInput
import com.drmohammed.antiporn.appmanager.domain.ManagedAppStateAggregator
import com.drmohammed.antiporn.core.model.DevicePolicyBundle

/**
 * Outcome of attempting to update a package's daily app timer quota.
 */
internal sealed interface DailyLimitUpdateOutcome {
    data class Applied(val newState: RemoteAppManagerUiState) : DailyLimitUpdateOutcome
    object LockedByGuardian : DailyLimitUpdateOutcome
    data class FloorViolated(val floorMinutes: Int) : DailyLimitUpdateOutcome
}

internal sealed interface AppScheduleUpdateOutcome {
    data class Applied(val newState: RemoteAppManagerUiState) : AppScheduleUpdateOutcome
    object LockedByGuardian : AppScheduleUpdateOutcome
    object GuardianWindowProtected : AppScheduleUpdateOutcome
}

/**
 * Pure state-transition helpers for [RemoteAppManagerViewModel] keeping the ViewModel concise.
 */
internal object RemoteAppManagerStateReducer {

    fun updateDailyLimit(
        state: RemoteAppManagerUiState,
        packageName: String,
        limitMinutes: Int?,
        aggregator: ManagedAppStateAggregator
    ): DailyLimitUpdateOutcome {
        val overview = state.allOverviews.firstOrNull { it.packageName == packageName }
        if (state.isLocalMode && state.currentPolicy.isSupervised) {
            if (!state.currentPolicy.selfControlAppsAllowed) {
                return DailyLimitUpdateOutcome.LockedByGuardian
            }
            val floor = overview?.guardianFloorLimitMinutes
                ?: state.currentPolicy.appTimerConfig.guardianFloorLimitsMinutes[packageName]
            if (floor != null && (limitMinutes == null || limitMinutes > floor)) {
                return DailyLimitUpdateOutcome.FloorViolated(floor)
            }
        }
        val updatedMap = state.appTimersMinutes.toMutableMap()
        if (limitMinutes == null || limitMinutes <= 0) {
            updatedMap.remove(packageName)
        } else {
            updatedMap[packageName] = limitMinutes
        }
        return DailyLimitUpdateOutcome.Applied(
            recomputeDerived(state.copy(appTimersMinutes = updatedMap), aggregator)
        )
    }

    fun resolveGuardianSessionCap(policy: DevicePolicyBundle, packageName: String): Int? {
        if (!policy.isSupervised) return null
        val snapshotCfg = policy.guardianPolicySnapshot
            ?.let { DevicePolicyBundle.fromJsonOrNull(it)?.appTimerConfig?.normalized() }
        return snapshotCfg?.maxSessionMinutes?.get(packageName)
    }

    fun updateMaxSessionMinutes(
        state: RemoteAppManagerUiState,
        packageName: String,
        sessionMinutes: Int?,
        aggregator: ManagedAppStateAggregator
    ): DailyLimitUpdateOutcome {
        if (state.isLocalMode && state.currentPolicy.isSupervised) {
            if (!state.currentPolicy.selfControlAppsAllowed) {
                return DailyLimitUpdateOutcome.LockedByGuardian
            }
            val guardianCap = resolveGuardianSessionCap(state.currentPolicy, packageName)
            if (guardianCap != null && (sessionMinutes == null || sessionMinutes > guardianCap)) {
                return DailyLimitUpdateOutcome.FloorViolated(guardianCap)
            }
        }
        val updatedMap = state.maxSessionMinutes.toMutableMap()
        if (sessionMinutes == null || sessionMinutes <= 0) {
            updatedMap.remove(packageName)
        } else {
            updatedMap[packageName] = sessionMinutes
        }
        return DailyLimitUpdateOutcome.Applied(
            recomputeDerived(state.copy(maxSessionMinutes = updatedMap), aggregator)
        )
    }

    fun updateAppSchedule(
        state: RemoteAppManagerUiState,
        packageName: String,
        window: com.drmohammed.antiporn.core.model.AppScheduleWindow?,
        aggregator: ManagedAppStateAggregator
    ): AppScheduleUpdateOutcome {
        val cleanWindow = window?.normalized()
        val targetWindows = if (cleanWindow == null) {
            emptyList()
        } else {
            val existingTail = state.appSchedules[packageName].orEmpty().drop(1)
            listOf(cleanWindow) + existingTail
        }
        return updateAppScheduleWindows(state, packageName, targetWindows, aggregator)
    }

    fun updateAppScheduleWindows(
        state: RemoteAppManagerUiState,
        packageName: String,
        windows: List<com.drmohammed.antiporn.core.model.AppScheduleWindow>,
        aggregator: ManagedAppStateAggregator
    ): AppScheduleUpdateOutcome {
        val overview = state.allOverviews.firstOrNull { it.packageName == packageName }
        val cleanWindows = windows
            .mapNotNull { it.normalized() }
            .distinct()
            .take(com.drmohammed.antiporn.core.model.AppScheduleConfig.MAX_WINDOWS_PER_APP)

        if (state.isLocalMode && state.currentPolicy.isSupervised) {
            if (!state.currentPolicy.selfControlAppsAllowed) {
                return AppScheduleUpdateOutcome.LockedByGuardian
            }
            val locked = overview?.guardianLockedScheduleWindows
                ?: state.currentPolicy.appScheduleConfig.guardianLockedSchedules[packageName].orEmpty()
            if (locked.any { it !in cleanWindows }) {
                return AppScheduleUpdateOutcome.GuardianWindowProtected
            }
        }

        val updatedMap = state.appSchedules.toMutableMap()
        if (cleanWindows.isEmpty()) {
            updatedMap.remove(packageName)
        } else {
            updatedMap[packageName] = cleanWindows
        }
        return AppScheduleUpdateOutcome.Applied(
            recomputeDerived(state.copy(appSchedules = updatedMap), aggregator)
        )
    }

    fun applySnapshot(
        state: RemoteAppManagerUiState,
        snap: LoadedAppManagerSnapshot,
        isAiRunning: Boolean,
        aggregator: ManagedAppStateAggregator
    ): RemoteAppManagerUiState {
        val base = state.copy(
            allApps = snap.apps,
            localActiveLeasesByPkg = snap.activeLeasesByPkg,
            localTodayUsageMillisByPkg = snap.todayUsageMillisByPkg,
            todayDateKey = snap.todayDateKey,
            localPendingApprovalPkgs = snap.pendingApprovalPkgs,
            localRejectedApprovalPkgs = snap.rejectedApprovalPkgs,
            isCurfewActiveNow = snap.isCurfewActiveNow,
            curfewTargetPkgs = snap.curfewTargetPkgs,
            isScreenAiServiceRunning = isAiRunning
        )
        return applyPolicyBaselines(base, snap.policy, aggregator)
    }

    fun applyPolicyBaselines(
        state: RemoteAppManagerUiState,
        policy: DevicePolicyBundle,
        aggregator: ManagedAppStateAggregator
    ): RemoteAppManagerUiState {
        val normalizedTimer = policy.appTimerConfig.normalized()
        val timers = normalizedTimer.dailyLimitsMinutes
        val maxSessions = normalizedTimer.maxSessionMinutes
        val schedules = policy.appScheduleConfig.normalized().appSchedules
        val freezeConfig = policy.effectiveNewInstallFreezeConfig()
        val updated = state.copy(
            currentPolicy = policy,
            customBlacklist = policy.customBlacklistPackages.toSet(),
            customCurfewWhitelist = policy.customCurfewWhitelistPackages.toSet(),
            customAiScanPackages = policy.customAiScanPackages.toSet(),
            excludedAiScanPackages = policy.excludedAiScanPackages.toSet(),
            curfewVpnBypass = policy.curfewVpnBypassPackages.toSet(),
            protectedApps = policy.protectedAppPackages.toSet(),
            lockNewInstallsUntilApproved = (freezeConfig.mode == com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL),
            newInstallFreezeConfig = freezeConfig,
            appTimersMinutes = timers,
            maxSessionMinutes = maxSessions,
            appSchedules = schedules,
            guardianLockedTargets = policy.guardianLockedTargets,
            isScreenAiEnabledGlobally = policy.isScreenAiEnabledGlobally,
            initialBlacklist = policy.customBlacklistPackages.toSet(),
            initialCurfewWhitelist = policy.customCurfewWhitelistPackages.toSet(),
            initialAiScanPackages = policy.customAiScanPackages.toSet(),
            initialExcludedAiScanPackages = policy.excludedAiScanPackages.toSet(),
            initialCurfewVpnBypass = policy.curfewVpnBypassPackages.toSet(),
            initialProtectedApps = policy.protectedAppPackages.toSet(),
            initialLockNewInstalls = (freezeConfig.mode == com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL),
            initialNewInstallFreezeConfig = freezeConfig,
            initialAppTimersMinutes = timers,
            initialMaxSessionMinutes = maxSessions,
            initialAppSchedules = schedules,
            initialGuardianLockedTargets = policy.guardianLockedTargets
        )
        return recomputeDerived(updated, aggregator)
    }

    fun recomputeDerived(
        state: RemoteAppManagerUiState,
        aggregator: ManagedAppStateAggregator
    ): RemoteAppManagerUiState {
        val (overviews, counts) = aggregator.aggregate(
            ManagedAppAggregationInput(
                apps = state.allApps,
                policy = state.currentPolicy,
                draftBlacklist = state.customBlacklist,
                draftCurfewWhitelist = state.customCurfewWhitelist,
                draftCurfewVpnBypass = state.curfewVpnBypass,
                draftProtectedApps = state.protectedApps,
                draftCustomAiScan = state.customAiScanPackages,
                draftExcludedAiScan = state.excludedAiScanPackages,
                draftDailyLimitsMinutes = state.appTimersMinutes,
                draftAppSchedules = state.appSchedules,
                localActiveLeasesByPkg = state.localActiveLeasesByPkg,
                localTodayUsageMillisByPkg = state.localTodayUsageMillisByPkg,
                todayDateKey = state.todayDateKey,
                localPendingApprovalPkgs = state.localPendingApprovalPkgs,
                localRejectedApprovalPkgs = state.localRejectedApprovalPkgs,
                isCurfewActiveNow = state.isCurfewActiveNow,
                curfewTargetPkgs = state.curfewTargetPkgs,
                isLocalMode = state.isLocalMode
            )
        )
        val q = state.searchQuery.trim().lowercase()
        val matchingOverviews = overviews.filter { overview ->
            overview.matchesFilter(state.selectedFilter) &&
                (q.isEmpty() || overview.appName.lowercase().contains(q) || overview.packageName.lowercase().contains(q))
        }
        val visiblePkgs = matchingOverviews.mapTo(HashSet(matchingOverviews.size)) { it.packageName }
        val filteredDtos = state.allApps.filter { it.packageName in visiblePkgs }

        return state.copy(
            allOverviews = overviews,
            filterCounts = counts,
            displayedOverviews = matchingOverviews,
            displayedApps = filteredDtos
        )
    }

    fun toggleFreeze247(
        state: RemoteAppManagerUiState,
        packageName: String,
        isFrozen: Boolean,
        aggregator: ManagedAppStateAggregator
    ): RemoteAppManagerUiState {
        val blacklist = state.customBlacklist.toMutableSet()
        val curfewWhitelist = state.customCurfewWhitelist.toMutableSet()
        val curfewVpn = state.curfewVpnBypass.toMutableSet()
        if (isFrozen) {
            blacklist.add(packageName)
            curfewWhitelist.remove(packageName)
            curfewVpn.remove(packageName)
        } else {
            blacklist.remove(packageName)
            if (state.initialCurfewWhitelist.contains(packageName)) curfewWhitelist.add(packageName)
            if (state.initialCurfewVpnBypass.contains(packageName)) curfewVpn.add(packageName)
        }
        return recomputeDerived(
            state.copy(
                customBlacklist = blacklist,
                customCurfewWhitelist = curfewWhitelist,
                curfewVpnBypass = curfewVpn
            ),
            aggregator
        )
    }

    fun toggleCurfewWhitelist(
        state: RemoteAppManagerUiState,
        packageName: String,
        isAllowed: Boolean,
        aggregator: ManagedAppStateAggregator
    ): RemoteAppManagerUiState {
        val curfewWhitelist = state.customCurfewWhitelist.toMutableSet()
        val curfewVpn = state.curfewVpnBypass.toMutableSet()
        if (isAllowed) {
            curfewWhitelist.add(packageName)
        } else {
            curfewWhitelist.remove(packageName)
            curfewVpn.remove(packageName)
        }
        return recomputeDerived(
            state.copy(customCurfewWhitelist = curfewWhitelist, curfewVpnBypass = curfewVpn),
            aggregator
        )
    }

    fun toggleCurfewVpnBypass(
        state: RemoteAppManagerUiState,
        packageName: String,
        isBypassed: Boolean,
        aggregator: ManagedAppStateAggregator
    ): RemoteAppManagerUiState {
        val curfewVpn = state.curfewVpnBypass.toMutableSet()
        if (isBypassed) curfewVpn.add(packageName) else curfewVpn.remove(packageName)
        return recomputeDerived(state.copy(curfewVpnBypass = curfewVpn), aggregator)
    }

    fun toggleProtectedApp(
        state: RemoteAppManagerUiState,
        packageName: String,
        isProtected: Boolean,
        aggregator: ManagedAppStateAggregator
    ): RemoteAppManagerUiState {
        val updated = state.protectedApps.toMutableSet()
        if (isProtected) updated.add(packageName) else updated.remove(packageName)
        return recomputeDerived(state.copy(protectedApps = updated), aggregator)
    }

    fun toggleAiScanTarget(
        state: RemoteAppManagerUiState,
        packageName: String,
        isTarget: Boolean,
        aggregator: ManagedAppStateAggregator
    ): RemoteAppManagerUiState {
        val aiScan = state.customAiScanPackages.toMutableSet()
        val excluded = state.excludedAiScanPackages.toMutableSet()
        if (isTarget) {
            aiScan.add(packageName)
            excluded.remove(packageName)
        } else {
            aiScan.remove(packageName)
            if (AiExemptionRegistry.isTarget(packageName)) excluded.add(packageName)
        }
        return recomputeDerived(
            state.copy(customAiScanPackages = aiScan, excludedAiScanPackages = excluded),
            aggregator
        )
    }

    fun mergeSubScreenPolicyResult(
        state: RemoteAppManagerUiState,
        updatedPolicy: DevicePolicyBundle,
        aggregator: ManagedAppStateAggregator
    ): RemoteAppManagerUiState {
        val mergedCurrent = state.currentPolicy.copy(
            waqfaConfig = updatedPolicy.waqfaConfig,
            pageShieldConfig = updatedPolicy.pageShieldConfig
        )
        return recomputeDerived(state.copy(currentPolicy = mergedCurrent), aggregator)
    }
}
