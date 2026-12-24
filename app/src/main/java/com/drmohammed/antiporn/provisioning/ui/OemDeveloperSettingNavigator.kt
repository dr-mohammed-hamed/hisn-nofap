package com.drmohammed.antiporn.provisioning.ui

import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.profiles.ActivationProfileRegistry
import com.drmohammed.antiporn.provisioning.profiles.DeviceActivationProfile
import com.drmohammed.antiporn.provisioning.profiles.OemFamily
import com.drmohammed.antiporn.provisioning.profiles.specs.HonorHuaweiProfiles
import com.drmohammed.antiporn.provisioning.profiles.specs.OplusProfiles
import com.drmohammed.antiporn.provisioning.profiles.specs.XiaomiProfiles
import timber.log.Timber

/**
 * Navigates directly to highlighted Developer Options preferences (such as
 * "Disable permission monitoring", Xiaomi "Security settings", or "Wireless debugging")
 * with safe multi-tier fallback cascades across OEM Settings implementations.
 */
object OemDeveloperSettingNavigator {

    private const val TAG = "AntiPorn_DevNav"

    const val KEY_OPLUS_PROHIBIT_MONITOR = OplusProfiles.KEY_OPLUS_PROHIBIT_MONITOR
    const val KEY_XIAOMI_ADB_INPUT = XiaomiProfiles.KEY_XIAOMI_ADB_INPUT
    const val KEY_XIAOMI_ADB_INSTALL = XiaomiProfiles.KEY_XIAOMI_ADB_INSTALL
    const val KEY_HONOR_WIRELESS_DEBUGGING = HonorHuaweiProfiles.KEY_HONOR_WIRELESS_DEBUGGING
    const val KEY_HUAWEI_ALLOW_CHARGING_ADB = HonorHuaweiProfiles.KEY_ALLOW_CHARGING_ADB
    const val KEY_HUAWEI_ADB_INSTALL_CONFIRM = HonorHuaweiProfiles.KEY_ADB_INSTALL_NEED_CONFIRM
    const val KEY_TOGGLE_ADB_WIRELESS = "toggle_adb_wireless"
    const val EXTRA_OPLUS_CATEGORY_HIGHLIGHTED = OplusProfiles.EXTRA_OPLUS_CATEGORY_HIGHLIGHTED

    private const val EXTRA_FRAGMENT_ARGS_KEY = ":settings:fragment_args_key"
    private const val EXTRA_SHOW_FRAGMENT_ARGS = ":settings:show_fragment_args"
    private const val ACTION_QS_TILE_PREFERENCES = "android.service.quicksettings.action.QS_TILE_PREFERENCES"
    private const val SETTINGS_PKG = "com.android.settings"
    private const val WIRELESS_DEBUGGING_TILE_CLS =
        "com.android.settings.development.qstile.DevelopmentTiles\$WirelessDebugging"

    internal fun resolvePermissionMonitorKey(
        oemType: OemPermissionType? = null,
        profile: DeviceActivationProfile = ActivationProfileRegistry.currentProfile()
    ): String? = when (oemType) {
        OemPermissionType.XIAOMI_SECURITY_SETTINGS -> KEY_XIAOMI_ADB_INPUT
        OemPermissionType.REALME_OPPO_PERMISSION_MONITORING -> KEY_OPLUS_PROHIBIT_MONITOR
        OemPermissionType.SAMSUNG_AUTO_BLOCKER -> null
        null -> profile.primaryPermissionGate?.highlightKey
            ?: if (profile.oemFamily == OemFamily.XIAOMI) KEY_XIAOMI_ADB_INPUT else null
    }

    internal fun resolveWirelessDebuggingKeys(
        profile: DeviceActivationProfile = ActivationProfileRegistry.currentProfile()
    ): List<String> = profile.navigation.wirelessDebuggingKeys

