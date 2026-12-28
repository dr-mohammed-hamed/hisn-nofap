package com.drmohammed.antiporn.data.repository

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry

/**
 * Computes supervisory policy diffs between incoming cloud snapshots and the local policy bundle.
 */
internal object PolicySupervisoryDiffHelper {

    fun hasLocalAheadSelfControlEdits(
        candidateCloudPolicy: DevicePolicyBundle,
        cur: DevicePolicyBundle,
        isFromGuardian: Boolean
    ): Boolean = isFromGuardian &&
        candidateCloudPolicy.version <= cur.version &&
        candidateCloudPolicy.remoteSelfControlResetRequestedAt == cur.remoteSelfControlResetRequestedAt &&
        cur.isSelfControlAllowed &&
        ((cur.selfControlCurfewAllowed &&
            (cur.customCurfewWhitelistPackages != candidateCloudPolicy.customCurfewWhitelistPackages ||
                cur.curfewVpnBypassPackages != candidateCloudPolicy.curfewVpnBypassPackages ||
                cur.curfewAppMode != candidateCloudPolicy.curfewAppMode ||
                cur.customCurfewBlacklistPackages != candidateCloudPolicy.customCurfewBlacklistPackages)) ||
            (cur.selfControlFortressesAllowed &&
                candidateCloudPolicy.fortressesConfig.getCustomFortresses().isEmpty() &&
                cur.fortressesConfig.getCustomFortresses().isNotEmpty()) ||
            (cur.selfControlAppsAllowed &&
                (cur.appTimerConfig != candidateCloudPolicy.appTimerConfig ||
                    cur.appScheduleConfig != candidateCloudPolicy.appScheduleConfig)) ||
            (cur.isSelfControlAllowed &&
                candidateCloudPolicy.isSelfControlAllowed &&
                candidateCloudPolicy.updatedAt <= cur.updatedAt &&
                (cur.lastSelfModifiedAt == null || cur.lastSelfModifiedAt >= candidateCloudPolicy.updatedAt) &&
                (cur.screenAiProtectionLevel != candidateCloudPolicy.screenAiProtectionLevel ||
                    cur.screenAiSensitivity != candidateCloudPolicy.screenAiSensitivity)))

