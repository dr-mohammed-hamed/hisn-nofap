package com.drmohammed.antiporn.plus.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.drmohammed.antiporn.databinding.BottomSheetPlusTrialEndedBinding
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import org.koin.androidx.viewmodel.ext.android.activityViewModel

/**
 * Calm conversion sheet shown once after a user's 48-hour free Hisn Plus trial expires.
 */
class PlusTrialEndedBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetPlusTrialEndedBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding only valid between onCreateView and onDestroyView")

    private val viewModel: HisnPlusViewModel by activityViewModel()
    private var dismissGuard: HisnSheetDismissGuard? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetPlusTrialEndedBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.FREE_DISMISS,
            disableSwipeToDismiss = false
        ).also { it.attach() }

        binding.btnTrialEndedContinue.setOnClickListener {
            viewModel.dismissTrialExpiredPrompt()
            parentFragmentManager.setFragmentResult(
                RESULT_KEY_TRIAL_ENDED_ACTION,
                Bundle().apply { putBoolean(EXTRA_CONTINUE_SUBSCRIPTION, true) }
            )
            dismissGuard?.markCompletedAndDismiss() ?: dismissAllowingStateLoss()
        }
        binding.btnTrialEndedStayFree.setOnClickListener {
            viewModel.dismissTrialExpiredPrompt()
            dismissGuard?.markCompletedAndDismiss() ?: dismissAllowingStateLoss()
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        viewModel.dismissTrialExpiredPrompt()
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "PlusTrialEndedBottomSheet"
        const val RESULT_KEY_TRIAL_ENDED_ACTION = "plus_trial_ended_action"
        const val EXTRA_CONTINUE_SUBSCRIPTION = "continue_subscription"

        fun newInstance(): PlusTrialEndedBottomSheet = PlusTrialEndedBottomSheet()
    }
}
