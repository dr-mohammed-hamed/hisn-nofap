package com.drmohammed.antiporn.ui.control.gate.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.drmohammed.antiporn.databinding.BottomSheetCoreWallPromptBinding
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

/**
 * Material 3 XML bottom sheet prompting the user to apply their newly configured
 * key to Hisn's Core Protection Wall in one tap.
 */
class CoreWallPromptBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetCoreWallPromptBinding? = null
    private val binding get() = _binding ?: error("View binding accessed outside lifecycle")

    private val requestKey: String
        get() = arguments?.getString(ARG_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY

    private val lockTypeKey: String
        get() = arguments?.getString(ARG_LOCK_TYPE_KEY).orEmpty()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetCoreWallPromptBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        binding.btnCoreWallPromptConfirm.setOnClickListener {
            parentFragmentManager.setFragmentResult(
                requestKey,
                Bundle().apply {
                    putBoolean(RESULT_CONFIRMED, true)
                    putString(RESULT_LOCK_TYPE_KEY, lockTypeKey)
                }
            )
            dismissAllowingStateLoss()
        }
        binding.btnCoreWallPromptLater.setOnClickListener {
            dismissAllowingStateLoss()
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "CoreWallPromptBottomSheet"
        const val DEFAULT_REQUEST_KEY = "req_core_wall_prompt"
        const val RESULT_CONFIRMED = "result_core_wall_confirmed"
        const val RESULT_LOCK_TYPE_KEY = "result_core_wall_lock_type_key"
        private const val ARG_REQUEST_KEY = "arg_request_key"
        private const val ARG_LOCK_TYPE_KEY = "arg_lock_type_key"

        fun newInstance(
            lockType: SelfControlLockType,
            requestKey: String = DEFAULT_REQUEST_KEY
        ): CoreWallPromptBottomSheet = CoreWallPromptBottomSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_LOCK_TYPE_KEY, lockType.storageKey)
                putString(ARG_REQUEST_KEY, requestKey)
            }
        }
    }
}
