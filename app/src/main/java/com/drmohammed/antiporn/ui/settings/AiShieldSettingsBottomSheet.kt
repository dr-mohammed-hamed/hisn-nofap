package com.drmohammed.antiporn.ui.settings

import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.databinding.BottomSheetAiShieldSettingsBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Progressive-disclosure bottom sheet for Screen AI Vision toggle, sensitivity control,
 * collapsible developer diagnostics, target apps management, and banking note.
 *
 * Supports both local instant-save mode and remote guardian internal draft mode.
 */
class AiShieldSettingsBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetAiShieldSettingsBinding? = null
    private val binding: BottomSheetAiShieldSettingsBinding
        get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private val viewModel: SettingsViewModel by viewModel()
    private var isRenderingState = false
    private var isDiagnosticsExpanded = false

    private var isRemote = false
    private var wardId: String? = null
    private var initialRemoteEnabled = false
    private var initialRemoteSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED
    private var initialRemoteProtectionLevel: String = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED
    private var hasExplicitInitialProtectionLevel = false
    private var draftEnabled = false
    private var draftSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED
    private var draftProtectionLevel: String = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED
    private var hasModifiedEnabled = false
    private var hasModifiedSensitivity = false
    private var hasModifiedProtectionLevel = false
    private var discardDialog: AlertDialog? = null
    private var allowImmediateDismiss = false
    private var wasReprobingGpu = false
    private var lastRuntimeAlertKey: String = ""
    private var hasBoundRuntimeAlert = false
    private var remoteSheetBehaviorCallback: BottomSheetBehavior.BottomSheetCallback? = null
    private var remoteBackPressedCallback: OnBackPressedCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isRemote = arguments?.getBoolean(ARG_IS_REMOTE, false) ?: false
        wardId = arguments?.getString(ARG_WARD_ID)
        isDiagnosticsExpanded = savedInstanceState?.getBoolean(KEY_DIAGNOSTICS_EXPANDED, false) ?: false

        if (isRemote) {
            val args = arguments
            if (args != null && args.containsKey(ARG_INITIAL_ENABLED)) {
                initialRemoteEnabled = args.getBoolean(ARG_INITIAL_ENABLED, false)
                initialRemoteSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(
                    args.getString(ARG_INITIAL_SENSITIVITY)
                        ?: DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED
                )
                hasExplicitInitialProtectionLevel = args.containsKey(ARG_INITIAL_PROTECTION_LEVEL)
                initialRemoteProtectionLevel = if (hasExplicitInitialProtectionLevel) {
                    AiProtectionLevel.normalizeForRoundTrip(args.getString(ARG_INITIAL_PROTECTION_LEVEL))
                } else {
                    DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED
                }
            } else {
                val parsed = args?.getString(ARG_INITIAL_POLICY_JSON)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { DevicePolicyBundle.fromJsonOrNull(it) }
                initialRemoteEnabled = parsed?.isScreenAiEnabledGlobally ?: false
                initialRemoteSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(
                    parsed?.screenAiSensitivity ?: DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED
                )
                hasExplicitInitialProtectionLevel = parsed != null
                initialRemoteProtectionLevel = AiProtectionLevel.normalizeForRoundTrip(
                    parsed?.screenAiProtectionLevel ?: DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED
                )
            }
            if (savedInstanceState != null && savedInstanceState.containsKey(KEY_INITIAL_ENABLED)) {
                initialRemoteEnabled = savedInstanceState.getBoolean(KEY_INITIAL_ENABLED, initialRemoteEnabled)
                initialRemoteSensitivity = savedInstanceState.getString(KEY_INITIAL_SENSITIVITY)
                    ?.let { DevicePolicyBundle.normalizeScreenAiSensitivity(it) }
                    ?: initialRemoteSensitivity
                initialRemoteProtectionLevel = savedInstanceState.getString(KEY_INITIAL_PROTECTION_LEVEL)
                    ?.let { AiProtectionLevel.normalizeForRoundTrip(it) }
                    ?: initialRemoteProtectionLevel
            }
            draftEnabled = savedInstanceState?.getBoolean(KEY_DRAFT_ENABLED, initialRemoteEnabled)
                ?: initialRemoteEnabled
            draftSensitivity = savedInstanceState?.getString(KEY_DRAFT_SENSITIVITY)
                ?.let { DevicePolicyBundle.normalizeScreenAiSensitivity(it) }
                ?: initialRemoteSensitivity
            draftProtectionLevel = savedInstanceState?.getString(KEY_DRAFT_PROTECTION_LEVEL)
                ?.let { AiProtectionLevel.normalizeForRoundTrip(it) }
                ?: initialRemoteProtectionLevel
            hasModifiedEnabled = savedInstanceState?.getBoolean(KEY_MODIFIED_ENABLED, draftEnabled != initialRemoteEnabled)
                ?: (draftEnabled != initialRemoteEnabled)
            hasModifiedSensitivity = savedInstanceState?.getBoolean(KEY_MODIFIED_SENSITIVITY, draftSensitivity != initialRemoteSensitivity)
                ?: (draftSensitivity != initialRemoteSensitivity)
            hasModifiedProtectionLevel = savedInstanceState?.getBoolean(KEY_MODIFIED_PROTECTION_LEVEL, draftProtectionLevel != initialRemoteProtectionLevel)
                ?: (draftProtectionLevel != initialRemoteProtectionLevel)
        }
    }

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

        setupDiagnosticsToggle()
        setupRemoteBackAndCancelGuard()

        if (isRemote) {
            binding.cardAiDiagnostics.isVisible = false
            binding.cardAiSheetMetrics.isVisible = false
            binding.cardManageAiTargetApps.isVisible = false
            binding.tvRemoteAiScopeNote.isVisible = true
            renderRemoteDraftState(requireContext())
        } else {
            binding.tvRemoteAiScopeNote.isVisible = false
            binding.btnSaveRemoteAiShield.isVisible = false
            renderState(viewModel.uiState.value, requireContext())
        }

        binding.switchAiSheetToggle.setOnCheckedChangeListener { buttonView, isChecked ->
            if (isRenderingState || !buttonView.isPressed) return@setOnCheckedChangeListener
            if (isRemote) {
                draftEnabled = isChecked
                hasModifiedEnabled = (isChecked != initialRemoteEnabled)
                context?.let { renderRemoteDraftState(it) }
                return@setOnCheckedChangeListener
            }
            if (viewModel.uiState.value.isAiControlLocked) {
                isRenderingState = true
                try {
                    buttonView.isChecked = !isChecked
                } finally {
                    isRenderingState = false
                }
                HisnFeedback.show(
                    binding.root,
                    R.string.self_control_section_locked_by_guardian,
                    HisnFeedback.Severity.WARNING
                )
                return@setOnCheckedChangeListener
            }
            // Keep switch synced to uiState until MainActivity finishes permission/engine transition
            isRenderingState = true
            try {
                buttonView.isChecked = viewModel.uiState.value.isAiRunning
            } finally {
                isRenderingState = false
            }
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                Bundle().apply {
                    putString(RESULT_ACTION, ACTION_TOGGLE_AI)
                    putBoolean(RESULT_ENABLE_AI, isChecked)
                }
            )
        }

        binding.chipGroupAiProtectionLevel.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isRenderingState) return@setOnCheckedStateChangeListener
            val selected = when (checkedIds.firstOrNull()) {
                R.id.chipProtectionStrict -> DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT
                R.id.chipProtectionMaximum -> DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM
                else -> DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED
            }
            if (isRemote) {
                draftProtectionLevel = selected
                hasModifiedProtectionLevel = (selected != initialRemoteProtectionLevel)
                context?.let { renderRemoteDraftState(it) }
                return@setOnCheckedStateChangeListener
            }
            if (viewModel.uiState.value.isAiControlLocked) {
                isRenderingState = true
                try {
                    renderProtectionLevel(viewModel.uiState.value.aiProtectionLevel, isLocked = true)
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
            // Always forward user selection so rapid A -> B -> A clicks are never dropped against stale saved uiState.
            viewModel.setAiProtectionLevel(selected) { result ->
                    if (!isAdded || _binding == null) return@setAiProtectionLevel
                    if (result != SettingsViewModel.AiSensitivitySaveResult.SAVED) {
                        isRenderingState = true
                        try {
                            renderProtectionLevel(
                                viewModel.uiState.value.aiProtectionLevel,
                                isLocked = viewModel.uiState.value.isAiControlLocked
                            )
                        } finally {
                            isRenderingState = false
                        }
                    }
                    when (result) {
                        SettingsViewModel.AiSensitivitySaveResult.SAVED -> HisnFeedback.show(
                            binding.root,
                            R.string.app_control_saved_instant,
                            HisnFeedback.Severity.SUCCESS
                        )
                        SettingsViewModel.AiSensitivitySaveResult.LOCKED -> HisnFeedback.show(
                            binding.root,
                            R.string.self_control_section_locked_by_guardian,
                            HisnFeedback.Severity.WARNING
                        )
                        SettingsViewModel.AiSensitivitySaveResult.FAILED -> HisnFeedback.show(
                            binding.root,
                            R.string.toast_self_policy_save_failed,
                            HisnFeedback.Severity.ERROR
                        )
                    }
                }
        }

        binding.chipGroupAiSensitivity.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isRenderingState) return@setOnCheckedStateChangeListener
            val selected = when (checkedIds.firstOrNull()) {
                R.id.chipSensitivityStrict -> DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT
                R.id.chipSensitivityQuiet -> DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET
                else -> DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED
            }
            if (isRemote) {
                draftSensitivity = selected
                hasModifiedSensitivity = (selected != initialRemoteSensitivity)
                context?.let { renderRemoteDraftState(it) }
                return@setOnCheckedStateChangeListener
            }
            if (viewModel.uiState.value.isAiControlLocked) {
                isRenderingState = true
                try {
                    renderSensitivity(viewModel.uiState.value.aiSensitivity, isLocked = true)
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
            // Always forward user selection so rapid A -> B -> A clicks are never dropped against stale saved uiState.
            viewModel.setAiSensitivity(selected) { result ->
                if (!isAdded || _binding == null) return@setAiSensitivity
                if (result != SettingsViewModel.AiSensitivitySaveResult.SAVED) {
                    isRenderingState = true
                    try {
                        renderSensitivity(
                            viewModel.uiState.value.aiSensitivity,
                            isLocked = viewModel.uiState.value.isAiControlLocked
                        )
                    } finally {
                        isRenderingState = false
                    }
                }
                when (result) {
                    SettingsViewModel.AiSensitivitySaveResult.SAVED -> HisnFeedback.show(
                        binding.root,
                        R.string.app_control_saved_instant,
                        HisnFeedback.Severity.SUCCESS
                    )
                    SettingsViewModel.AiSensitivitySaveResult.LOCKED -> HisnFeedback.show(
                        binding.root,
                        R.string.self_control_section_locked_by_guardian,
                        HisnFeedback.Severity.WARNING
                    )
                    SettingsViewModel.AiSensitivitySaveResult.FAILED -> HisnFeedback.show(
                        binding.root,
                        R.string.toast_self_policy_save_failed,
                        HisnFeedback.Severity.ERROR
                    )
                }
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
            if (viewModel.uiState.value.isAiControlLocked) {
                HisnFeedback.show(
                    binding.root,
                    R.string.ai_shield_reprobe_locked_feedback,
                    HisnFeedback.Severity.WARNING
                )
                return@setOnClickListener
            }
            viewModel.triggerGpuReprobe()
        }

        binding.btnSaveRemoteAiShield.setOnClickListener {
            if (!isRemote) return@setOnClickListener
            allowImmediateDismiss = true
            remoteBackPressedCallback?.isEnabled = false
            parentFragmentManager.setFragmentResult(
                RESULT_KEY_REMOTE_AI_SAVED,
                Bundle().apply {
                    putString(RESULT_REMOTE_WARD_ID, wardId)
                    putBoolean(RESULT_REMOTE_BASE_ENABLED, initialRemoteEnabled)
                    putString(RESULT_REMOTE_BASE_SENSITIVITY, initialRemoteSensitivity)
                    putString(RESULT_REMOTE_BASE_PROTECTION_LEVEL, initialRemoteProtectionLevel)
                    if (hasModifiedEnabled) {
                        putBoolean(RESULT_REMOTE_AI_ENABLED, draftEnabled)
                    }
                    if (hasModifiedSensitivity) {
                        putString(RESULT_REMOTE_AI_SENSITIVITY, draftSensitivity)
                    }
                    if (hasModifiedProtectionLevel) {
                        putString(RESULT_REMOTE_AI_PROTECTION_LEVEL, draftProtectionLevel)
                    }
                }
            )
            dismissAllowingStateLoss()
        }

        if (!isRemote) {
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
    }

    private fun setupDiagnosticsToggle() {
        applyDiagnosticsExpanded(isDiagnosticsExpanded, animate = false)
        binding.rowToggleAiDiagnostics.setOnClickListener {
            isDiagnosticsExpanded = !isDiagnosticsExpanded
            applyDiagnosticsExpanded(isDiagnosticsExpanded, animate = true)
        }
    }

    private fun applyDiagnosticsExpanded(expanded: Boolean, animate: Boolean) {
        binding.layoutAiDiagnosticsContent.isVisible = expanded
        val targetRotation = if (expanded) 180f else 0f
        binding.ivToggleAiDiagnosticsChevron.animate().cancel()
        if (animate) {
            binding.ivToggleAiDiagnosticsChevron.animate()
                .rotation(targetRotation)
                .setDuration(180L)
                .start()
        } else {
            binding.ivToggleAiDiagnosticsChevron.rotation = targetRotation
        }
    }

    override fun onStart() {
        super.onStart()
        attachRemoteTouchAndDragGuards()
    }

    private fun setupRemoteBackAndCancelGuard() {
        val currentDialog = dialog ?: return
        if (isRemote) {
            remoteBackPressedCallback?.remove()
            val callback = object : OnBackPressedCallback(hasRemoteDraftChanges()) {
                override fun handleOnBackPressed() {
                    if (isRemote && !allowImmediateDismiss && hasRemoteDraftChanges()) {
                        showDiscardRemoteDraftDialog()
                    } else {
                        isEnabled = false
                        (currentDialog as? ComponentDialog)?.onBackPressedDispatcher?.onBackPressed()
                    }
                }
            }
            (currentDialog as? ComponentDialog)?.onBackPressedDispatcher?.addCallback(
                viewLifecycleOwner,
                callback
            )
            remoteBackPressedCallback = callback
        }
        currentDialog.setOnKeyListener { _, keyCode, event ->
            if (isRemote &&
                keyCode == KeyEvent.KEYCODE_BACK &&
                event.action == KeyEvent.ACTION_UP &&
                hasRemoteDraftChanges()
            ) {
                showDiscardRemoteDraftDialog()
                true
            } else {
                false
            }
        }
    }

    private fun attachRemoteTouchAndDragGuards() {
        val currentDialog = dialog ?: return
        currentDialog.findViewById<View>(com.google.android.material.R.id.touch_outside)
            ?.setOnClickListener {
                if (isRemote && !allowImmediateDismiss && hasRemoteDraftChanges()) {
                    showDiscardRemoteDraftDialog()
                } else if (isCancelable) {
                    currentDialog.cancel()
                }
            }
        val behavior = (currentDialog as? BottomSheetDialog)?.behavior ?: return
        remoteSheetBehaviorCallback?.let { behavior.removeBottomSheetCallback(it) }
        val callback = object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                if (isRemote &&
                    !allowImmediateDismiss &&
                    hasRemoteDraftChanges() &&
                    newState == BottomSheetBehavior.STATE_HIDDEN
                ) {
                    behavior.state = BottomSheetBehavior.STATE_EXPANDED
                    showDiscardRemoteDraftDialog()
                }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) = Unit
        }
        remoteSheetBehaviorCallback = callback
        behavior.addBottomSheetCallback(callback)
    }

    override fun onCancel(dialog: DialogInterface) {
        if (isRemote && !allowImmediateDismiss && hasRemoteDraftChanges()) {
            showDiscardRemoteDraftDialog()
            return
        }
        super.onCancel(dialog)
    }

    private fun hasRemoteDraftChanges(): Boolean =
        isRemote && (
            draftEnabled != initialRemoteEnabled ||
                draftSensitivity != initialRemoteSensitivity ||
                draftProtectionLevel != initialRemoteProtectionLevel
            )

    private fun showDiscardRemoteDraftDialog() {
        val ctx = context ?: return
        if (discardDialog?.isShowing == true) return
        discardDialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.dialog_unsaved_changes_title)
            .setMessage(R.string.dialog_unsaved_changes_msg)
            .setPositiveButton(R.string.btn_discard_changes) { d, _ ->
                d.dismiss()
                allowImmediateDismiss = true
                remoteBackPressedCallback?.isEnabled = false
                dismissAllowingStateLoss()
            }
            .setNegativeButton(R.string.btn_keep_editing, null)
            .setOnDismissListener { discardDialog = null }
            .show()
    }

    private fun renderRemoteDraftState(ctx: Context) {
        isRenderingState = true
        try {
            if (binding.switchAiSheetToggle.isChecked != draftEnabled) {
                binding.switchAiSheetToggle.isChecked = draftEnabled
            }
            binding.switchAiSheetToggle.alpha = 1.0f

            val onSurfaceVariant = MaterialColors.getColor(
                binding.root,
                com.google.android.material.R.attr.colorOnSurfaceVariant
            )
            val cautionColor = MaterialColors.getColor(binding.root, R.attr.colorCaution)
            val primaryColor = MaterialColors.getColor(
                binding.root,
                androidx.appcompat.R.attr.colorPrimary
            )
            val dirty = hasRemoteDraftChanges()
            val toggleChanged = draftEnabled != initialRemoteEnabled
            when {
                toggleChanged && draftEnabled -> {
                    binding.tvAiSheetStatus.setText(R.string.ai_shield_remote_draft_will_enable)
                    binding.tvAiSheetStatus.setTextColor(cautionColor)
                    binding.tvAiSheetStatusBadge.setText(R.string.status_draft_badge)
                    binding.tvAiSheetStatusBadge.setTextColor(cautionColor)
                    binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_amber)
                }
                toggleChanged && !draftEnabled -> {
                    binding.tvAiSheetStatus.setText(R.string.ai_shield_remote_draft_will_disable)
                    binding.tvAiSheetStatus.setTextColor(cautionColor)
                    binding.tvAiSheetStatusBadge.setText(R.string.status_draft_badge)
                    binding.tvAiSheetStatusBadge.setTextColor(cautionColor)
                    binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_amber)
                }
                dirty && initialRemoteEnabled -> {
                    binding.tvAiSheetStatus.setText(R.string.ai_shield_remote_policy_requested)
                    binding.tvAiSheetStatus.setTextColor(cautionColor)
                    binding.tvAiSheetStatusBadge.setText(R.string.status_draft_badge)
                    binding.tvAiSheetStatusBadge.setTextColor(cautionColor)
                    binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_amber)
                }
                dirty -> {
                    binding.tvAiSheetStatus.setText(R.string.ai_shield_status_stopped_short)
                    binding.tvAiSheetStatus.setTextColor(cautionColor)
                    binding.tvAiSheetStatusBadge.setText(R.string.status_draft_badge)
                    binding.tvAiSheetStatusBadge.setTextColor(cautionColor)
                    binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_amber)
                }
                !dirty && initialRemoteEnabled -> {
                    binding.tvAiSheetStatus.setText(R.string.ai_shield_remote_policy_requested)
                    binding.tvAiSheetStatus.setTextColor(primaryColor)
                    binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_remote_badge_requested)
                    binding.tvAiSheetStatusBadge.setTextColor(primaryColor)
                    binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_primary)
                }
                else -> {
                    binding.tvAiSheetStatus.setText(R.string.ai_shield_status_stopped_short)
                    binding.tvAiSheetStatus.setTextColor(onSurfaceVariant)
                    binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_stopped)
                    binding.tvAiSheetStatusBadge.setTextColor(onSurfaceVariant)
                    binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_neutral)
                }
            }

            renderProtectionLevel(draftProtectionLevel, isLocked = false)
            renderSensitivity(draftSensitivity, isLocked = false)
            binding.cardAiRuntimeAlert.isVisible = false

            binding.btnSaveRemoteAiShield.isVisible = dirty
            isCancelable = !dirty
            remoteBackPressedCallback?.isEnabled = dirty
        } finally {
            isRenderingState = false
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
            renderRuntimeAlertBanner(state)
            renderLiveMetricsCard(state, ctx)
            renderProtectionLevel(state.aiProtectionLevel, isLocked = state.isAiControlLocked)
            renderSensitivity(state.aiSensitivity, isLocked = state.isAiControlLocked)
            renderDiagnosticsCard(state, ctx)
        } finally {
            isRenderingState = false
        }
    }

    private fun resolveProtectionLevelShortLabel(level: String): String = when (
        AiProtectionLevel.parseStrictOrNull(level)
    ) {
        AiProtectionLevel.MAXIMUM -> getString(R.string.ai_protection_level_maximum)
        AiProtectionLevel.STRICT -> getString(R.string.ai_protection_level_strict)
        else -> getString(R.string.ai_protection_level_balanced)
    }

    private fun resolveSensitivityShortLabel(sensitivity: String): String = when (
        DevicePolicyBundle.normalizeScreenAiSensitivity(sensitivity)
    ) {
        DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT -> getString(R.string.ai_sensitivity_strict_short)
        DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET -> getString(R.string.ai_sensitivity_quiet_short)
        else -> getString(R.string.ai_sensitivity_balanced_short)
    }

    private fun renderStatusHeader(state: SettingsUiState, ctx: Context) {
        val onSurfaceVariant = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOnSurfaceVariant
        )
        val cautionColor = MaterialColors.getColor(binding.root, R.attr.colorCaution)
        val successColor = MaterialColors.getColor(binding.root, R.attr.colorSuccess)
        val isDegradedStrict = state.aiProtectionLevel == DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM &&
            state.aiEffectiveProtectionLevel == DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT
        val fallback = state.aiProtectionFallbackReason

        when {
            fallback == AiProtectionFallbackReason.TOUCH_PASSTHROUGH_RESTRICTED.name ||
                fallback == AiProtectionFallbackReason.OVERLAY_UNAVAILABLE.name -> {
                binding.tvAiSheetStatus.setText(R.string.ai_shield_status_overlay_unavailable)
                binding.tvAiSheetStatus.setTextColor(cautionColor)
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_error)
                binding.tvAiSheetStatusBadge.setTextColor(cautionColor)
                binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_amber)
            }
            state.aiInitError.isNotEmpty() -> {
                binding.tvAiSheetStatus.text = state.aiInitError
                binding.tvAiSheetStatus.setTextColor(cautionColor)
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_error)
                binding.tvAiSheetStatusBadge.setTextColor(cautionColor)
                binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_amber)
            }
            fallback == AiProtectionFallbackReason.SCANNER_STOPPED.name -> {
                binding.tvAiSheetStatus.setText(R.string.ai_shield_status_scanner_stopped)
                binding.tvAiSheetStatus.setTextColor(cautionColor)
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_stopped)
                binding.tvAiSheetStatusBadge.setTextColor(cautionColor)
                binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_amber)
            }
            state.isAiEngineActiveNow && isDegradedStrict -> {
                binding.tvAiSheetStatus.setText(R.string.ai_shield_status_degraded_strict_temp)
                binding.tvAiSheetStatus.setTextColor(cautionColor)
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_degraded)
                binding.tvAiSheetStatusBadge.setTextColor(cautionColor)
                binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_amber)
            }
            state.isAiEngineActiveNow -> {
                val summary = getString(
                    R.string.self_control_summary_ai_shield_profile,
                    resolveProtectionLevelShortLabel(state.aiEffectiveProtectionLevel),
                    resolveSensitivityShortLabel(state.aiSensitivity)
                )
                binding.tvAiSheetStatus.text = summary
                binding.tvAiSheetStatus.setTextColor(successColor)
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_active)
                binding.tvAiSheetStatusBadge.setTextColor(successColor)
                binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_green)
            }
            state.isAiStandbyReady && isDegradedStrict -> {
                binding.tvAiSheetStatus.setText(R.string.ai_shield_status_degraded_strict_temp)
                binding.tvAiSheetStatus.setTextColor(cautionColor)
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_degraded)
                binding.tvAiSheetStatusBadge.setTextColor(cautionColor)
                binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_amber)
            }
            state.isAiStandbyReady -> {
                val summary = getString(
                    R.string.self_control_summary_ai_shield_profile,
                    resolveProtectionLevelShortLabel(state.aiEffectiveProtectionLevel),
                    resolveSensitivityShortLabel(state.aiSensitivity)
                )
                binding.tvAiSheetStatus.text = summary
                binding.tvAiSheetStatus.setTextColor(successColor)
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_standby)
                binding.tvAiSheetStatusBadge.setTextColor(successColor)
                binding.tvAiSheetStatusBadge.setBackgroundResource(R.drawable.bg_app_badge_green)
            }
            state.isAiRunning -> {
                binding.tvAiSheetStatus.setText(R.string.ai_shield_status_running_short)
                binding.tvAiSheetStatus.setTextColor(successColor)
                binding.tvAiSheetStatusBadge.setText(R.string.ai_shield_badge_active)
                binding.tvAiSheetStatusBadge.setTextColor(successColor)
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

    private fun renderRuntimeAlertBanner(state: SettingsUiState) {
        val isDegradedStrict = state.isAiEnabledInPolicy &&
            state.aiProtectionLevel == DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM &&
            state.aiEffectiveProtectionLevel == DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT
        val alertText: String? = when {
            state.aiIsUnsupportedProtectionLevel -> getString(
                R.string.ai_protection_level_unsupported_notice,
                state.aiRawProtectionLevel.orEmpty()
            )
            state.aiProtectionFallbackReason == AiProtectionFallbackReason.TOUCH_PASSTHROUGH_RESTRICTED.name ->
                getString(R.string.ai_shield_status_touch_restricted)
            state.aiProtectionFallbackReason == AiProtectionFallbackReason.OVERLAY_UNAVAILABLE.name ->
                if (isDegradedStrict) {
                    getString(R.string.ai_shield_status_degraded_strict_reason_overlay)
                } else {
                    getString(R.string.ai_shield_status_overlay_unavailable)
                }
            state.aiProtectionFallbackReason == AiProtectionFallbackReason.SCANNER_STOPPED.name ->
                getString(R.string.ai_shield_status_scanner_stopped)
            isDegradedStrict ->
                if (!state.aiEngineV2Enabled) {
                    getString(R.string.ai_shield_status_degraded_strict_reason_flag)
                } else {
                    getString(R.string.ai_shield_status_degraded_strict_reason_capture)
                }
            else -> null
        }

        val key = alertText.orEmpty()
        if (hasBoundRuntimeAlert && key == lastRuntimeAlertKey) return
        hasBoundRuntimeAlert = true
        lastRuntimeAlertKey = key
        if (alertText != null) {
            binding.tvAiRuntimeAlert.text = alertText
            binding.cardAiRuntimeAlert.isVisible = true
        } else {
            binding.cardAiRuntimeAlert.isVisible = false
        }
    }

    private fun renderProtectionLevel(level: String, isLocked: Boolean) {
        val parsed = AiProtectionLevel.parseStrictOrNull(level) ?: AiProtectionLevel.BALANCED
        val targetChipId = when (parsed) {
            AiProtectionLevel.STRICT -> R.id.chipProtectionStrict
            AiProtectionLevel.MAXIMUM -> R.id.chipProtectionMaximum
            AiProtectionLevel.BALANCED -> R.id.chipProtectionBalanced
        }
        if (binding.chipGroupAiProtectionLevel.checkedChipId != targetChipId) {
            binding.chipGroupAiProtectionLevel.check(targetChipId)
        }
        val descRes = when (parsed) {
            AiProtectionLevel.STRICT -> R.string.ai_protection_level_desc_strict
            AiProtectionLevel.MAXIMUM -> R.string.ai_protection_level_desc_maximum
            AiProtectionLevel.BALANCED -> R.string.ai_protection_level_desc_balanced
        }
        binding.tvAiProtectionLevelDesc.setText(descRes)

        val enabled = !isLocked
        binding.chipProtectionBalanced.isEnabled = enabled
        binding.chipProtectionStrict.isEnabled = enabled
        binding.chipProtectionMaximum.isEnabled = enabled
        binding.cardAiProtectionLevel.alpha = if (enabled) 1.0f else 0.6f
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

    private fun renderSensitivity(sensitivity: String, isLocked: Boolean) {
        val normalized = DevicePolicyBundle.normalizeScreenAiSensitivity(sensitivity)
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

        val enabled = !isLocked
        binding.chipSensitivityBalanced.isEnabled = enabled
        binding.chipSensitivityStrict.isEnabled = enabled
        binding.chipSensitivityQuiet.isEnabled = enabled
        binding.cardAiSensitivity.alpha = if (enabled) 1.0f else 0.6f
    }

    private fun renderDiagnosticsCard(state: SettingsUiState, ctx: Context) {
        binding.tvDiagEffectiveLevelValue.text = getString(
            R.string.ai_diagnostics_effective_level_format,
            state.aiEffectiveProtectionLevel,
            state.aiProtectionFallbackReason
        )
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
        if (wasReprobingGpu && !reprobing && !isRemote) {
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                Bundle().apply { putString(RESULT_ACTION, ACTION_REFRESH_AI_STATE) }
            )
        }
        wasReprobingGpu = reprobing
        val locked = state.isAiControlLocked
        binding.btnReprobeGpu.isEnabled = !reprobing
        binding.btnReprobeGpu.alpha = if (locked) 0.45f else 1.0f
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_DIAGNOSTICS_EXPANDED, isDiagnosticsExpanded)
        if (isRemote) {
            outState.putBoolean(KEY_INITIAL_ENABLED, initialRemoteEnabled)
            outState.putString(KEY_INITIAL_SENSITIVITY, initialRemoteSensitivity)
            outState.putString(KEY_INITIAL_PROTECTION_LEVEL, initialRemoteProtectionLevel)
            outState.putBoolean(KEY_DRAFT_ENABLED, draftEnabled)
            outState.putString(KEY_DRAFT_SENSITIVITY, draftSensitivity)
            outState.putString(KEY_DRAFT_PROTECTION_LEVEL, draftProtectionLevel)
            outState.putBoolean(KEY_MODIFIED_ENABLED, hasModifiedEnabled)
            outState.putBoolean(KEY_MODIFIED_SENSITIVITY, hasModifiedSensitivity)
            outState.putBoolean(KEY_MODIFIED_PROTECTION_LEVEL, hasModifiedProtectionLevel)
        }
    }

    override fun onDestroyView() {
        remoteBackPressedCallback?.remove()
        remoteBackPressedCallback = null
        remoteSheetBehaviorCallback?.let { cb ->
            (dialog as? BottomSheetDialog)?.behavior?.removeBottomSheetCallback(cb)
        }
        remoteSheetBehaviorCallback = null
        discardDialog?.dismiss()
        discardDialog = null
        _binding?.ivToggleAiDiagnosticsChevron?.animate()?.cancel()
        hasBoundRuntimeAlert = false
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
        const val ACTION_REFRESH_AI_STATE = "action_refresh_ai_state"

        const val RESULT_KEY_REMOTE_AI_SAVED = "result_key_remote_ai_saved"
        const val RESULT_REMOTE_WARD_ID = "result_remote_ward_id"
        const val RESULT_REMOTE_AI_ENABLED = "result_remote_ai_enabled"
        const val RESULT_REMOTE_AI_SENSITIVITY = "result_remote_ai_sensitivity"
        const val RESULT_REMOTE_AI_PROTECTION_LEVEL = "result_remote_ai_protection_level"
        const val RESULT_REMOTE_BASE_ENABLED = "result_remote_base_enabled"
        const val RESULT_REMOTE_BASE_SENSITIVITY = "result_remote_base_sensitivity"
        const val RESULT_REMOTE_BASE_PROTECTION_LEVEL = "result_remote_base_protection_level"

        private const val ARG_IS_REMOTE = "arg_is_remote"
        private const val ARG_WARD_ID = "arg_ward_id"
        private const val ARG_INITIAL_POLICY_JSON = "arg_initial_policy_json"
        private const val ARG_INITIAL_ENABLED = "arg_initial_enabled"
        private const val ARG_INITIAL_SENSITIVITY = "arg_initial_sensitivity"
        private const val ARG_INITIAL_PROTECTION_LEVEL = "arg_initial_protection_level"

        private const val KEY_DIAGNOSTICS_EXPANDED = "key_diagnostics_expanded"
        private const val KEY_INITIAL_ENABLED = "key_initial_enabled"
        private const val KEY_INITIAL_SENSITIVITY = "key_initial_sensitivity"
        private const val KEY_INITIAL_PROTECTION_LEVEL = "key_initial_protection_level"
        private const val KEY_DRAFT_ENABLED = "key_draft_enabled"
        private const val KEY_DRAFT_SENSITIVITY = "key_draft_sensitivity"
        private const val KEY_DRAFT_PROTECTION_LEVEL = "key_draft_protection_level"
        private const val KEY_MODIFIED_ENABLED = "key_modified_enabled"
        private const val KEY_MODIFIED_SENSITIVITY = "key_modified_sensitivity"
        private const val KEY_MODIFIED_PROTECTION_LEVEL = "key_modified_protection_level"

        fun newInstance(
            isRemote: Boolean = false,
            wardId: String? = null,
            initialPolicyJson: String? = null
        ): AiShieldSettingsBottomSheet = AiShieldSettingsBottomSheet().apply {
            arguments = Bundle().apply {
                putBoolean(ARG_IS_REMOTE, isRemote)
                putString(ARG_WARD_ID, wardId)
                putString(ARG_INITIAL_POLICY_JSON, initialPolicyJson)
            }
        }

        /**
         * Binder-safe factory for remote guardian editing that passes only scalar values,
         * preventing `TransactionTooLargeException` on large policies.
         */
        fun newRemoteInstance(
            wardId: String,
            initialEnabled: Boolean,
            initialSensitivity: String,
            initialProtectionLevel: String = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED
        ): AiShieldSettingsBottomSheet = AiShieldSettingsBottomSheet().apply {
            arguments = Bundle().apply {
                putBoolean(ARG_IS_REMOTE, true)
                putString(ARG_WARD_ID, wardId)
                putBoolean(ARG_INITIAL_ENABLED, initialEnabled)
                putString(
                    ARG_INITIAL_SENSITIVITY,
                    DevicePolicyBundle.normalizeScreenAiSensitivity(initialSensitivity)
                )
                putString(
                    ARG_INITIAL_PROTECTION_LEVEL,
                    AiProtectionLevel.normalizeForRoundTrip(initialProtectionLevel)
                )
            }
        }
    }
}