    @VisibleForTesting
    internal data class HighlightedDevOptionsSpec(
        val action: String,
        val flags: Int,
        val preferenceKey: String,
        val extraBooleans: Map<String, Boolean> = emptyMap()
    )

    @VisibleForTesting
    internal fun buildHighlightedDevOptionsSpec(
        preferenceKey: String,
        inMultiWindow: Boolean,
        extraBooleans: Map<String, Boolean> = emptyMap()
    ): HighlightedDevOptionsSpec {
        val adjacentFlag = if (inMultiWindow) Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT else 0
        return HighlightedDevOptionsSpec(
            action = Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or adjacentFlag,
            preferenceKey = preferenceKey,
            extraBooleans = extraBooleans
        )
    }

    @VisibleForTesting
    internal data class WirelessDebuggingTileSpec(
        val action: String,
        val targetPackage: String,
        val componentPackage: String,
        val componentClass: String,
        val flags: Int
    )

    @VisibleForTesting
    internal fun buildWirelessDebuggingTileSpec(inMultiWindow: Boolean): WirelessDebuggingTileSpec {
        val adjacentFlag = if (inMultiWindow) Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT else 0
        return WirelessDebuggingTileSpec(
            action = ACTION_QS_TILE_PREFERENCES,
            targetPackage = SETTINGS_PKG,
            componentPackage = SETTINGS_PKG,
            componentClass = WIRELESS_DEBUGGING_TILE_CLS,
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or adjacentFlag
        )
    }

    fun buildHighlightedDevOptionsIntent(
        preferenceKey: String,
        inMultiWindow: Boolean,
        extraBooleans: Map<String, Boolean> = emptyMap()
    ): Intent {
        val spec = buildHighlightedDevOptionsSpec(preferenceKey, inMultiWindow, extraBooleans)
        val args = Bundle().apply { putString(EXTRA_FRAGMENT_ARGS_KEY, spec.preferenceKey) }
        return Intent(spec.action).apply {
            flags = spec.flags
            putExtra(EXTRA_FRAGMENT_ARGS_KEY, spec.preferenceKey)
            putExtra(EXTRA_SHOW_FRAGMENT_ARGS, args)
            spec.extraBooleans.forEach { (key, value) -> putExtra(key, value) }
        }
    }

    fun openPermissionMonitorSetting(
        activity: AppCompatActivity,
        oemType: OemPermissionType? = null
    ) {
        if (!isActivityActive(activity)) return
        val profile = ActivationProfileRegistry.currentProfile(activity)
        if (oemType == OemPermissionType.SAMSUNG_AUTO_BLOCKER ||
            (oemType == null && profile.checksSamsungAutoBlocker)
        ) {
            openSamsungAutoBlockerOrSecuritySettings(activity)
            return
        }
        val inMultiWindow = readMultiWindowMode(activity)
        if (!profile.navigation.supportsHighlightNavigation) {
            // Transient Toast survives immediately navigating away to system Settings.
            Toast.makeText(
                activity.applicationContext,
                R.string.provisioning_oem_coloros6_manual_scroll_hint,
                Toast.LENGTH_LONG
            ).show()
            launchSettingsCandidates(
                activity,
                listOf(
                    buildPlainDevOptionsIntent(inMultiWindow),
                    buildSettingsFallbackIntent(inMultiWindow)
                )
            )
            return
        }
        val preferenceKey = resolvePermissionMonitorKey(oemType, profile)
        val candidates = buildList {
            if (preferenceKey != null) {
                add(
                    buildHighlightedDevOptionsIntent(
                        preferenceKey = preferenceKey,
                        inMultiWindow = inMultiWindow,
                        extraBooleans = profile.navigation.extraHighlightBooleans
                    )
                )
            }
            add(buildPlainDevOptionsIntent(inMultiWindow))
            add(buildSettingsFallbackIntent(inMultiWindow))
        }
        launchSettingsCandidates(activity, candidates)
    }

