package com.drmohammed.antiporn.ui.guide

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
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
        val modeName = arguments?.getString(ARG_MODE).orEmpty()
        val requestKey = arguments?.getString(ARG_REQUEST_KEY).orEmpty()
        val guideId = runCatching { FeatureGuideId.valueOf(guideIdName) }
            .onFailure { Timber.tag(TAG).w(it, "Invalid guideId argument: %s", guideIdName) }
            .getOrNull() ?: run {
            if (modeName == FeatureGuideMode.CONFIRM.name && requestKey.isNotBlank()) {
                dispatchResult(requestKey, ACTION_CANCEL)
            }
            dismissAllowingStateLoss()
            return
        }
        val mode = runCatching { FeatureGuideMode.valueOf(modeName) }
            .onFailure { Timber.tag(TAG).w(it, "Invalid mode argument: %s", modeName) }
            .getOrDefault(FeatureGuideMode.PREVIEW)
        val extraNote = arguments?.getString(ARG_EXTRA_NOTE).orEmpty().trim()
        val showSecondary = arguments?.getBoolean(ARG_SHOW_SECONDARY, false) == true
        val showCancel = arguments?.getBoolean(ARG_SHOW_CANCEL, true) != false
        val messageOverrideRes = arguments?.getInt(ARG_MESSAGE_OVERRIDE_RES, 0)?.takeIf { it > 0 }
        val confirmOverrideRes = arguments?.getInt(ARG_CONFIRM_OVERRIDE_RES, 0)?.takeIf { it > 0 }
        val cancelOverrideRes = arguments?.getInt(ARG_CANCEL_OVERRIDE_RES, 0)?.takeIf { it > 0 }

        val spec = FeatureGuideCatalog.getSpec(guideId)
        binding.tvGuideTitle.setText(spec.titleRes)
        binding.tvGuideMessage.text = resolveStringOverride(messageOverrideRes, spec.messageRes)
        binding.cardGuidePreview.visibility = View.VISIBLE
        applyPreviewCardAspect(spec.previewAspect)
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
            binding.btnGuidePrimary.text = resolveStringOverride(confirmOverrideRes, spec.confirmButtonRes)
            binding.btnGuidePrimary.setOnClickListener {
                dispatchResult(requestKey, ACTION_CONFIRM)
                dismissAllowingStateLoss()
            }
            if (showCancel) {
                binding.btnGuideCancel.visibility = View.VISIBLE
                binding.btnGuideCancel.text = resolveStringOverride(cancelOverrideRes, android.R.string.cancel)
                binding.btnGuideCancel.setOnClickListener {
                    dispatchResult(requestKey, ACTION_CANCEL)
                    dismissAllowingStateLoss()
                }
            } else {
                binding.btnGuideCancel.visibility = View.GONE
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

    private fun applyPreviewCardAspect(aspect: FeatureGuidePreviewAspect) {
        if (aspect != FeatureGuidePreviewAspect.LANDSCAPE_3_2) return
        val card = binding.cardGuidePreview
        val density = resources.displayMetrics.density
        val isLandscape = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val lp = card.layoutParams ?: return
        if (isLandscape) {
            lp.width = (264 * density).toInt()
            lp.height = (176 * density).toInt()
        } else {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = (216 * density).toInt()
        }
        card.layoutParams = lp
    }

    private fun dispatchResult(requestKey: String, action: String) {
        if (!isAdded || resultDispatched || requestKey.isBlank()) return
        resultDispatched = true
        val result = Bundle().apply {
            putString(RESULT_ACTION, action)
            arguments?.getBundle(ARG_RESULT_PAYLOAD)?.let { payload ->
                putBundle(RESULT_PAYLOAD, Bundle(payload))
            }
        }
        parentFragmentManager.setFragmentResult(requestKey, result)
    }

    private fun resolveStringOverride(@StringRes overrideRes: Int?, @StringRes fallbackRes: Int): String {
        if (overrideRes != null) {
            try {
                return getString(overrideRes)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Invalid string override resId: %d", overrideRes)
            }
        }
        return getString(fallbackRes)
    }

    companion object {
        private const val TAG = "FeatureGuideBottomSheet"
        private const val KEY_RESULT_DISPATCHED = "key_result_dispatched"
        const val RESULT_ACTION = "feature_guide_result_action"
        const val RESULT_PAYLOAD = "feature_guide_result_payload"
        const val ACTION_CONFIRM = "confirm"
        const val ACTION_SECONDARY = "secondary"
        const val ACTION_CANCEL = "cancel"

        private const val ARG_GUIDE_ID = "arg_guide_id"
        private const val ARG_MODE = "arg_mode"
        private const val ARG_REQUEST_KEY = "arg_request_key"
        private const val ARG_EXTRA_NOTE = "arg_extra_note"
        private const val ARG_SHOW_SECONDARY = "arg_show_secondary"
        private const val ARG_SHOW_CANCEL = "arg_show_cancel"
        private const val ARG_MESSAGE_OVERRIDE_RES = "arg_message_override_res"
        private const val ARG_CONFIRM_OVERRIDE_RES = "arg_confirm_override_res"
        private const val ARG_CANCEL_OVERRIDE_RES = "arg_cancel_override_res"
        private const val ARG_RESULT_PAYLOAD = "arg_result_payload"

        fun newInstance(
            guideId: FeatureGuideId,
            mode: FeatureGuideMode,
            requestKey: String = "",
            extraNote: String? = null,
            showSecondary: Boolean = false,
            showCancel: Boolean = true,
            @StringRes messageOverrideRes: Int = 0,
            @StringRes confirmOverrideRes: Int = 0,
            @StringRes cancelOverrideRes: Int = 0,
            resultPayload: Bundle? = null
        ): FeatureGuideBottomSheet {
            return FeatureGuideBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_GUIDE_ID, guideId.name)
                    putString(ARG_MODE, mode.name)
                    putString(ARG_REQUEST_KEY, requestKey)
                    putString(ARG_EXTRA_NOTE, extraNote.orEmpty())
                    putBoolean(ARG_SHOW_SECONDARY, showSecondary)
                    putBoolean(ARG_SHOW_CANCEL, showCancel)
                    putInt(ARG_MESSAGE_OVERRIDE_RES, messageOverrideRes)
                    putInt(ARG_CONFIRM_OVERRIDE_RES, confirmOverrideRes)
                    putInt(ARG_CANCEL_OVERRIDE_RES, cancelOverrideRes)
                    if (resultPayload != null) putBundle(ARG_RESULT_PAYLOAD, resultPayload)
                }
            }
        }
    }
}
