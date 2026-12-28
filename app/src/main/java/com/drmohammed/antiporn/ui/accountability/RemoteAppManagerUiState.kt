package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.appmanager.domain.ManagedAppCounts
import com.drmohammed.antiporn.appmanager.domain.ManagedAppFilter
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.model.InstalledAppDto

/**
 * Immutable UI state for [RemoteAppManagerActivity] and [AppControlBottomSheet].
 */
data class RemoteAppManagerUiState(
    val isLocalMode: Boolean = false,
    val wardId: String = "",
    val wardName: String = "",
    val isLoading: Boolean = true,
    val isPolicyLoadFailed: Boolean = false,
    val isSaving: Boolean = false,
    val isRepairing: Boolean = false,
    val errorMessage: String? = null,
    val searchQuery: String = "",
    val selectedFilter: ManagedAppFilter = ManagedAppFilter.ALL,
    val filterCounts: ManagedAppCounts = ManagedAppCounts(),
    val currentPolicy: DevicePolicyBundle = DevicePolicyBundle.defaultPolicy(),
    val isScreenAiEnabledGlobally: Boolean = false,
    val isScreenAiServiceRunning: Boolean = false,
    val allApps: List<InstalledAppDto> = emptyList(),
    val displayedApps: List<InstalledAppDto> = emptyList(),
    val allOverviews: List<ManagedAppOverview> = emptyList(),
    val displayedOverviews: List<ManagedAppOverview> = emptyList(),
    val customBlacklist: Set<String> = emptySet(),
    val customCurfewWhitelist: Set<String> = emptySet(),
    val customAiScanPackages: Set<String> = emptySet(),
    val excludedAiScanPackages: Set<String> = emptySet(),
    val curfewVpnBypass: Set<String> = emptySet(),
    val protectedApps: Set<String> = emptySet(),
    val lockNewInstallsUntilApproved: Boolean = false,
    val newInstallFreezeConfig: com.drmohammed.antiporn.core.model.NewInstallFreezeConfig =
        com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(),
    val appTimersMinutes: Map<String, Int> = emptyMap(),
    val maxSessionMinutes: Map<String, Int> = emptyMap(),
    val sessionCooldownMinutes: Int = com.drmohammed.antiporn.core.model.AppTimerConfig.DEFAULT_SESSION_COOLDOWN_MINUTES,
    val appSchedules: Map<String, List<com.drmohammed.antiporn.core.model.AppScheduleWindow>> = emptyMap(),
    val waqfaTargetPackages: Set<String> = emptySet(),
    val pageShieldEnabledPages: Map<String, Set<String>> = emptyMap(),
    val hiddenBrowserPackages: Set<String> = emptySet(),
    val guardianLockedTargets: Map<String, String> = emptyMap(),
    val initialBlacklist: Set<String> = emptySet(),
    val initialCurfewWhitelist: Set<String> = emptySet(),
    val initialAiScanPackages: Set<String> = emptySet(),
    val initialExcludedAiScanPackages: Set<String> = emptySet(),
    val initialCurfewVpnBypass: Set<String> = emptySet(),
    val initialProtectedApps: Set<String> = emptySet(),
    val initialLockNewInstalls: Boolean = false,
    val initialNewInstallFreezeConfig: com.drmohammed.antiporn.core.model.NewInstallFreezeConfig =
        com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(),
    val initialAppTimersMinutes: Map<String, Int> = emptyMap(),
    val initialMaxSessionMinutes: Map<String, Int> = emptyMap(),
    val initialSessionCooldownMinutes: Int = com.drmohammed.antiporn.core.model.AppTimerConfig.DEFAULT_SESSION_COOLDOWN_MINUTES,
    val initialAppSchedules: Map<String, List<com.drmohammed.antiporn.core.model.AppScheduleWindow>> = emptyMap(),
    val initialWaqfaTargetPackages: Set<String> = emptySet(),
    val initialPageShieldEnabledPages: Map<String, Set<String>> = emptyMap(),
    val initialHiddenBrowserPackages: Set<String> = emptySet(),
    val initialGuardianLockedTargets: Map<String, String> = emptyMap(),
    val localActiveLeasesByPkg: Map<String, List<FreezeLeaseStore.FreezeLease>> = emptyMap(),
    val localTodayUsageMillisByPkg: Map<String, Long> = emptyMap(),
    val todayDateKey: String? = null,
    val localPendingApprovalPkgs: Set<String> = emptySet(),
    val localRejectedApprovalPkgs: Set<String> = emptySet(),
    val isCurfewActiveNow: Boolean = false,
    val curfewTargetPkgs: Set<String> = emptySet()
) {
    val hasUnsavedChanges: Boolean
        get() = customBlacklist != initialBlacklist ||
            customCurfewWhitelist != initialCurfewWhitelist ||
            customAiScanPackages != initialAiScanPackages ||
            excludedAiScanPackages != initialExcludedAiScanPackages ||
            curfewVpnBypass != initialCurfewVpnBypass ||
            protectedApps != initialProtectedApps ||
            newInstallFreezeConfig.normalized() != initialNewInstallFreezeConfig.normalized() ||
            appTimersMinutes != initialAppTimersMinutes ||
            maxSessionMinutes != initialMaxSessionMinutes ||
            sessionCooldownMinutes != initialSessionCooldownMinutes ||
            appSchedules != initialAppSchedules ||
            waqfaTargetPackages != initialWaqfaTargetPackages ||
            pageShieldEnabledPages != initialPageShieldEnabledPages ||
            hiddenBrowserPackages != initialHiddenBrowserPackages ||
            (!isLocalMode && guardianLockedTargets != initialGuardianLockedTargets)

    val isSaveEnabled: Boolean
        get() = hasUnsavedChanges && !isSaving && !isLoading && !isRepairing && (isLocalMode || !isPolicyLoadFailed)

    val isEmptyState: Boolean
        get() = displayedOverviews.isEmpty() && !isLoading
}

/**
 * Outcome status for local instant-save mutations inside AppControlBottomSheet / App Manager.
 */
enum class LocalInstantSaveStatus {
    SAVED,
    NO_OP,
    REJECTED_WITH_MESSAGE,
    FAILED_PERSIST
}

data class LocalInstantSaveOutcome(
    val status: LocalInstantSaveStatus,
    val messageResId: Int? = null,
    val errorResId: Int? = null,
    val errorMessage: String? = null
)

/**
 * One-shot UI events emitted by [RemoteAppManagerViewModel].
 */
sealed class RemoteAppManagerEvent {
    data class ShowToastRes(
        val resId: Int,
        val isLong: Boolean = false,
        val allowOfflineFallback: Boolean = true
    ) : RemoteAppManagerEvent()
    data class ShowToastString(val message: String, val isLong: Boolean = false) : RemoteAppManagerEvent()
    data class ShowPluralToastRes(val pluralResId: Int, val quantity: Int, val isLong: Boolean = false) : RemoteAppManagerEvent()
    data class InstantSaveResult(val success: Boolean, val errorResId: Int? = null) : RemoteAppManagerEvent()
    data class PromptFreezeInstalledMatches(
        val matches: List<com.drmohammed.antiporn.core.policy.MatchedInstalledApp>
    ) : RemoteAppManagerEvent()
    object SaveSuccess : RemoteAppManagerEvent()
}
