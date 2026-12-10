package com.drmohammed.antiporn.ui.accountability

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.databinding.BottomSheetAppControlBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.showSafely
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Unified per-app control sheet showing Live Status, Daily App Timer configuration,
 * permanent/curfew/AI rules, and shortcuts to Waqfa and Page Shield settings.
 */
class AppControlBottomSheet : BottomSheetDialogFragment() {

    private val viewModel: RemoteAppManagerViewModel by viewModel(ownerProducer = { requireActivity() })

    private var _binding: BottomSheetAppControlBinding? = null
    private val binding: BottomSheetAppControlBinding
        get() = _binding ?: throw IllegalStateException("Binding only valid between onCreateView and onDestroyView")

    private lateinit var targetPackageName: String
    private lateinit var policyBinder: AppControlSheetPolicyBinder
    private lateinit var scheduleBinder: AppControlSheetScheduleBinder

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetPackageName = arguments?.getString(ARG_PACKAGE_NAME).orEmpty()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetAppControlBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (targetPackageName.isBlank()) {
            dismiss()
            return
        }

        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        policyBinder = AppControlSheetPolicyBinder(
            viewModel = viewModel,
            onRequestQuickUnsuspendConfirm = { showQuickUnsuspendConfirmation(it) },
            onLaunchSubScreen = { intent ->
                (activity as? RemoteAppManagerActivity)?.launchSubScreenForResult(intent)
                    ?: startActivity(intent)
            },
            onNavigateAway = { dismiss() }
        )
        scheduleBinder = AppControlSheetScheduleBinder(viewModel, childFragmentManager)