    fun hasSupervisoryDiff(
        cloudPolicy: DevicePolicyBundle,
        current: DevicePolicyBundle,
        migratedExemptPackages: Set<String> = emptySet()
    ): Boolean {
        return cloudPolicy.isSelfControlAllowed != current.isSelfControlAllowed ||
            cloudPolicy.selfControlCurfewAllowed != current.selfControlCurfewAllowed ||
            cloudPolicy.selfControlWebAllowed != current.selfControlWebAllowed ||
            cloudPolicy.selfControlAppsAllowed != current.selfControlAppsAllowed ||
            cloudPolicy.selfControlWaqfaAllowed != current.selfControlWaqfaAllowed ||
            cloudPolicy.selfControlNewAppsAllowed != current.selfControlNewAppsAllowed ||
            cloudPolicy.isCurfewEnabled != current.isCurfewEnabled ||
            cloudPolicy.curfewStartHour != current.curfewStartHour ||
            cloudPolicy.curfewStartMinute != current.curfewStartMinute ||
            cloudPolicy.curfewEndHour != current.curfewEndHour ||
            cloudPolicy.curfewEndMinute != current.curfewEndMinute ||
            cloudPolicy.isWeekendCurfewEnabled != current.isWeekendCurfewEnabled ||
            cloudPolicy.weekendCurfewStartHour != current.weekendCurfewStartHour ||
            cloudPolicy.weekendCurfewStartMinute != current.weekendCurfewStartMinute ||
            cloudPolicy.weekendCurfewEndHour != current.weekendCurfewEndHour ||
            cloudPolicy.weekendCurfewEndMinute != current.weekendCurfewEndMinute ||
            cloudPolicy.isVpnBlackholeEnabled != current.isVpnBlackholeEnabled ||
            cloudPolicy.isIncognitoBlocked != current.isIncognitoBlocked ||
            cloudPolicy.effectiveNewInstallFreezeConfig() != current.effectiveNewInstallFreezeConfig() ||
            cloudPolicy.isScreenAiEnabledGlobally != current.isScreenAiEnabledGlobally ||
            isAiTuningSupervisoryDiff(cloudPolicy, current) ||
            cloudPolicy.customBlacklistPackages != current.customBlacklistPackages ||
            isCurfewListSupervisoryDiff(cloudPolicy, current, migratedExemptPackages) ||
            cloudPolicy.customAiScanPackages != current.customAiScanPackages ||
            cloudPolicy.excludedAiScanPackages != current.excludedAiScanPackages ||
            cloudPolicy.protectedAppPackages != current.protectedAppPackages ||
            cloudPolicy.isDateTimeLocked != current.isDateTimeLocked ||
            cloudPolicy.isClearAppDataAllowed != current.isClearAppDataAllowed ||
            cloudPolicy.isDualAppsAllowed != current.isDualAppsAllowed ||
            cloudPolicy.isGalaxyStoreVisible != current.isGalaxyStoreVisible ||
            cloudPolicy.isBackgroundKeepAliveEnabled != current.isBackgroundKeepAliveEnabled ||
            cloudPolicy.isRecentsLockGuardEnabled != current.isRecentsLockGuardEnabled ||
            cloudPolicy.isTetheringBlocked != current.isTetheringBlocked ||
            cloudPolicy.timeZoneId != current.timeZoneId ||
            cloudPolicy.dnsHost != current.dnsHost ||
            cloudPolicy.browserFilterMode != current.browserFilterMode ||
            cloudPolicy.isFullSystemFilteringEnabled != current.isFullSystemFilteringEnabled ||
            cloudPolicy.isYouTubeRestrictedModeEnabled != current.isYouTubeRestrictedModeEnabled ||
            cloudPolicy.isForceGoogleSearchEnabled != current.isForceGoogleSearchEnabled ||
            cloudPolicy.isAdBlockingEnabled != current.isAdBlockingEnabled ||
            cloudPolicy.isLocalVpnFallbackEnabled != current.isLocalVpnFallbackEnabled ||
            cloudPolicy.isTelegramWebBlocked != current.isTelegramWebBlocked ||
            cloudPolicy.isBlockExternalVpnEnabled != current.isBlockExternalVpnEnabled ||
            cloudPolicy.customBlockedUrls != current.customBlockedUrls ||
            cloudPolicy.customAllowedUrls != current.customAllowedUrls ||
            cloudPolicy.guardianUid != current.guardianUid ||
            cloudPolicy.waqfaConfig != current.waqfaConfig ||
            cloudPolicy.pageShieldConfig != current.pageShieldConfig ||
            cloudPolicy.selfControlPageShieldAllowed != current.selfControlPageShieldAllowed ||
            cloudPolicy.wordShieldConfig != current.wordShieldConfig ||
            cloudPolicy.selfControlWordShieldAllowed != current.selfControlWordShieldAllowed ||
            cloudPolicy.hiddenBrowserShieldConfig != current.hiddenBrowserShieldConfig ||
            cloudPolicy.unmanagedBrowserGuardConfig != current.unmanagedBrowserGuardConfig ||
            cloudPolicy.selfControlHiddenBrowserAllowed != current.selfControlHiddenBrowserAllowed ||
            isAppTimerSupervisoryDiff(cloudPolicy, current) ||
            isAppScheduleSupervisoryDiff(cloudPolicy, current) ||
            cloudPolicy.selfControlFortressesAllowed != current.selfControlFortressesAllowed ||
            cloudPolicy.selfControlFortressUnlockAllowed != current.selfControlFortressUnlockAllowed ||
            cloudPolicy.selfControlOtherSettingsAllowed != current.selfControlOtherSettingsAllowed ||
            cloudPolicy.selfControlLockSettingsAllowed != current.selfControlLockSettingsAllowed ||
            isFortressSupervisoryDiff(cloudPolicy, current) ||
            cloudPolicy.remoteModeUnlockTarget != current.remoteModeUnlockTarget ||
            cloudPolicy.remoteModeUnlockRequestedAt != current.remoteModeUnlockRequestedAt ||
            cloudPolicy.remoteSelfControlResetRequestedAt != current.remoteSelfControlResetRequestedAt ||
            cloudPolicy.remoteSelfControlResetTarget != current.remoteSelfControlResetTarget ||
            cloudPolicy.remoteTeardownRequestedAt != current.remoteTeardownRequestedAt ||
            cloudPolicy.guardianLockedTargets != current.guardianLockedTargets
    }