    fun openSamsungAutoBlockerOrSecuritySettings(activity: AppCompatActivity) {
        if (!isActivityActive(activity)) return
        val inMultiWindow = readMultiWindowMode(activity)
        val adjacentFlag = if (inMultiWindow) Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT else 0
        val securityIntent = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or adjacentFlag
        }
        launchSettingsCandidates(
            activity,
            listOf(securityIntent, buildSettingsFallbackIntent(inMultiWindow))
        )
    }

    fun openWirelessDebuggingHighlighted(activity: AppCompatActivity) {
        if (!isActivityActive(activity)) return
        val inMultiWindow = readMultiWindowMode(activity)
        val profile = ActivationProfileRegistry.currentProfile(activity)
        val candidates = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && profile.navigation.supportsQsTileWirelessShortcut) {
            val tileSpec = buildWirelessDebuggingTileSpec(inMultiWindow)
            candidates.add(
                Intent(tileSpec.action).apply {
                    setPackage(tileSpec.targetPackage)
                    putExtra(
                        Intent.EXTRA_COMPONENT_NAME,
                        ComponentName(tileSpec.componentPackage, tileSpec.componentClass)
                    )
                    flags = tileSpec.flags
                }
            )
        }
        resolveWirelessDebuggingKeys(profile).firstOrNull()?.let { key ->
            candidates.add(buildHighlightedDevOptionsIntent(key, inMultiWindow))
        }
        candidates.add(buildPlainDevOptionsIntent(inMultiWindow))
        candidates.add(buildSettingsFallbackIntent(inMultiWindow))

        launchSettingsCandidates(activity, candidates)
    }

    fun openWirelessDebuggingAdjacent(activity: AppCompatActivity) {
        if (!isActivityActive(activity)) return
        val profile = ActivationProfileRegistry.currentProfile(activity)
        val candidates = buildList {
            resolveWirelessDebuggingKeys(profile).firstOrNull()?.let { key ->
                add(buildHighlightedDevOptionsIntent(key, inMultiWindow = true))
            }
            add(buildPlainDevOptionsIntent(inMultiWindow = true))
            add(buildSettingsFallbackIntent(inMultiWindow = true))
        }
        launchSettingsCandidates(activity, candidates)
    }

    private fun launchSettingsCandidates(activity: AppCompatActivity, candidates: List<Intent>) {
        launchWithFallback(
            candidates = candidates,
            describe = { it.action },
            startAction = { intent -> activity.startActivity(intent) },
            onAllFailed = {
                if (isActivityActive(activity)) {
                    Toast.makeText(
                        activity.applicationContext,
                        R.string.toast_open_settings_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    private fun isActivityActive(activity: AppCompatActivity): Boolean =
        !activity.isFinishing && !activity.isDestroyed

    private fun readMultiWindowMode(activity: AppCompatActivity): Boolean =
        runCatching { activity.isInMultiWindowMode }
            .onFailure { Timber.tag(TAG).w(it, "Failed reading activity multi-window mode") }
            .getOrDefault(false)

    @VisibleForTesting
    internal fun <T> launchWithFallback(
        candidates: List<T>,
        describe: (T) -> String? = { it?.toString() },
        startAction: (T) -> Unit,
        onAllFailed: () -> Unit
    ): Boolean {
        for (candidate in candidates) {
            try {
                startAction(candidate)
                return true
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed launching settings intent: %s", describe(candidate))
            }
        }
        onAllFailed()
        return false
    }

    private fun buildPlainDevOptionsIntent(inMultiWindow: Boolean): Intent {
        val adjacentFlag = if (inMultiWindow) Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT else 0
        return Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or adjacentFlag
        }
    }

    private fun buildSettingsFallbackIntent(inMultiWindow: Boolean): Intent {
        val adjacentFlag = if (inMultiWindow) Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT else 0
        return Intent(Settings.ACTION_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or adjacentFlag
        }
    }
}
