package com.drmohammed.antiporn.provisioning.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Rotation-safe [DialogFragment] displaying the Private Space / Dual App Device Owner danger
 * warning, retaining acknowledgment state across configuration changes and reporting outcomes via
 * Fragment Result API.
 */
class DangerPrivateSpaceDialogFragment : DialogFragment() {

    private var ackChecked = false
    private var resultDelivered = false
    private var activeAckCheckBox: MaterialCheckBox? = null
    private var recheckJob: Job? = null
    private var copyLoadJob: Job? = null

    @SuppressLint("InflateParams")
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val appCtx = ctx.applicationContext ?: ctx
        ackChecked = savedInstanceState?.getBoolean(STATE_ACK_CHECKED, false) ?: false

        val dialogView = layoutInflater.inflate(R.layout.dialog_private_space_danger, null)
        val precomputedCopy = extractPrecomputedCopy(arguments)

        val tvDangerTitle = dialogView.findViewById<TextView>(R.id.tvDangerTitle)
        val tvDangerDesc = dialogView.findViewById<TextView>(R.id.tvDangerDesc)
        val chkAcknowledgeDanger = dialogView.findViewById<MaterialCheckBox>(R.id.chkAcknowledgeDanger)
        val btnDialogProceed = dialogView.findViewById<MaterialButton>(R.id.btnDialogProceed)
        val btnDialogRecheck = dialogView.findViewById<MaterialButton>(R.id.btnDialogRecheck)
        val btnDialogCancel = dialogView.findViewById<MaterialButton>(R.id.btnDialogCancel)

        activeAckCheckBox = chkAcknowledgeDanger
        if (precomputedCopy != null) {
            applyCopy(tvDangerTitle, tvDangerDesc, btnDialogRecheck, precomputedCopy)
        } else {
            applyCopy(
                tvDangerTitle,
                tvDangerDesc,
                btnDialogRecheck,
                OemProvisioningHelper.DangerDialogCopy(
                    titleRes = R.string.dialog_danger_private_space_title,
                    descRes = R.string.dialog_danger_private_space_desc,
                    showRecheckButton = false
                )
            )
            copyLoadJob?.cancel()
            copyLoadJob = lifecycleScope.launch {
                try {
                    val snapshot = OemProvisioningHelper.inspectPreActivationRisk(appCtx)
                    if (!isAdded || dialog == null) return@launch
                    applyCopy(tvDangerTitle, tvDangerDesc, btnDialogRecheck, snapshot.dangerDialogCopy)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed loading pre-activation danger dialog copy asynchronously")
                }
            }
        }

        chkAcknowledgeDanger.isChecked = ackChecked
        btnDialogProceed.isEnabled = ackChecked

        chkAcknowledgeDanger.setOnCheckedChangeListener { _, isChecked ->
            ackChecked = isChecked
            btnDialogProceed.isEnabled = isChecked
        }

        btnDialogProceed.setOnClickListener {
            if (resultDelivered || !chkAcknowledgeDanger.isChecked) return@setOnClickListener
            btnDialogProceed.isEnabled = false
            deliverResult(ACTION_PROCEED)
            dismissAllowingStateLoss()
        }

        btnDialogRecheck.setOnClickListener {
            if (recheckJob?.isActive == true || resultDelivered) return@setOnClickListener
            btnDialogRecheck.isEnabled = false
            recheckJob = lifecycleScope.launch {
                try {
                    val stillExists = withContext(Dispatchers.IO) {
                        OemProvisioningHelper.isDangerConditionStillPresent(appCtx)
                    }
                    if (!isAdded || dialog == null || resultDelivered) return@launch
                    if (!stillExists) {
                        Toast.makeText(
                            appCtx,
                            R.string.dialog_danger_private_space_cleared,
                            Toast.LENGTH_LONG
                        ).show()
                        deliverResult(ACTION_CLEARED_PROFILE)
                        dismissAllowingStateLoss()
                    } else {
                        btnDialogRecheck.isEnabled = true
                        Toast.makeText(
                            appCtx,
                            R.string.dialog_danger_private_space_still_exists,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed rechecking danger condition")
                    if (isAdded && dialog != null) {
                        btnDialogRecheck.isEnabled = true
                    }
                }
            }
        }

        btnDialogCancel.setOnClickListener {
            deliverResult(ACTION_CANCEL)
            dismissAllowingStateLoss()
        }

        isCancelable = true
        return MaterialAlertDialogBuilder(ctx)
            .setView(dialogView)
            .setCancelable(true)
            .create()
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        deliverResult(ACTION_CANCEL)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ACK_CHECKED, activeAckCheckBox?.isChecked ?: ackChecked)
    }