        setupStaticChipLabels()
        setupFragmentResultListeners()
        setupClickListeners()
        observeUiState()
    }

    override fun onDestroyView() {
        AppIconResolver.cancelLoad(binding.ivSheetAppIcon)
        _binding = null
        super.onDestroyView()
    }

    private fun setupStaticChipLabels() {
        val b = binding
        b.chipTimer15m.text = getString(R.string.app_timer_chip_minutes, 15)
        b.chipTimer30m.text = getString(R.string.app_timer_chip_minutes, 30)
        b.chipTimer45m.text = getString(R.string.app_timer_chip_minutes, 45)
        b.chipTimer60m.text = getString(R.string.app_timer_chip_minutes, 60)
        b.chipSession10m.text = getString(R.string.app_timer_chip_minutes, 10)
        b.chipSession15m.text = getString(R.string.app_timer_chip_minutes, 15)
        b.chipSession20m.text = getString(R.string.app_timer_chip_minutes, 20)
        b.chipSession30m.text = getString(R.string.app_timer_chip_minutes, 30)
    }

    private fun setupFragmentResultListeners() {
        childFragmentManager.setFragmentResultListener(REQ_CUSTOM_LIMIT, viewLifecycleOwner) { _, bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) {
                val mins = bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.toIntOrNull()
                if (mins != null && mins in AppTimerConfig.MIN_LIMIT_MINUTES..AppTimerConfig.MAX_LIMIT_MINUTES) {
                    viewModel.setDailyLimitMinutes(targetPackageName, mins)
                }
            }
            // Always re-sync chips (handles cancel, invalid input, floor violation, lock, or unchanged limit).
            val latestState = viewModel.uiState.value
            latestState.allOverviews
                .firstOrNull { it.packageName == targetPackageName }
                ?.let { bindDailyTimer(it, latestState) }
        }

        childFragmentManager.setFragmentResultListener(REQ_CONFIRM_UNSUSPEND, viewLifecycleOwner) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                viewModel.uiState.value.allOverviews
                    .firstOrNull { it.packageName == targetPackageName }
                    ?.let { viewModel.executeQuickUnsuspend(it) }
            }
        }
    }

    private fun setupClickListeners() {
        binding.btnSheetDone.setOnClickListener { dismiss() }
        binding.chipTimerUnlimited.setOnClickListener { viewModel.setDailyLimitMinutes(targetPackageName, null) }
        binding.chipTimer15m.setOnClickListener { viewModel.setDailyLimitMinutes(targetPackageName, 15) }
        binding.chipTimer30m.setOnClickListener { viewModel.setDailyLimitMinutes(targetPackageName, 30) }
        binding.chipTimer45m.setOnClickListener { viewModel.setDailyLimitMinutes(targetPackageName, 45) }
        binding.chipTimer60m.setOnClickListener { viewModel.setDailyLimitMinutes(targetPackageName, 60) }
        binding.chipTimerCustom.setOnClickListener { showCustomLimitDialog() }
        binding.chipSessionOff.setOnClickListener { viewModel.setMaxSessionMinutes(targetPackageName, null) }
        binding.chipSession10m.setOnClickListener { viewModel.setMaxSessionMinutes(targetPackageName, 10) }
        binding.chipSession15m.setOnClickListener { viewModel.setMaxSessionMinutes(targetPackageName, 15) }
        binding.chipSession20m.setOnClickListener { viewModel.setMaxSessionMinutes(targetPackageName, 20) }
        binding.chipSession30m.setOnClickListener { viewModel.setMaxSessionMinutes(targetPackageName, 30) }
    }

    private fun observeUiState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    val overview = state.allOverviews.firstOrNull { it.packageName == targetPackageName } ?: return@collect
                    bindOverview(overview, state)
                }
            }
        }
    }

    private fun bindOverview(overview: ManagedAppOverview, state: RemoteAppManagerUiState) {
        val b = binding
        b.tvSheetAppName.text = overview.appName
        b.tvSheetPackageName.text = overview.packageName
        b.tvSheetHighRiskBadge.visibility = if (overview.isHighRisk) View.VISIBLE else View.GONE

        AppIconResolver.loadIcon(
            imageView = b.ivSheetAppIcon,
            packageName = overview.packageName,
            appName = overview.appName,
            isLocalMode = state.isLocalMode
        )

        policyBinder.bindLiveStatus(b, overview)
        bindDailyTimer(overview, state)
        scheduleBinder.bindSchedule(b, overview, state)
        policyBinder.bindRuleSwitches(b, overview, state)
        policyBinder.bindOtherShields(b, overview, state)
    }

    private fun bindDailyTimer(overview: ManagedAppOverview, state: RemoteAppManagerUiState) {
        val b = binding
        val ctx = requireContext()
        val isEditable = (state.isLocalMode || !state.isPolicyLoadFailed) &&
            !state.isSaving && !state.isLoading && !state.isRepairing
        val lockedAll = overview.isDailyLimitLockedByGuardian
        val floor = overview.guardianFloorLimitMinutes

        when {
            lockedAll -> {
                b.tvSheetTimerPolicyHint.visibility = View.VISIBLE
                b.tvSheetTimerPolicyHint.text = getString(R.string.app_timer_locked_by_guardian)
            }
            floor != null -> {
                b.tvSheetTimerPolicyHint.visibility = View.VISIBLE
                b.tvSheetTimerPolicyHint.text = getString(R.string.app_timer_monotonic_floor_hint, floor)
            }
            else -> b.tvSheetTimerPolicyHint.visibility = View.GONE
        }

        b.tvSheetDailyUsageStats.text = AppOverviewFormatter.formatUsageStatsLine(ctx, overview)
        val limit = overview.dailyLimitMinutes
        if (limit != null && limit > 0) {
            b.progressDailyUsage.visibility = View.VISIBLE
            val limitSec = limit * 60
            val pct = ((overview.dailyUsedSeconds.toFloat() / limitSec.toFloat()) * 100f)
                .toInt().coerceIn(0, 100)
            b.progressDailyUsage.setProgressCompat(pct, true)
            val indicatorColor = when {
                overview.isDailyTimerExhausted -> ContextCompat.getColor(ctx, R.color.status_red)
                pct >= 80 -> ContextCompat.getColor(ctx, R.color.shield_amber_calm)
                else -> MaterialColors.getColor(b.root, androidx.appcompat.R.attr.colorPrimary)
            }
            b.progressDailyUsage.setIndicatorColor(indicatorColor)
        } else {
            b.progressDailyUsage.visibility = View.GONE
        }

        val chipsToPresets = listOf(
            b.chipTimerUnlimited to null,
            b.chipTimer15m to 15,
            b.chipTimer30m to 30,
            b.chipTimer45m to 45,
            b.chipTimer60m to 60
        )
        for ((chip, mins) in chipsToPresets) {
            val allowedByFloor = floor == null || (mins != null && mins <= floor)
            applyChipAvailability(chip, enabled = isEditable && !lockedAll && allowedByFloor)
            chip.isChecked = (limit == mins)
        }

        applyChipAvailability(b.chipTimerCustom, enabled = isEditable && !lockedAll)
        val isCustom = limit != null && limit !in AppTimerConfig.QUICK_PRESET_MINUTES
        b.chipTimerCustom.isChecked = isCustom
        b.chipTimerCustom.text = if (isCustom) {
            getString(R.string.app_timer_chip_minutes, limit ?: 0)
        } else {
            getString(R.string.app_timer_chip_custom)
        }

        val sessionLimit = state.maxSessionMinutes[overview.packageName]
        val sessionFloor = if (state.isLocalMode) {
            RemoteAppManagerStateReducer.resolveGuardianSessionCap(state.currentPolicy, overview.packageName)
        } else {
            null
        }
        val sessionPresets = listOf(
            b.chipSessionOff to null,
            b.chipSession10m to 10,
            b.chipSession15m to 15,
            b.chipSession20m to 20,
            b.chipSession30m to 30
        )
        for ((chip, mins) in sessionPresets) {
            val allowedBySessionFloor = sessionFloor == null || (mins != null && mins <= sessionFloor)
            applyChipAvailability(chip, enabled = isEditable && !lockedAll && allowedBySessionFloor)
            chip.isChecked = (sessionLimit == mins)
        }
    }

    private fun applyChipAvailability(chip: Chip, enabled: Boolean) {
        chip.isEnabled = enabled
        chip.alpha = if (enabled) 1.0f else 0.45f
    }

    private fun showCustomLimitDialog() {
        val current = viewModel.uiState.value.appTimersMinutes[targetPackageName]
        childFragmentManager.showSafely(TAG_CUSTOM_LIMIT) {
            TextInputDialogFragment.newInstance(
                requestKey = REQ_CUSTOM_LIMIT,
                titleRes = R.string.app_timer_dialog_custom_title,
                hintRes = R.string.app_timer_dialog_custom_hint,
                initialText = current?.toString().orEmpty(),
                positiveRes = R.string.btn_save,
                negativeRes = R.string.dialog_btn_cancel,
                inputType = InputType.TYPE_CLASS_NUMBER,
                singleLine = true,
                validationMode = TextInputDialogFragment.VALIDATION_INT_RANGE_1_720
            )
        }
    }

    private fun showQuickUnsuspendConfirmation(overview: ManagedAppOverview) {
        val state = viewModel.uiState.value
        val message = if (state.isLocalMode) {
            getString(R.string.dialog_quick_unsuspend_msg_local, overview.appName)
        } else {
            getString(R.string.dialog_quick_unsuspend_msg_remote, overview.appName, state.wardName)
        }
        childFragmentManager.showSafely(TAG_CONFIRM_UNSUSPEND) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CONFIRM_UNSUSPEND,
                titleRes = R.string.dialog_quick_unsuspend_title,
                messageText = message,
                positiveRes = R.string.btn_unsuspend_action,
                negativeRes = android.R.string.cancel,
                payload = bundleOf(ARG_PACKAGE_NAME to overview.packageName)
            )
        }
    }

    companion object {
        const val TAG = "AppControlBottomSheet"
        private const val ARG_PACKAGE_NAME = "arg_package_name"
        private const val REQ_CUSTOM_LIMIT = "req_app_timer_custom_limit"
        private const val TAG_CUSTOM_LIMIT = "tag_app_timer_custom_limit"
        private const val REQ_CONFIRM_UNSUSPEND = "req_sheet_quick_unsuspend"
        private const val TAG_CONFIRM_UNSUSPEND = "tag_sheet_quick_unsuspend"

        fun newInstance(packageName: String): AppControlBottomSheet {
            return AppControlBottomSheet().apply {
                arguments = bundleOf(ARG_PACKAGE_NAME to packageName)
            }
        }
    }
}
