package com.drmohammed.antiporn.ui.settings

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetOtaUpdatesBinding
import com.drmohammed.antiporn.ota.model.OtaUpdateState
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.showSafely
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Progressive-disclosure bottom sheet for OTA updates, progress, and Beta channel opt-in.
 */
class OtaUpdatesBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetOtaUpdatesBinding? = null
    private val binding: BottomSheetOtaUpdatesBinding
        get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private val viewModel: SettingsViewModel by viewModel(ownerProducer = { requireParentFragment() })
    private var dismissGuard: HisnSheetDismissGuard? = null

    private data class OtaDisplaySpec(
        val statusText: String,
        val showProgress: Boolean,
        val indeterminate: Boolean,
        val progress: Int = 0,
        val buttonEnabled: Boolean,
        val buttonTextRes: Int,
        val primaryAction: String = ACTION_CHECK_OTA,
        val showRedownload: Boolean = false,
        val redownloadEnabled: Boolean = true
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetOtaUpdatesBinding.inflate(inflater, container, false)
        return binding.root
    }

    private var lastActionClickElapsedMs: Long = 0L

    private fun runActionDebounced(action: () -> Unit) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastActionClickElapsedMs < ACTION_DEBOUNCE_MS) return
        lastActionClickElapsedMs = now
        action()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.FREE_DISMISS,
            isBusy = { isOperationInProgress() },
            disableSwipeToDismiss = true
        ).also { it.attach() }

        setupBetaConsentListener()
        renderState(viewModel.uiState.value)

        binding.btnOtaSheetAction.setOnClickListener {
            runActionDebounced {
                val action = it.tag as? String ?: ACTION_CHECK_OTA
                parentFragmentManager.setFragmentResult(
                    REQUEST_KEY,
                    Bundle().apply { putString(RESULT_ACTION, action) }
                )
            }
        }

        binding.btnOtaSheetRedownload.setOnClickListener {
            runActionDebounced {
                parentFragmentManager.setFragmentResult(
                    REQUEST_KEY,
                    Bundle().apply { putString(RESULT_ACTION, ACTION_FORCE_REDOWNLOAD_OTA) }
                )
            }
        }

        binding.switchOtaSheetBeta.setOnCheckedChangeListener { buttonView, isChecked ->
            if (!buttonView.isPressed) return@setOnCheckedChangeListener
            if (isChecked) {
                buttonView.isChecked = false
                childFragmentManager.showSafely(TAG_BETA_CONSENT) {
                    ConfirmActionDialogFragment.newInstance(
                        requestKey = REQ_BETA_CONSENT,
                        titleRes = R.string.ota_beta_consent_title,
                        messageRes = R.string.ota_beta_consent_message,
                        positiveRes = R.string.ota_beta_consent_confirm,
                        negativeRes = android.R.string.cancel
                    )
                }
            } else {
                viewModel.setBetaChannelEnabled(false)
                HisnFeedback.show(binding.root, R.string.ota_beta_disabled_notice, HisnFeedback.Severity.INFO)
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    if (_binding != null) {
                        renderState(state)
                    }
                }
            }
        }
    }

    private fun setupBetaConsentListener() {
        childFragmentManager.setFragmentResultListener(REQ_BETA_CONSENT, viewLifecycleOwner) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                viewModel.setBetaChannelEnabled(true)
                parentFragmentManager.setFragmentResult(
                    REQUEST_KEY,
                    Bundle().apply { putString(RESULT_ACTION, ACTION_FORCE_CHECK_OTA) }
                )
            }
        }
    }

    private fun renderState(state: SettingsUiState) {
        val hasCachedApkForLastTarget = state.hasCachedApkForTarget
        val showRedownloadOption = state.hasCachedApkForTarget || state.hasTempDownloadForTarget

        val spec = when (val ota = state.otaState) {
            is OtaUpdateState.Idle, is OtaUpdateState.NoUpdateAvailable -> OtaDisplaySpec(
                getString(R.string.ota_status_up_to_date_short), false, false, 0, true, R.string.btn_check_update_short
            )
            is OtaUpdateState.Checking -> OtaDisplaySpec(
                getString(R.string.ota_status_checking_short), true, true, 0, false, R.string.btn_checking_update
            )
            is OtaUpdateState.UpdateAvailable -> OtaDisplaySpec(
                getString(R.string.ota_status_available_short, ota.info.versionName), false, false, 0, true, R.string.btn_download_update
            )
            is OtaUpdateState.Downloading -> OtaDisplaySpec(
                getString(R.string.ota_status_downloading_short, ota.progressPercent),
                true, ota.progressPercent < 0, ota.progressPercent.coerceAtLeast(0), false, R.string.btn_download_update
            )
            is OtaUpdateState.Verifying -> OtaDisplaySpec(
                getString(R.string.btn_verifying_update), true, true, 0, false, R.string.btn_verifying_update
            )
            is OtaUpdateState.ReadyToInstall -> OtaDisplaySpec(
                getString(R.string.ota_status_ready_to_install_short),
                false,
                false,
                0,
                true,
                R.string.ota_btn_install_now,
                primaryAction = ACTION_INSTALL_CACHED_OTA,
                showRedownload = true
            )
            is OtaUpdateState.Installing -> OtaDisplaySpec(
                getString(R.string.ota_status_installing_short), true, true, 0, false, R.string.ota_installing
            )
            is OtaUpdateState.PendingUserAction -> OtaDisplaySpec(
                getString(R.string.ota_status_action_required_short),
                false,
                false,
                0,
                true,
                if (ota.isFallbackAfterFailure) R.string.ota_btn_reinstall else R.string.btn_complete_install,
                primaryAction = ACTION_CHECK_OTA,
                showRedownload = showRedownloadOption
            )
            is OtaUpdateState.Error -> OtaDisplaySpec(
                ota.message.ifBlank { getString(R.string.ota_status_error_short) },
                false,
                false,
                0,
                true,
                if (hasCachedApkForLastTarget) R.string.ota_btn_reinstall else R.string.btn_check_update_short,
                primaryAction = if (hasCachedApkForLastTarget) ACTION_INSTALL_CACHED_OTA else ACTION_CHECK_OTA,
                showRedownload = showRedownloadOption
            )
        }

        binding.tvOtaSheetVersion.text = getString(R.string.card_ota_status_compact, state.appVersionName, "")
            .trim()
            .removeSuffix("•")
            .trim()
        binding.tvOtaSheetStatus.text = spec.statusText
        binding.pbOtaSheetProgress.visibility = if (spec.showProgress) View.VISIBLE else View.GONE
        binding.pbOtaSheetProgress.isIndeterminate = spec.indeterminate
        if (spec.showProgress && !spec.indeterminate) {
            binding.pbOtaSheetProgress.progress = spec.progress
        }
        binding.btnOtaSheetAction.tag = spec.primaryAction
        binding.btnOtaSheetAction.isEnabled = spec.buttonEnabled
        binding.btnOtaSheetAction.setText(spec.buttonTextRes)
        binding.btnOtaSheetRedownload.visibility = if (spec.showRedownload) View.VISIBLE else View.GONE
        binding.btnOtaSheetRedownload.isEnabled = spec.redownloadEnabled

        if (binding.switchOtaSheetBeta.isChecked != state.isBetaChannelEnabled) {
            binding.switchOtaSheetBeta.isChecked = state.isBetaChannelEnabled
        }
        binding.tvOtaSheetBetaSubtitle.setText(
            if (state.isBetaChannelEnabled) R.string.ota_beta_channel_subtitle_on
            else R.string.ota_beta_channel_subtitle_off
        )
        dismissGuard?.syncState()
    }

    private fun isOperationInProgress(): Boolean = when (viewModel.uiState.value.otaState) {
        is OtaUpdateState.Checking,
        is OtaUpdateState.Downloading,
        is OtaUpdateState.Verifying,
        is OtaUpdateState.Installing -> true
        else -> false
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
        const val TAG = "tag_ota_updates_sheet"
        const val REQUEST_KEY = "req_ota_updates_sheet"
        const val RESULT_ACTION = "result_action"
        const val ACTION_CHECK_OTA = "action_check_ota"
        const val ACTION_FORCE_CHECK_OTA = "action_force_check_ota"
        const val ACTION_INSTALL_CACHED_OTA = "action_install_cached_ota"
        const val ACTION_FORCE_REDOWNLOAD_OTA = "action_force_redownload_ota"
        private const val ACTION_DEBOUNCE_MS = 600L
        private const val REQ_BETA_CONSENT = "req_ota_sheet_beta_consent"
        private const val TAG_BETA_CONSENT = "tag_ota_sheet_beta_consent"

        fun newInstance(): OtaUpdatesBottomSheet = OtaUpdatesBottomSheet()
    }
}
