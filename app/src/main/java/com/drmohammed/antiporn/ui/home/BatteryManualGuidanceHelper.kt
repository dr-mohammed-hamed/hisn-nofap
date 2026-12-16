package com.drmohammed.antiporn.ui.home

import android.content.Context
import android.os.Bundle
import androidx.fragment.app.Fragment
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import com.drmohammed.antiporn.ui.guide.FeatureGuideId
import com.drmohammed.antiporn.ui.guide.FeatureGuideMode
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * Coordinates the battery exemption manual guidance bottom sheet shown from [HomeFragment].
 */
internal object BatteryManualGuidanceHelper {

    private const val TAG = "BatteryManualGuidance"
    const val TAG_SHEET = "BatteryManualGuidanceDialog"
    const val REQUEST_KEY = "battery_manual_guidance_ack"
    private const val ARG_IS_SUPERVISED = "is_supervised"

    fun readIsSupervisedSafely(appCtx: Context): Boolean {
        return try {
            PolicyRepository.getInstance(appCtx).getCurrentPolicy().isSupervised
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed reading supervision policy for battery guidance")
            false
        }
    }

    fun recordNoOpAttemptSafely(appCtx: Context): Boolean {
        return try {
            BatteryExemptionHelper.recordExemptionAttemptNoOp(appCtx)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed recording battery exemption no-op")
            false
        }
    }

    fun clearSuppressionSafely(appCtx: Context) {
        try {
            BatteryExemptionHelper.clearHomeNoticeSuppression(appCtx)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed clearing battery notice suppression")
        }
    }

    fun markAcknowledgedSafely(appCtx: Context, isSupervised: Boolean) {
        try {
            BatteryExemptionHelper.markHomeNoticeAcknowledged(appCtx, isSupervised = isSupervised)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed marking battery notice acknowledged")
        }
    }

    /**
     * Extracts whether the device is supervised from the result payload.
     */
    fun extractIsSupervised(bundle: Bundle): Boolean {
        return bundle.getBundle(FeatureGuideBottomSheet.RESULT_PAYLOAD)
            ?.getBoolean(ARG_IS_SUPERVISED, false) == true
    }

    /**
     * Extracts whether the device is supervised when the user confirmed the guide,
     * or returns `null` if the sheet was cancelled or dismissed.
     */
    fun extractConfirmedSupervised(bundle: Bundle): Boolean? {
        if (bundle.getString(FeatureGuideBottomSheet.RESULT_ACTION) != FeatureGuideBottomSheet.ACTION_CONFIRM) {
            return null
        }
        return extractIsSupervised(bundle)
    }

    fun show(fragment: Fragment, isSupervised: Boolean) {
        if (!fragment.isAdded || fragment.view == null) return
        val act = fragment.activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return
        if (fragment.childFragmentManager.isStateSaved) return

        val isAggressiveUnattended = !isSupervised && BatteryExemptionHelper.isAggressiveOemRom()
        val messageRes = if (BatteryExemptionHelper.isAggressiveOemRom()) {
            R.string.battery_manual_guidance_message_oem
        } else {
            R.string.battery_manual_guidance_message_generic
        }
        val cancelRes = if (isAggressiveUnattended) {
            R.string.battery_manual_guidance_btn_done
        } else {
            R.string.battery_manual_guidance_btn_later
        }
        fragment.childFragmentManager.showSafely(TAG_SHEET) {
            FeatureGuideBottomSheet.newInstance(
                guideId = FeatureGuideId.BATTERY_UNRESTRICTED_AND_AUTOSTART,
                mode = FeatureGuideMode.CONFIRM,
                requestKey = REQUEST_KEY,
                messageOverrideRes = messageRes,
                confirmOverrideRes = R.string.battery_manual_guidance_btn_open_settings,
                cancelOverrideRes = cancelRes,
                resultPayload = Bundle().apply {
                    putBoolean(ARG_IS_SUPERVISED, isSupervised)
                }
            )
        }
    }
}
