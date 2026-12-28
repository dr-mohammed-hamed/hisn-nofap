package com.drmohammed.antiporn.appmanager.domain

import com.drmohammed.antiporn.ai.core.policy.AiExemptionRegistry
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.data.model.InstalledAppDto

/**
 * Immutable input bundle for [ManagedAppStateAggregator.aggregate].
 */
data class ManagedAppAggregationInput(
    val apps: List<InstalledAppDto>,
    val policy: DevicePolicyBundle,
    val draftBlacklist: Set<String>,
    val draftCurfewWhitelist: Set<String>,
    val draftCurfewVpnBypass: Set<String>,
    val draftProtectedApps: Set<String>,
    val draftCustomAiScan: Set<String>,
    val draftExcludedAiScan: Set<String>,
    val draftDailyLimitsMinutes: Map<String, Int>,
    val draftAppSchedules: Map<String, List<com.drmohammed.antiporn.core.model.AppScheduleWindow>> = emptyMap(),
    val localActiveLeasesByPkg: Map<String, List<FreezeLeaseStore.FreezeLease>> = emptyMap(),
    val localTodayUsageMillisByPkg: Map<String, Long> = emptyMap(),
    val todayDateKey: String? = null,
    val localPendingApprovalPkgs: Set<String> = emptySet(),
    val localRejectedApprovalPkgs: Set<String> = emptySet(),
    val isCurfewActiveNow: Boolean = false,
    val curfewTargetPkgs: Set<String> = emptySet(),
    val isLocalMode: Boolean = true,
    val nowEpochMs: Long = System.currentTimeMillis(),
    val draftWaqfaTargets: Set<String>? = null,
    val draftPageShieldPages: Map<String, Set<String>>? = null,
    val draftHiddenBrowserTargets: Set<String>? = null
)

/**
 * Pure domain aggregator combining all enforcement, freeze lease, daily timer,
 * and shield metadata into sorted [ManagedAppOverview] models and [ManagedAppCounts].
 */
class ManagedAppStateAggregator {

