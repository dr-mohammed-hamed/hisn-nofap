package com.drmohammed.antiporn.core.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Serializes [DevicePolicyBundle] instances to Firestore maps and JSON strings.
 */
internal object DevicePolicySerializer {

    fun toMap(bundle: DevicePolicyBundle): Map<String, Any?> = with(bundle) {
        val effectiveNewInstallFreeze = effectiveNewInstallFreezeConfig()
        val map = mutableMapOf<String, Any?>(
            "curfewStartHour" to curfewStartHour,
            "curfewStartMinute" to curfewStartMinute,
            "curfewEndHour" to curfewEndHour,
            "curfewEndMinute" to curfewEndMinute,
            "isCurfewEnabled" to isCurfewEnabled,
            // Emitted as false for one release cycle to clear any legacy supervised wards
            "isInstantInternetKillEnabled" to false,
            "isWeekendCurfewEnabled" to isWeekendCurfewEnabled,
            "weekendCurfewStartHour" to weekendCurfewStartHour,
            "weekendCurfewStartMinute" to weekendCurfewStartMinute,
            "weekendCurfewEndHour" to weekendCurfewEndHour,
            "weekendCurfewEndMinute" to weekendCurfewEndMinute,
            "isVpnBlackholeEnabled" to isVpnBlackholeEnabled,
            "isIncognitoBlocked" to isIncognitoBlocked,
            "lockNewInstallsUntilApproved" to (effectiveNewInstallFreeze.mode == NewInstallFreezeMode.ALL),
            "newInstallFreezeConfig" to effectiveNewInstallFreeze.toMap(),
            "isScreenAiEnabledGlobally" to isScreenAiEnabledGlobally,
            "screenAiSchemaVersion" to screenAiSchemaVersion,
            "screenAiSensitivity" to DevicePolicyBundle.normalizeScreenAiSensitivity(screenAiSensitivity),
            "screenAiProtectionLevel" to DevicePolicyBundle.normalizeScreenAiProtectionLevelForRoundTrip(screenAiProtectionLevel),
            "customBlacklistPackages" to customBlacklistPackages.toList(),
            "customCurfewWhitelistPackages" to customCurfewWhitelistPackages.toList(),
            "customAiScanPackages" to customAiScanPackages.toList(),
            "excludedAiScanPackages" to excludedAiScanPackages.toList(),
            "curfewVpnBypassPackages" to curfewVpnBypassPackages.toList(),
            "protectedAppPackages" to protectedAppPackages.toList(),
            "browserFilterMode" to browserFilterMode,
            "isFullSystemFilteringEnabled" to isFullSystemFilteringEnabled,
            "customBlockedUrls" to customBlockedUrls.toList(),
            "customAllowedUrls" to customAllowedUrls.toList(),
            "dnsHost" to dnsHost,
            "isYouTubeRestrictedModeEnabled" to isYouTubeRestrictedModeEnabled,
            "isForceGoogleSearchEnabled" to isForceGoogleSearchEnabled,
            "isAdBlockingEnabled" to isAdBlockingEnabled,
            "isLocalVpnFallbackEnabled" to isLocalVpnFallbackEnabled,
            "isTelegramWebBlocked" to isTelegramWebBlocked,
            "isBlockExternalVpnEnabled" to isBlockExternalVpnEnabled,
            "isSupervised" to isSupervised,
            "isSelfControlAllowed" to isSelfControlAllowed,
            "selfControlCurfewAllowed" to selfControlCurfewAllowed,
            "selfControlWebAllowed" to selfControlWebAllowed,
            "selfControlAppsAllowed" to selfControlAppsAllowed,
            "selfControlWaqfaAllowed" to selfControlWaqfaAllowed,
            "selfControlNewAppsAllowed" to selfControlNewAppsAllowed,
            "isDateTimeLocked" to isDateTimeLocked,
            "isClearAppDataAllowed" to isClearAppDataAllowed,
            "isDualAppsAllowed" to isDualAppsAllowed,
            "isGalaxyStoreVisible" to isGalaxyStoreVisible,
            "isBackgroundKeepAliveEnabled" to isBackgroundKeepAliveEnabled,
            "isRecentsLockGuardEnabled" to isRecentsLockGuardEnabled,
            "isTetheringBlocked" to isTetheringBlocked,
            "timeZoneId" to timeZoneId,
            "lastHeartbeat" to lastHeartbeat,
            "breakoutStatus" to breakoutStatus,
            "breakoutRequestedAt" to breakoutRequestedAt,
            "breakoutUnlockAt" to breakoutUnlockAt,
            "deactivationStatus" to deactivationStatus,
            "deactivationRequestedAt" to deactivationRequestedAt,
            "deactivationUnlockAt" to deactivationUnlockAt,
            "deactivationHasQr" to deactivationHasQr,
            "guardianPolicySnapshot" to guardianPolicySnapshot,
            "lastSelfModifiedAt" to lastSelfModifiedAt,
            "waqfaConfig" to waqfaConfig.toMap(),
            "pageShieldConfig" to pageShieldConfig.toMap(),
            "selfControlPageShieldAllowed" to selfControlPageShieldAllowed,
            "wordShieldConfig" to wordShieldConfig.toMap(),
            "selfControlWordShieldAllowed" to selfControlWordShieldAllowed,
            "hiddenBrowserShieldConfig" to hiddenBrowserShieldConfig.toMap(),
            "unmanagedBrowserGuardConfig" to unmanagedBrowserGuardConfig.toMap(),
            "selfControlHiddenBrowserAllowed" to selfControlHiddenBrowserAllowed,
            "appTimerConfig" to appTimerConfig.toMap(),
            "appScheduleConfig" to appScheduleConfig.toMap(),
            "version" to version,
            "updatedAt" to updatedAt,
            "remoteSelfControlResetRequestedAt" to remoteSelfControlResetRequestedAt,
            "remoteSelfControlResetTarget" to remoteSelfControlResetTarget,
            "remoteTeardownRequestedAt" to remoteTeardownRequestedAt,
            "fortressesConfig" to fortressesConfig.toMap(),
            "selfControlFortressesAllowed" to selfControlFortressesAllowed,
            "selfControlFortressUnlockAllowed" to selfControlFortressUnlockAllowed,
            "selfControlOtherSettingsAllowed" to selfControlOtherSettingsAllowed,
            "selfControlLockSettingsAllowed" to selfControlLockSettingsAllowed,
            "remoteModeUnlockTarget" to remoteModeUnlockTarget,
            "remoteModeUnlockRequestedAt" to remoteModeUnlockRequestedAt,
            "curfewAppMode" to curfewAppMode.wireValue,
            "customCurfewBlacklistPackages" to customCurfewBlacklistPackages.toList(),
            "guardianLockedTargets" to GuardianTargetLocksCodec.toMap(guardianLockedTargets)
        )
        map["guardianUid"] = guardianUid
        map["guardianName"] = guardianName
        return map
    }