    fun isAiTuningSupervisoryDiff(
        cloudPolicy: DevicePolicyBundle,
        current: DevicePolicyBundle
    ): Boolean {
        if (cloudPolicy.screenAiProtectionLevel == current.screenAiProtectionLevel &&
            cloudPolicy.screenAiSensitivity == current.screenAiSensitivity
        ) return false
        val isNotReset = cloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
        val wardAiEditNotOlderThanCloud =
            cloudPolicy.updatedAt <= current.updatedAt &&
                (current.lastSelfModifiedAt == null || current.lastSelfModifiedAt >= cloudPolicy.updatedAt)
        val allowWardSelfAiTuning = isNotReset &&
            current.isSelfControlAllowed &&
            cloudPolicy.isSelfControlAllowed &&
            wardAiEditNotOlderThanCloud
        return !(allowWardSelfAiTuning && cloudPolicy.version <= current.version)
    }

    fun isAppTimerSupervisoryDiff(cloudPolicy: DevicePolicyBundle, current: DevicePolicyBundle): Boolean {
        if (cloudPolicy.appTimerConfig.normalized() == current.appTimerConfig.normalized()) return false
        val isNotReset = cloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
        val allowWardSelfTimers = isNotReset &&
            current.isSelfControlAllowed &&
            current.selfControlAppsAllowed &&
            cloudPolicy.version <= current.version &&
            cloudPolicy.appTimerConfig.guardianFloorLimitsMinutes == current.appTimerConfig.guardianFloorLimitsMinutes
        return !allowWardSelfTimers
    }

    fun isAppScheduleSupervisoryDiff(cloudPolicy: DevicePolicyBundle, current: DevicePolicyBundle): Boolean {
        if (cloudPolicy.appScheduleConfig.normalized() == current.appScheduleConfig.normalized()) return false
        val isNotReset = cloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
        val allowWardSelfSchedules = isNotReset &&
            current.isSelfControlAllowed &&
            current.selfControlAppsAllowed &&
            cloudPolicy.version <= current.version &&
            cloudPolicy.appScheduleConfig.guardianLockedSchedules == current.appScheduleConfig.guardianLockedSchedules
        return !allowWardSelfSchedules
    }

    fun isFortressSupervisoryDiff(cloudPolicy: DevicePolicyBundle, current: DevicePolicyBundle): Boolean {
        if (cloudPolicy.fortressesConfig == current.fortressesConfig) return false
        val isNotReset = cloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
        val allowWardSelfFortresses = isNotReset && current.isSelfControlAllowed && current.selfControlFortressesAllowed
        return !(allowWardSelfFortresses && cloudPolicy.version <= current.version)
    }

    fun isCurfewListSupervisoryDiff(
        cloudPolicy: DevicePolicyBundle,
        current: DevicePolicyBundle,
        migratedExemptPackages: Set<String> = emptySet()
    ): Boolean {
        if (cloudPolicy.customCurfewWhitelistPackages == current.customCurfewWhitelistPackages &&
            cloudPolicy.curfewVpnBypassPackages == current.curfewVpnBypassPackages &&
            cloudPolicy.curfewAppMode == current.curfewAppMode &&
            cloudPolicy.customCurfewBlacklistPackages == current.customCurfewBlacklistPackages
        ) return false
        val isNotReset = cloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
        val allowWardSelfCurfew = isNotReset && current.isSelfControlAllowed && current.selfControlCurfewAllowed
        if (allowWardSelfCurfew && cloudPolicy.version <= current.version) return false
        if (isNotReset &&
            cloudPolicy.version <= current.version &&
            migratedExemptPackages.isNotEmpty() &&
            cloudPolicy.curfewVpnBypassPackages == current.curfewVpnBypassPackages &&
            cloudPolicy.curfewAppMode == current.curfewAppMode &&
            cloudPolicy.customCurfewBlacklistPackages == current.customCurfewBlacklistPackages
        ) {
            val symmetricDiff = (current.customCurfewWhitelistPackages - cloudPolicy.customCurfewWhitelistPackages) +
                (cloudPolicy.customCurfewWhitelistPackages - current.customCurfewWhitelistPackages)
            if (symmetricDiff.all { it in migratedExemptPackages && AppPolicyRegistry.isExemptFromCurfew(it) }) {
                return false
            }
        }
        return true
    }
}
