package com.drmohammed.antiporn.ui.control.gate.locks

import android.content.DialogInterface
import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetNfcTagScanBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class NfcTagScanBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetNfcTagScanBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding accessed outside lifecycle")

    private val lockStore: SelfControlLockStore by inject()
    private var nfcAdapter: NfcAdapter? = null

    @Volatile
    private var completed = false
    private var cancelEmitted = false
    private val isTagProcessing = AtomicBoolean(false)
    private var isTagIoInFlight = false
    private var isEmergencyActionInFlight = false
    private val scanGeneration = AtomicInteger(0)
    private var countdownJob: Job? = null
    private var dismissGuard: HisnSheetDismissGuard? = null

    private val mode: String by lazy {
        arguments?.getString(EXTRA_MODE) ?: MODE_VERIFY
    }
    private val requestKey: String by lazy {
        arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
    }
    private val deferEmergencyCompletion: Boolean by lazy {
        arguments?.getBoolean(EXTRA_DEFER_EMERGENCY_COMPLETION, false) ?: false
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetNfcTagScanBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = true)
        applyBottomSheetInsets(view, includeIme = true)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
            isDirty = { !completed && mode == MODE_REGISTER && _binding?.etNfcLabel?.text?.isNotBlank() == true },
            isBusy = { isEmergencyActionInFlight || isTagIoInFlight },
            onConfirmDiscard = {
                emitCancelled()
                if (isAdded) {
                    dismissAllowingStateLoss()
                }
            }
        ).also { it.attach() }

        nfcAdapter = NfcAdapter.getDefaultAdapter(requireContext().applicationContext)

        val stepBadge = arguments?.getString(EXTRA_STEP_BADGE_TEXT)?.takeIf { it.isNotBlank() }
        binding.cardStepBadge.isVisible = stepBadge != null
        binding.tvStepBadge.text = stepBadge.orEmpty()

        val isRegister = mode == MODE_REGISTER
        binding.tilNfcLabel.isVisible = isRegister
        binding.tvNfcTitle.setText(
            if (isRegister) R.string.gate_nfc_register_title else R.string.gate_nfc_scan_title
        )
        binding.tvNfcSubtitle.setText(
            if (isRegister) R.string.gate_nfc_register_subtitle else R.string.gate_nfc_scan_subtitle
        )
        binding.etNfcLabel.doAfterTextChanged {
            dismissGuard?.syncState()
        }
        binding.etNfcLabel.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                binding.etNfcLabel.clearFocus()
                true
            } else {
                false
            }
        }
        binding.btnOpenNfcSettings.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) }
                .onFailure { Timber.tag(TAG).e(it, "Failed to open NFC settings") }
        }

        if (!isRegister) {
            binding.layoutNfcEmergency.isVisible = true
            childFragmentManager.setFragmentResultListener(REQ_CONFIRM_EMERGENCY, viewLifecycleOwner) { _, bundle ->
                if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                    if (isEmergencyActionInFlight) return@setFragmentResultListener
                    setEmergencyActionInFlight(true)
                    viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            val started = withContext(Dispatchers.IO + NonCancellable) {
                                lockStore.requestEmergencyRecovery(SelfControlLockType.NFC_TAG)
                            }
                            if (!isAdded || _binding == null) return@launch
                            refreshEmergencyUi()
                            val b = _binding ?: return@launch
                            val msg = if (started) {
                                getString(R.string.gate_emergency_started_hours, lockStore.getEmergencyDelayHours())
                            } else {
                                getString(R.string.gate_emergency_unavailable)
                            }
                            HisnFeedback.show(
                                b.root,
                                msg,
                                if (started) HisnFeedback.Severity.INFO else HisnFeedback.Severity.WARNING
                            )
                        } finally {
                            if (!completed) {
                                setEmergencyActionInFlight(false)
                            }
                        }
                    }
                }
            }
            refreshEmergencyUi()
            binding.btnNfcEmergency.setOnClickListener { handleEmergencyClick() }
            binding.btnNfcCancelEmergency.setOnClickListener {
                if (isEmergencyActionInFlight) return@setOnClickListener
                setEmergencyActionInFlight(true)
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO + NonCancellable) {
                            lockStore.cancelEmergencyRecovery(SelfControlLockType.NFC_TAG)
                        }
                        if (!isAdded || _binding == null) return@launch
                        refreshEmergencyUi()
                    } finally {
                        if (!completed) {
                            setEmergencyActionInFlight(false)
                        }
                    }
                }
            }
            countdownJob?.cancel()
            countdownJob = viewLifecycleOwner.lifecycleScope.launch {
                while (isActive) {
                    delay(30_000L)
                    if (isAdded && _binding != null && !completed) {
                        refreshEmergencyUi()
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val adapter = nfcAdapter
        val activity = activity ?: return
        if (adapter == null || !adapter.isEnabled) {
            binding.btnOpenNfcSettings.isVisible = true
            binding.tvNfcStatus.setText(R.string.gate_nfc_disabled_message)
            return
        }
        binding.btnOpenNfcSettings.isVisible = false
        binding.tvNfcStatus.setText(R.string.gate_nfc_waiting_tag)

        runCatching {
            adapter.enableReaderMode(
                activity,
                { tag -> handleTagDiscovered(tag) },
                NfcAdapter.FLAG_READER_NFC_A or
                    NfcAdapter.FLAG_READER_NFC_B or
                    NfcAdapter.FLAG_READER_NFC_F or
                    NfcAdapter.FLAG_READER_NFC_V or
                    NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS,
                null
            )
        }.onFailure { e ->
            Timber.tag(TAG).e(e, "Failed to enable NFC reader mode")
            binding.tvNfcStatus.setText(R.string.gate_nfc_disabled_message)
        }
    }

    override fun onPause() {
        activity?.let { act ->
            runCatching { nfcAdapter?.disableReaderMode(act) }
                .onFailure { Timber.tag(TAG).w(it, "Failed to disable NFC reader mode") }
        }
        super.onPause()
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        countdownJob?.cancel()
        countdownJob = null
        scanGeneration.incrementAndGet()
        isTagProcessing.set(false)
        _binding = null
        super.onDestroyView()
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
        emitCancelled()
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (activity?.isChangingConfigurations != true && !isStateSaved) {
            emitCancelled()
        }
        super.onDismiss(dialog)
    }

    private fun emitCancelled() {
        if (completed || cancelEmitted || !isAdded) return
        cancelEmitted = true
        parentFragmentManager.setFragmentResult(
            requestKey,
            bundleOf(RESULT_KEY_CANCELLED to true)
        )
    }

    private fun handleTagDiscovered(tag: Tag) {
        val uidBytes = tag.id ?: return
        val uidHex = NfcHardwareHelper.bytesToHex(uidBytes)
        if (uidHex.isEmpty() || completed || !isTagProcessing.compareAndSet(false, true)) return
        val gen = scanGeneration.get()
        val viewOwner = runCatching { viewLifecycleOwner }.getOrNull() ?: run {
            isTagProcessing.set(false)
            return
        }

        viewOwner.lifecycleScope.launch(Dispatchers.Main) {
            var shouldDelayRelease = false
            isTagIoInFlight = true
            dismissGuard?.syncState()
            try {
                if (!isAdded || _binding == null || completed || scanGeneration.get() != gen) return@launch
                if (!NfcHardwareHelper.isValidUidHex(uidHex)) {
                    binding.tvNfcStatus.setText(R.string.gate_nfc_invalid_tag)
                    shouldDelayRelease = true
                    return@launch
                }
                if (mode == MODE_REGISTER) {
                    if (NfcHardwareHelper.isRandomFourByteUid(uidBytes)) {
                        binding.tvNfcStatus.setText(R.string.gate_nfc_random_uid_warning)
                        shouldDelayRelease = true
                        return@launch
                    }
                    val label = binding.etNfcLabel.text?.toString()?.trim().orEmpty()
                        .ifEmpty { getString(R.string.gate_nfc_default_label) }
                    val nfcSaved = lockStore.saveNfcTagUid(uidHex, label, enableLock = !lockStore.isV3Authoritative())
                    if (!isAdded || _binding == null || completed || scanGeneration.get() != gen) return@launch
                    if (!nfcSaved) {
                        activity?.let { host ->
                            com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(host)
                        }
                        shouldDelayRelease = true
                        return@launch
                    }
                            binding.root.performHapticFeedback(
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.VIRTUAL_KEY
            }
        )
                    completed = true
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(RESULT_KEY_REGISTERED to true)
                    )
                    dismissGuard?.markCompletedAndDismiss()
                } else {
                    val cooldown = lockStore.getNfcTagCooldownSeconds()
                    if (cooldown > 0) {
                        binding.tvNfcStatus.text = getString(R.string.gate_secret_cooldown_active, cooldown)
                        shouldDelayRelease = true
                        return@launch
                    }
                    val matched = lockStore.verifyNfcTagUid(uidHex)
                    if (!isAdded || _binding == null || completed || scanGeneration.get() != gen) return@launch
                    if (matched) {
                                binding.root.performHapticFeedback(
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.VIRTUAL_KEY
            }
        )
                        completed = true
                        parentFragmentManager.setFragmentResult(
                            requestKey,
                            bundleOf(RESULT_KEY_VERIFIED to true)
                        )
                        dismissGuard?.markCompletedAndDismiss()
                    } else {
                        val afterCooldown = lockStore.getNfcTagCooldownSeconds()
                        binding.tvNfcStatus.text = if (afterCooldown > 0) {
                            getString(R.string.gate_secret_cooldown_active, afterCooldown)
                        } else {
                            getString(R.string.gate_nfc_wrong_tag)
                        }
                        shouldDelayRelease = true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "NFC tag processing failed")
                if (isAdded && _binding != null) {
                    binding.tvNfcStatus.setText(R.string.gate_nfc_processing_failed)
                }
                shouldDelayRelease = true
            } finally {
                if (scanGeneration.get() == gen) {
                    isTagIoInFlight = false
                    dismissGuard?.syncState()
                }
                if (shouldDelayRelease && isAdded && scanGeneration.get() == gen) {
                    delay(WRONG_TAG_BACKOFF_MS)
                }
                if (scanGeneration.get() == gen) {
                    isTagProcessing.set(false)
                }
            }
        }
    }

    private fun handleEmergencyClick() {
        if (!isAdded || _binding == null || completed || isEmergencyActionInFlight) return
        val type = SelfControlLockType.NFC_TAG
        setEmergencyActionInFlight(true)
        viewLifecycleOwner.lifecycleScope.launch {
            var completedAndDismissed = false
            try {
                val isElapsed = withContext(Dispatchers.IO) { lockStore.isEmergencyRecoveryElapsed(type) }
                if (isElapsed) {
                    val ok = if (deferEmergencyCompletion) {
                        true
                    } else {
                        withContext(Dispatchers.IO + NonCancellable) { lockStore.completeEmergencyRecovery(type) }
                    }
                    if (!ok || !isAdded || _binding == null) return@launch
                    completed = true
                    completedAndDismissed = true
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(
                            RESULT_KEY_VERIFIED to true,
                            RESULT_KEY_EMERGENCY_BYPASS to true
                        )
                    )
                    dismissGuard?.markCompletedAndDismiss()
                    return@launch
                }
                val isRequested = withContext(Dispatchers.IO) { lockStore.isEmergencyRecoveryRequested(type) }
                if (!isAdded || _binding == null) return@launch
                if (!isRequested) {
                    childFragmentManager.showSafely(TAG_CONFIRM_EMERGENCY) {
                        ConfirmActionDialogFragment.newInstance(
                            requestKey = REQ_CONFIRM_EMERGENCY,
                            titleRes = R.string.gate_emergency_confirm_title,
                            messageText = getString(
                                R.string.gate_emergency_confirm_message,
                                lockStore.getEmergencyDelayHours()
                            ),
                            positiveRes = R.string.gate_emergency_confirm_action,
                            negativeRes = android.R.string.cancel,
                            positiveDanger = true
                        )
                    }
                } else {
                    refreshEmergencyUi()
                }
            } finally {
                if (!completedAndDismissed && !completed) {
                    setEmergencyActionInFlight(false)
                } else {
                    isEmergencyActionInFlight = false
                    dismissGuard?.syncState()
                }
            }
        }
    }

    private fun setEmergencyActionInFlight(inFlight: Boolean) {
        isEmergencyActionInFlight = inFlight
        if (isAdded && _binding != null && !completed) {
            binding.btnNfcEmergency.isEnabled = !inFlight
            binding.btnNfcCancelEmergency.isEnabled = !inFlight
        }
        dismissGuard?.syncState()
    }

    private fun refreshEmergencyUi() {
        val b = _binding ?: return
        val type = SelfControlLockType.NFC_TAG
        val isRequested = lockStore.isEmergencyRecoveryRequested(type)
        b.btnNfcCancelEmergency.isVisible = isRequested
        if (!isRequested) {
            b.tvNfcEmergencyStatus.isVisible = false
            b.btnNfcEmergency.setText(R.string.gate_nfc_lost_emergency)
            return
        }
        val remainingMs = lockStore.getEmergencyRecoveryRemainingMs(type)
        b.tvNfcEmergencyStatus.isVisible = true
        if (remainingMs <= 0L) {
            b.tvNfcEmergencyStatus.setText(R.string.gate_emergency_ready_message)
            b.btnNfcEmergency.setText(R.string.gate_emergency_complete_now)
        } else {
            val ctx = context ?: return
            val eta = LockTargetLabelResolver.formatUnlockEta(ctx, remainingMs)
            val remaining = LockTargetLabelResolver.formatReadableDuration(ctx, remainingMs)
            b.tvNfcEmergencyStatus.text = getString(
                R.string.gate_emergency_eta_countdown_status,
                eta,
                remaining
            )
            b.btnNfcEmergency.setText(R.string.gate_nfc_lost_emergency)
        }
    }

    companion object {
        const val TAG = "NfcTagScanBottomSheet"
        const val EXTRA_MODE = "mode"
        const val EXTRA_REQUEST_KEY = "request_key"
        const val EXTRA_DEFER_EMERGENCY_COMPLETION = "defer_emergency_completion"
        const val EXTRA_STEP_BADGE_TEXT = "step_badge_text"
        const val DEFAULT_REQUEST_KEY = "nfc_tag_scan_result"
        const val MODE_REGISTER = "register"
        const val MODE_VERIFY = "verify"
        const val RESULT_KEY_REGISTERED = "registered"
        const val RESULT_KEY_VERIFIED = "verified"
        const val RESULT_KEY_EMERGENCY_BYPASS = "emergency_bypass"
        const val RESULT_KEY_CANCELLED = "cancelled"
        private const val WRONG_TAG_BACKOFF_MS = 1_500L
        private const val REQ_CONFIRM_EMERGENCY = "req_confirm_nfc_emergency"
        private const val TAG_CONFIRM_EMERGENCY = "ConfirmNfcEmergencyDialog"

        fun newInstance(
            mode: String = MODE_VERIFY,
            requestKey: String = DEFAULT_REQUEST_KEY,
            deferEmergencyCompletion: Boolean = false,
            stepBadgeText: String? = null
        ): NfcTagScanBottomSheet {
            return NfcTagScanBottomSheet().apply {
                arguments = bundleOf(
                    EXTRA_MODE to mode,
                    EXTRA_REQUEST_KEY to requestKey,
                    EXTRA_DEFER_EMERGENCY_COMPLETION to deferEmergencyCompletion,
                    EXTRA_STEP_BADGE_TEXT to stepBadgeText
                )
            }
        }
    }
}
