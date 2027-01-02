package com.drmohammed.antiporn.banking

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.settings.SafeSecureSettingsGateway
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber

/**
 * Safely attempts to disable ADB and Developer Options on explicit user request
 * (post-provisioning or inside BankingAppsBottomSheet) so banking apps open cleanly.
 * NEVER sets DISALLOW_DEBUGGING_FEATURES or DISALLOW_CONFIG_DEVELOPER_OPTIONS.
 */
object DeveloperOptionsDisabler {

    private const val TAG = "AntiPorn_DevOptsDisabler"

    enum class DisableOutcome {
        ALREADY_DISABLED,
        DISABLED_SILENTLY,
        FALLBACK_OPENED_SETTINGS,
        FAILED
    }

    @VisibleForTesting
    @Volatile
    internal var isEnabledChecker: ((Context) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var dpmGlobalWriteAction: ((Context, String, String) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var settingsGlobalWriteAction: ((Context, String, Int) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var openSettingsAction: ((Context) -> Boolean)? = null

    /**
     * Attempts to disable ADB and Developer Options silently on a background/IO thread without
     * launching any UI activity. Callers on the Main thread should call [openDeveloperSettings]
     * if this returns [DisableOutcome.FAILED].
     */
    fun tryDisableSilently(context: Context): DisableOutcome {
        val appCtx = context.applicationContext ?: context
        val checkEnabled = isEnabledChecker ?: { BankingCloakManager.isDeveloperOptionsEnabled(it) }
        if (!checkEnabled(appCtx)) {
            return DisableOutcome.ALREADY_DISABLED
        }

        val keys = listOf(
            Settings.Global.ADB_ENABLED,
            "adb_wifi_enabled",
            Settings.Global.DEVELOPMENT_SETTINGS_ENABLED
        )

        for (key in keys) {
            val dpmWritten = try {
                val override = dpmGlobalWriteAction
                if (override != null) {
                    override(appCtx, key, "0")
                } else if (SafeDpmGateway.isDeviceOwner(appCtx)) {
                    SafeDpmGateway.setGlobalSettingBlocking(appCtx, key, "0").isSuccess
                } else {
                    false
                }
            } catch (se: SecurityException) {
                Timber.tag(TAG).w(se, "SecurityException writing $key via DPM")
                false
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed writing $key via DPM")
                false
            }

            if (!dpmWritten) {
                try {
                    val override = settingsGlobalWriteAction
                    if (override != null) {
                        override(appCtx, key, 0)
                    } else {
                        SafeSecureSettingsGateway.putGlobalIntIfChanged(appCtx, key, 0)
                    }
                } catch (se: SecurityException) {
                    Timber.tag(TAG).w(se, "SecurityException writing $key via Settings.Global")
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed writing $key via Settings.Global")
                }
            }
        }

        if (!checkEnabled(appCtx)) {
            BlackBoxRecorder.recordBanking(appCtx, "DEV_OPTIONS_DISABLED_SILENTLY", isSuccess = true)
            return DisableOutcome.DISABLED_SILENTLY
        }

        return DisableOutcome.FAILED
    }

    fun disableOrOpenSettings(context: Context): DisableOutcome {
        val appCtx = context.applicationContext ?: context
        val silentOutcome = tryDisableSilently(appCtx)
        if (silentOutcome != DisableOutcome.FAILED) {
            return silentOutcome
        }

        val opened = openDeveloperSettings(context)
        BlackBoxRecorder.recordBanking(
            appCtx,
            "DEV_OPTIONS_FALLBACK_SETTINGS",
            isSuccess = opened,
            details = "opened=$opened"
        )
        return if (opened) DisableOutcome.FALLBACK_OPENED_SETTINGS else DisableOutcome.FAILED
    }

    fun buildDeveloperSettingsIntent(context: Context): Intent {
        return Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun openDeveloperSettings(context: Context): Boolean {
        openSettingsAction?.let { return it(context) }
        return try {
            val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed opening ACTION_APPLICATION_DEVELOPMENT_SETTINGS; falling back to Settings")
            try {
                val fallback = Intent(Settings.ACTION_SETTINGS).apply {
                    if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallback)
                true
            } catch (ex: Exception) {
                Timber.tag(TAG).e(ex, "Failed opening system settings fallback")
                false
            }
        }
    }

    @VisibleForTesting
    fun resetForTesting() {
        isEnabledChecker = null
        dpmGlobalWriteAction = null
        settingsGlobalWriteAction = null
        openSettingsAction = null
    }
}
