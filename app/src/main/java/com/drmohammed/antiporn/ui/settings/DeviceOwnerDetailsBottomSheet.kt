package com.drmohammed.antiporn.ui.settings

import android.content.DialogInterface
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.SilentActivationEligibility
import com.drmohammed.antiporn.core.engine.DeactivationWindowPhase
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.databinding.BottomSheetDeviceOwnerDetailsBinding
import com.drmohammed.antiporn.provisioning.ui.SilentActivationUpgradeActivity
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.ui.common.CommunityLinkOpener
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.showSafely
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * Material 3 BottomSheet showing active Device Owner status, deactivation countdown/actions,
 * and quick links to diagnostic logs and telemetry export.
 */
class DeviceOwnerDetailsBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetDeviceOwnerDetailsBinding? = null
    private val binding: BottomSheetDeviceOwnerDetailsBinding
        get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private val viewModel: SettingsViewModel by viewModel(ownerProducer = { requireParentFragment() })
    private var silentCardJob: Job? = null
    private var dismissGuard: HisnSheetDismissGuard? = null

    private val silentUpgradeLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        if (isAdded && _binding != null) {
            refreshSilentActivationCard()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetDeviceOwnerDetailsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.FREE_DISMISS,
            disableSwipeToDismiss = true
        ).also { it.attach() }

        setupConfirmListeners()
        renderDeactivationState(viewModel.uiState.value)
        refreshSilentActivationCard()

        binding.btnSilentActivationUpgrade.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            silentUpgradeLauncher.launch(
                SilentActivationUpgradeActivity.createIntent(ctx, allowDirectEnable = false)
            )
        }

        binding.btnJoinTelegramCommunity.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            CommunityLinkOpener.openTelegramCommunity(ctx)
        }

        binding.btnRequestDeactivation.setOnClickListener {
            val state = viewModel.uiState.value
            childFragmentManager.showSafely(TAG_CONFIRM_REQUEST_DEACTIVATION) {
                DeactivationChallengeDialogFragment.newInstance(
                    requestKey = REQ_CONFIRM_REQUEST_DEACTIVATION,
                    delayHours = state.deactivationDelayTier.hours,
                    isSupervised = state.isSupervised
                )
            }
        }

        binding.btnAdjustDeactivationDelay.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            DeactivationDelayPickerHelper.showTierPickerDialog(
                ctx = ctx,
                state = viewModel.uiState.value,
                viewModel = viewModel,
                isUiActive = { isAdded && _binding != null }
            )
        }

        binding.btnCancelDeactivation.setOnClickListener {
            childFragmentManager.showSafely(TAG_CONFIRM_CANCEL_DEACTIVATION) {
                ConfirmActionDialogFragment.newInstance(
                    requestKey = REQ_CONFIRM_CANCEL_DEACTIVATION,
                    titleRes = R.string.btn_cancel_deactivation,
                    messageRes = R.string.dialog_deactivation_cancel_confirm,
                    positiveRes = R.string.btn_confirm_cancel_deactivation,
                    negativeRes = android.R.string.cancel
                )
            }
        }

        binding.btnExecuteDeactivation.setOnClickListener {
            childFragmentManager.showSafely(TAG_CONFIRM_EXECUTE_DEACTIVATION) {
                ConfirmActionDialogFragment.newInstance(
                    requestKey = REQ_CONFIRM_EXECUTE_DEACTIVATION,
                    titleRes = R.string.btn_execute_deactivation,
                    messageRes = R.string.dialog_deactivation_execute_confirm,
                    positiveRes = R.string.btn_confirm_execute_deactivation,
                    negativeRes = android.R.string.cancel
                )
            }
        }

        binding.cardViewLogs.setOnClickListener {
            deliverAction(ACTION_VIEW_LOGS)
            dismiss()
        }

        binding.cardShareTelemetry.setOnClickListener {
            deliverAction(ACTION_SHARE_TELEMETRY)
            dismiss()
        }

        binding.cardSendToDeveloper.setOnClickListener {
            deliverAction(ACTION_SEND_TO_DEVELOPER)
            dismiss()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    if (_binding != null) {
                        renderDeactivationState(state)
                    }
                }
            }
        }
    }

    private fun setupConfirmListeners() {
        childFragmentManager.setFragmentResultListener(REQ_CONFIRM_REQUEST_DEACTIVATION, viewLifecycleOwner) { _, bundle ->
            if (bundle.getBoolean(DeactivationChallengeDialogFragment.RESULT_CONFIRMED, false)) {
                viewModel.requestDeactivation(hasQr = false) { result ->
                    val c = context ?: return@requestDeactivation
                    if (!isAdded || _binding == null || viewLifecycleOwner.lifecycle.currentState < Lifecycle.State.STARTED) {
                        return@requestDeactivation
                    }
                    if (result.isSuccess) {
                        Toast.makeText(c, R.string.toast_deactivation_requested, Toast.LENGTH_LONG).show()
                    } else {
                        val err = result.exceptionOrNull()?.message ?: ""
                        Toast.makeText(c, getString(R.string.error_prefix, err), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        childFragmentManager.setFragmentResultListener(REQ_CONFIRM_CANCEL_DEACTIVATION, viewLifecycleOwner) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                viewModel.cancelDeactivation { result ->
                    val c = context ?: return@cancelDeactivation
                    if (!isAdded || _binding == null || viewLifecycleOwner.lifecycle.currentState < Lifecycle.State.STARTED) {
                        return@cancelDeactivation
                    }
                    if (result.isSuccess) {
                        Toast.makeText(c, R.string.toast_deactivation_cancelled, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        childFragmentManager.setFragmentResultListener(REQ_CONFIRM_EXECUTE_DEACTIVATION, viewLifecycleOwner) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                viewModel.executeDeactivation { result ->
                    val c = context ?: return@executeDeactivation
                    if (!isAdded || _binding == null || viewLifecycleOwner.lifecycle.currentState < Lifecycle.State.STARTED) {
                        return@executeDeactivation
                    }
                    if (result.isSuccess) {
                        Toast.makeText(c, R.string.toast_deactivation_success, Toast.LENGTH_LONG).show()
                        dismissAllowingStateLoss()
                    } else {
                        val err = result.exceptionOrNull()?.message ?: ""
                        Toast.makeText(c, getString(R.string.error_deactivation_execution, err), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun renderDeactivationState(state: SettingsUiState) {
        val ctx = context ?: return
        if (state.isDeactivationPending) {
            binding.btnRequestDeactivation.visibility = View.GONE
            binding.layoutDeactivationDelayOption.visibility = View.GONE
            binding.layoutDeactivationPending.visibility = View.VISIBLE

            binding.pbDeactivationProgress.visibility = if (state.isDeactivating) View.VISIBLE else View.GONE
            binding.btnCancelDeactivation.isEnabled = !state.isDeactivating

            when (state.deactivationWindowPhase) {
                DeactivationWindowPhase.READY_TO_EXECUTE -> {
                    binding.tvDeactivationCountdown.text = getString(
                        R.string.deactivation_execution_window_format,
                        DeactivationDelayPickerHelper.formatDuration(ctx, state.remainingExecutionWindowMs)
                    )
                    binding.tvDeactivationCountdown.setTextColor(ContextCompat.getColor(ctx, R.color.status_green))
                    binding.btnExecuteDeactivation.isEnabled = !state.isDeactivating
                }
                DeactivationWindowPhase.COOLING_DOWN -> {
                    binding.tvDeactivationCountdown.text = getString(
                        R.string.deactivation_countdown_format,
                        DeactivationDelayPickerHelper.formatDuration(ctx, state.remainingDeactivationMs)
                    )
                    binding.tvDeactivationCountdown.setTextColor(ContextCompat.getColor(ctx, R.color.shield_amber_calm))
                    binding.btnExecuteDeactivation.isEnabled = false
                }
                else -> {
                    binding.layoutDeactivationPending.visibility = View.GONE
                    binding.btnRequestDeactivation.visibility = View.VISIBLE
                    binding.layoutDeactivationDelayOption.visibility = View.VISIBLE
                }
            }
        } else {
            binding.btnRequestDeactivation.visibility = View.VISIBLE
            binding.layoutDeactivationDelayOption.visibility = View.VISIBLE
            binding.layoutDeactivationPending.visibility = View.GONE
            binding.tvDeactivationDelaySummary.text = getString(
                R.string.deactivation_current_delay_format,
                DeactivationDelayPickerHelper.tierLabel(ctx, state.deactivationDelayTier)
            )
            val pendingTier = state.pendingDelayReductionTier
            val pendingAt = state.pendingDelayReductionAt
            if (pendingTier != null && pendingAt != null && pendingAt > 0L) {
                val remainingMs = (pendingAt - TrustedTimeProvider.currentTimeMillis(ctx)).coerceAtLeast(0L)
                binding.tvDeactivationPendingReduction.visibility = View.VISIBLE
                binding.tvDeactivationPendingReduction.text = getString(
                    R.string.deactivation_pending_reduction_format,
                    DeactivationDelayPickerHelper.tierLabel(ctx, pendingTier),
                    DeactivationDelayPickerHelper.formatDuration(ctx, remainingMs)
                )
            } else {
                binding.tvDeactivationPendingReduction.visibility = View.GONE
            }
        }
    }

    private fun deliverAction(action: String) {
        parentFragmentManager.setFragmentResult(
            REQUEST_KEY,
            bundleOf(RESULT_ACTION to action)
        )
    }

    override fun onResume() {
        super.onResume()
        refreshSilentActivationCard()
    }

    private fun refreshSilentActivationCard() {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext ?: ctx
        silentCardJob?.cancel()
        silentCardJob = viewLifecycleOwner.lifecycleScope.launch {
            val state = try {
                withContext(Dispatchers.IO) {
                    val isApi30Plus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    val isDo = SafeDpmGateway.isDeviceOwner(appCtx)
                    val canWriteSecure = AccessibilitySelfActivator.canWriteSecureSettings(appCtx)
                    val isEligible = SilentActivationEligibility.isEligible(appCtx)
                    Pair(isApi30Plus && isDo, canWriteSecure to isEligible)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed checking silent activation status for DeviceOwnerDetailsBottomSheet")
                return@launch
            }
            if (!isAdded || _binding == null) return@launch
            val currentCtx = context ?: return@launch
            val (isSupportedDo, flags) = state
            val (canWriteSecure, isEligible) = flags
            when {
                !isSupportedDo -> {
                    binding.cardSilentActivationUpgrade.visibility = View.GONE
                }
                canWriteSecure -> {
                    binding.cardSilentActivationUpgrade.visibility = View.VISIBLE
                    binding.tvSilentActivationStatusBadge.setText(R.string.do_silent_activation_status_active)
                    binding.tvSilentActivationStatusBadge.setBackgroundResource(R.drawable.bg_shield_status_badge)
                    binding.tvSilentActivationStatusBadge.setTextColor(
                        ContextCompat.getColor(currentCtx, R.color.shield_emerald_radiant)
                    )
                    binding.tvSilentActivationDesc.setText(R.string.do_silent_activation_desc_active)
                    binding.btnSilentActivationUpgrade.visibility = View.GONE
                }
                isEligible -> {
                    binding.cardSilentActivationUpgrade.visibility = View.VISIBLE
                    binding.tvSilentActivationStatusBadge.setText(R.string.do_silent_activation_status_available)
                    binding.tvSilentActivationStatusBadge.setBackgroundResource(R.drawable.bg_shield_status_badge_amber)
                    binding.tvSilentActivationStatusBadge.setTextColor(
                        ContextCompat.getColor(currentCtx, R.color.shield_amber_calm)
                    )
                    binding.tvSilentActivationDesc.setText(R.string.do_silent_activation_desc_available)
                    binding.btnSilentActivationUpgrade.visibility = View.VISIBLE
                }
                else -> {
                    binding.cardSilentActivationUpgrade.visibility = View.GONE
                }
            }
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        silentCardJob?.cancel()
        silentCardJob = null
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "DeviceOwnerDetailsSheet"
        const val REQUEST_KEY = "device_owner_details_action_request"
        const val RESULT_ACTION = "result_action"
        const val ACTION_VIEW_LOGS = "action_view_logs"
        const val ACTION_SHARE_TELEMETRY = "action_share_telemetry"
        const val ACTION_SEND_TO_DEVELOPER = "action_send_to_developer"

        private const val REQ_CONFIRM_REQUEST_DEACTIVATION = "req_do_confirm_request_deactivation"
        private const val TAG_CONFIRM_REQUEST_DEACTIVATION = "tag_do_confirm_request_deactivation"
        private const val REQ_CONFIRM_CANCEL_DEACTIVATION = "req_do_confirm_cancel_deactivation"
        private const val TAG_CONFIRM_CANCEL_DEACTIVATION = "tag_do_confirm_cancel_deactivation"
        private const val REQ_CONFIRM_EXECUTE_DEACTIVATION = "req_do_confirm_execute_deactivation"
        private const val TAG_CONFIRM_EXECUTE_DEACTIVATION = "tag_do_confirm_execute_deactivation"

        fun newInstance(): DeviceOwnerDetailsBottomSheet = DeviceOwnerDetailsBottomSheet()
    }
}
