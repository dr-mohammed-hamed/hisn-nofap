package com.drmohammed.antiporn.assistant.domain

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import timber.log.Timber
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.ota.channel.OtaChannelManager
import org.json.JSONObject
import java.util.Locale

/**
 * STRICT ALLOWLIST-ONLY device diagnostics collector for the AI Assistant.
 *
 * ZERO PII: Never collects Google account email, phone number, installed app packages,
 * guardian/ward UIDs, or any chat/usage history.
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
    val isVpnActive: Boolean,
    val isIgnoringBatteryOptimizations: Boolean,
    val isCurfewActive: Boolean,
    val isFortressActive: Boolean,
    val language: String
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
        put("isVpnActive", isVpnActive)
        put("isIgnoringBatteryOptimizations", isIgnoringBatteryOptimizations)
        put("isCurfewActive", isCurfewActive)
        put("isFortressActive", isFortressActive)
        put("language", language)
    }

    fun toJsonString(): String = toJsonObject().toString()

    companion object {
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
            "isVpnActive",
            "isIgnoringBatteryOptimizations",
            "isCurfewActive",
            "isFortressActive",
            "language"
        )
    }
}

object DeviceContextCollector {

    private const val TAG = "Hisn_DeviceContext"

    fun collect(context: Context): DeviceContextSnapshot {
        val appContext = context.applicationContext
        val (versionName, versionCode) = resolveVersionInfo(appContext)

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
            language = Locale.getDefault().language.ifBlank { "ar" }
        )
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
