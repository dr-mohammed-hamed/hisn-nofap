package com.drmohammed.antiporn.plus.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetPlusRedeemGiftBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.activityViewModel

class PlusRedeemGiftBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetPlusRedeemGiftBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding only valid between onCreateView and onDestroyView")

    private val viewModel: HisnPlusViewModel by activityViewModel()
    private var dismissGuard: HisnSheetDismissGuard? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetPlusRedeemGiftBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = true)
        applyBottomSheetInsets(view, includeIme = true)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = { _binding?.etGiftCode?.text?.isNotBlank() == true },
            isBusy = { viewModel.uiState.value.isSubmitting }
        ).also { it.attach() }

        binding.etGiftCode.doAfterTextChanged {
            dismissGuard?.syncState()
        }

        binding.btnRedeemSubmit.setOnClickListener {
            val code = binding.etGiftCode.text?.toString()?.trim()?.uppercase().orEmpty()
            if (!GIFT_CODE_REGEX.matches(code)) {
                binding.tilGiftCode.error = getString(R.string.plus_redeem_invalid)
                return@setOnClickListener
            }
            binding.tilGiftCode.error = null
            viewModel.redeemGiftCode(code)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        if (_binding == null) return@collect
                        binding.btnRedeemSubmit.isEnabled = !state.isSubmitting
                        dismissGuard?.syncState()
                    }
                }
            }
        }
    }

    internal fun dismissAfterSuccess() {
        dismissGuard?.markCompletedAndDismiss() ?: dismissAllowingStateLoss()
    }

    override fun onCancel(dialog: DialogInterface) {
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
        const val TAG = "PlusRedeemGiftBottomSheet"
        private val GIFT_CODE_REGEX = Regex("^GIFT-[A-Z0-9]{4}-[A-Z0-9]{4}$")

        fun newInstance(): PlusRedeemGiftBottomSheet = PlusRedeemGiftBottomSheet()
    }
}
