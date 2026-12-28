package com.drmohammed.antiporn.hiddenbrowser.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.drmohammed.antiporn.databinding.BottomSheetHiddenBrowserHowItWorksBinding
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

/**
 * Simple 3-step explainer sheet clarifying the in-app browser loophole and how the shield closes it.
 */
class HiddenBrowserHowItWorksBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetHiddenBrowserHowItWorksBinding? = null
    private val binding
        get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetHiddenBrowserHowItWorksBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)
        binding.btnGotIt.setOnClickListener { dismiss() }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "HiddenBrowserHowItWorks"

        fun newInstance(): HiddenBrowserHowItWorksBottomSheet = HiddenBrowserHowItWorksBottomSheet()
    }
}
