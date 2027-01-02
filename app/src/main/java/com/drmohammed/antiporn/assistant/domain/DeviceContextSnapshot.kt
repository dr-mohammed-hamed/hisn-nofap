package com.drmohammed.antiporn.assistant.domain

import org.json.JSONObject

/**
 * STRICT ALLOWLIST-ONLY device diagnostics snapshot for the AI Assistant.
 *
 * ZERO PII: Never collects Google account email, phone number, installed app packages,
 * blocked URLs, blocked keywords, guardian/ward UIDs, or any chat/usage history.
 */
data class DeviceContextSnapshot(
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int,
    val appVersionName: String,
    val appVersionCode: Long,
    val channel: String,
    val isDeviceOwner: Boolean,
    val isAccessibilityEnabled: Boolean,
    val isAccessibilityRequired: Boolean = false,
    val hasWriteSecureSettings: Boolean = false,
    val isPrivateDnsActive: Boolean = false,
    val isVpnActive: Boolean,
    val isIgnoringBatteryOptimizations: Boolean,
    val isCurfewActive: Boolean,
    val isFortressActive: Boolean,
    val language: String,
    val isCurfewEnabled: Boolean = false,
    val isWaqfaEnabled: Boolean = false,
    val isWordShieldEnabled: Boolean = false,
    val isPageShieldEnabled: Boolean = false,
    val isHiddenBrowserShieldEnabled: Boolean = false,
    val isYouTubeRestrictedEnabled: Boolean = false,
    val isNewInstallsLocked: Boolean = false,
    val isDateTimeLocked: Boolean = false,
    val isClearAppDataBlocked: Boolean = false,
    val isSupervised: Boolean = false,
    val hasSelfControlLocks: Boolean = false,
    val isAppLimitsEnabled: Boolean = false,
    val plusStatus: String = "none",
    val isAppLockEnabled: Boolean = false,
    val isStealthIconActive: Boolean = false,
    val networkHealthStatus: String = "healthy",
    val isDataSaverActive: Boolean = false,
    val dnsModeSummary: String = "off",
    val isFullSystemFilteringEnabled: Boolean = false,
    val isAdBlockingEnabled: Boolean = false,
    val browserFilterMode: String = "off",
    val isCoreWallLocked: Boolean = false,
    val activeLockCount: Int = 0,
    val hasEmergencyRecoveryPending: Boolean = false,
    val isRecentsLockGuardEnabled: Boolean = false,
    val isBackgroundKeepAliveEnabled: Boolean = false,
    val lastActivationErrorCode: String = "",
    val isBankingCloakConfigured: Boolean = false,
    val activationCoachExtras: Map<String, Any> = emptyMap()
) {
    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("manufacturer", manufacturer)
        put("model", model)
        put("androidVersion", androidVersion)
        put("sdkInt", sdkInt)
        put("appVersionName", appVersionName)
        put("appVersionCode", appVersionCode)
        put("channel", channel)
        put("isDeviceOwner", isDeviceOwner)
        put("isAccessibilityEnabled", isAccessibilityEnabled)
        put("isAccessibilityRequired", isAccessibilityRequired)
        put("hasWriteSecureSettings", hasWriteSecureSettings)
        put("isPrivateDnsActive", isPrivateDnsActive)
        put("isVpnActive", isVpnActive)
        put("isIgnoringBatteryOptimizations", isIgnoringBatteryOptimizations)
        put("isCurfewActive", isCurfewActive)
        put("isFortressActive", isFortressActive)
        put("language", language)
        put("isCurfewEnabled", isCurfewEnabled)
        put("isWaqfaEnabled", isWaqfaEnabled)
        put("isWordShieldEnabled", isWordShieldEnabled)
        put("isPageShieldEnabled", isPageShieldEnabled)
        put("isHiddenBrowserShieldEnabled", isHiddenBrowserShieldEnabled)
        put("isYouTubeRestrictedEnabled", isYouTubeRestrictedEnabled)
        put("isNewInstallsLocked", isNewInstallsLocked)
        put("isDateTimeLocked", isDateTimeLocked)
        put("isClearAppDataBlocked", isClearAppDataBlocked)
        put("isSupervised", isSupervised)
        put("hasSelfControlLocks", hasSelfControlLocks)
        put("isAppLimitsEnabled", isAppLimitsEnabled)
        put("plusStatus", plusStatus)
        put("isAppLockEnabled", isAppLockEnabled)
        put("isStealthIconActive", isStealthIconActive)
        put("networkHealthStatus", networkHealthStatus)
        put("isDataSaverActive", isDataSaverActive)
        put("dnsModeSummary", dnsModeSummary)
        put("isFullSystemFilteringEnabled", isFullSystemFilteringEnabled)
        put("isAdBlockingEnabled", isAdBlockingEnabled)
        put("browserFilterMode", browserFilterMode)
        put("isCoreWallLocked", isCoreWallLocked)
        put("activeLockCount", activeLockCount.coerceAtLeast(0))
        put("hasEmergencyRecoveryPending", hasEmergencyRecoveryPending)
        put("isRecentsLockGuardEnabled", isRecentsLockGuardEnabled)
        put("isBackgroundKeepAliveEnabled", isBackgroundKeepAliveEnabled)
        if (lastActivationErrorCode.isNotBlank()) {
            put("lastActivationErrorCode", lastActivationErrorCode.take(MAX_EXTRA_STRING_LEN))
        }
        put("isBankingCloakConfigured", isBankingCloakConfigured)
        activationCoachExtras.forEach { (key, value) ->
            if (key in ACTIVATION_COACH_ALLOWED_KEYS) {
                when (value) {
                    is Boolean -> put(key, value)
                    is Double -> if (value.isFinite()) put(key, value)
                    is Float -> if (value.isFinite()) put(key, value.toDouble())
                    is Number -> put(key, value)
                    is String -> put(key, value.take(MAX_EXTRA_STRING_LEN))
                }
            }
        }
    }

    fun toJsonString(): String = toJsonObject().toString()

    companion object {
        private const val MAX_EXTRA_STRING_LEN = 200

        val ACTIVATION_COACH_ALLOWED_KEYS: Set<String> = setOf(
            "oemBrand",
            "romSkin",
            "systemLocale",
            "wizardStep",
            "isWifiConnected",
            "isDevOptionsEnabled",
            "isWirelessAdbEnabled",
            "hasPairingPort",
            "notifReadiness",
            "hasConflictingProfile",
            "lastProvisioningErrorCode",
            "coachRetryCount"
        )

        val ALLOWED_KEYS: Set<String> = setOf(
            "manufacturer",
            "model",
            "androidVersion",
            "sdkInt",
            "appVersionName",
            "appVersionCode",
            "channel",
            "isDeviceOwner",
            "isAccessibilityEnabled",
            "isAccessibilityRequired",
            "hasWriteSecureSettings",
            "isPrivateDnsActive",
            "isVpnActive",
            "isIgnoringBatteryOptimizations",
            "isCurfewActive",
            "isFortressActive",
            "language",
            "isCurfewEnabled",
            "isWaqfaEnabled",
            "isWordShieldEnabled",
            "isPageShieldEnabled",
            "isHiddenBrowserShieldEnabled",
            "isYouTubeRestrictedEnabled",
            "isNewInstallsLocked",
            "isDateTimeLocked",
            "isClearAppDataBlocked",
            "isSupervised",
            "hasSelfControlLocks",
            "isAppLimitsEnabled",
            "plusStatus",
            "isAppLockEnabled",
            "isStealthIconActive",
            "networkHealthStatus",
            "isDataSaverActive",
            "dnsModeSummary",
            "isFullSystemFilteringEnabled",
            "isAdBlockingEnabled",
            "browserFilterMode",
            "isCoreWallLocked",
            "activeLockCount",
            "hasEmergencyRecoveryPending",
            "isRecentsLockGuardEnabled",
            "isBackgroundKeepAliveEnabled",
            "lastActivationErrorCode",
            "isBankingCloakConfigured"
        ) + ACTIVATION_COACH_ALLOWED_KEYS
    }
}
