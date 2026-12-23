package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.ai.core.policy.AiExemptionRegistry
import com.drmohammed.antiporn.appmanager.domain.ManagedAppAggregationInput
import com.drmohammed.antiporn.appmanager.domain.ManagedAppStateAggregator
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils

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

internal sealed interface SessionCooldownUpdateOutcome {
    data class Applied(val newState: RemoteAppManagerUiState) : SessionCooldownUpdateOutcome
    object InvalidRange : SessionCooldownUpdateOutcome
    object LockedByGuardian : SessionCooldownUpdateOutcome
    data class FloorViolated(val floorMinutes: Int) : SessionCooldownUpdateOutcome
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

    fun resolveGuardianCooldownFloor(policy: DevicePolicyBundle): Int? {
        if (!policy.isSupervised) return null
        val snapshotCfg = policy.guardianPolicySnapshot
            ?.let { DevicePolicyBundle.fromJsonOrNull(it)?.appTimerConfig?.normalized() }
        return if (snapshotCfg != null && snapshotCfg.maxSessionMinutes.isNotEmpty()) {
            snapshotCfg.sessionCooldownMinutes
        } else {
            null
        }
    }

    fun updateSessionCooldownMinutes(
        state: RemoteAppManagerUiState,
        cooldownMinutes: Int,
        aggregator: ManagedAppStateAggregator
    ): SessionCooldownUpdateOutcome {
        if (cooldownMinutes !in com.drmohammed.antiporn.core.model.AppTimerConfig.MIN_SESSION_COOLDOWN_MINUTES..
            com.drmohammed.antiporn.core.model.AppTimerConfig.MAX_SESSION_COOLDOWN_MINUTES
        ) {
            return SessionCooldownUpdateOutcome.InvalidRange
        }
        if (state.isLocalMode && state.currentPolicy.isSupervised) {
            if (!state.currentPolicy.selfControlAppsAllowed) {
                return SessionCooldownUpdateOutcome.LockedByGuardian
            }
            val floor = resolveGuardianCooldownFloor(state.currentPolicy)
            if (floor != null && cooldownMinutes < floor) {
                return SessionCooldownUpdateOutcome.FloorViolated(floor)
            }
        }
        return SessionCooldownUpdateOutcome.Applied(
            recomputeDerived(state.copy(sessionCooldownMinutes = cooldownMinutes), aggregator)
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
        val sessionCooldown = normalizedTimer.sessionCooldownMinutes
        val schedules = policy.appScheduleConfig.normalized().appSchedules
        val freezeConfig = policy.effectiveNewInstallFreezeConfig()
        val waqfaTargets = if (policy.waqfaConfig.isEnabled) policy.waqfaConfig.targetPackages else emptySet()
        val pageShieldMap = extractPageShieldMap(policy)
        val hiddenBrowserPkgs = if (policy.hiddenBrowserShieldConfig.isEnabled) policy.hiddenBrowserShieldConfig.appRules.keys else emptySet()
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
            sessionCooldownMinutes = sessionCooldown,
            appSchedules = schedules,
            waqfaTargetPackages = waqfaTargets,
            pageShieldEnabledPages = pageShieldMap,
            hiddenBrowserPackages = hiddenBrowserPkgs,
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
            initialSessionCooldownMinutes = sessionCooldown,
            initialAppSchedules = schedules,
            initialWaqfaTargetPackages = waqfaTargets,
            initialPageShieldEnabledPages = pageShieldMap,
            initialHiddenBrowserPackages = hiddenBrowserPkgs,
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
                isLocalMode = state.isLocalMode,
                draftWaqfaTargets = state.waqfaTargetPackages,
                draftPageShieldPages = state.pageShieldEnabledPages,
                draftHiddenBrowserTargets = state.hiddenBrowserPackages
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

    fun toggleWaqfaTarget(state: RemoteAppManagerUiState, pkg: String, enabled: Boolean, aggregator: ManagedAppStateAggregator): RemoteAppManagerUiState {
        val updated = if (enabled) state.waqfaTargetPackages + pkg else state.waqfaTargetPackages - pkg
        return recomputeDerived(state.copy(waqfaTargetPackages = updated), aggregator)
    }

    fun togglePageShieldPage(state: RemoteAppManagerUiState, pkg: String, pageId: String, enabled: Boolean, aggregator: ManagedAppStateAggregator): RemoteAppManagerUiState {
        val canonical = com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry.canonicalPackageName(pkg)
        val nextMap = state.pageShieldEnabledPages.toMutableMap()
        val updatedPages = if (enabled) nextMap[canonical].orEmpty() + pageId else nextMap[canonical].orEmpty() - pageId
        if (updatedPages.isEmpty()) nextMap.remove(canonical) else nextMap[canonical] = updatedPages
        return recomputeDerived(state.copy(pageShieldEnabledPages = nextMap), aggregator)
    }

    fun toggleHiddenBrowserTarget(state: RemoteAppManagerUiState, pkg: String, enabled: Boolean, aggregator: ManagedAppStateAggregator): RemoteAppManagerUiState {
        val updated = if (enabled) state.hiddenBrowserPackages + pkg else state.hiddenBrowserPackages - pkg
        return recomputeDerived(state.copy(hiddenBrowserPackages = updated), aggregator)
    }

    private fun extractPageShieldMap(policy: DevicePolicyBundle): Map<String, Set<String>> {
        if (!policy.pageShieldConfig.isEnabled) return emptyMap()
        return policy.pageShieldConfig.appPolicies.mapNotNull { (pkg, appPolicy) ->
            val canonical = com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry.canonicalPackageName(pkg)
            val pages = appPolicy.enabledPageIds.filter { it.isNotBlank() }.toSet()
            if (pages.isEmpty()) null else canonical to pages
        }.toMap()
    }

    fun mergeSubScreenPolicyResult(
        state: RemoteAppManagerUiState,
        updatedPolicy: DevicePolicyBundle,
        aggregator: ManagedAppStateAggregator
    ): RemoteAppManagerUiState {
        val mergedCurrent = state.currentPolicy.copy(
            waqfaConfig = updatedPolicy.waqfaConfig,
            pageShieldConfig = updatedPolicy.pageShieldConfig,
            hiddenBrowserShieldConfig = updatedPolicy.hiddenBrowserShieldConfig
        )
        val waqfaBase = if (mergedCurrent.waqfaConfig.isEnabled) mergedCurrent.waqfaConfig.targetPackages else emptySet()
        val pageShieldBase = extractPageShieldMap(mergedCurrent)
        val hiddenBrowserBase = if (mergedCurrent.hiddenBrowserShieldConfig.isEnabled) {
            mergedCurrent.hiddenBrowserShieldConfig.appRules.keys
        } else {
            emptySet()
        }

        // Preserve unsaved local draft deltas for packages untouched in the sub-screen.
        val nextWaqfaDraft = if (state.isLocalMode && state.waqfaTargetPackages != state.initialWaqfaTargetPackages) {
            PolicyMergeUtils.mergeSet(waqfaBase, state.initialWaqfaTargetPackages, state.waqfaTargetPackages)
        } else {
            waqfaBase
        }
        val nextPageShieldDraft = if (state.isLocalMode && state.pageShieldEnabledPages != state.initialPageShieldEnabledPages) {
            val merged = pageShieldBase.toMutableMap()
            for (pkg in state.initialPageShieldEnabledPages.keys + state.pageShieldEnabledPages.keys) {
                val initSet = state.initialPageShieldEnabledPages[pkg].orEmpty()
                val draftSet = state.pageShieldEnabledPages[pkg].orEmpty()
                if (initSet == draftSet) continue
                val mergedPages = PolicyMergeUtils.mergeSet(merged[pkg].orEmpty(), initSet, draftSet)
                if (mergedPages.isEmpty()) merged.remove(pkg) else merged[pkg] = mergedPages
            }
            merged
        } else {
            pageShieldBase
        }
        val nextHiddenBrowserDraft = if (state.isLocalMode && state.hiddenBrowserPackages != state.initialHiddenBrowserPackages) {
            PolicyMergeUtils.mergeSet(hiddenBrowserBase, state.initialHiddenBrowserPackages, state.hiddenBrowserPackages)
        } else {
            hiddenBrowserBase
        }

        return recomputeDerived(
            state.copy(
                currentPolicy = mergedCurrent,
                waqfaTargetPackages = nextWaqfaDraft,
                initialWaqfaTargetPackages = waqfaBase,
                pageShieldEnabledPages = nextPageShieldDraft,
                initialPageShieldEnabledPages = pageShieldBase,
                hiddenBrowserPackages = nextHiddenBrowserDraft,
                initialHiddenBrowserPackages = hiddenBrowserBase
            ),
            aggregator
        )
    }
}
