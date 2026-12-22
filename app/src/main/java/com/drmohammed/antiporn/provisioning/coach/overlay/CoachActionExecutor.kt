package com.drmohammed.antiporn.provisioning.coach.overlay

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.drmohammed.antiporn.provisioning.coach.model.CoachAction
import com.drmohammed.antiporn.provisioning.ui.OemDeveloperSettingNavigator
import com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity
import timber.log.Timber

/**
 * Executes zero-agency safe navigation actions suggested by the Activation Coach AI.
 * Never calls DevicePolicyManager or mutates protection policies.
 */
object CoachActionExecutor {

    private const val TAG = "Hisn_CoachAction"
    const val EXTRA_OPEN_SPLIT_GUIDE = "extra_open_split_guide"

    fun execute(
        context: Context,
        action: CoachAction,
        onOpenKeypad: () -> Unit
    ): Boolean {
        return when (action) {
            CoachAction.OPEN_PAIRING_KEYPAD -> {
                onOpenKeypad()
                true
            }
            CoachAction.OPEN_DEV_OPTIONS -> launchFirstAvailable(
                context = context,
                candidates = listOf(
                    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS)
                )
            )
            CoachAction.OPEN_WIRELESS_DEBUGGING -> launchFirstAvailable(
                context = context,
                candidates = listOf(
                    OemDeveloperSettingNavigator.buildHighlightedDevOptionsIntent(
                        OemDeveloperSettingNavigator.KEY_TOGGLE_ADB_WIRELESS,
                        inMultiWindow = false
                    ),
                    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS)
                )
            )
            CoachAction.OPEN_PERMISSION_MONITOR -> launchFirstAvailable(
                context = context,
                candidates = listOf(
                    OemDeveloperSettingNavigator.buildHighlightedDevOptionsIntent(
                        OemDeveloperSettingNavigator.resolvePermissionMonitorKey(),
                        inMultiWindow = false
                    ),
                    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS)
                )
            )
            CoachAction.OPEN_ACCOUNTS -> launchFirstAvailable(
                context = context,
                candidates = listOf(
                    Intent(Settings.ACTION_SYNC_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS)
                )
            )
            CoachAction.OPEN_APP_INFO -> launchFirstAvailable(
                context = context,
                candidates = listOf(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", context.packageName, null)
                    },
                    Intent(Settings.ACTION_SETTINGS)
                )
            )
            CoachAction.OPEN_LANGUAGE_SETTINGS -> launchFirstAvailable(
                context = context,
                candidates = listOf(
                    Intent(Settings.ACTION_LOCALE_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS)
                )
            )
            CoachAction.OPEN_SPLIT_SCREEN_GUIDE -> launchFirstAvailable(
                context = context,
                candidates = listOf(
                    Intent(context, ProvisioningWizardActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        putExtra(EXTRA_OPEN_SPLIT_GUIDE, true)
                    }
                )
            )
        }
    }

    private fun launchFirstAvailable(
        context: Context,
        candidates: List<Intent>
    ): Boolean {
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return true
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed executing coach action intent: %s", intent.action)
            }
        }
        Timber.tag(TAG).e("All coach action fallback intents failed")
        return false
    }
}
