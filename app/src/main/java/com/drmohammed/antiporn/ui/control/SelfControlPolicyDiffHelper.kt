package com.drmohammed.antiporn.ui.control

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.NewInstallFreezeMode
import com.drmohammed.antiporn.core.model.PolicyMergeUtils

/**
 * Pure three-way diff merge helper for [SelfControlViewModel].
 */
internal object SelfControlPolicyDiffHelper {

    fun applyDiffOntoLatest(
        latest: DevicePolicyBundle,
        baseline: DevicePolicyBundle?,
        draft: DevicePolicyBundle
    ): DevicePolicyBundle {
        if (baseline == null) return draft
        if (baseline == draft) return latest

        fun <T> pick(latestVal: T, baseVal: T, draftVal: T): T =
            PolicyMergeUtils.pickIfChanged(latestVal, baseVal, draftVal)

        fun mergeSet(
            latestVal: Set<String>,
            baseVal: Set<String>,
            draftVal: Set<String>
        ): Set<String> = PolicyMergeUtils.mergeSet(latestVal, baseVal, draftVal)

        val mergedFreezeConfig = pick(
            latest.effectiveNewInstallFreezeConfig(),
            baseline.effectiveNewInstallFreezeConfig(),
            draft.effectiveNewInstallFreezeConfig()
        ).normalized()

        return latest.copy(
            curfewStartHour = pick(latest.curfewStartHour, baseline.curfewStartHour, draft.curfewStartHour),
            curfewStartMinute = pick(latest.curfewStartMinute, baseline.curfewStartMinute, draft.curfewStartMinute),
            curfewEndHour = pick(latest.curfewEndHour, baseline.curfewEndHour, draft.curfewEndHour),
            curfewEndMinute = pick(latest.curfewEndMinute, baseline.curfewEndMinute, draft.curfewEndMinute),
            isCurfewEnabled = pick(latest.isCurfewEnabled, baseline.isCurfewEnabled, draft.isCurfewEnabled),
            isWeekendCurfewEnabled = pick(
                latest.isWeekendCurfewEnabled,
                baseline.isWeekendCurfewEnabled,
                draft.isWeekendCurfewEnabled
            ),
            weekendCurfewStartHour = pick(
                latest.weekendCurfewStartHour,
                baseline.weekendCurfewStartHour,
                draft.weekendCurfewStartHour
            ),
            weekendCurfewStartMinute = pick(
                latest.weekendCurfewStartMinute,
                baseline.weekendCurfewStartMinute,
                draft.weekendCurfewStartMinute
            ),
            weekendCurfewEndHour = pick(
                latest.weekendCurfewEndHour,
                baseline.weekendCurfewEndHour,
                draft.weekendCurfewEndHour
            ),
            weekendCurfewEndMinute = pick(
                latest.weekendCurfewEndMinute,
                baseline.weekendCurfewEndMinute,
                draft.weekendCurfewEndMinute
            ),
            isVpnBlackholeEnabled = pick(
                latest.isVpnBlackholeEnabled,
                baseline.isVpnBlackholeEnabled,
                draft.isVpnBlackholeEnabled
            ),
            isIncognitoBlocked = pick(
                latest.isIncognitoBlocked,
                baseline.isIncognitoBlocked,
                draft.isIncognitoBlocked
            ),
            lockNewInstallsUntilApproved = (mergedFreezeConfig.mode == NewInstallFreezeMode.ALL),
            newInstallFreezeConfig = mergedFreezeConfig,
            isScreenAiEnabledGlobally = pick(
                latest.isScreenAiEnabledGlobally,
                baseline.isScreenAiEnabledGlobally,
                draft.isScreenAiEnabledGlobally
            ),
            screenAiSchemaVersion = maxOf(
                latest.screenAiSchemaVersion,
                pick(
                    latest.screenAiSchemaVersion,
                    baseline.screenAiSchemaVersion,
                    draft.screenAiSchemaVersion
                )
            ),
            screenAiProtectionLevel = pick(
                latest.screenAiProtectionLevel,
                baseline.screenAiProtectionLevel,
                draft.screenAiProtectionLevel
            ),
            screenAiSensitivity = pick(
                latest.screenAiSensitivity,
                baseline.screenAiSensitivity,
                draft.screenAiSensitivity
            ),
            customBlacklistPackages = mergeSet(
                latest.customBlacklistPackages,
                baseline.customBlacklistPackages,
                draft.customBlacklistPackages
            ),
            customCurfewWhitelistPackages = mergeSet(
                latest.customCurfewWhitelistPackages,
                baseline.customCurfewWhitelistPackages,
                draft.customCurfewWhitelistPackages
            ),
            customAiScanPackages = mergeSet(
                latest.customAiScanPackages,
                baseline.customAiScanPackages,
                draft.customAiScanPackages
            ),
            excludedAiScanPackages = mergeSet(
                latest.excludedAiScanPackages,
                baseline.excludedAiScanPackages,
                draft.excludedAiScanPackages
            ),
            curfewVpnBypassPackages = mergeSet(
                latest.curfewVpnBypassPackages,
                baseline.curfewVpnBypassPackages,
                draft.curfewVpnBypassPackages
            ),
            protectedAppPackages = mergeSet(
                latest.protectedAppPackages,
                baseline.protectedAppPackages,
                draft.protectedAppPackages
            ),
            browserFilterMode = pick(
                latest.browserFilterMode,
                baseline.browserFilterMode,
                draft.browserFilterMode
            ),
            isFullSystemFilteringEnabled = pick(
                latest.isFullSystemFilteringEnabled,
                baseline.isFullSystemFilteringEnabled,
                draft.isFullSystemFilteringEnabled
            ),
            customBlockedUrls = mergeSet(
                latest.customBlockedUrls,
                baseline.customBlockedUrls,
                draft.customBlockedUrls
            ),
            customAllowedUrls = mergeSet(
                latest.customAllowedUrls,
                baseline.customAllowedUrls,
                draft.customAllowedUrls
            ),
            dnsHost = pick(latest.dnsHost, baseline.dnsHost, draft.dnsHost),
            isYouTubeRestrictedModeEnabled = pick(
                latest.isYouTubeRestrictedModeEnabled,
                baseline.isYouTubeRestrictedModeEnabled,
                draft.isYouTubeRestrictedModeEnabled
            ),
            isForceGoogleSearchEnabled = pick(
                latest.isForceGoogleSearchEnabled,
                baseline.isForceGoogleSearchEnabled,
                draft.isForceGoogleSearchEnabled
            ),
            isAdBlockingEnabled = pick(
                latest.isAdBlockingEnabled,
                baseline.isAdBlockingEnabled,
                draft.isAdBlockingEnabled
            ),
            isLocalVpnFallbackEnabled = pick(
                latest.isLocalVpnFallbackEnabled,
                baseline.isLocalVpnFallbackEnabled,
                draft.isLocalVpnFallbackEnabled
            ),
            isTelegramWebBlocked = pick(
                latest.isTelegramWebBlocked,
                baseline.isTelegramWebBlocked,
                draft.isTelegramWebBlocked
            ),
            isBlockExternalVpnEnabled = pick(
                latest.isBlockExternalVpnEnabled,
                baseline.isBlockExternalVpnEnabled,
                draft.isBlockExternalVpnEnabled
            ),
            isDateTimeLocked = pick(
                latest.isDateTimeLocked,
                baseline.isDateTimeLocked,
                draft.isDateTimeLocked
            ),
            isClearAppDataAllowed = pick(
                latest.isClearAppDataAllowed,
                baseline.isClearAppDataAllowed,
                draft.isClearAppDataAllowed
            ),
            isDualAppsAllowed = pick(
                latest.isDualAppsAllowed,
                baseline.isDualAppsAllowed,
                draft.isDualAppsAllowed
            ),
            isGalaxyStoreVisible = pick(
                latest.isGalaxyStoreVisible,
                baseline.isGalaxyStoreVisible,
                draft.isGalaxyStoreVisible
            ),
            isBackgroundKeepAliveEnabled = pick(
                latest.isBackgroundKeepAliveEnabled,
                baseline.isBackgroundKeepAliveEnabled,
                draft.isBackgroundKeepAliveEnabled
            ),
            isRecentsLockGuardEnabled = pick(
                latest.isRecentsLockGuardEnabled,
                baseline.isRecentsLockGuardEnabled,
                draft.isRecentsLockGuardEnabled
            ),
            isTetheringBlocked = pick(
                latest.isTetheringBlocked,
                baseline.isTetheringBlocked,
                draft.isTetheringBlocked
            ),
            timeZoneId = pick(latest.timeZoneId, baseline.timeZoneId, draft.timeZoneId),
            waqfaConfig = pick(latest.waqfaConfig, baseline.waqfaConfig, draft.waqfaConfig),
            pageShieldConfig = pick(latest.pageShieldConfig, baseline.pageShieldConfig, draft.pageShieldConfig),
            wordShieldConfig = pick(latest.wordShieldConfig, baseline.wordShieldConfig, draft.wordShieldConfig),
            hiddenBrowserShieldConfig = pick(latest.hiddenBrowserShieldConfig, baseline.hiddenBrowserShieldConfig, draft.hiddenBrowserShieldConfig),
            unmanagedBrowserGuardConfig = pick(latest.unmanagedBrowserGuardConfig, baseline.unmanagedBrowserGuardConfig, draft.unmanagedBrowserGuardConfig),
            fortressesConfig = pick(latest.fortressesConfig, baseline.fortressesConfig, draft.fortressesConfig)
        )
    }
}
