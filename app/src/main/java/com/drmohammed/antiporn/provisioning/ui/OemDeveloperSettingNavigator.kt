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
        val inMultiWindow = activity.isInMultiWindowMode
        val preferenceKey = resolvePermissionMonitorKey(oemType)
        val candidates = listOf(
            buildHighlightedDevOptionsIntent(preferenceKey, inMultiWindow),
            buildPlainDevOptionsIntent(inMultiWindow),
            buildSettingsFallbackIntent(inMultiWindow)
        )
        launchWithFallback(
            candidates = candidates,
            describe = { it.action },
            startAction = { intent -> activity.startActivity(intent) },
            onAllFailed = {
                Toast.makeText(activity, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
            }
        )
    }

    fun openWirelessDebuggingHighlighted(activity: AppCompatActivity) {
        val inMultiWindow = activity.isInMultiWindowMode
        val adjacentFlag = if (inMultiWindow) Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT else 0
        val candidates = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            candidates.add(
                Intent(ACTION_QS_TILE_PREFERENCES).apply {
                    setPackage(SETTINGS_PKG)
                    putExtra(
                        Intent.EXTRA_COMPONENT_NAME,
                        ComponentName(SETTINGS_PKG, WIRELESS_DEBUGGING_TILE_CLS)
                    )
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or adjacentFlag
                }
            )
        }
        candidates.add(buildHighlightedDevOptionsIntent(KEY_TOGGLE_ADB_WIRELESS, inMultiWindow))
        candidates.add(buildPlainDevOptionsIntent(inMultiWindow))
        candidates.add(buildSettingsFallbackIntent(inMultiWindow))

        launchWithFallback(
            candidates = candidates,
            describe = { it.action },
            startAction = { intent -> activity.startActivity(intent) },
            onAllFailed = {
                Toast.makeText(activity, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
            }
        )
    }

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
