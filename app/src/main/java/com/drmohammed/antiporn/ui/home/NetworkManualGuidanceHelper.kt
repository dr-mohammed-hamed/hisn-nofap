package com.drmohammed.antiporn.ui.home

import android.os.Bundle
import androidx.fragment.app.Fragment
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import com.drmohammed.antiporn.ui.guide.FeatureGuideId
import com.drmohammed.antiporn.ui.guide.FeatureGuideMode

/**
 * Coordinates the step-by-step network access manual guidance bottom sheet shown from [HomeFragment]
 * when OEM firewall / Restrict Data Usage or Xiaomi Data Saver blocks Hisn's connectivity.
 */
internal object NetworkManualGuidanceHelper {

    const val TAG_SHEET = "NetworkManualGuidanceDialog"
    const val REQUEST_KEY = "network_manual_guidance_action"
    private const val ARG_USE_DATA_SAVER_ROUTER = "use_data_saver_router"

    /**
     * Extracts whether Data Saver router should be used when the user confirmed opening settings,
     * or returns `null` if the sheet was cancelled or dismissed.
     */
    fun extractConfirmedUseDataSaverRouter(bundle: Bundle): Boolean? {
        if (bundle.getString(FeatureGuideBottomSheet.RESULT_ACTION) != FeatureGuideBottomSheet.ACTION_CONFIRM) {
            return null
        }
        return bundle.getBundle(FeatureGuideBottomSheet.RESULT_PAYLOAD)
            ?.getBoolean(ARG_USE_DATA_SAVER_ROUTER, false) == true
    }

    fun show(
        fragment: Fragment,
        isXiaomi: Boolean,
        useDataSaverRouter: Boolean = false
    ) {
        if (!fragment.isAdded || fragment.view == null) return
        val act = fragment.activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return
        if (fragment.childFragmentManager.isStateSaved) return

        val messageRes = if (isXiaomi) {
            R.string.network_manual_guidance_message_xiaomi
        } else {
            R.string.network_manual_guidance_message_generic
        }

        fragment.childFragmentManager.showSafely(TAG_SHEET) {
            FeatureGuideBottomSheet.newInstance(
                guideId = FeatureGuideId.NETWORK_ACCESS_UNRESTRICTED,
                mode = FeatureGuideMode.CONFIRM,
                requestKey = REQUEST_KEY,
                messageOverrideRes = messageRes,
                confirmOverrideRes = R.string.network_manual_guidance_btn_open_settings,
                cancelOverrideRes = R.string.network_manual_guidance_btn_close,
                resultPayload = Bundle().apply {
                    putBoolean(ARG_USE_DATA_SAVER_ROUTER, useDataSaverRouter)
                }
            )
        }
    }
}
