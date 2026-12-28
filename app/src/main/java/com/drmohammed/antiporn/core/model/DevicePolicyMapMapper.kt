package com.drmohammed.antiporn.core.model

import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig

/**
 * Deserializes Firestore map payloads into [DevicePolicyBundle] instances.
 */
internal object DevicePolicyMapMapper {

    fun fromMap(map: Map<String, Any?>): DevicePolicyBundle {
        val startHour = ((map["curfewStartHour"] as? Number)?.toInt() ?: com.drmohammed.antiporn.curfew.CurfewConfig.START_HOUR).coerceIn(0, 23)
        val startMin = ((map["curfewStartMinute"] as? Number)?.toInt() ?: com.drmohammed.antiporn.curfew.CurfewConfig.START_MINUTE).coerceIn(0, 59)
        val endHour = ((map["curfewEndHour"] as? Number)?.toInt() ?: com.drmohammed.antiporn.curfew.CurfewConfig.END_HOUR).coerceIn(0, 23)
        val endMin = ((map["curfewEndMinute"] as? Number)?.toInt() ?: com.drmohammed.antiporn.curfew.CurfewConfig.END_MINUTE).coerceIn(0, 59)
        val isCurfew = (map["isCurfewEnabled"] as? Boolean) ?: false
        val isWeekendCurfew = (map["isWeekendCurfewEnabled"] as? Boolean) ?: false
        val wkStartHour = ((map["weekendCurfewStartHour"] as? Number)?.toInt() ?: com.drmohammed.antiporn.curfew.CurfewConfig.START_HOUR).coerceIn(0, 23)
        val wkStartMin = ((map["weekendCurfewStartMinute"] as? Number)?.toInt() ?: com.drmohammed.antiporn.curfew.CurfewConfig.START_MINUTE).coerceIn(0, 59)
        val wkEndHour = ((map["weekendCurfewEndHour"] as? Number)?.toInt() ?: com.drmohammed.antiporn.curfew.CurfewConfig.END_HOUR).coerceIn(0, 23)
        val wkEndMin = ((map["weekendCurfewEndMinute"] as? Number)?.toInt() ?: com.drmohammed.antiporn.curfew.CurfewConfig.END_MINUTE).coerceIn(0, 59)
        val vpn = (map["isVpnBlackholeEnabled"] as? Boolean) ?: com.drmohammed.antiporn.curfew.CurfewConfig.DEFAULT_VPN_BLACKHOLE_ENABLED
        val incognito = (map["isIncognitoBlocked"] as? Boolean) ?: true
        val lockNew = (map["lockNewInstallsUntilApproved"] as? Boolean) ?: false
        val newInstallFreeze = NewInstallFreezeConfig.fromMap(map["newInstallFreezeConfig"], legacyLockNewInstalls = lockNew)

        val blacklist = (map["customBlacklistPackages"] as? List<*>)?.filterIsInstance<String>()?.toSet() ?: emptySet()
        val whitelist = if (!map.containsKey("customCurfewWhitelistPackages")) {
            com.drmohammed.antiporn.curfew.CurfewConfig.STATIC_WHITELIST
        } else {
            (map["customCurfewWhitelistPackages"] as? List<*>)?.filterIsInstance<String>()?.toSet() ?: emptySet()
        }
        val aiScan = (map["customAiScanPackages"] as? List<*>)?.filterIsInstance<String>()?.toSet() ?: emptySet()
        val excludedAiScan = (map["excludedAiScanPackages"] as? List<*>)?.filterIsInstance<String>()?.toSet() ?: emptySet()
        val vpnBypass = (map["curfewVpnBypassPackages"] as? List<*>)?.filterIsInstance<String>()?.toSet() ?: emptySet()
        val protectedApps = (map["protectedAppPackages"] as? List<*>)?.filterIsInstance<String>()?.toSet() ?: emptySet()

        val browserFilterMode = ((map["browserFilterMode"] as? Number)?.toInt()
            ?: (map["browserFilterMode"] as? String)?.toIntOrNull()
            ?: DevicePolicyBundle.BROWSER_FILTER_OFF).coerceIn(0, 2)
        val isFullSystemFilteringEnabled = (map["isFullSystemFilteringEnabled"] as? Boolean) ?: false
        val rawScreenAiSchemaVersion = (map["screenAiSchemaVersion"] as? Number)?.toInt() ?: 1
        val isScreenAiEnabledGlobally: Boolean
        val screenAiSchemaVersion: Int
        if (rawScreenAiSchemaVersion < DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION) {
            isScreenAiEnabledGlobally = false
            screenAiSchemaVersion = DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
        } else {
            isScreenAiEnabledGlobally = (map["isScreenAiEnabledGlobally"] as? Boolean) ?: false
            screenAiSchemaVersion = rawScreenAiSchemaVersion
        }
        val screenAiSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(map["screenAiSensitivity"] as? String)
        val screenAiProtectionLevel = DevicePolicyBundle.normalizeScreenAiProtectionLevelForRoundTrip(map["screenAiProtectionLevel"] as? String)
        val customBlockedUrls = (map["customBlockedUrls"] as? List<*>)?.filterIsInstance<String>()?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
        val customAllowedUrls = (map["customAllowedUrls"] as? List<*>)?.filterIsInstance<String>()?.filter { it.isNotBlank() }?.toSet() ?: emptySet()

        val dns = (map["dnsHost"] as? String)?.takeIf { it.isNotBlank() } ?: DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST
        val ytRestricted = (map["isYouTubeRestrictedModeEnabled"] as? Boolean) ?: false
        val isForceGoogleSearchEnabled = (map["isForceGoogleSearchEnabled"] as? Boolean) ?: true
        val adBlocking = (map["isAdBlockingEnabled"] as? Boolean) ?: false
        val localVpnFallback = (map["isLocalVpnFallbackEnabled"] as? Boolean) ?: false
        val tgBlocked = (map["isTelegramWebBlocked"] as? Boolean) ?: false
        val blockExternalVpn = (map["isBlockExternalVpnEnabled"] as? Boolean) ?: true

        val gUid = (map["guardianUid"] as? String)?.takeIf { it.isNotBlank() }
        val gName = (map["guardianName"] as? String)?.takeIf { it.isNotBlank() }
        val supervised = (map["isSupervised"] as? Boolean) ?: (!gUid.isNullOrBlank())
        val isSelfControlAllowed = (map["isSelfControlAllowed"] as? Boolean) ?: true
        val selfControlCurfewAllowed = (map["selfControlCurfewAllowed"] as? Boolean) ?: true
        val selfControlWebAllowed = (map["selfControlWebAllowed"] as? Boolean) ?: true
        val selfControlAppsAllowed = (map["selfControlAppsAllowed"] as? Boolean) ?: true
        val selfControlWaqfaAllowed = (map["selfControlWaqfaAllowed"] as? Boolean) ?: true
        val selfControlNewAppsAllowed = (map["selfControlNewAppsAllowed"] as? Boolean) ?: true
        val isDateTimeLocked = (map["isDateTimeLocked"] as? Boolean) ?: false
        val isClearAppDataAllowed = (map["isClearAppDataAllowed"] as? Boolean) ?: true
        val isDualAppsAllowed = (map["isDualAppsAllowed"] as? Boolean) ?: true
        val isGalaxyStoreVisible = (map["isGalaxyStoreVisible"] as? Boolean) ?: false
        val isBackgroundKeepAliveEnabled = (map["isBackgroundKeepAliveEnabled"] as? Boolean) ?: false
        val isRecentsLockGuardEnabled = (map["isRecentsLockGuardEnabled"] as? Boolean) ?: false
        val isTetheringBlocked = (map["isTetheringBlocked"] as? Boolean) ?: false
        val timeZoneId = (map["timeZoneId"] as? String)?.takeIf { it.isNotBlank() } ?: com.drmohammed.antiporn.curfew.CurfewConfig.DEFAULT_TIMEZONE_ID
        val lastHeartbeat = (map["lastHeartbeat"] as? Number)?.toLong() ?: 0L
        val breakoutStatus = (map["breakoutStatus"] as? String)?.takeIf { it.isNotBlank() }
        val breakoutRequestedAt = (map["breakoutRequestedAt"] as? Number)?.toLong()
        val breakoutUnlockAt = (map["breakoutUnlockAt"] as? Number)?.toLong()
        val deactivationStatus = (map["deactivationStatus"] as? String)?.takeIf { it.isNotBlank() }
        val deactivationRequestedAt = (map["deactivationRequestedAt"] as? Number)?.toLong()
        val deactivationUnlockAt = (map["deactivationUnlockAt"] as? Number)?.toLong()
        val deactivationHasQr = (map["deactivationHasQr"] as? Boolean) ?: false
        val guardianPolicySnapshot = (map["guardianPolicySnapshot"] as? String)?.takeIf { it.isNotBlank() }
        val lastSelfModifiedAt = (map["lastSelfModifiedAt"] as? Number)?.toLong()
        val remoteResetAt = (map["remoteSelfControlResetRequestedAt"] as? Number)?.toLong()
        val remoteTeardownAt = (map["remoteTeardownRequestedAt"] as? Number)?.toLong()
        val waqfa = WaqfaConfig.fromMap(map["waqfaConfig"])
        val pageShield = com.drmohammed.antiporn.pageshield.model.PageShieldConfig.fromMap(map["pageShieldConfig"])
        val selfControlPageShieldAllowed = (map["selfControlPageShieldAllowed"] as? Boolean) ?: true
        val wordShield = com.drmohammed.antiporn.wordshield.model.WordShieldConfig.fromMap(map["wordShieldConfig"])
        val selfControlWordShieldAllowed = (map["selfControlWordShieldAllowed"] as? Boolean) ?: true
        val hiddenBrowserShield = com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig.fromMap(map["hiddenBrowserShieldConfig"])
        val unmanagedBrowserGuard = com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserGuardConfig.fromMap(map["unmanagedBrowserGuardConfig"])
        val selfControlHiddenBrowserAllowed = (map["selfControlHiddenBrowserAllowed"] as? Boolean) ?: true
        val appTimer = AppTimerConfig.fromMap(map["appTimerConfig"])
        val appSchedule = AppScheduleConfig.fromMap(map["appScheduleConfig"])

        val version = (map["version"] as? Number)?.toLong() ?: 1L
        val updatedAt = (map["updatedAt"] as? Number)?.toLong() ?: 0L
        val wardHasAccessibilityService = map["wardHasAccessibilityService"] as? Boolean
        val wardHasUsageStats = map["wardHasUsageStats"] as? Boolean
        val wardCanWriteSecureSettings = map["wardCanWriteSecureSettings"] as? Boolean
        val wardLocalVpnFallbackActive = map["wardLocalVpnFallbackActive"] as? Boolean
        val wardCapabilitiesUpdatedAt = (map["wardCapabilitiesUpdatedAt"] as? Number)?.toLong() ?: 0L
        val wardA11yTamperAt = (map["wardA11yTamperAt"] as? Number)?.toLong() ?: 0L
        val wardSdkInt = (map["wardSdkInt"] as? Number)?.toInt()
        val wardNeedsGalaxyStoreKsp = (map["wardNeedsGalaxyStoreKsp"] as? Boolean) ?: false
        val wardHasKnoxServicePlugin = (map["wardHasKnoxServicePlugin"] as? Boolean) ?: false
        val wardSupportsDualApps = map["wardSupportsDualApps"] as? Boolean

        val fortressesConfig = FortressesConfig.fromMap(map["fortressesConfig"])
        val selfControlFortressesAllowed = (map["selfControlFortressesAllowed"] as? Boolean) ?: true
        val selfControlFortressUnlockAllowed = (map["selfControlFortressUnlockAllowed"] as? Boolean) ?: true
        val selfControlOtherSettingsAllowed = (map["selfControlOtherSettingsAllowed"] as? Boolean) ?: true
        val selfControlLockSettingsAllowed = (map["selfControlLockSettingsAllowed"] as? Boolean) ?: true
        val remoteSelfControlResetTarget = (map["remoteSelfControlResetTarget"] as? String)?.takeIf { it.isNotBlank() }
        val remoteModeUnlockTarget = (map["remoteModeUnlockTarget"] as? String)?.takeIf { it.isNotBlank() }
        val remoteModeUnlockRequestedAt = (map["remoteModeUnlockRequestedAt"] as? Number)?.toLong()
        val wardActiveFortressId = (map["wardActiveFortressId"] as? String)?.takeIf { it.isNotBlank() }
        val wardActiveFortressName = (map["wardActiveFortressName"] as? String)?.takeIf { it.isNotBlank() }
        val wardActiveFortressIsEmergency = (map["wardActiveFortressIsEmergency"] as? Boolean) ?: false
        val wardActiveFortressEndsAtWall = (map["wardActiveFortressEndsAtWall"] as? Number)?.toLong() ?: 0L
        val wardIsCurfewActiveNow = (map["wardIsCurfewActiveNow"] as? Boolean) ?: false
        val wardActiveModesUpdatedAt = (map["wardActiveModesUpdatedAt"] as? Number)?.toLong() ?: 0L
        val wardActiveLockTypes = (map["wardActiveLockTypes"] as? List<*>)
            ?.mapNotNull { it as? String }
            ?.filter { it.isNotBlank() }
            ?.distinct()
            ?: emptyList()
        val wardLockCombinationMode = (map["wardLockCombinationMode"] as? String)
            ?.takeIf { it == "and" || it == "or" }
            ?: "and"
        val wardTimeLockUnlockAtMs = (map["wardTimeLockUnlockAtMs"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
        val wardEmergencyRecoveryLocks = (map["wardEmergencyRecoveryLocks"] as? List<*>)
            ?.mapNotNull { it as? String }
            ?.filter { it.isNotBlank() }
            ?.distinct()
            ?: emptyList()
        val wardLockedOptionIds = (map["wardLockedOptionIds"] as? List<*>)
            ?.mapNotNull { it as? String }
            ?.filter { it.isNotBlank() }
            ?.distinct()
            ?.take(DevicePolicyBundle.MAX_WARD_LOCKED_OPTION_IDS)
            ?: emptyList()
        val curfewAppMode = FortressAppMode.fromWire(map["curfewAppMode"] as? String)
        val customCurfewBlacklistPackages = (map["customCurfewBlacklistPackages"] as? List<*>)
            ?.filterIsInstance<String>()
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            ?.toSet() ?: emptySet()
        val guardianLockedTargets = GuardianTargetLocksCodec.fromMap(map["guardianLockedTargets"])

        return DevicePolicyBundle(
            curfewStartHour = startHour, curfewStartMinute = startMin,
            curfewEndHour = endHour, curfewEndMinute = endMin,
            isCurfewEnabled = isCurfew,
            isWeekendCurfewEnabled = isWeekendCurfew,
            weekendCurfewStartHour = wkStartHour, weekendCurfewStartMinute = wkStartMin,
            weekendCurfewEndHour = wkEndHour, weekendCurfewEndMinute = wkEndMin,
            isVpnBlackholeEnabled = vpn, isIncognitoBlocked = incognito,
            lockNewInstallsUntilApproved = (newInstallFreeze.mode == NewInstallFreezeMode.ALL),
            newInstallFreezeConfig = newInstallFreeze,
            isScreenAiEnabledGlobally = isScreenAiEnabledGlobally,
            screenAiSchemaVersion = screenAiSchemaVersion,
            screenAiSensitivity = screenAiSensitivity,
            screenAiProtectionLevel = screenAiProtectionLevel,
            customBlacklistPackages = blacklist,
            customCurfewWhitelistPackages = whitelist,
            customAiScanPackages = aiScan,
            excludedAiScanPackages = excludedAiScan,
            curfewVpnBypassPackages = vpnBypass,
            protectedAppPackages = protectedApps,
            browserFilterMode = browserFilterMode,
            isFullSystemFilteringEnabled = isFullSystemFilteringEnabled,
            customBlockedUrls = customBlockedUrls,
            customAllowedUrls = customAllowedUrls,
            dnsHost = dns,
            isYouTubeRestrictedModeEnabled = ytRestricted,
            isForceGoogleSearchEnabled = isForceGoogleSearchEnabled,
            isAdBlockingEnabled = adBlocking,
            isLocalVpnFallbackEnabled = localVpnFallback,
            isTelegramWebBlocked = tgBlocked,
            isBlockExternalVpnEnabled = blockExternalVpn,
            guardianUid = gUid, guardianName = gName,
            isSupervised = supervised,
            isSelfControlAllowed = isSelfControlAllowed,
            selfControlCurfewAllowed = selfControlCurfewAllowed,
            selfControlWebAllowed = selfControlWebAllowed,
            selfControlAppsAllowed = selfControlAppsAllowed,
            selfControlWaqfaAllowed = selfControlWaqfaAllowed,
            selfControlNewAppsAllowed = selfControlNewAppsAllowed,
            isDateTimeLocked = isDateTimeLocked,
            isClearAppDataAllowed = isClearAppDataAllowed,
            isDualAppsAllowed = isDualAppsAllowed,
            isGalaxyStoreVisible = isGalaxyStoreVisible,
            isBackgroundKeepAliveEnabled = isBackgroundKeepAliveEnabled,
            isRecentsLockGuardEnabled = isRecentsLockGuardEnabled,
            isTetheringBlocked = isTetheringBlocked,
            timeZoneId = timeZoneId, lastHeartbeat = lastHeartbeat,
            breakoutStatus = breakoutStatus,
            breakoutRequestedAt = breakoutRequestedAt, breakoutUnlockAt = breakoutUnlockAt,
            deactivationStatus = deactivationStatus,
            deactivationRequestedAt = deactivationRequestedAt, deactivationUnlockAt = deactivationUnlockAt,
            deactivationHasQr = deactivationHasQr,
            guardianPolicySnapshot = guardianPolicySnapshot,
            lastSelfModifiedAt = lastSelfModifiedAt,
            waqfaConfig = waqfa,
            pageShieldConfig = pageShield,
            selfControlPageShieldAllowed = selfControlPageShieldAllowed,
            wordShieldConfig = wordShield,
            selfControlWordShieldAllowed = selfControlWordShieldAllowed,
            hiddenBrowserShieldConfig = hiddenBrowserShield,
            unmanagedBrowserGuardConfig = unmanagedBrowserGuard,
            selfControlHiddenBrowserAllowed = selfControlHiddenBrowserAllowed,
            appTimerConfig = appTimer,
            appScheduleConfig = appSchedule,
            version = version, updatedAt = updatedAt,
            remoteSelfControlResetRequestedAt = remoteResetAt,
            remoteSelfControlResetTarget = remoteSelfControlResetTarget,
            remoteTeardownRequestedAt = remoteTeardownAt,
            wardHasAccessibilityService = wardHasAccessibilityService,
            wardHasUsageStats = wardHasUsageStats,
            wardCanWriteSecureSettings = wardCanWriteSecureSettings,
            wardLocalVpnFallbackActive = wardLocalVpnFallbackActive,
            wardCapabilitiesUpdatedAt = wardCapabilitiesUpdatedAt,
            wardA11yTamperAt = wardA11yTamperAt,
            wardSdkInt = wardSdkInt,
            wardNeedsGalaxyStoreKsp = wardNeedsGalaxyStoreKsp,
            wardHasKnoxServicePlugin = wardHasKnoxServicePlugin,
            wardSupportsDualApps = wardSupportsDualApps,
            fortressesConfig = fortressesConfig,
            selfControlFortressesAllowed = selfControlFortressesAllowed,
            selfControlFortressUnlockAllowed = selfControlFortressUnlockAllowed,
            selfControlOtherSettingsAllowed = selfControlOtherSettingsAllowed,
            selfControlLockSettingsAllowed = selfControlLockSettingsAllowed,
            remoteModeUnlockTarget = remoteModeUnlockTarget,
            remoteModeUnlockRequestedAt = remoteModeUnlockRequestedAt,
            wardActiveFortressId = wardActiveFortressId,
            wardActiveFortressName = wardActiveFortressName,
            wardActiveFortressIsEmergency = wardActiveFortressIsEmergency,
            wardActiveFortressEndsAtWall = wardActiveFortressEndsAtWall,
            wardIsCurfewActiveNow = wardIsCurfewActiveNow,
            wardActiveModesUpdatedAt = wardActiveModesUpdatedAt,
            wardActiveLockTypes = wardActiveLockTypes,
            wardLockCombinationMode = wardLockCombinationMode,
            wardTimeLockUnlockAtMs = wardTimeLockUnlockAtMs,
            wardEmergencyRecoveryLocks = wardEmergencyRecoveryLocks,
            wardLockedOptionIds = wardLockedOptionIds,
            curfewAppMode = curfewAppMode,
            customCurfewBlacklistPackages = customCurfewBlacklistPackages,
            guardianLockedTargets = guardianLockedTargets
        )
    }
}
