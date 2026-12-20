package com.drmohammed.antiporn.provisioning.ui

import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.banking.DeveloperOptionsDisabler
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.engine.LedgerReadResult
import com.drmohammed.antiporn.provisioning.engine.ProvisioningFreezeRecoveryStore
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.hasActiveOrPendingDialog
import com.drmohammed.antiporn.ui.common.showSafely
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manages the W07 optional post-upgrade Developer Options review & disable dialog flow
 * (including freeze-ledger guard, rotation-safe fallback dialog, and notification cleanup)
 * for [SilentActivationUpgradeActivity].
 */
internal class SilentUpgradeDevOptionsHandler(
    private val onFinishWithSuccess: (String?) -> Unit
) {
    var isReviewingDevOptions: Boolean = false
        private set
    var lastPostUpgradeOutcomeName: String? = null
    private var devOptionsDisableJob: Job? = null

    fun saveState(outState: Bundle) {
        outState.putString(KEY_POST_UPGRADE_OUTCOME, lastPostUpgradeOutcomeName)
        outState.putBoolean(KEY_REVIEWING_DEV_OPTIONS, isReviewingDevOptions)
    }

    fun restoreState(savedInstanceState: Bundle) {
        lastPostUpgradeOutcomeName = savedInstanceState.getString(KEY_POST_UPGRADE_OUTCOME)
        isReviewingDevOptions = savedInstanceState.getBoolean(KEY_REVIEWING_DEV_OPTIONS, false)
    }

    fun hasActiveReviewFlow(activity: AppCompatActivity): Boolean {
        if (!isReviewingDevOptions) return false
        val active = activity.supportFragmentManager.hasActiveOrPendingDialog(TAG_DISABLE_DEV_OPTIONS) ||
            activity.supportFragmentManager.hasActiveOrPendingDialog(TAG_DISABLE_DEV_OPTIONS_FAILED) ||
            devOptionsDisableJob?.isActive == true
        if (!active) {
            isReviewingDevOptions = false
        }
        return active
    }

    fun cancelJobs() {
        devOptionsDisableJob?.cancel()
        devOptionsDisableJob = null
    }

    fun cancelReviewNotification(context: Context) {
        runCatching {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?.cancel(NotificationRegistry.EVENT_DEV_OPTIONS_REVIEW_ID)
        }
    }

    fun registerResultListeners(activity: AppCompatActivity) {
        activity.supportFragmentManager.setFragmentResultListener(REQ_DISABLE_DEV_OPTIONS, activity) { _, bundle ->
            val button = bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON)
            if (button == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                devOptionsDisableJob?.cancel()
                devOptionsDisableJob = activity.lifecycleScope.launch {
                    val appCtx = activity.applicationContext
                    val ledgerState = withContext(Dispatchers.IO) {
                        try {
                            ProvisioningFreezeRecoveryStore.readPendingLedgerResult(appCtx)
                        } catch (t: Throwable) {
                            LedgerReadResult.Corrupt(t)
                        }
                    }
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    if (ledgerState !is LedgerReadResult.Empty) {
                        Toast.makeText(
                            activity,
                            R.string.silent_upgrade_dev_opts_kept_for_recovery,
                            Toast.LENGTH_LONG
                        ).show()
                        onFinishWithSuccess(lastPostUpgradeOutcomeName)
                        return@launch
                    }
                    val outcome = withContext(Dispatchers.IO) {
                        DeveloperOptionsDisabler.tryDisableSilently(appCtx)
                    }
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    when (outcome) {
                        DeveloperOptionsDisabler.DisableOutcome.DISABLED_SILENTLY,
                        DeveloperOptionsDisabler.DisableOutcome.ALREADY_DISABLED -> {
                            Toast.makeText(
                                activity,
                                R.string.silent_upgrade_dev_opts_disabled_toast,
                                Toast.LENGTH_SHORT
                            ).show()
                            onFinishWithSuccess(lastPostUpgradeOutcomeName)
                        }
                        DeveloperOptionsDisabler.DisableOutcome.FAILED,
                        DeveloperOptionsDisabler.DisableOutcome.FALLBACK_OPENED_SETTINGS -> {
                            showDisableFailedDialog(activity)
                        }
                    }
                }
            } else {
                onFinishWithSuccess(lastPostUpgradeOutcomeName)
            }
        }

        activity.supportFragmentManager.setFragmentResultListener(REQ_DISABLE_DEV_OPTIONS_FAILED, activity) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                DeveloperOptionsDisabler.openDeveloperSettings(activity)
            }
            onFinishWithSuccess(lastPostUpgradeOutcomeName)
        }
    }

    fun showOptionalDisableDialog(activity: AppCompatActivity): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        cancelReviewNotification(activity)
        val ledgerState = try {
            ProvisioningFreezeRecoveryStore.readPendingLedgerResult(activity.applicationContext)
        } catch (t: Throwable) {
            LedgerReadResult.Corrupt(t)
        }
        if (ledgerState !is LedgerReadResult.Empty) {
            Toast.makeText(activity, R.string.silent_upgrade_dev_opts_kept_for_recovery, Toast.LENGTH_LONG).show()
            onFinishWithSuccess(lastPostUpgradeOutcomeName)
            return true
        }
        isReviewingDevOptions = true
        val resolver = activity.contentResolver
        val devOn = resolver != null && runCatching {
            Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        }.getOrDefault(false)
        val usbOn = resolver != null && runCatching {
            Settings.Global.getInt(resolver, Settings.Global.ADB_ENABLED, 0) == 1
        }.getOrDefault(false)

        if (!devOn && !usbOn) {
            onFinishWithSuccess(lastPostUpgradeOutcomeName)
            return true
        }

        val messageRes = when {
            devOn && usbOn -> R.string.silent_upgrade_dev_opts_review_msg_both
            devOn -> R.string.silent_upgrade_dev_opts_review_msg_dev_only
            else -> R.string.silent_upgrade_dev_opts_review_msg_usb_only
        }
        val shown = activity.supportFragmentManager.showSafely(TAG_DISABLE_DEV_OPTIONS) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_DISABLE_DEV_OPTIONS,
                titleRes = R.string.silent_upgrade_dev_opts_review_title,
                messageRes = messageRes,
                positiveRes = R.string.silent_upgrade_dev_opts_review_btn_turn_off,
                negativeRes = R.string.silent_upgrade_dev_opts_review_btn_keep
            )
        }
        if (!shown) {
            isReviewingDevOptions = false
        }
        return shown
    }

    private fun showDisableFailedDialog(activity: AppCompatActivity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val shown = activity.supportFragmentManager.showSafely(TAG_DISABLE_DEV_OPTIONS_FAILED) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_DISABLE_DEV_OPTIONS_FAILED,
                titleRes = R.string.silent_upgrade_dev_opts_disable_failed_title,
                messageRes = R.string.silent_upgrade_dev_opts_disable_failed_msg,
                positiveRes = R.string.silent_upgrade_dev_opts_btn_open_settings,
                negativeRes = R.string.silent_upgrade_dev_opts_btn_done
            )
        }
        if (!shown) {
            DeveloperOptionsDisabler.openDeveloperSettings(activity)
            onFinishWithSuccess(lastPostUpgradeOutcomeName)
        }
    }

    companion object {
        private const val KEY_POST_UPGRADE_OUTCOME = "state_post_upgrade_outcome"
        private const val KEY_REVIEWING_DEV_OPTIONS = "state_reviewing_dev_options"
        private const val REQ_DISABLE_DEV_OPTIONS = "req_silent_upgrade_disable_dev_options"
        private const val TAG_DISABLE_DEV_OPTIONS = "tag_silent_upgrade_disable_dev_options"
        private const val REQ_DISABLE_DEV_OPTIONS_FAILED = "req_silent_upgrade_disable_dev_options_failed"
        private const val TAG_DISABLE_DEV_OPTIONS_FAILED = "tag_silent_upgrade_disable_dev_options_failed"
    }
}
