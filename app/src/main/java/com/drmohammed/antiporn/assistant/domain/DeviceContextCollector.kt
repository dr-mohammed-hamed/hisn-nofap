package com.drmohammed.antiporn.assistant.domain

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import androidx.core.content.pm.PackageInfoCompat
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.ota.channel.OtaChannelManager
import org.json.JSONObject
import timber.log.Timber
import java.util.Locale

/**
 * STRICT ALLOWLIST-ONLY device diagnostics collector for the AI Assistant.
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
            "isAppLimitsEnabled"
        ) + ACTIVATION_COACH_ALLOWED_KEYS
    }
}

object DeviceContextCollector {

    private const val TAG = "Hisn_DeviceContext"

    fun collect(
        context: Context,
        hasAnySelfControlLock: Boolean = false
    ): DeviceContextSnapshot {
        val appContext = context.applicationContext
        val (versionName, versionCode) = resolveVersionInfo(appContext)
        val policy = runCatching {
            PolicyRepository.getInstance(appContext).getCurrentPolicy()
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed to read policy snapshot for device context")
        }.getOrDefault(DevicePolicyBundle.defaultPolicy())

        val isWordShieldActive = policy.wordShieldConfig.isEffectivelyActive()
        val isPageShieldActive = policy.pageShieldConfig.isEnabled &&
            policy.pageShieldConfig.appPolicies.values.any { it.enabledPageIds.isNotEmpty() }
        val isWaqfaActive = policy.waqfaConfig.isEnabled && policy.waqfaConfig.targetPackages.isNotEmpty()
        val isAppLimitsActive = policy.appTimerConfig.isEffectivelyActive() ||
            policy.appScheduleConfig.isEffectivelyActive()

        return DeviceContextSnapshot(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            androidVersion = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            appVersionName = versionName,
            appVersionCode = versionCode,
            channel = runCatching { OtaChannelManager.getChannel(appContext).wireName }
                .onFailure { Timber.tag(TAG).w(it, "Failed to read OTA channel") }
                .getOrDefault("stable"),
            isDeviceOwner = runCatching { ProtectionEngine.isDeviceOwner(appContext) }
                .onFailure { Timber.tag(TAG).w(it, "Failed to check Device Owner") }
                .getOrDefault(false),
            isAccessibilityEnabled = runCatching {
                HisnAccessibilityService.instance != null ||
                    AccessibilitySelfActivator.isServiceEnabledInSettings(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "Failed to check Accessibility state") }
                .getOrDefault(false),
            isAccessibilityRequired = runCatching {
                AccessibilityPolicyCoordinator.isAccessibilityRequired(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "Failed to check Accessibility requirement") }
                .getOrDefault(false),
            hasWriteSecureSettings = runCatching {
                AccessibilitySelfActivator.canWriteSecureSettings(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "Failed to check WRITE_SECURE_SETTINGS") }
                .getOrDefault(false),
            isPrivateDnsActive = isPrivateDnsHostnameActive(appContext),
            isVpnActive = isVpnTransportActive(appContext),
            isIgnoringBatteryOptimizations = runCatching {
                BatteryExemptionHelper.isIgnoringBatteryOptimizations(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "Failed to check battery exemption") }
                .getOrDefault(false),
            isCurfewActive = runCatching {
                CurfewEnforcer.isEffectiveCurfewActive(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "Failed to check curfew state") }
                .getOrDefault(false),
            isFortressActive = runCatching {
                FortressSessionController.isFortressActive(appContext)
            }.onFailure { Timber.tag(TAG).w(it, "Failed to check fortress state") }
                .getOrDefault(false),
            language = Locale.getDefault().language.ifBlank { "ar" },
            isCurfewEnabled = policy.isCurfewEnabled || policy.isWeekendCurfewEnabled,
            isWaqfaEnabled = isWaqfaActive,
            isWordShieldEnabled = isWordShieldActive,
            isPageShieldEnabled = isPageShieldActive,
            isHiddenBrowserShieldEnabled = policy.hiddenBrowserShieldConfig.isEffectivelyActive(),
            isYouTubeRestrictedEnabled = policy.isYouTubeRestrictedModeEnabled,
            isNewInstallsLocked = policy.lockNewInstallsUntilApproved,
            isDateTimeLocked = policy.isDateTimeLocked,
            isClearAppDataBlocked = !policy.isClearAppDataAllowed,
            isSupervised = policy.isSupervised,
            hasSelfControlLocks = hasAnySelfControlLock,
            isAppLimitsEnabled = isAppLimitsActive
        )
    }

    private fun isPrivateDnsHostnameActive(context: Context): Boolean {
        return runCatching {
            val mode = Settings.Global.getString(context.contentResolver, "private_dns_mode").orEmpty()
            val specifier = Settings.Global.getString(context.contentResolver, "private_dns_specifier").orEmpty()
            if (mode.equals("hostname", ignoreCase = true) && specifier.isNotBlank()) {
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val activeNet = cm?.activeNetwork
                val lp = if (activeNet != null) cm.getLinkProperties(activeNet) else null
                if (lp != null && lp.isPrivateDnsActive && !lp.privateDnsServerName.isNullOrBlank()) {
                    return true
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun resolveVersionInfo(context: Context): Pair<String, Long> {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val name = info.versionName ?: "unknown"
            val code = PackageInfoCompat.getLongVersionCode(info)
            name to code
        }.getOrDefault("unknown" to 0L)
    }

    private fun isVpnTransportActive(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNet = cm.activeNetwork
            if (activeNet != null &&
                cm.getNetworkCapabilities(activeNet)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            ) {
                return true
            }
            @Suppress("DEPRECATION")
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)
    }
}
