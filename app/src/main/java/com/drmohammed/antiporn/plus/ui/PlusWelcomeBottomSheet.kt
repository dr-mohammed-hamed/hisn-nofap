package com.drmohammed.antiporn.plus.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetPlusWelcomeBinding
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

/**
 * One-time celebratory welcome & thank-you sheet shown when a Hisn Plus subscription
 * becomes active (after approval, gift redemption, or Gift Vault claim).
 */
class PlusWelcomeBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetPlusWelcomeBinding? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val inflated = BottomSheetPlusWelcomeBinding.inflate(inflater, container, false)
        _binding = inflated
        return inflated.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = _binding ?: return
        HisnHaptics.confirm(view)
        val daysRemaining = arguments?.getInt(ARG_DAYS_REMAINING, 0)?.coerceAtLeast(0) ?: 0
        b.tvWelcomeDays.text = resources.getQuantityString(
            R.plurals.plus_welcome_days_format,
            daysRemaining,
            daysRemaining
        )

        b.btnStartCustomizing.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            dismissAllowingStateLoss()
            ctx.startActivity(PlusCustomizationActivity.createIntent(ctx))
        }
        b.btnWelcomeLater.setOnClickListener {
            dismissAllowingStateLoss()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "PlusWelcomeBottomSheet"
        private const val ARG_DAYS_REMAINING = "arg_days_remaining"

        fun newInstance(daysRemaining: Int): PlusWelcomeBottomSheet =
            PlusWelcomeBottomSheet().apply {
                arguments = Bundle().apply {
                    putInt(ARG_DAYS_REMAINING, daysRemaining)
                }
            }
    }
}
