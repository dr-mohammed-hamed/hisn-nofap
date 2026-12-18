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
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.databinding.BottomSheetAiShieldSettingsBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Progressive-disclosure bottom sheet for Screen AI Vision toggle, sensitivity control,
 * live engine & GPU accelerator diagnostics, target apps management, and banking note.
 */
class AiShieldSettingsBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetAiShieldSettingsBinding? = null
    private val binding: BottomSheetAiShieldSettingsBinding
        get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private val viewModel: SettingsViewModel by viewModel(ownerProducer = { requireParentFragment() })
    private var isRenderingState = false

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
            if (isRenderingState || !buttonView.isPressed) return@setOnCheckedChangeListener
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
                Bundle().apply {
                    putString(RESULT_ACTION, ACTION_TOGGLE_AI)
                    putBoolean(RESULT_ENABLE_AI, isChecked)
                }
            )
        }

        binding.chipGroupAiSensitivity.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isRenderingState) return@setOnCheckedStateChangeListener
            if (viewModel.uiState.value.isAiControlLocked) {
                isRenderingState = true
                try {
                    renderSensitivity(viewModel.uiState.value)
                } finally {
                    isRenderingState = false
                }
                HisnFeedback.show(
                    binding.root,
                    R.string.self_control_section_locked_by_guardian,
                    HisnFeedback.Severity.WARNING
                )
                return@setOnCheckedStateChangeListener
            }
            val selected = when (checkedIds.firstOrNull()) {
                R.id.chipSensitivityStrict -> DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT
                R.id.chipSensitivityQuiet -> DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET
                else -> DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED
            }
            if (selected != viewModel.uiState.value.aiSensitivity) {
                viewModel.setAiSensitivity(selected)
            }
        }

        binding.cardManageAiTargetApps.setOnClickListener {
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                Bundle().apply { putString(RESULT_ACTION, ACTION_MANAGE_TARGET_APPS) }
            )
            dismissAllowingStateLoss()
        }

        binding.btnReprobeGpu.setOnClickListener {
            viewModel.triggerGpuReprobe()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    try {
                        viewModel.startAiMetricsTicker()
                        awaitCancellation()
                    } finally {
                        viewModel.stopAiMetricsTicker()
                    }
                }
                launch {
                    viewModel.uiState.collect { state ->
                        val ctx = context ?: return@collect
                        if (_binding != null) {
                            renderState(state, ctx)
                        }
                    }
                }
            }
        }
    }

    private fun renderState(state: SettingsUiState, ctx: Context) {
        isRenderingState = true
        try {
            if (binding.switchAiSheetToggle.isChecked != state.isAiRunning) {
                binding.switchAiSheetToggle.isChecked = state.isAiRunning
            }
            binding.switchAiSheetToggle.alpha = if (state.isAiControlLocked) 0.55f else 1.0f

            renderStatusHeader(state, ctx)
            renderLiveMetricsCard(state, ctx)
            renderSensitivity(state)
            renderDiagnosticsCard(state, ctx)
        } finally {
            isRenderingState = false
        }
    }

    private fun renderStatusHeader(state: SettingsUiState, ctx: Context) {
        val onSurfaceVariant = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOnSurfaceVariant
        )
        when {
            state.aiInitError.isNotEmpty() -> {
                binding.tvAiSheetStatus.text = state.aiInitError
                binding.tvAiSheetStatus.setTextColor(ContextCompat.getColor(ctx, R.color.status_orange))
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_error)
                binding.tvAiSheetStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.status_orange))
                binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_amber)
            }
            state.isAiEngineActiveNow -> {
                binding.tvAiSheetStatus.setText(R.string.ai_shield_status_running_short)
                binding.tvAiSheetStatus.setTextColor(ContextCompat.getColor(ctx, R.color.status_green))
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_active)
                binding.tvAiSheetStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.status_green))
                binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_green)
            }
            state.isAiStandbyReady -> {
                binding.tvAiSheetStatus.setText(R.string.ai_shield_status_standby_ready)
                binding.tvAiSheetStatus.setTextColor(ContextCompat.getColor(ctx, R.color.status_green))
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_standby)
                binding.tvAiSheetStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.status_green))
                binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_green)
            }
            state.isAiRunning -> {
                binding.tvAiSheetStatus.setText(R.string.ai_shield_status_running_short)
                binding.tvAiSheetStatus.setTextColor(ContextCompat.getColor(ctx, R.color.status_green))
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_active)
                binding.tvAiSheetStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.status_green))
                binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_green)
            }
            else -> {
                binding.tvAiSheetStatus.setText(R.string.ai_shield_status_stopped_short)
                binding.tvAiSheetStatus.setTextColor(onSurfaceVariant)
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_stopped)
                binding.tvAiSheetStatusBadge.setTextColor(onSurfaceVariant)
                binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_neutral)
            }
        }
    }

    private fun renderLiveMetricsCard(state: SettingsUiState, ctx: Context) {
        val onSurfaceVariant = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOnSurfaceVariant
        )
        if (state.isAiEngineActiveNow || (state.isAiRunning && !state.isAiStandbyReady)) {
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
            binding.cardAiSheetMetrics.visibility = View.GONE
        }
    }

    private fun renderSensitivity(state: SettingsUiState) {
        val normalized = DevicePolicyBundle.normalizeScreenAiSensitivity(state.aiSensitivity)
        val targetChipId = when (normalized) {
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT -> R.id.chipSensitivityStrict
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET -> R.id.chipSensitivityQuiet
            else -> R.id.chipSensitivityBalanced
        }
        if (binding.chipGroupAiSensitivity.checkedChipId != targetChipId) {
            binding.chipGroupAiSensitivity.check(targetChipId)
        }
        val descRes = when (normalized) {
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT -> R.string.ai_sensitivity_desc_strict
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET -> R.string.ai_sensitivity_desc_quiet
            else -> R.string.ai_sensitivity_desc_balanced
        }
        binding.tvAiSensitivityDesc.setText(descRes)

        val enabled = !state.isAiControlLocked
        binding.chipSensitivityBalanced.isEnabled = enabled
        binding.chipSensitivityStrict.isEnabled = enabled
        binding.chipSensitivityQuiet.isEnabled = enabled
        binding.cardAiSensitivity.alpha = if (enabled) 1.0f else 0.6f
    }

    private fun renderDiagnosticsCard(state: SettingsUiState, ctx: Context) {
        binding.tvDiagBackendValue.text = when (state.aiDelegateName) {
            "GPU_FP16" -> getString(R.string.ai_diagnostics_backend_gpu_fp16)
            "GPU_FP32" -> getString(R.string.ai_diagnostics_backend_gpu_fp32)
            "XNNPACK", "XNNPACK_ONLY" -> getString(R.string.ai_diagnostics_backend_xnnpack)
            else -> getString(R.string.ai_diagnostics_backend_unknown)
        }

        binding.tvDiagCaptureValue.text = when (state.aiCaptureMode) {
            "STANDALONE_A11Y" -> getString(R.string.ai_diagnostics_capture_a11y)
            "MEDIA_PROJECTION" -> getString(R.string.ai_diagnostics_capture_projection)
            else -> getString(R.string.ai_diagnostics_capture_idle)
        }

        binding.tvDiagLatencyValue.text = getString(
            R.string.ai_diagnostics_latency_format,
            state.aiFps,
            state.aiAvgInferenceMs,
            state.aiAvgCaptureMs
        )

        binding.tvDiagProbeValue.text = getString(
            R.string.ai_diagnostics_probe_format,
            state.aiProbeStatus,
            state.aiProbeReason
        )

        binding.tvDiagBenchmarkValue.text = if (state.aiBenchmarkGpuMs > 0L || state.aiBenchmarkXnnpackMs > 0L) {
            getString(
                R.string.ai_diagnostics_benchmark_format,
                state.aiBenchmarkGpuMs,
                state.aiBenchmarkXnnpackMs
            )
        } else {
            getString(R.string.ai_diagnostics_benchmark_pending)
        }

        binding.tvDiagSkippedValue.text = getString(
            R.string.ai_diagnostics_skipped_format,
            state.aiSkippedStaticFrames,
            state.aiSkippedTextFrames
        )

        val reprobing = state.isGpuReprobeInProgress
        binding.btnReprobeGpu.isEnabled = !reprobing
        binding.btnReprobeGpu.setText(
            if (reprobing) R.string.ai_reprobe_gpu_running else R.string.ai_reprobe_gpu_btn
        )
        binding.progressReprobeGpu.visibility = if (reprobing) View.VISIBLE else View.GONE

        val onSurface = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOnSurface
        )
        binding.tvDiagBackendValue.setTextColor(
            if (state.aiDelegateName.startsWith("GPU")) ContextCompat.getColor(ctx, R.color.status_green) else onSurface
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "tag_ai_shield_settings_sheet"
        const val REQUEST_KEY = "req_ai_shield_settings"
        const val RESULT_ACTION = "result_action"
        const val RESULT_ENABLE_AI = "result_enable_ai"
        const val ACTION_TOGGLE_AI = "action_toggle_ai"
        const val ACTION_MANAGE_TARGET_APPS = "action_manage_target_apps"

        fun newInstance(): AiShieldSettingsBottomSheet = AiShieldSettingsBottomSheet()
    }
}
