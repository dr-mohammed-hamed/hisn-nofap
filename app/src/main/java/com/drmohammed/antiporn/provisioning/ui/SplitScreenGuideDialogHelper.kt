package com.drmohammed.antiporn.provisioning.ui

import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely

/**
 * Manages the rotation-safe split-screen instruction dialog for devices where
 * heads-up notification input is unavailable or unreliable.
 */
object SplitScreenGuideDialogHelper {

    const val TAG_SPLIT_SCREEN_GUIDE = "tag_wizard_split_screen_guide"
    const val REQ_SPLIT_SCREEN_GUIDE = "req_wizard_split_screen_guide"

    @VisibleForTesting
    @StringRes
    internal fun resolveGuideMessageRes(
        isXiaomi: Boolean,
        isRealmeOrOppo: Boolean,
        isSamsung: Boolean
    ): Int = when {
        isRealmeOrOppo -> R.string.provisioning_split_guide_desc_realme
        isXiaomi -> R.string.provisioning_split_guide_desc_xiaomi
        isSamsung -> R.string.provisioning_split_guide_desc_samsung
        else -> R.string.provisioning_split_guide_desc_generic
    }

    fun show(activity: AppCompatActivity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val msgRes = resolveGuideMessageRes(
            isXiaomi = OemProvisioningHelper.isXiaomi(),
            isRealmeOrOppo = OemProvisioningHelper.isRealmeOrOppo(),
            isSamsung = OemProvisioningHelper.isSamsung()
        )
        activity.supportFragmentManager.showSafely(TAG_SPLIT_SCREEN_GUIDE) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_SPLIT_SCREEN_GUIDE,
                titleRes = R.string.provisioning_split_guide_title,
                messageText = activity.getString(msgRes),
                positiveRes = R.string.provisioning_split_guide_btn_ok,
                negativeRes = R.string.provisioning_split_guide_btn_open_settings
            )
        }
    }

    fun dismissIfShowing(activity: AppCompatActivity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dialog = activity.supportFragmentManager.findFragmentByTag(TAG_SPLIT_SCREEN_GUIDE) as? DialogFragment
        dialog?.dismissAllowingStateLoss()
    }
}
