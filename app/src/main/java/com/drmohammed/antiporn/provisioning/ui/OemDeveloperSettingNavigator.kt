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
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import timber.log.Timber

/**
 * Navigates directly to highlighted Developer Options preferences (such as
 * "Disable permission monitoring", Xiaomi "Security settings", or "Wireless debugging")
 * with safe multi-tier fallback cascades across OEM Settings implementations.
 */
object OemDeveloperSettingNavigator {

    private const val TAG = "AntiPorn_DevNav"

    const val KEY_DISABLE_PERMISSION_MONITOR = "disable_permission_monitor"
    const val KEY_TOGGLE_ADB_WIRELESS = "toggle_adb_wireless"
    const val KEY_XIAOMI_ENABLE_ADB = "enable_adb"

    private const val EXTRA_FRAGMENT_ARGS_KEY = ":settings:fragment_args_key"
    private const val EXTRA_SHOW_FRAGMENT_ARGS = ":settings:show_fragment_args"
    private const val ACTION_QS_TILE_PREFERENCES = "android.service.quicksettings.action.QS_TILE_PREFERENCES"
    private const val SETTINGS_PKG = "com.android.settings"
    private const val WIRELESS_DEBUGGING_TILE_CLS =
        "com.android.settings.development.qstile.DevelopmentTiles\$WirelessDebugging"

    @VisibleForTesting
    internal fun resolvePermissionMonitorKey(
        oemType: OemPermissionType? = null,
        isXiaomiDevice: Boolean = OemProvisioningHelper.isXiaomi()
    ): String = when {
        oemType == OemPermissionType.XIAOMI_SECURITY_SETTINGS -> KEY_XIAOMI_ENABLE_ADB
        oemType == null && isXiaomiDevice -> KEY_XIAOMI_ENABLE_ADB
        else -> KEY_DISABLE_PERMISSION_MONITOR
    }

    @VisibleForTesting
    internal data class HighlightedDevOptionsSpec(
        val action: String,
        val flags: Int,
        val preferenceKey: String
    )

    @VisibleForTesting
    internal fun buildHighlightedDevOptionsSpec(
        preferenceKey: String,
        inMultiWindow: Boolean
    ): HighlightedDevOptionsSpec {
        val adjacentFlag = if (inMultiWindow) Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT else 0
        return HighlightedDevOptionsSpec(
            action = Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or adjacentFlag,
            preferenceKey = preferenceKey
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

    fun buildHighlightedDevOptionsIntent(preferenceKey: String, inMultiWindow: Boolean): Intent {
        val spec = buildHighlightedDevOptionsSpec(preferenceKey, inMultiWindow)
        val args = Bundle().apply { putString(EXTRA_FRAGMENT_ARGS_KEY, spec.preferenceKey) }
        return Intent(spec.action).apply {
            flags = spec.flags
            putExtra(EXTRA_FRAGMENT_ARGS_KEY, spec.preferenceKey)
            putExtra(EXTRA_SHOW_FRAGMENT_ARGS, args)
        }
    }

    fun openPermissionMonitorSetting(
        activity: AppCompatActivity,
        oemType: OemPermissionType? = null
    ) {
        if (!isActivityActive(activity)) return
        val inMultiWindow = readMultiWindowMode(activity)
        val preferenceKey = resolvePermissionMonitorKey(oemType)
        val candidates = listOf(
            buildHighlightedDevOptionsIntent(preferenceKey, inMultiWindow),
            buildPlainDevOptionsIntent(inMultiWindow),
            buildSettingsFallbackIntent(inMultiWindow)
        )
        launchSettingsCandidates(activity, candidates)
    }

    fun openWirelessDebuggingHighlighted(activity: AppCompatActivity) {
        if (!isActivityActive(activity)) return
        val inMultiWindow = readMultiWindowMode(activity)
        val candidates = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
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
        candidates.add(buildHighlightedDevOptionsIntent(KEY_TOGGLE_ADB_WIRELESS, inMultiWindow))
        candidates.add(buildPlainDevOptionsIntent(inMultiWindow))
        candidates.add(buildSettingsFallbackIntent(inMultiWindow))

        launchSettingsCandidates(activity, candidates)
    }

    fun openWirelessDebuggingAdjacent(activity: AppCompatActivity) {
        if (!isActivityActive(activity)) return
        val candidates = listOf(
            buildHighlightedDevOptionsIntent(KEY_TOGGLE_ADB_WIRELESS, inMultiWindow = true),
            buildPlainDevOptionsIntent(inMultiWindow = true),
            buildSettingsFallbackIntent(inMultiWindow = true)
        )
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
