package com.drmohammed.antiporn.provisioning.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.banking.BankingCloakManager
import com.drmohammed.antiporn.banking.DeveloperOptionsDisabler
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation
import com.drmohammed.antiporn.provisioning.engine.ProvisioningAckStore
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.hasActiveOrPendingDialog
import com.drmohammed.antiporn.ui.common.showSafely
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Handles post-promotion completion flows (full success, partial success, optional developer
 * options teardown, and navigation to [MainActivity]) for [ProvisioningWizardActivity].
 */
internal class ProvisioningPostSuccessHandler(
    private val onClearOutcomeDialogs: () -> Unit
) {
    var hasHandledSuccess: Boolean = false
        private set
    var pendingPartialSuccessOfferUpgrade: Boolean = false
        private set
    var pendingPostProvisionDisableDevDialog: Boolean = false
        private set

    fun saveState(outState: Bundle) {
        outState.putBoolean(KEY_HAS_HANDLED_SUCCESS, hasHandledSuccess)
        outState.putBoolean(KEY_PENDING_PARTIAL_SUCCESS_OFFER_UPGRADE, pendingPartialSuccessOfferUpgrade)
        outState.putBoolean(KEY_PENDING_POST_PROVISION_DISABLE_DEV, pendingPostProvisionDisableDevDialog)
    }

    fun restoreState(savedInstanceState: Bundle) {
        hasHandledSuccess = savedInstanceState.getBoolean(KEY_HAS_HANDLED_SUCCESS, false)
        pendingPartialSuccessOfferUpgrade = savedInstanceState.getBoolean(KEY_PENDING_PARTIAL_SUCCESS_OFFER_UPGRADE, false)
        pendingPostProvisionDisableDevDialog = savedInstanceState.getBoolean(KEY_PENDING_POST_PROVISION_DISABLE_DEV, false)
    }

    fun hasActiveOrPendingDialog(fragmentManager: FragmentManager): Boolean =
        pendingPostProvisionDisableDevDialog ||
            fragmentManager.hasActiveOrPendingDialog(TAG_POST_PROVISION_DISABLE_DEV) ||
            fragmentManager.hasActiveOrPendingDialog(TAG_PARTIAL_SUCCESS)

    fun registerResultListeners(activity: AppCompatActivity) {
        activity.supportFragmentManager.setFragmentResultListener(REQ_POST_PROVISION_DISABLE_DEV, activity) { _, bundle ->
            val positive = bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) ==
                ConfirmActionDialogFragment.BUTTON_POSITIVE
            if (positive) {
                val appCtx = activity.applicationContext ?: activity
                activity.lifecycleScope.launch(Dispatchers.IO) {
                    val silentOutcome = DeveloperOptionsDisabler.tryDisableSilently(appCtx)
                    withContext(Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            when (silentOutcome) {
                                DeveloperOptionsDisabler.DisableOutcome.DISABLED_SILENTLY -> {
                                    Toast.makeText(
                                        activity,
                                        R.string.toast_dev_options_disabled_success,
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    navigateToMain(activity)
                                }
                                DeveloperOptionsDisabler.DisableOutcome.ALREADY_DISABLED -> {
                                    navigateToMain(activity)
                                }
                                else -> {
                                    navigateToMain(activity)
                                    val opened = DeveloperOptionsDisabler.openDeveloperSettings(appCtx)
                                    BlackBoxRecorder.recordBanking(
                                        appCtx,
                                        "DEV_OPTIONS_FALLBACK_SETTINGS",
                                        isSuccess = opened,
                                        details = "opened=$opened"
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                navigateToMain(activity)
            }
        }

        activity.supportFragmentManager.setFragmentResultListener(REQ_PARTIAL_SUCCESS, activity) { _, bundle ->
            val positive = bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) ==
                ConfirmActionDialogFragment.BUTTON_POSITIVE
            val shouldLaunchUpgrade = ProvisioningWizardActivity.shouldLaunchSilentUpgradeAfterPartialSuccess(
                positiveClicked = positive,
                offerUpgrade = pendingPartialSuccessOfferUpgrade
            )
            pendingPartialSuccessOfferUpgrade = false
            if (shouldLaunchUpgrade) {
                activity.startActivity(Intent(activity, SilentActivationUpgradeActivity::class.java))
                activity.finish()
            } else {
                navigateToMain(activity)
            }
        }
    }

    fun onPartialSuccessMissingWss(activity: AppCompatActivity) {
        onProvisioningPartialSuccess(
            activity = activity,
            message = activity.getString(
                R.string.provisioning_partial_success_desc,
                activity.getString(R.string.provisioning_partial_success_missing_wss)
            ),
            missingWriteSecureSettings = true
        )
    }

    fun onProvisioningPartialSuccess(
        activity: AppCompatActivity,
        message: String,
        missingWriteSecureSettings: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed || hasHandledSuccess) return
        if (activity.supportFragmentManager.hasActiveOrPendingDialog(TAG_PARTIAL_SUCCESS)) return
        val offerUpgrade = missingWriteSecureSettings && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        pendingPartialSuccessOfferUpgrade = offerUpgrade
        hasHandledSuccess = true
        onClearOutcomeDialogs()
        AdbPairingNotificationService.pendingStickyOutcome = null
        ProvisioningAckStore.clearAck(activity)
        AdbShellValidation.cancelFreezeRecoveryNotification(activity)
        AdbPairingNotificationService.stop(activity)

        val shown = activity.supportFragmentManager.showSafely(TAG_PARTIAL_SUCCESS) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_PARTIAL_SUCCESS,
                titleRes = R.string.provisioning_partial_success_title,
                messageText = message,
                positiveRes = if (offerUpgrade) R.string.provisioning_partial_success_btn_finish_upgrade
                else R.string.provisioning_partial_success_btn_continue,
                negativeRes = if (offerUpgrade) R.string.provisioning_partial_success_btn_continue else 0
            )
        }
        if (!shown) {
            if (activity.supportFragmentManager.hasActiveOrPendingDialog(TAG_PARTIAL_SUCCESS)) return
            pendingPartialSuccessOfferUpgrade = false
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
            navigateToMain(activity)
        }
    }

    fun onProvisioningSuccessful(activity: AppCompatActivity) {
        if (activity.isFinishing || activity.isDestroyed || hasHandledSuccess) return
        hasHandledSuccess = true
        onClearOutcomeDialogs()
        AdbPairingNotificationService.pendingStickyOutcome = null
        ProvisioningAckStore.clearAck(activity)
        AdbShellValidation.cancelFreezeRecoveryNotification(activity)
        AdbPairingNotificationService.stop(activity)
        val appCtx = activity.applicationContext ?: activity
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val shouldLaunchOnboarding = runCatching {
                val koin = org.koin.java.KoinJavaComponent.getKoin()
                val onboardingStore = koin.get<com.drmohammed.antiporn.ui.onboarding.PostDoOnboardingStore>()
                val lockStore = koin.get<com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore>()
                !onboardingStore.isCompleted() && !lockStore.hasAnyActiveLock()
            }.getOrElse {
                !com.drmohammed.antiporn.ui.onboarding.PostDoOnboardingStore(appCtx).isCompleted()
            }
            withContext(Dispatchers.Main) {
                if (activity.isFinishing || activity.isDestroyed) return@withContext
                if (shouldLaunchOnboarding) {
                    activity.startActivity(
                        Intent(activity, com.drmohammed.antiporn.ui.onboarding.PostDoOnboardingActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                        }
                    )
                    activity.finish()
                    return@withContext
                }
                Toast.makeText(activity, R.string.toast_provisioning_success, Toast.LENGTH_LONG).show()
                if (BankingCloakManager.isDeveloperOptionsEnabled(activity)) {
                    showPostProvisionDisableDevDialog(activity)
                } else {
                    navigateToMain(activity)
                }
            }
        }
    }

    fun showPostProvisionDisableDevDialog(activity: AppCompatActivity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val shown = activity.supportFragmentManager.showSafely(TAG_POST_PROVISION_DISABLE_DEV) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_POST_PROVISION_DISABLE_DEV,
                titleRes = R.string.dialog_post_provision_dev_opts_title,
                messageText = activity.getString(R.string.dialog_post_provision_dev_opts_msg),
                positiveRes = R.string.btn_disable_dev_options_now,
                negativeRes = R.string.btn_later
            )
        }
        if (shown) {
            pendingPostProvisionDisableDevDialog = false
        } else {
            pendingPostProvisionDisableDevDialog =
                !activity.supportFragmentManager.hasActiveOrPendingDialog(TAG_POST_PROVISION_DISABLE_DEV)
            Timber.tag(TAG).w("Deferred post-provision disable dev options dialog (pending=%b)", pendingPostProvisionDisableDevDialog)
        }
    }

    fun navigateToMain(activity: AppCompatActivity) {
        if (activity.isFinishing || activity.isDestroyed) return
        activity.startActivity(Intent(activity, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        })
        activity.finish()
    }

    companion object {
        private const val TAG = "AntiPorn_PostSuccess"
        private const val KEY_HAS_HANDLED_SUCCESS = "key_has_handled_success"
        private const val KEY_PENDING_PARTIAL_SUCCESS_OFFER_UPGRADE = "key_pending_partial_success_offer_upgrade"
        private const val KEY_PENDING_POST_PROVISION_DISABLE_DEV = "key_pending_post_provision_disable_dev"
        private const val REQ_POST_PROVISION_DISABLE_DEV = "req_post_provision_disable_dev"
        private const val TAG_POST_PROVISION_DISABLE_DEV = "tag_post_provision_disable_dev"
        private const val REQ_PARTIAL_SUCCESS = "req_provisioning_partial_success"
        private const val TAG_PARTIAL_SUCCESS = "tag_provisioning_partial_success"
    }
}