    fun aggregate(input: ManagedAppAggregationInput): Pair<List<ManagedAppOverview>, ManagedAppCounts> {
        val policy = input.policy
        val snapshotLimits = if (input.isLocalMode && policy.isSupervised) {
            policy.guardianPolicySnapshot
                ?.let { DevicePolicyBundle.fromJsonOrNull(it)?.appTimerConfig?.normalized()?.dailyLimitsMinutes }
                ?: emptyMap()
        } else {
            emptyMap()
        }
        val floorLimitsMap = policy.appTimerConfig.guardianFloorLimitsMinutes
        val snapshotSchedules = if (input.isLocalMode && policy.isSupervised) {
            policy.guardianPolicySnapshot
                ?.let { DevicePolicyBundle.fromJsonOrNull(it)?.appScheduleConfig?.normalized()?.appSchedules }
                ?: emptyMap()
        } else {
            emptyMap()
        }
        val lockedSchedulesMap = policy.appScheduleConfig.guardianLockedSchedules
        val isTimerLockedByGuardian = input.isLocalMode && policy.isSupervised && !policy.selfControlAppsAllowed
        val waqfaTargets = input.draftWaqfaTargets
            ?: if (policy.waqfaConfig.isEnabled) policy.waqfaConfig.targetPackages else emptySet()
        val hiddenBrowserTargets = input.draftHiddenBrowserTargets
            ?: if (policy.hiddenBrowserShieldConfig.isEnabled) policy.hiddenBrowserShieldConfig.appRules.keys else emptySet()
        val pageShieldConfig = policy.pageShieldConfig
        val pageShieldEnabled = pageShieldConfig.isEnabled

        var frozenNowCount = 0
        var dailyTimerCount = 0
        var scheduledCount = 0
        var frozen247Count = 0
        var protectedShieldsCount = 0
        var curfewAllowedCount = 0
        var newPendingCount = 0

        val result = ArrayList<ManagedAppOverview>(input.apps.size)
        for (app in input.apps) {
            val pkg = app.packageName
            val isFrozen247 = pkg in input.draftBlacklist
            val (activeOwners, freezeUntil) = resolveFreezeLeases(app, input)
            val isPhysicallySuspended = app.isSuspended || activeOwners.isNotEmpty()
            val isPending = pkg in input.localPendingApprovalPkgs
            val isRejected = pkg in input.localRejectedApprovalPkgs

            val limitMinutes = input.draftDailyLimitsMinutes[pkg]?.takeIf { it > 0 }
            val floorLimit = if (input.isLocalMode && policy.isSupervised) {
                listOfNotNull(snapshotLimits[pkg], floorLimitsMap[pkg]).minOrNull()
            } else {
                null
            }
            val usedSeconds = resolveUsedSeconds(app, input)
            val remainingSeconds = limitMinutes?.let { maxOf(0, it * 60 - usedSeconds) }
            val isTimerExhausted = limitMinutes != null && remainingSeconds == 0

            val activeReason = resolveActiveReason(
                pkg = pkg,
                isPhysicallySuspended = isPhysicallySuspended,
                isFrozen247 = isFrozen247,
                activeOwners = activeOwners,
                isApprovalPending = isPending,
                isApprovalRejected = isRejected,
                isCurfewActiveNow = input.isCurfewActiveNow,
                curfewTargets = input.curfewTargetPkgs,
                draftCurfewWhitelist = input.draftCurfewWhitelist
            )

            val canQuickUnsuspend = isPhysicallySuspended &&
                !isFrozen247 &&
                !AppPolicyRegistry.isPermanentlyBlacklisted(pkg) &&
                activeOwners.isEmpty() &&
                !isTimerExhausted &&
                (!isRejected || !input.isLocalMode || !policy.isSupervised ||
                    (policy.isSelfControlAllowed && policy.selfControlAppsAllowed))

            val isAiConfigured = !AiExemptionRegistry.isExempt(pkg) &&
                !BankingAppRegistry.isAllowed(pkg) &&
                (pkg in input.draftCustomAiScan || AiExemptionRegistry.isTarget(pkg)) &&
                pkg !in input.draftExcludedAiScan
            val isAiActive = policy.isScreenAiEnabledGlobally && isAiConfigured
            val isWaqfaTargeted = pkg in waqfaTargets
            val canonicalPkg = com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry.canonicalPackageName(pkg)
            val enabledPageIds: Set<String> = if (input.draftPageShieldPages != null) {
                input.draftPageShieldPages[canonicalPkg].orEmpty()
            } else if (pageShieldEnabled) {
                pageShieldConfig.policyForPackage(pkg)?.enabledPageIds.orEmpty()
            } else {
                emptySet()
            }
            val isHiddenBrowserTargeted = pkg in hiddenBrowserTargets
            val isCurfewAllowed = !isFrozen247 && pkg in input.draftCurfewWhitelist
            val isCurfewVpnBypassed = isCurfewAllowed && pkg in input.draftCurfewVpnBypass
            val isProtected = pkg in input.draftProtectedApps
            val isWordFrozen = FreezeLeaseStore.SHIELD_WORD_SHIELD in activeOwners
            val isHiddenBrowserFrozen = FreezeLeaseStore.SHIELD_HIDDEN_BROWSER in activeOwners
            val appScheduleWindows = input.draftAppSchedules[pkg].orEmpty().filter { it.isEnabled && it.isValid() }
            val guardianLockedWindows = if (input.isLocalMode && policy.isSupervised) {
                (snapshotSchedules[pkg].orEmpty() + lockedSchedulesMap[pkg].orEmpty())
                    .filter { it.isEnabled && it.isValid() }
                    .distinct()
            } else {
                emptyList()
            }

            val overview = ManagedAppOverview(
                packageName = pkg,
                appName = app.appName.ifBlank { pkg },
                isSystem = app.isSystem,
                isHighRisk = AppPolicyRegistry.isHighRisk(pkg),
                isPhysicallySuspended = isPhysicallySuspended,
                isFrozen247 = isFrozen247,
                activeFreezeOwners = activeOwners,
                activeFreezeReason = activeReason,
                freezeUntilEpochMs = freezeUntil,
                canQuickUnsuspend = canQuickUnsuspend,
                dailyLimitMinutes = limitMinutes,
                guardianFloorLimitMinutes = floorLimit,
                isDailyLimitLockedByGuardian = isTimerLockedByGuardian,
                dailyUsedSeconds = usedSeconds,
                dailyRemainingSeconds = remainingSeconds,
                isDailyTimerExhausted = isTimerExhausted,
                isCurfewWhitelisted = isCurfewAllowed,
                isCurfewVpnBypassed = isCurfewVpnBypassed,
                isProtected = isProtected,
                isAiScanConfigured = isAiConfigured,
                isAiScanActive = isAiActive,
                isWaqfaTargeted = isWaqfaTargeted,
                hasPageShieldRules = enabledPageIds.isNotEmpty(),
                pageShieldEnabledCount = enabledPageIds.size,
                isWordShieldFrozen = isWordFrozen,
                isHiddenBrowserFrozen = isHiddenBrowserFrozen,
                isHiddenBrowserTargeted = isHiddenBrowserTargeted,
                enabledPageShieldIds = enabledPageIds,
                isApprovalPending = isPending,
                isApprovalRejected = isRejected,
                scheduleWindows = appScheduleWindows,
                guardianLockedScheduleWindows = guardianLockedWindows,
                isScheduleLockedByGuardian = isTimerLockedByGuardian,
                isHiddenAsFreezeFallback = app.isHiddenFallback
            )
            result.add(overview)

            if (overview.isFrozenNow) frozenNowCount++
            if (overview.dailyLimitMinutes != null) dailyTimerCount++
            if (overview.hasActiveSchedule) scheduledCount++
            if (overview.isFrozen247) frozen247Count++
            if (overview.hasAnyShieldProtection) protectedShieldsCount++
            if (overview.isCurfewWhitelisted) curfewAllowedCount++
            if (overview.isApprovalPending || overview.isApprovalRejected) newPendingCount++
        }

        val counts = ManagedAppCounts(
            all = result.size,
            frozenNow = frozenNowCount,
            dailyTimer = dailyTimerCount,
            scheduled = scheduledCount,
            frozen247 = frozen247Count,
            protectedShields = protectedShieldsCount,
            curfewAllowed = curfewAllowedCount,
            newPending = newPendingCount
        )
        return result to counts
    }

