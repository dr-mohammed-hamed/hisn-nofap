package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.core.model.AppScheduleWindow

/**
 * Pure immutable snapshot of all remote-editable fields belonging to a single package
 * in [RemoteAppManagerUiState], used to isolate `AppControlBottomSheet` edits and
 * restore ONLY that package on discard without disturbing other packages' draft edits.
 */
data class AppControlPackageSnapshot(
    val packageName: String,
    val isBlacklisted: Boolean,
    val isCurfewWhitelisted: Boolean,
    val isCurfewVpnBypass: Boolean,
    val isProtected: Boolean,
    val isCustomAiScan: Boolean,
    val isExcludedAiScan: Boolean,
    val dailyLimitMinutes: Int?,
    val maxSessionMinutes: Int?,
    val sessionCooldownMinutes: Int,
    val schedules: List<AppScheduleWindow>,
    val isWaqfaTarget: Boolean,
    val pageShieldPages: Set<String>,
    val isHiddenBrowserTarget: Boolean,
    val guardianLockedTargetsSlice: Map<String, String>
) {
    fun hasChanges(state: RemoteAppManagerUiState): Boolean =
        this != capture(state, packageName)

    fun restoreInto(state: RemoteAppManagerUiState): RemoteAppManagerUiState {
        val pkg = packageName
        val prefix = guardianTargetPrefix(pkg)
        val updatedBlacklist = state.customBlacklist.withMembership(pkg, isBlacklisted)
        val updatedCurfewWhitelist = state.customCurfewWhitelist.withMembership(pkg, isCurfewWhitelisted)
        val updatedCurfewVpnBypass = state.curfewVpnBypass.withMembership(pkg, isCurfewVpnBypass)
        val updatedProtectedApps = state.protectedApps.withMembership(pkg, isProtected)
        val updatedCustomAi = state.customAiScanPackages.withMembership(pkg, isCustomAiScan)
        val updatedExcludedAi = state.excludedAiScanPackages.withMembership(pkg, isExcludedAiScan)
        val updatedDailyLimits = state.appTimersMinutes.toMutableMap().apply {
            if (dailyLimitMinutes == null) remove(pkg) else put(pkg, dailyLimitMinutes)
        }
        val updatedSessionLimits = state.maxSessionMinutes.toMutableMap().apply {
            if (maxSessionMinutes == null) remove(pkg) else put(pkg, maxSessionMinutes)
        }
        val updatedSchedules = state.appSchedules.toMutableMap().apply {
            if (schedules.isEmpty()) remove(pkg) else put(pkg, schedules.toList())
        }
        val updatedWaqfaTargets = state.waqfaTargetPackages.withMembership(pkg, isWaqfaTarget)
        val updatedPageShieldPages = state.pageShieldEnabledPages.toMutableMap().apply {
            if (pageShieldPages.isEmpty()) remove(pkg) else put(pkg, pageShieldPages.toSet())
        }
        val updatedHiddenBrowser = state.hiddenBrowserPackages.withMembership(pkg, isHiddenBrowserTarget)
        val updatedGuardianLocks = state.guardianLockedTargets
            .filterKeys { !it.startsWith(prefix) }
            .toMutableMap()
            .apply { putAll(guardianLockedTargetsSlice) }

        return state.copy(
            customBlacklist = updatedBlacklist,
            customCurfewWhitelist = updatedCurfewWhitelist,
            curfewVpnBypass = updatedCurfewVpnBypass,
            protectedApps = updatedProtectedApps,
            customAiScanPackages = updatedCustomAi,
            excludedAiScanPackages = updatedExcludedAi,
            appTimersMinutes = updatedDailyLimits,
            maxSessionMinutes = updatedSessionLimits,
            sessionCooldownMinutes = sessionCooldownMinutes,
            appSchedules = updatedSchedules,
            waqfaTargetPackages = updatedWaqfaTargets,
            pageShieldEnabledPages = updatedPageShieldPages,
            hiddenBrowserPackages = updatedHiddenBrowser,
            guardianLockedTargets = updatedGuardianLocks
        )
    }

    companion object {
        fun guardianTargetPrefix(packageName: String): String = "opt:app:$packageName:"

        fun capture(state: RemoteAppManagerUiState, packageName: String): AppControlPackageSnapshot {
            val prefix = guardianTargetPrefix(packageName)
            return AppControlPackageSnapshot(
                packageName = packageName,
                isBlacklisted = packageName in state.customBlacklist,
                isCurfewWhitelisted = packageName in state.customCurfewWhitelist,
                isCurfewVpnBypass = packageName in state.curfewVpnBypass,
                isProtected = packageName in state.protectedApps,
                isCustomAiScan = packageName in state.customAiScanPackages,
                isExcludedAiScan = packageName in state.excludedAiScanPackages,
                dailyLimitMinutes = state.appTimersMinutes[packageName],
                maxSessionMinutes = state.maxSessionMinutes[packageName],
                sessionCooldownMinutes = state.sessionCooldownMinutes,
                schedules = state.appSchedules[packageName]?.toList().orEmpty(),
                isWaqfaTarget = packageName in state.waqfaTargetPackages,
                pageShieldPages = state.pageShieldEnabledPages[packageName]?.toSet().orEmpty(),
                isHiddenBrowserTarget = packageName in state.hiddenBrowserPackages,
                guardianLockedTargetsSlice = state.guardianLockedTargets.filterKeys { it.startsWith(prefix) }
            )
        }

        private fun Set<String>.withMembership(item: String, present: Boolean): Set<String> =
            if (present) this + item else this - item
    }
}
