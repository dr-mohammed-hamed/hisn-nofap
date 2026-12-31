package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.ui.common.HisnFeedback

/**
 * Pre-formatted, concise live status subtitles for the Guardian Control Hub tiles.
 * Computed off the main thread inside [GuardianControlViewModel].
 */
data class GuardianHubSummaries(
    val webFilterSummary: String = "",
    val appManagerSummary: String = "",
    val fortressesSummary: String = "",
    val curfewSummary: String = "",
    val waqfaSummary: String = "",
    val aiShieldSummary: String = "",
    val pageShieldSummary: String = "",
    val wordShieldSummary: String = "",
    val otherSettingsSummary: String = "",
    val selfControlPermissionsSummary: String = ""
)

/**
 * Immutable UI State representing the state of the Guardian Control panel.
 */
data class GuardianControlUiState(
    val wardId: String = "",
    val wardName: String = "",
    val wardPairingCode: String? = null,
    val hasPendingLocalTeardown: Boolean = false,
    val isLoading: Boolean = true,
    val isSaving: Boolean = false,
    val isOffline: Boolean = false,
    val isPolicyFromCache: Boolean = false,
    val hasPendingRemoteWrites: Boolean = false,
    val lastServerSyncWallMs: Long = 0L,
    val isAccessDenied: Boolean = false,
    val currentPolicy: DevicePolicyBundle = DevicePolicyBundle.defaultPolicy(),
    val initialPolicySnapshot: DevicePolicyBundle? = null,
    val selectedStartHour: Int = CurfewConfig.START_HOUR,
    val selectedStartMinute: Int = CurfewConfig.START_MINUTE,
    val selectedEndHour: Int = CurfewConfig.END_HOUR,
    val selectedEndMinute: Int = CurfewConfig.END_MINUTE,
    val selectedWeekendStartHour: Int = CurfewConfig.START_HOUR,
    val selectedWeekendStartMinute: Int = CurfewConfig.START_MINUTE,
    val selectedWeekendEndHour: Int = CurfewConfig.END_HOUR,
    val selectedWeekendEndMinute: Int = CurfewConfig.END_MINUTE,
    val selectedTimeZoneId: String = CurfewConfig.getDefaultFallbackTimeZone(),
    val isCurfewEnabled: Boolean = false,
    val isWeekendCurfewEnabled: Boolean = false,
    val isSelfControlAllowed: Boolean = true,
    val isVpnBlackholeEnabled: Boolean = CurfewConfig.DEFAULT_VPN_BLACKHOLE_ENABLED,
    val isIncognitoBlocked: Boolean = true,
    val lockNewInstallsUntilApproved: Boolean = false,
    val newInstallFreezeConfig: com.drmohammed.antiporn.core.model.NewInstallFreezeConfig =
        com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(),
    val isDateTimeLocked: Boolean = false,
    val isYouTubeRestrictedModeEnabled: Boolean = false,
    val isForceGoogleSearchEnabled: Boolean = true,
    val isTelegramWebBlocked: Boolean = false,
    val isScreenAiEnabledGlobally: Boolean = false,
    val dnsHost: String = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST,
    val version: Long = 0L,
    val acknowledgedVersion: Long = 0L,
    val lastAcknowledgedAt: Long = 0L,
    val lastHeartbeat: Long = 0L,
    val wardHasAccessibilityService: Boolean? = null,
    val wardHasUsageStats: Boolean? = null,
    val wardCanWriteSecureSettings: Boolean? = null,
    val wardCapabilitiesUpdatedAt: Long = 0L,
    val wardA11yTamperAt: Long = 0L,
    val wardSdkInt: Int? = null,
    val wardActiveFortressId: String? = null,
    val wardActiveFortressName: String? = null,
    val wardActiveFortressIsEmergency: Boolean = false,
    val wardActiveFortressEndsAtWall: Long = 0L,
    val wardIsCurfewActiveNow: Boolean = false,
    val wardActiveModesUpdatedAt: Long = 0L,
    val isWardPlusBadgeVisible: Boolean = false,
    val hubSummaries: GuardianHubSummaries = GuardianHubSummaries(),
    val selfControlDiffLines: List<String> = emptyList(),
    val pendingApprovalsCount: Int = 0,
    val hasApprovalsCountError: Boolean = false,
    val errorMessage: String? = null
) {
    val hasUnsavedChanges: Boolean
        get() {
            val initial = initialPolicySnapshot ?: return false
            return selectedStartHour != initial.curfewStartHour ||
                    selectedStartMinute != initial.curfewStartMinute ||
                    selectedEndHour != initial.curfewEndHour ||
                    selectedEndMinute != initial.curfewEndMinute ||
                    selectedWeekendStartHour != initial.weekendCurfewStartHour ||
                    selectedWeekendStartMinute != initial.weekendCurfewStartMinute ||
                    selectedWeekendEndHour != initial.weekendCurfewEndHour ||
                    selectedWeekendEndMinute != initial.weekendCurfewEndMinute ||
                    selectedTimeZoneId != initial.timeZoneId ||
                    isCurfewEnabled != initial.isCurfewEnabled ||
                    isWeekendCurfewEnabled != initial.isWeekendCurfewEnabled ||
                    isSelfControlAllowed != initial.isSelfControlAllowed ||
                    isVpnBlackholeEnabled != initial.isVpnBlackholeEnabled ||
                    isIncognitoBlocked != initial.isIncognitoBlocked ||
                    lockNewInstallsUntilApproved != initial.lockNewInstallsUntilApproved ||
                    newInstallFreezeConfig.normalized() != initial.effectiveNewInstallFreezeConfig() ||
                    isDateTimeLocked != initial.isDateTimeLocked ||
                    isYouTubeRestrictedModeEnabled != initial.isYouTubeRestrictedModeEnabled ||
                    isForceGoogleSearchEnabled != initial.isForceGoogleSearchEnabled ||
                    isTelegramWebBlocked != initial.isTelegramWebBlocked ||
                    isScreenAiEnabledGlobally != initial.isScreenAiEnabledGlobally ||
                    dnsHost.trim() != initial.dnsHost.trim() ||
                    currentPolicy.customBlockedUrls != initial.customBlockedUrls ||
                    currentPolicy.customAllowedUrls != initial.customAllowedUrls ||
                    currentPolicy.browserFilterMode != initial.browserFilterMode ||
                    currentPolicy.isFullSystemFilteringEnabled != initial.isFullSystemFilteringEnabled ||
                    currentPolicy.isAdBlockingEnabled != initial.isAdBlockingEnabled ||
                    currentPolicy.isLocalVpnFallbackEnabled != initial.isLocalVpnFallbackEnabled ||
                    currentPolicy.waqfaConfig != initial.waqfaConfig ||
                    currentPolicy.customAiScanPackages != initial.customAiScanPackages
        }
}

/**
 * Single-shot UI events emitted from GuardianControlViewModel.
 */
sealed interface GuardianControlEvent {
    data class ShowFeedbackRes(
        val resId: Int,
        val severity: HisnFeedback.Severity = HisnFeedback.Severity.INFO
    ) : GuardianControlEvent

    data class ShowActionFeedbackRes(
        val resId: Int,
        val actionResId: Int,
        val severity: HisnFeedback.Severity = HisnFeedback.Severity.WARNING
    ) : GuardianControlEvent

    data class ShowFeedbackString(
        val message: String,
        val severity: HisnFeedback.Severity = HisnFeedback.Severity.INFO
    ) : GuardianControlEvent

    data object WardTeardownCompleted : GuardianControlEvent
    data object SupervisionEnded : GuardianControlEvent
    data class RevokeUnverifiedPermissionDenied(
        val wardId: String,
        val wardName: String
    ) : GuardianControlEvent
    data object RemovedFromListOnly : GuardianControlEvent
}