    fun toJson(bundle: DevicePolicyBundle): String = with(bundle) {
        val json = JSONObject()
        json.put("curfewStartHour", curfewStartHour); json.put("curfewStartMinute", curfewStartMinute)
        json.put("curfewEndHour", curfewEndHour); json.put("curfewEndMinute", curfewEndMinute)
        json.put("isCurfewEnabled", isCurfewEnabled)
        json.put("isWeekendCurfewEnabled", isWeekendCurfewEnabled)
        json.put("weekendCurfewStartHour", weekendCurfewStartHour); json.put("weekendCurfewStartMinute", weekendCurfewStartMinute)
        json.put("weekendCurfewEndHour", weekendCurfewEndHour); json.put("weekendCurfewEndMinute", weekendCurfewEndMinute)
        json.put("isVpnBlackholeEnabled", isVpnBlackholeEnabled)
        json.put("isIncognitoBlocked", isIncognitoBlocked)
        val effectiveNewInstallFreeze = effectiveNewInstallFreezeConfig()
        json.put("lockNewInstallsUntilApproved", effectiveNewInstallFreeze.mode == NewInstallFreezeMode.ALL)
        json.put("newInstallFreezeConfig", effectiveNewInstallFreeze.toJson())

        val blacklistArr = JSONArray().apply { customBlacklistPackages.forEach { put(it) } }
        json.put("customBlacklistPackages", blacklistArr)
        json.put("isScreenAiEnabledGlobally", isScreenAiEnabledGlobally)
        json.put("screenAiSchemaVersion", screenAiSchemaVersion)
        json.put("screenAiSensitivity", DevicePolicyBundle.normalizeScreenAiSensitivity(screenAiSensitivity))
        json.put("screenAiProtectionLevel", DevicePolicyBundle.normalizeScreenAiProtectionLevelForRoundTrip(screenAiProtectionLevel))

        val whitelistArr = JSONArray().apply { customCurfewWhitelistPackages.forEach { put(it) } }
        json.put("customCurfewWhitelistPackages", whitelistArr)

        val aiScanArr = JSONArray().apply { customAiScanPackages.forEach { put(it) } }
        json.put("customAiScanPackages", aiScanArr)

        val excludedAiScanArr = JSONArray().apply { excludedAiScanPackages.forEach { put(it) } }
        json.put("excludedAiScanPackages", excludedAiScanArr)

        val vpnBypassArr = JSONArray().apply { curfewVpnBypassPackages.forEach { put(it) } }
        json.put("curfewVpnBypassPackages", vpnBypassArr)

        val protectedArr = JSONArray().apply { protectedAppPackages.forEach { put(it) } }
        json.put("protectedAppPackages", protectedArr)

        json.put("browserFilterMode", browserFilterMode)
        json.put("isFullSystemFilteringEnabled", isFullSystemFilteringEnabled)

        val blockedUrlsArr = JSONArray().apply { customBlockedUrls.forEach { put(it) } }
        json.put("customBlockedUrls", blockedUrlsArr)

        val allowedUrlsArr = JSONArray().apply { customAllowedUrls.forEach { put(it) } }
        json.put("customAllowedUrls", allowedUrlsArr)

        json.put("dnsHost", dnsHost)
        json.put("isYouTubeRestrictedModeEnabled", isYouTubeRestrictedModeEnabled)
        json.put("isForceGoogleSearchEnabled", isForceGoogleSearchEnabled)
        json.put("isAdBlockingEnabled", isAdBlockingEnabled)
        json.put("isLocalVpnFallbackEnabled", isLocalVpnFallbackEnabled)
        json.put("isTelegramWebBlocked", isTelegramWebBlocked)
        json.put("isBlockExternalVpnEnabled", isBlockExternalVpnEnabled)
        if (guardianUid != null) json.put("guardianUid", guardianUid)
        if (guardianName != null) json.put("guardianName", guardianName)
        json.put("isSupervised", isSupervised)
        json.put("isSelfControlAllowed", isSelfControlAllowed)
        json.put("selfControlCurfewAllowed", selfControlCurfewAllowed)
        json.put("selfControlWebAllowed", selfControlWebAllowed)
        json.put("selfControlAppsAllowed", selfControlAppsAllowed)
        json.put("selfControlWaqfaAllowed", selfControlWaqfaAllowed)
        json.put("selfControlNewAppsAllowed", selfControlNewAppsAllowed)
        json.put("isDateTimeLocked", isDateTimeLocked)
        json.put("isClearAppDataAllowed", isClearAppDataAllowed)
        json.put("isDualAppsAllowed", isDualAppsAllowed)
        json.put("isGalaxyStoreVisible", isGalaxyStoreVisible)
        json.put("isBackgroundKeepAliveEnabled", isBackgroundKeepAliveEnabled)
        json.put("isRecentsLockGuardEnabled", isRecentsLockGuardEnabled)
        json.put("isTetheringBlocked", isTetheringBlocked)
        json.put("timeZoneId", timeZoneId)
        json.put("lastHeartbeat", lastHeartbeat)
        if (breakoutStatus != null) json.put("breakoutStatus", breakoutStatus)
        if (breakoutRequestedAt != null) json.put("breakoutRequestedAt", breakoutRequestedAt)
        if (breakoutUnlockAt != null) json.put("breakoutUnlockAt", breakoutUnlockAt)
        if (deactivationStatus != null) json.put("deactivationStatus", deactivationStatus)
        if (deactivationRequestedAt != null) json.put("deactivationRequestedAt", deactivationRequestedAt)
        if (deactivationUnlockAt != null) json.put("deactivationUnlockAt", deactivationUnlockAt)
        json.put("deactivationHasQr", deactivationHasQr)
        if (guardianPolicySnapshot != null) json.put("guardianPolicySnapshot", guardianPolicySnapshot)
        if (lastSelfModifiedAt != null) json.put("lastSelfModifiedAt", lastSelfModifiedAt)
        if (remoteSelfControlResetRequestedAt != null) json.put("remoteSelfControlResetRequestedAt", remoteSelfControlResetRequestedAt)
        if (remoteSelfControlResetTarget != null) json.put("remoteSelfControlResetTarget", remoteSelfControlResetTarget)
        if (remoteTeardownRequestedAt != null) json.put("remoteTeardownRequestedAt", remoteTeardownRequestedAt)
        json.put("waqfaConfig", waqfaConfig.toJson())
        json.put("pageShieldConfig", pageShieldConfig.toJson())
        json.put("selfControlPageShieldAllowed", selfControlPageShieldAllowed)
        json.put("wordShieldConfig", wordShieldConfig.toJson())
        json.put("selfControlWordShieldAllowed", selfControlWordShieldAllowed)
        json.put("hiddenBrowserShieldConfig", hiddenBrowserShieldConfig.toJson())
        json.put("unmanagedBrowserGuardConfig", unmanagedBrowserGuardConfig.toJson())
        json.put("selfControlHiddenBrowserAllowed", selfControlHiddenBrowserAllowed)
        json.put("appTimerConfig", appTimerConfig.toJson())
        json.put("appScheduleConfig", appScheduleConfig.toJson())
        json.put("version", version)
        json.put("updatedAt", updatedAt)
        if (wardHasAccessibilityService != null) json.put("wardHasAccessibilityService", wardHasAccessibilityService)
        if (wardHasUsageStats != null) json.put("wardHasUsageStats", wardHasUsageStats)
        if (wardCanWriteSecureSettings != null) json.put("wardCanWriteSecureSettings", wardCanWriteSecureSettings)
        if (wardLocalVpnFallbackActive != null) json.put("wardLocalVpnFallbackActive", wardLocalVpnFallbackActive)
        json.put("wardCapabilitiesUpdatedAt", wardCapabilitiesUpdatedAt)
        json.put("wardA11yTamperAt", wardA11yTamperAt)
        if (wardSdkInt != null) json.put("wardSdkInt", wardSdkInt)
        json.put("wardNeedsGalaxyStoreKsp", wardNeedsGalaxyStoreKsp)
        json.put("wardHasKnoxServicePlugin", wardHasKnoxServicePlugin)
        if (wardSupportsDualApps != null) json.put("wardSupportsDualApps", wardSupportsDualApps)
        json.put("fortressesConfig", fortressesConfig.toJson())
        json.put("selfControlFortressesAllowed", selfControlFortressesAllowed)
        json.put("selfControlFortressUnlockAllowed", selfControlFortressUnlockAllowed)
        json.put("selfControlOtherSettingsAllowed", selfControlOtherSettingsAllowed)
        json.put("selfControlLockSettingsAllowed", selfControlLockSettingsAllowed)
        if (remoteModeUnlockTarget != null) json.put("remoteModeUnlockTarget", remoteModeUnlockTarget)
        if (remoteModeUnlockRequestedAt != null) json.put("remoteModeUnlockRequestedAt", remoteModeUnlockRequestedAt)
        if (wardActiveFortressId != null) json.put("wardActiveFortressId", wardActiveFortressId)
        if (wardActiveFortressName != null) json.put("wardActiveFortressName", wardActiveFortressName)
        json.put("wardActiveFortressIsEmergency", wardActiveFortressIsEmergency)
        json.put("wardActiveFortressEndsAtWall", wardActiveFortressEndsAtWall)
        json.put("wardIsCurfewActiveNow", wardIsCurfewActiveNow)
        json.put("wardActiveModesUpdatedAt", wardActiveModesUpdatedAt)
        json.put("wardActiveLockTypes", JSONArray(wardActiveLockTypes))
        json.put("wardLockCombinationMode", wardLockCombinationMode)
        json.put("wardTimeLockUnlockAtMs", wardTimeLockUnlockAtMs)
        json.put("wardEmergencyRecoveryLocks", JSONArray(wardEmergencyRecoveryLocks))
        json.put("wardLockedOptionIds", JSONArray(wardLockedOptionIds))
        json.put("curfewAppMode", curfewAppMode.wireValue)
        val curfewBlacklistArr = JSONArray().apply { customCurfewBlacklistPackages.forEach { put(it) } }
        json.put("customCurfewBlacklistPackages", curfewBlacklistArr)
        json.put("guardianLockedTargets", GuardianTargetLocksCodec.toJsonObject(guardianLockedTargets))
        return json.toString()
    }
}