    override fun onDestroy() {
        recheckJob?.cancel()
        recheckJob = null
        copyLoadJob?.cancel()
        copyLoadJob = null
        activeAckCheckBox = null
        super.onDestroy()
    }

    private fun applyCopy(
        tvTitle: TextView,
        tvDesc: TextView,
        btnRecheck: MaterialButton,
        copy: OemProvisioningHelper.DangerDialogCopy
    ) {
        tvTitle.setText(copy.titleRes)
        tvDesc.setText(copy.descRes)
        btnRecheck.visibility = if (copy.showRecheckButton) View.VISIBLE else View.GONE
    }

    private fun extractPrecomputedCopy(args: Bundle?): OemProvisioningHelper.DangerDialogCopy? {
        if (args == null) return null
        val titleRes = args.getInt(ARG_TITLE_RES, 0)
        val descRes = args.getInt(ARG_DESC_RES, 0)
        if (titleRes == 0 || descRes == 0) return null
        return OemProvisioningHelper.DangerDialogCopy(
            titleRes = titleRes,
            descRes = descRes,
            showRecheckButton = args.getBoolean(ARG_SHOW_RECHECK, false)
        )
    }

    private fun deliverResult(action: String) {
        if (resultDelivered) return
        resultDelivered = true
        val args = arguments ?: Bundle.EMPTY
        parentFragmentManager.setFragmentResult(
            REQUEST_KEY,
            bundleOf(
                RESULT_ACTION to action,
                RESULT_ACTION_TYPE to args.getString(ARG_ACTION_TYPE).orEmpty(),
                RESULT_PAIRING_CODE to args.getString(ARG_PAIRING_CODE)
            )
        )
    }

    companion object {
        const val TAG = "DangerPrivateSpaceDialog"
        const val REQUEST_KEY = "danger_private_space_request"
        const val RESULT_ACTION = "result_action"
        const val RESULT_ACTION_TYPE = "result_action_type"
        const val RESULT_PAIRING_CODE = "result_pairing_code"

        const val ACTION_PROCEED = "action_proceed"
        const val ACTION_CANCEL = "action_cancel"
        const val ACTION_CLEARED_PROFILE = "action_cleared_profile"

        private const val ARG_ACTION_TYPE = "arg_action_type"
        private const val ARG_PAIRING_CODE = "arg_pairing_code"
        private const val ARG_TITLE_RES = "arg_title_res"
        private const val ARG_DESC_RES = "arg_desc_res"
        private const val ARG_SHOW_RECHECK = "arg_show_recheck"
        private const val STATE_ACK_CHECKED = "state_ack_checked"

        fun newInstance(
            actionType: String,
            pairingCode: String? = null,
            dangerDialogCopy: OemProvisioningHelper.DangerDialogCopy? = null
        ): DangerPrivateSpaceDialogFragment {
            return DangerPrivateSpaceDialogFragment().apply {
                arguments = bundleOf(
                    ARG_ACTION_TYPE to actionType,
                    ARG_PAIRING_CODE to pairingCode
                ).apply {
                    if (dangerDialogCopy != null) {
                        putInt(ARG_TITLE_RES, dangerDialogCopy.titleRes)
                        putInt(ARG_DESC_RES, dangerDialogCopy.descRes)
                        putBoolean(ARG_SHOW_RECHECK, dangerDialogCopy.showRecheckButton)
                    }
                }
            }
        }
    }
}
