package com.drmohammed.antiporn.ui.control.other

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.locale.AppLanguage
import com.drmohammed.antiporn.core.locale.AppLocaleManager
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import com.drmohammed.antiporn.ui.guide.FeatureGuideId
import com.drmohammed.antiporn.ui.guide.FeatureGuideMode
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale

/**
 * Dialog and locale presentation helpers for [OtherSettingsActivity].
 */
internal object OtherSettingsDialogs {
    const val REQ_DISCARD_CHANGES = "req_other_discard_changes"
    private const val TAG_DISCARD_CHANGES = "tag_other_discard_changes"
    const val REQ_RECENTS_LOCK_GUARD_GUIDE = "req_recents_lock_guard_guide"
    private const val TAG_RECENTS_LOCK_GUARD_GUIDE = "tag_recents_lock_guard_guide"

    fun showBlockTetheringConfirmDialog(
        activity: AppCompatActivity,
        existingDialog: AlertDialog?,
        isAlreadyBlocked: Boolean,
        onConfirm: () -> Unit,
        onRevert: () -> Unit
    ): AlertDialog? {
        if (activity.isFinishing || activity.isDestroyed) {
            onRevert()
            return null
        }
        if (existingDialog?.isShowing == true) {
            if (!isAlreadyBlocked) onRevert()
            return existingDialog
        }
        return MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.dialog_block_tethering_confirm_title)
            .setMessage(R.string.dialog_block_tethering_confirm_msg)
            .setPositiveButton(R.string.btn_confirm_block_tethering) { _, _ -> onConfirm() }
            .setNegativeButton(android.R.string.cancel) { _, _ -> onRevert() }
            .setOnCancelListener { onRevert() }
            .show()
    }

    fun showRecentsLockGuardGuide(
        activity: AppCompatActivity,
        isRemote: Boolean,
        mode: FeatureGuideMode
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val extraNote = if (!isRemote &&
            !BatteryExemptionHelper.isAggressiveOemRom() &&
            ProtectionEngine.isDeviceOwner(activity)
        ) {
            activity.getString(R.string.dialog_recents_lock_guard_non_aggressive_oem_note).trim()
        } else {
            null
        }
        if (activity.supportFragmentManager.findFragmentByTag(TAG_RECENTS_LOCK_GUARD_GUIDE) != null) return
        activity.supportFragmentManager.showSafely(TAG_RECENTS_LOCK_GUARD_GUIDE) {
            FeatureGuideBottomSheet.newInstance(
                guideId = FeatureGuideId.RECENTS_LOCK_GUARD,
                mode = mode,
                requestKey = if (mode == FeatureGuideMode.CONFIRM) REQ_RECENTS_LOCK_GUARD_GUIDE else "",
                extraNote = extraNote,
                showSecondary = false
            )
        }
    }

    fun showDiscardConfirmationDialog(activity: AppCompatActivity) {
        activity.supportFragmentManager.showSafely(TAG_DISCARD_CHANGES) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_DISCARD_CHANGES,
                titleRes = R.string.dialog_unsaved_changes_title,
                messageRes = R.string.dialog_unsaved_changes_msg,
                positiveRes = R.string.btn_discard_changes,
                negativeRes = R.string.btn_keep_editing
            )
        }
    }

    fun isEnglishUiActive(activity: AppCompatActivity): Boolean {
        return when (AppLocaleManager.getSelectedLanguage(activity)) {
            AppLanguage.ENGLISH -> true
            AppLanguage.ARABIC -> false
            AppLanguage.SYSTEM -> Locale.getDefault().language.equals("en", ignoreCase = true)
        }
    }
}
