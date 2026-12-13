package com.drmohammed.antiporn.ui.home

import android.app.Dialog
import android.os.Bundle
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.setFragmentResult
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Rotation-safe guidance dialog explaining how to manually exempt Hisn from
 * battery optimization when the system prompt is unavailable or blocked by OEM ROMs.
 */
class BatteryManualGuidanceDialogFragment : DialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val isSupervised = arguments?.getBoolean(ARG_IS_SUPERVISED, false) ?: false
        val messageRes = if (BatteryExemptionHelper.isAggressiveOemRom()) {
            R.string.battery_manual_guidance_message_oem
        } else {
            R.string.battery_manual_guidance_message_generic
        }
        val ackBtnRes = if (isSupervised) {
            R.string.battery_manual_guidance_btn_ack_supervised
        } else {
            R.string.battery_manual_guidance_btn_ack
        }
        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.battery_manual_guidance_title)
            .setMessage(messageRes)
            .setPositiveButton(ackBtnRes) { _, _ ->
                setFragmentResult(
                    REQUEST_KEY,
                    Bundle().apply { putBoolean(ARG_IS_SUPERVISED, isSupervised) }
                )
            }
            .setNegativeButton(R.string.battery_manual_guidance_btn_later, null)
            .create()
    }

    companion object {
        const val TAG = "BatteryManualGuidanceDialog"
        const val REQUEST_KEY = "battery_manual_guidance_ack"
        const val ARG_IS_SUPERVISED = "is_supervised"

        fun newInstance(isSupervised: Boolean): BatteryManualGuidanceDialogFragment {
            return BatteryManualGuidanceDialogFragment().apply {
                arguments = Bundle().apply { putBoolean(ARG_IS_SUPERVISED, isSupervised) }
            }
        }
    }
}
