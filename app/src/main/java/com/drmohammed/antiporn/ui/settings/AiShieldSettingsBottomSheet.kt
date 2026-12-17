package com.drmohammed.antiporn.ui.settings

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetAiShieldSettingsBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Progressive-disclosure bottom sheet for Screen AI Vision toggle, live metrics, and banking note.
 */
class AiShieldSettingsBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetAiShieldSettingsBinding? = null
    private val binding: BottomSheetAiShieldSettingsBinding
        get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private val viewModel: SettingsViewModel by viewModel(ownerProducer = { requireParentFragment() })

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetAiShieldSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        renderState(viewModel.uiState.value, requireContext())

        binding.switchAiSheetToggle.setOnCheckedChangeListener { buttonView, isChecked ->
            if (!buttonView.isPressed) return@setOnCheckedChangeListener
            if (viewModel.uiState.value.isAiControlLocked) {
                buttonView.isChecked = !isChecked
                HisnFeedback.show(
                    binding.root,
                    R.string.self_control_section_locked_by_guardian,
                    HisnFeedback.Severity.WARNING
                )
                return@setOnCheckedChangeListener
            }
            // Keep switch synced to uiState until MainActivity finishes permission/engine transition
            buttonView.isChecked = viewModel.uiState.value.isAiRunning
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                Bundle().apply { putBoolean(RESULT_ENABLE_AI, isChecked) }
            )
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    val ctx = context ?: return@collect
                    if (_binding != null) {
                        renderState(state, ctx)
                    }
                }
            }
        }
    }

    private fun renderState(state: SettingsUiState, ctx: Context) {
        if (binding.switchAiSheetToggle.isChecked != state.isAiRunning) {
            binding.switchAiSheetToggle.isChecked = state.isAiRunning
        }
        binding.switchAiSheetToggle.alpha = if (state.isAiControlLocked) 0.55f else 1.0f

        val onSurfaceVariant = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOnSurfaceVariant
        )

        if (state.isAiRunning) {
            if (state.aiInitError.isNotEmpty()) {
                binding.tvAiSheetStatus.text = state.aiInitError
                binding.tvAiSheetStatus.setTextColor(ContextCompat.getColor(ctx, R.color.status_orange))
            } else {
                binding.tvAiSheetStatus.setText(R.string.ai_shield_status_running_short)
                binding.tvAiSheetStatus.setTextColor(ContextCompat.getColor(ctx, R.color.status_green))
            }

            val fpsText = getString(R.string.ai_fps_format, state.aiFps)
            val modelText = getString(R.string.ai_model_active_format, state.aiModelName)
            if (state.aiLastDetectionLabel.isNotEmpty()) {
                val confPercent = (state.aiLastDetectionConfidence * 100).toInt()
                val detText = getString(R.string.ai_last_detection_format, state.aiLastDetectionLabel, confPercent)
                binding.tvAiSheetMetrics.text = getString(R.string.ai_metrics_full_format, fpsText, detText, modelText)
                binding.tvAiSheetMetrics.setTextColor(ContextCompat.getColor(ctx, R.color.status_orange))
            } else {
                binding.tvAiSheetMetrics.text = getString(R.string.ai_metrics_simple_format, fpsText, modelText)
                binding.tvAiSheetMetrics.setTextColor(onSurfaceVariant)
            }
            binding.cardAiSheetMetrics.visibility = View.VISIBLE
        } else {
            if (state.aiInitError.isNotEmpty()) {
                binding.tvAiSheetStatus.text = state.aiInitError
                binding.tvAiSheetStatus.setTextColor(ContextCompat.getColor(ctx, R.color.status_orange))
            } else {
                binding.tvAiSheetStatus.setText(R.string.ai_shield_status_stopped_short)
                binding.tvAiSheetStatus.setTextColor(onSurfaceVariant)
            }
            binding.cardAiSheetMetrics.visibility = View.GONE
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "tag_ai_shield_settings_sheet"
        const val REQUEST_KEY = "req_ai_shield_settings"
        const val RESULT_ENABLE_AI = "result_enable_ai"

        fun newInstance(): AiShieldSettingsBottomSheet = AiShieldSettingsBottomSheet()
    }
}
