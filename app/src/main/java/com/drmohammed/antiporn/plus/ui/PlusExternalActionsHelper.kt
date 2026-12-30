package com.drmohammed.antiporn.plus.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.view.View
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.banking.BankingCloakManager
import com.drmohammed.antiporn.plus.model.PlusPaymentChannel
import com.drmohammed.antiporn.plus.util.PlusActionValidator
import com.drmohammed.antiporn.ui.common.HisnFeedback
import timber.log.Timber

/**
 * Handles external intents (payment channels, USSD dialer, Telegram support, share sheets)
 * and clipboard copy actions for [HisnPlusActivity].
 */
class PlusExternalActionsHelper(
    private val activity: Activity,
    private val feedbackAnchor: () -> View
) {
    fun openChannel(channel: PlusPaymentChannel): Boolean {
        val rawUrl = channel.actionUrl?.trim().orEmpty()
        if (rawUrl.isEmpty()) return false

        if (PlusActionValidator.isValidUssd(rawUrl)) {
            val dialUri = Uri.fromParts("tel", rawUrl, null)
            return try {
                activity.startActivity(Intent(Intent.ACTION_DIAL, dialUri))
                true
            } catch (e: ActivityNotFoundException) {
                Timber.tag(TAG).w(e, "No activity to handle Plus USSD dialer")
                HisnFeedback.show(feedbackAnchor(), R.string.plus_method_open_failed, HisnFeedback.Severity.WARNING)
                false
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed opening Plus USSD dialer")
                HisnFeedback.show(feedbackAnchor(), R.string.plus_method_open_failed, HisnFeedback.Severity.WARNING)
                false
            }
        }

        if (!PlusActionValidator.isSafeHttpsUrl(rawUrl)) {
            Timber.tag(TAG).w("Blocked unsafe Plus channel URL")
            HisnFeedback.show(feedbackAnchor(), R.string.plus_method_open_failed, HisnFeedback.Severity.WARNING)
            return false
        }

        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return false
        if (channel.requiresBankingCloak) {
            val targetPkg = channel.targetPackage?.takeIf { it.isNotBlank() }
                ?: BankingCloakManager.INSTAPAY_PACKAGE
            val ok = try {
                BankingCloakManager.launchUriWithCloakIfNeeded(activity, uri, targetPkg)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed launching cloaked Plus channel URL")
                false
            }
            if (!ok) {
                HisnFeedback.show(feedbackAnchor(), R.string.plus_method_open_failed, HisnFeedback.Severity.WARNING)
            }
            return ok
        }

        return openExternalHttpsUrl(rawUrl, R.string.plus_method_open_failed)
    }

    fun openExternalHttpsUrl(rawUrl: String, errorRes: Int): Boolean {
        if (!PlusActionValidator.isSafeHttpsUrl(rawUrl)) {
            Timber.tag(TAG).w("Blocked unsafe external URL")
            HisnFeedback.show(feedbackAnchor(), errorRes, HisnFeedback.Severity.WARNING)
            return false
        }
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return false
        return try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
            true
        } catch (e: ActivityNotFoundException) {
            Timber.tag(TAG).w(e, "No activity to handle external HTTPS URL")
            HisnFeedback.show(feedbackAnchor(), errorRes, HisnFeedback.Severity.WARNING)
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed launching external HTTPS URL")
            HisnFeedback.show(feedbackAnchor(), errorRes, HisnFeedback.Severity.WARNING)
            false
        }
    }

    fun shareApp() {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, activity.getString(R.string.plus_share_message))
            }
            activity.startActivity(Intent.createChooser(send, activity.getString(R.string.plus_share_chooser_title)))
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed sharing app")
            HisnFeedback.show(feedbackAnchor(), R.string.plus_share_failed, HisnFeedback.Severity.WARNING)
        }
    }

    fun shareGiftCode(code: String) {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, activity.getString(R.string.plus_req_share_message, code))
            }
            activity.startActivity(Intent.createChooser(send, activity.getString(R.string.plus_req_share_code)))
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed sharing gift code")
            HisnFeedback.show(feedbackAnchor(), R.string.plus_share_failed, HisnFeedback.Severity.WARNING)
        }
    }

    fun copyText(label: String, value: String, successRes: Int? = null, isSensitive: Boolean = false) {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText(label, value).apply {
            if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        clipboard.setPrimaryClip(clip)
        val msg = if (successRes != null) {
            activity.getString(successRes)
        } else {
            activity.getString(R.string.plus_method_copied, value)
        }
        HisnFeedback.show(feedbackAnchor(), msg, HisnFeedback.Severity.SUCCESS)
    }

    fun handleFeedback(
        event: HisnPlusFeedbackEvent,
        fragmentManager: androidx.fragment.app.FragmentManager
    ) {
        val paymentSheet = fragmentManager.findFragmentByTag(PlusPaymentConfirmBottomSheet.TAG)
            as? PlusPaymentConfirmBottomSheet
        val redeemSheet = fragmentManager.findFragmentByTag(PlusRedeemGiftBottomSheet.TAG)
            as? PlusRedeemGiftBottomSheet
        when (event) {
            HisnPlusFeedbackEvent.RequestSubmitted -> {
                paymentSheet?.dismissAfterSuccess()
                HisnFeedback.show(feedbackAnchor(), R.string.plus_sheet_submit_ok, HisnFeedback.Severity.SUCCESS)
            }
            HisnPlusFeedbackEvent.InstantActivationGranted -> {
                paymentSheet?.dismissAfterSuccess()
                HisnFeedback.show(feedbackAnchor(), R.string.plus_instant_activation_granted_ok, HisnFeedback.Severity.SUCCESS)
            }
            HisnPlusFeedbackEvent.TrialStarted -> {
                HisnFeedback.show(feedbackAnchor(), R.string.plus_trial_started_ok, HisnFeedback.Severity.SUCCESS)
            }
            HisnPlusFeedbackEvent.GiftRedeemed -> {
                redeemSheet?.dismissAfterSuccess()
                HisnFeedback.show(feedbackAnchor(), R.string.plus_redeem_ok, HisnFeedback.Severity.SUCCESS)
            }
            HisnPlusFeedbackEvent.VaultClaimed -> {
                HisnFeedback.show(feedbackAnchor(), R.string.plus_vault_claimed_ok, HisnFeedback.Severity.SUCCESS)
            }
            is HisnPlusFeedbackEvent.ShowMessage -> {
                val anchor = paymentSheet?.view ?: redeemSheet?.view ?: feedbackAnchor()
                val text = event.messageText?.takeIf { it.isNotBlank() } ?: activity.getString(event.messageRes)
                HisnFeedback.show(anchor, text, if (event.isError) HisnFeedback.Severity.ERROR else HisnFeedback.Severity.INFO)
            }
        }
    }

    companion object {
        private const val TAG = "Hisn_PlusActions"
    }
}