    private fun resolveFreezeLeases(
        app: InstalledAppDto,
        input: ManagedAppAggregationInput
    ): Pair<List<String>, Long?> {
        if (input.isLocalMode) {
            val leases = input.localActiveLeasesByPkg[app.packageName]
                .orEmpty()
                .filter { !it.isExpired(input.nowEpochMs) }
            if (leases.isEmpty()) return emptyList<String>() to null
            val owners = leases.map { it.ownerShieldId }.distinct()
            val endMs = leases.maxOfOrNull { it.freezeEndEpochMs }
            return owners to endMs
        }
        val owners = app.activeFreezeOwners.filter { it.isNotBlank() }.distinct()
        return owners to app.freezeUntilEpochMs
    }

    private fun resolveUsedSeconds(
        app: InstalledAppDto,
        input: ManagedAppAggregationInput
    ): Int {
        if (input.isLocalMode) {
            val localMs = input.localTodayUsageMillisByPkg[app.packageName]
            if (localMs != null) {
                return (localMs / 1000L).toInt().coerceAtLeast(0)
            }
        }
        val todayKey = input.todayDateKey
        val dayMatches = todayKey == null || app.dailyUsageDayKey == null || app.dailyUsageDayKey == todayKey
        return if (dayMatches) app.dailyUsedSecondsToday.coerceAtLeast(0) else 0
    }

    private fun resolveActiveReason(
        pkg: String,
        isPhysicallySuspended: Boolean,
        isFrozen247: Boolean,
        activeOwners: List<String>,
        isApprovalPending: Boolean,
        isApprovalRejected: Boolean,
        isCurfewActiveNow: Boolean,
        curfewTargets: Set<String>,
        draftCurfewWhitelist: Set<String>
    ): ActiveFreezeReason? {
        if (!isPhysicallySuspended && !isFrozen247 && activeOwners.isEmpty() && !isApprovalRejected) {
            return null
        }
        return when {
            isFrozen247 || AppPolicyRegistry.isPermanentlyBlacklisted(pkg) -> ActiveFreezeReason.BLACKLIST_247
            FreezeLeaseStore.SHIELD_APP_TIMER in activeOwners -> ActiveFreezeReason.APP_TIMER
            FreezeLeaseStore.SHIELD_SESSION_LIMIT in activeOwners -> ActiveFreezeReason.SESSION_LIMIT
            FreezeLeaseStore.SHIELD_APP_SCHEDULE in activeOwners -> ActiveFreezeReason.APP_SCHEDULE
            FreezeLeaseStore.SHIELD_WAQFA in activeOwners -> ActiveFreezeReason.WAQFA
            FreezeLeaseStore.SHIELD_PAGE_SHIELD in activeOwners -> ActiveFreezeReason.PAGE_SHIELD
            FreezeLeaseStore.SHIELD_WORD_SHIELD in activeOwners -> ActiveFreezeReason.WORD_SHIELD
            FreezeLeaseStore.SHIELD_HIDDEN_BROWSER in activeOwners -> ActiveFreezeReason.HIDDEN_BROWSER_SHIELD
            isApprovalPending || isApprovalRejected -> ActiveFreezeReason.APPROVAL_LOCK
            isCurfewActiveNow && pkg in curfewTargets && pkg !in draftCurfewWhitelist -> ActiveFreezeReason.CURFEW
            else -> ActiveFreezeReason.UNKNOWN_EXTERNAL
        }
    }
}
