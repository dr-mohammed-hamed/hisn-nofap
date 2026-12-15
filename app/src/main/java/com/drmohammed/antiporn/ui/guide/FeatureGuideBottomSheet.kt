package com.drmohammed.antiporn.ui.guide

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import com.drmohammed.antiporn.databinding.BottomSheetFeatureGuideBinding
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import timber.log.Timber

/**
 * Reusable Material 3 Bottom Sheet for displaying animated visual feature guides.
 *
 * Uses [androidx.fragment.app.FragmentManager.setFragmentResult] so confirmation callbacks
 * survive configuration changes (rotation / recreation).
 */
class FeatureGuideBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetFeatureGuideBinding? = null
    private val binding: BottomSheetFeatureGuideBinding
        get() = _binding ?: throw IllegalStateException("Binding only valid between onCreateView and onDestroyView")

    private var resultDispatched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        resultDispatched = savedInstanceState?.getBoolean(KEY_RESULT_DISPATCHED, false) == true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_RESULT_DISPATCHED, resultDispatched)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetFeatureGuideBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        val guideIdName = arguments?.getString(ARG_GUIDE_ID).orEmpty()
        val guideId = runCatching { FeatureGuideId.valueOf(guideIdName) }
            .onFailure { Timber.tag(TAG).w(it, "Invalid guideId argument: %s", guideIdName) }
            .getOrNull() ?: run {
            dismissAllowingStateLoss()
            return
        }
        val modeName = arguments?.getString(ARG_MODE).orEmpty()
        val mode = runCatching { FeatureGuideMode.valueOf(modeName) }
            .onFailure { Timber.tag(TAG).w(it, "Invalid mode argument: %s", modeName) }
            .getOrDefault(FeatureGuideMode.PREVIEW)
        val requestKey = arguments?.getString(ARG_REQUEST_KEY).orEmpty()
        val extraNote = arguments?.getString(ARG_EXTRA_NOTE).orEmpty().trim()
        val showSecondary = arguments?.getBoolean(ARG_SHOW_SECONDARY, false) == true

        val spec = FeatureGuideCatalog.getSpec(guideId)
        binding.tvGuideTitle.setText(spec.titleRes)
        binding.tvGuideMessage.setText(spec.messageRes)
        binding.cardGuidePreview.visibility = View.VISIBLE
        binding.animatedGuideView.setOnLoadFailedListener {
            _binding?.cardGuidePreview?.visibility = View.GONE
        }
        binding.animatedGuideView.setMediaSource(spec.mediaSource)

        if (extraNote.isNotEmpty()) {
            binding.cardGuideExtraNote.visibility = View.VISIBLE
            binding.tvGuideExtraNote.text = extraNote
        } else {
            binding.cardGuideExtraNote.visibility = View.GONE
        }

        if (mode == FeatureGuideMode.CONFIRM) {
            binding.btnGuidePrimary.setText(spec.confirmButtonRes)
            binding.btnGuidePrimary.setOnClickListener {
                dispatchResult(requestKey, ACTION_CONFIRM)
                dismissAllowingStateLoss()
            }
            binding.btnGuideCancel.visibility = View.VISIBLE
            binding.btnGuideCancel.setOnClickListener {
                dispatchResult(requestKey, ACTION_CANCEL)
                dismissAllowingStateLoss()
            }
        } else {
            binding.btnGuidePrimary.setText(spec.previewCloseButtonRes)
            binding.btnGuidePrimary.setOnClickListener {
                dismissAllowingStateLoss()
            }
            binding.btnGuideCancel.visibility = View.GONE
        }

        val secondaryRes = spec.secondaryButtonRes
        if (showSecondary && secondaryRes != null) {
            binding.btnGuideSecondary.visibility = View.VISIBLE
            binding.btnGuideSecondary.setText(secondaryRes)
            binding.btnGuideSecondary.setOnClickListener {
                dispatchResult(requestKey, ACTION_SECONDARY)
                dismissAllowingStateLoss()
            }
        } else {
            binding.btnGuideSecondary.visibility = View.GONE
        }
    }

    override fun onStart() {
        super.onStart()
        _binding?.animatedGuideView?.startAnimation()
    }

    override fun onStop() {
        _binding?.animatedGuideView?.stopAnimation()
        super.onStop()
    }

    override fun onCancel(dialog: DialogInterface) {
        val modeName = arguments?.getString(ARG_MODE).orEmpty()
        val requestKey = arguments?.getString(ARG_REQUEST_KEY).orEmpty()
        if (modeName == FeatureGuideMode.CONFIRM.name && requestKey.isNotBlank()) {
            dispatchResult(requestKey, ACTION_CANCEL)
        }
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        _binding?.animatedGuideView?.release()
        _binding = null
        super.onDestroyView()
    }

    private fun dispatchResult(requestKey: String, action: String) {
        if (resultDispatched || requestKey.isBlank()) return
        resultDispatched = true
        parentFragmentManager.setFragmentResult(
            requestKey,
            bundleOf(RESULT_ACTION to action)
        )
    }

    companion object {
        private const val TAG = "FeatureGuideBottomSheet"
        private const val KEY_RESULT_DISPATCHED = "key_result_dispatched"
        const val RESULT_ACTION = "feature_guide_result_action"
        const val ACTION_CONFIRM = "confirm"
        const val ACTION_SECONDARY = "secondary"
        const val ACTION_CANCEL = "cancel"

        private const val ARG_GUIDE_ID = "arg_guide_id"
        private const val ARG_MODE = "arg_mode"
        private const val ARG_REQUEST_KEY = "arg_request_key"
        private const val ARG_EXTRA_NOTE = "arg_extra_note"
        private const val ARG_SHOW_SECONDARY = "arg_show_secondary"

        fun newInstance(
            guideId: FeatureGuideId,
            mode: FeatureGuideMode,
            requestKey: String = "",
            extraNote: String? = null,
            showSecondary: Boolean = false
        ): FeatureGuideBottomSheet {
            return FeatureGuideBottomSheet().apply {
                arguments = bundleOf(
                    ARG_GUIDE_ID to guideId.name,
                    ARG_MODE to mode.name,
                    ARG_REQUEST_KEY to requestKey,
                    ARG_EXTRA_NOTE to extraNote.orEmpty(),
                    ARG_SHOW_SECONDARY to showSecondary
                )
            }
        }
    }
}
