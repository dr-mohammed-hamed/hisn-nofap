package com.drmohammed.antiporn.provisioning.ui

import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import com.drmohammed.antiporn.ui.guide.FeatureGuideId
import com.drmohammed.antiporn.ui.guide.FeatureGuideMode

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
        val m = OemProvisioningHelper.manufacturer
        val msgRes = resolveGuideMessageRes(
            isXiaomi = OemProvisioningHelper.isXiaomi(),
            isRealmeOrOppo = OemProvisioningHelper.isRealmeOrOppo() ||
                m.contains("realme") || m.contains("oppo") || m.contains("oneplus"),
            isSamsung = OemProvisioningHelper.isSamsung()
        )
        activity.supportFragmentManager.showSafely(TAG_SPLIT_SCREEN_GUIDE) {
            FeatureGuideBottomSheet.newInstance(
                guideId = FeatureGuideId.SPLIT_SCREEN_PAIRING,
                mode = FeatureGuideMode.CONFIRM,
                requestKey = REQ_SPLIT_SCREEN_GUIDE,
                showSecondary = true,
                showCancel = false,
                messageOverrideRes = msgRes
            )
        }
    }

    fun dismissIfShowing(activity: AppCompatActivity) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching { activity.supportFragmentManager.executePendingTransactions() }
            .onFailure { timber.log.Timber.tag(TAG_SPLIT_SCREEN_GUIDE).w(it, "Failed executing pending transactions before dismiss") }
        val dialog = activity.supportFragmentManager.findFragmentByTag(TAG_SPLIT_SCREEN_GUIDE) as? DialogFragment
        dialog?.dismissAllowingStateLoss()
    }
}
