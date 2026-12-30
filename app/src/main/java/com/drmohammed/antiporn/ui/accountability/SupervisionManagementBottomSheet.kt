package com.drmohammed.antiporn.ui.accountability

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetSupervisionManagementBinding
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

/**
 * Unified «إدارة الإشراف» BottomSheet separating non-destructive "End Supervision Only"
 * from destructive immediate "Full Protection Removal" (which routes to the existing
 * multi-stage [RemoteTeardownDialogFragment] verbatim).
 */
class SupervisionManagementBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetSupervisionManagementBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding only valid between onCreateView and onDestroyView")

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetSupervisionManagementBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(binding.root, includeIme = false)
        val args = arguments ?: Bundle.EMPTY
        val wardId = args.getString(ARG_WARD_ID).orEmpty()
        val wardName = args.getString(ARG_WARD_NAME).orEmpty()
        val pairingCode = args.getString(ARG_PAIRING_CODE)
        val isPendingTeardown = args.getBoolean(ARG_IS_PENDING_TEARDOWN, false)
        val requestKey = args.getString(ARG_REQUEST_KEY).orEmpty().ifBlank { REQUEST_KEY }

        val formattedIdentity = WardIdentityFormatter.formatWardIdentity(
            name = wardName,
            wardId = wardId,
            pairingCode = pairingCode,
            fallbackName = getString(R.string.status_ward_badge)
        )

        binding.tvSupervisionSheetWardIdentity.text = formattedIdentity
        binding.tvEndSupervisionDesc.text = getString(R.string.supervision_mgmt_end_desc, formattedIdentity)

        binding.btnFullImmediateTeardown.isVisible = !isPendingTeardown
        binding.layoutPendingTeardownInSheet.isVisible = isPendingTeardown

        binding.btnEndSupervisionOnly.setOnClickListener {
            parentFragmentManager.setFragmentResult(
                requestKey,
                bundleOf(RESULT_ACTION to ACTION_END_SUPERVISION)
            )
            dismissAllowingStateLoss()
        }

        binding.btnFullImmediateTeardown.setOnClickListener {
            parentFragmentManager.setFragmentResult(
                requestKey,
                bundleOf(RESULT_ACTION to ACTION_START_FULL_TEARDOWN)
            )
            dismissAllowingStateLoss()
        }

        binding.btnCancelPendingTeardownSheet.setOnClickListener {
            parentFragmentManager.setFragmentResult(
                requestKey,
                bundleOf(RESULT_ACTION to ACTION_CANCEL_PENDING_TEARDOWN)
            )
            dismissAllowingStateLoss()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "SupervisionManagementSheet"
        const val REQUEST_KEY = "req_supervision_management"
        const val RESULT_ACTION = "result_action"
        const val ACTION_END_SUPERVISION = "action_end_supervision"
        const val ACTION_START_FULL_TEARDOWN = "action_start_full_teardown"
        const val ACTION_CANCEL_PENDING_TEARDOWN = "action_cancel_pending_teardown"

        private const val ARG_WARD_ID = "arg_ward_id"
        private const val ARG_WARD_NAME = "arg_ward_name"
        private const val ARG_PAIRING_CODE = "arg_pairing_code"
        private const val ARG_IS_PENDING_TEARDOWN = "arg_is_pending_teardown"
        private const val ARG_REQUEST_KEY = "arg_request_key"

        fun newInstance(
            wardId: String,
            wardName: String,
            pairingCode: String? = null,
            isPendingTeardown: Boolean = false,
            requestKey: String = REQUEST_KEY
        ): SupervisionManagementBottomSheet {
            return SupervisionManagementBottomSheet().apply {
                arguments = bundleOf(
                    ARG_WARD_ID to wardId,
                    ARG_WARD_NAME to wardName,
                    ARG_PAIRING_CODE to pairingCode,
                    ARG_IS_PENDING_TEARDOWN to isPendingTeardown,
                    ARG_REQUEST_KEY to requestKey
                )
            }
        }
    }
}
