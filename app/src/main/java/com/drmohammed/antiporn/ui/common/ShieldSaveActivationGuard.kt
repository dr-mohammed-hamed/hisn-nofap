package com.drmohammed.antiporn.ui.common

import android.content.Context
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.fragment.app.FragmentActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale

/**
 * Unified pre-save guard that detects when a user modifies rules inside a disabled shield
 * and offers a one-tap "Enable & Save" vs "Save Without Enabling" confirmation.
 */
object ShieldSaveActivationGuard {

    /**
     * Returns true only when the shield started disabled, remains disabled at save time,
     * the user edited internal rules/settings, and valid rules exist to enforce if enabled.
     * Deliberate disabling (started enabled -> switched off) returns false without interrupting.
     */
    fun shouldPromptMasterActivation(
        wasEnabledInitially: Boolean,
        isEnabledNow: Boolean,
        hasRuleChanges: Boolean,
        hasEffectiveRules: Boolean
    ): Boolean = !wasEnabledInitially && !isEnabledNow && hasRuleChanges && hasEffectiveRules

    fun attachResultListener(
        activity: FragmentActivity,
        requestKey: String,
        onEnableAndSave: () -> Unit,
        onSaveWithoutEnabling: () -> Unit,
        onCancelled: () -> Unit = {}
    ) {
        activity.supportFragmentManager.setFragmentResultListener(requestKey, activity) { _, bundle ->
            when (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON)) {
                ConfirmActionDialogFragment.BUTTON_POSITIVE -> onEnableAndSave()
                ConfirmActionDialogFragment.BUTTON_NEGATIVE -> onSaveWithoutEnabling()
                else -> onCancelled()
            }
        }
    }

    fun showInactiveShieldSaveDialog(
        activity: FragmentActivity,
        requestKey: String,
        dialogTag: String,
        @StringRes shieldNameRes: Int,
        isRemote: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val shieldName = activity.getString(shieldNameRes)
        val title = activity.getString(R.string.shield_inactive_guard_title_format, shieldName)
        val msgRes = if (isRemote) {
            R.string.shield_inactive_guard_remote_msg_format
        } else {
            R.string.shield_inactive_guard_local_msg_format
        }
        activity.supportFragmentManager.showSafely(dialogTag) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = requestKey,
                titleText = title,
                messageText = activity.getString(msgRes, shieldName),
                positiveRes = R.string.shield_inactive_guard_enable_and_save,
                negativeRes = R.string.shield_inactive_guard_save_without_enable,
                cancelable = true
            )
        }
    }

    fun showSavedWhileDisabledToast(
        context: Context,
        @StringRes shieldNameRes: Int,
        isRemote: Boolean
    ) {
        val appContext = context.applicationContext
        val localized = appContext.withAppLocale()
        val shieldName = localized.getString(shieldNameRes)
        val msgRes = if (isRemote) {
            R.string.shield_saved_disabled_remote_toast_format
        } else {
            R.string.shield_saved_disabled_local_toast_format
        }
        val msg = localized.getString(msgRes, shieldName)
        Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show()
    }

    /**
     * Shows a short application-scoped Toast. Use **only** when the hosting Activity is finishing
     * immediately (where [HisnFeedback] Snackbars would be torn down); prefer [HisnFeedback]
     * whenever the Activity stays open.
     */
    fun showShortToast(context: Context, @StringRes messageRes: Int) {
        val appContext = context.applicationContext
        Toast.makeText(appContext, appContext.withAppLocale().getString(messageRes), Toast.LENGTH_SHORT).show()
    }

    fun showLongToast(context: Context, message: CharSequence) {
        val appContext = context.applicationContext
        Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
    }
}
