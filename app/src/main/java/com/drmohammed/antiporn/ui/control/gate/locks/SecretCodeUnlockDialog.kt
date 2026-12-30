package com.drmohammed.antiporn.ui.control.gate.locks

import android.app.Dialog
import android.content.DialogInterface
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetSecretCodeUnlockBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.engine.createGateStepBadgeView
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
import java.util.concurrent.TimeUnit

class SecretCodeUnlockDialog : BottomSheetDialogFragment() {

    private var _binding: BottomSheetSecretCodeUnlockBinding? = null
    private val binding get() = requireNotNull(_binding)

    private val lockStore: SelfControlLockStore by inject()

    var onVerified: ((isEmergencyBypass: Boolean) -> Unit)? = null
    var onCancelled: (() -> Unit)? = null

    private var completed = false
    private var cancelEmitted = false
    private var isSubmitting = false
    private var isLegacyPinMode: Boolean = false
    private var isCaseInsensitiveMode: Boolean = false
    private var unlockWatcher: android.text.TextWatcher? = null
    private var countdownJob: Job? = null
    private var dismissGuard: HisnSheetDismissGuard? = null

    private val requestKey: String by lazy {
        arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
    }

    private val deferEmergencyCompletion: Boolean by lazy {
        arguments?.getBoolean(EXTRA_DEFER_EMERGENCY_COMPLETION, false) ?: false
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        return super.onCreateDialog(savedInstanceState).apply {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetSecretCodeUnlockBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        configureLandscapeFriendlySheet(enableImeResize = true)
        applyBottomSheetInsets(view, includeIme = true)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
            isDirty = { !completed && _binding?.etSecretCode?.text?.isNotBlank() == true },
            isBusy = { isSubmitting },
            onConfirmDiscard = {
                _binding?.etSecretCode?.text?.clear()
                emitCancelled()
                dismissAllowingStateLoss()
            }
        ).also { it.attach() }

        val ctx = requireContext()
        val isLegacyPin = lockStore.isLegacyPinMode()
        val isCaseInsensitive = !isLegacyPin && lockStore.isSecretCodeCaseInsensitive()
        isLegacyPinMode = isLegacyPin
        isCaseInsensitiveMode = isCaseInsensitive

        binding.tvSecretUnlockTitle.setText(
            if (isLegacyPin) R.string.gate_secret_legacy_pin_title else R.string.gate_secret_unlock_title
        )
        binding.containerSecretStepBadge.removeAllViews()
        createGateStepBadgeView(ctx, arguments?.getString(EXTRA_STEP_BADGE_TEXT))?.let {
            binding.containerSecretStepBadge.addView(it)
        }

        binding.tilSecretCode.hint = getString(
            when {
                isLegacyPin -> R.string.gate_secret_legacy_pin_hint
                isCaseInsensitive -> R.string.gate_secret_input_hint
                else -> R.string.gate_secret_input_hint_legacy_15
            }
        )
        binding.etSecretCode.apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            }
            if (isLegacyPin) {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                textDirection = View.TEXT_DIRECTION_LTR
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            } else {
                inputType = if (isCaseInsensitive) {
                    InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                        InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
                        InputType.TYPE_TEXT_VARIATION_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                        InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                typeface = Typeface.MONOSPACE
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                textDirection = View.TEXT_DIRECTION_LTR
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            }
        }

        binding.tvSecretUnlockCounter.isVisible = isCaseInsensitive
        if (isCaseInsensitive) {
            unlockWatcher = SecretCodeInputFormatter.attach(binding.etSecretCode) { cleanLength ->
                _binding?.tvSecretUnlockCounter?.apply {
                    text = getString(
                        R.string.gate_secret_char_counter,
                        cleanLength,
                        RandomSecretCodeGenerator.CODE_LENGTH
                    )
                    contentDescription = getString(
                        R.string.gate_secret_char_counter_cd,
                        cleanLength,
                        RandomSecretCodeGenerator.CODE_LENGTH
                    )
                }
                if (cleanLength > 0) {
                    _binding?.tilSecretCode?.error = null
                }
                dismissGuard?.syncState()
            }
        } else {
            binding.etSecretCode.doAfterTextChanged {
                dismissGuard?.syncState()
            }
        }

        updateEmergencyStatusUi()

        childFragmentManager.setFragmentResultListener(REQ_CONFIRM_EMERGENCY, viewLifecycleOwner) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) != ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                return@setFragmentResultListener
            }
            if (isSubmitting || completed) return@setFragmentResultListener
            isSubmitting = true
            setActionsEnabled(false)
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val started = withContext(Dispatchers.IO + NonCancellable) {
                        lockStore.requestEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE)
                    }
                    if (!isAdded || _binding == null) return@launch
                    updateEmergencyStatusUi()
                    val msg = if (started) {
                        getString(R.string.gate_emergency_started_hours, lockStore.getEmergencyDelayHours())
                    } else {
                        getString(R.string.gate_emergency_unavailable)
                    }
                    val severity = if (started) HisnFeedback.Severity.INFO else HisnFeedback.Severity.WARNING
                    HisnFeedback.show(binding.root, msg, severity)
                } finally {
                    isSubmitting = false
                    if (isAdded && _binding != null && !completed) {
                        setActionsEnabled(true)
                    }
                }
            }
        }

        binding.btnSecretCancelEmergency.setOnClickListener {
            if (isSubmitting || completed) return@setOnClickListener
            isSubmitting = true
            setActionsEnabled(false)
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO + NonCancellable) {
                        lockStore.cancelEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE)
                    }
                    if (!isAdded || _binding == null) return@launch
                    updateEmergencyStatusUi()
                    HisnFeedback.show(
                        binding.root,
                        R.string.gate_secret_emergency_cancelled_toast,
                        HisnFeedback.Severity.INFO
                    )
                } finally {
                    isSubmitting = false
                    if (isAdded && _binding != null && !completed) {
                        setActionsEnabled(true)
                    }
                }
            }
        }

        binding.btnSecretVerify.setOnClickListener { handleVerifyClicked() }
        binding.btnSecretEmergency.setOnClickListener { handleEmergencyClicked() }
        binding.btnSecretCancel.setOnClickListener {
            if (isSubmitting) return@setOnClickListener
            dismissGuard?.requestClose()
        }
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        countdownJob?.cancel()
        countdownJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                delay(15_000L)
                if (!isAdded || _binding == null || completed) break
                updateEmergencyStatusUi()
            }
        }
    }

    override fun onStop() {
        countdownJob?.cancel()
        countdownJob = null
        super.onStop()
    }

    private fun handleVerifyClicked() {
        if (completed || isSubmitting || _binding == null) return
        val cooldown = lockStore.getSecretCodeCooldownSeconds()
        if (cooldown > 0) {
            binding.tilSecretCode.error = getString(R.string.gate_secret_cooldown_active, cooldown)
            return
        }
        val raw = binding.etSecretCode.text?.toString().orEmpty()
        val candidate = when {
            isLegacyPinMode -> raw.trim()
            isCaseInsensitiveMode -> RandomSecretCodeGenerator.normalizeInput(raw)
            else -> RandomSecretCodeGenerator.normalizeLegacyCaseSensitiveInput(raw)
        }
        isSubmitting = true
        setActionsEnabled(false)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                var verifyError = false
                val ok = try {
                    withContext(Dispatchers.IO) {
                        lockStore.verifySecretCode(candidate)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Secret code verification failed")
                    verifyError = true
                    false
                }
                if (!isAdded || _binding == null || completed) return@launch
                if (ok) {
                    completed = true
                    binding.etSecretCode.text?.clear()
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(
                            RESULT_KEY_VERIFIED to true,
                            RESULT_KEY_EMERGENCY_BYPASS to false
                        )
                    )
                    dismissGuard?.markCompletedAndDismiss()
                    onVerified?.invoke(false)
                } else if (verifyError) {
                    binding.tilSecretCode.error = getString(R.string.gate_secret_verify_failed)
                } else {
                    val afterCooldown = lockStore.getSecretCodeCooldownSeconds()
                    binding.tilSecretCode.error = if (afterCooldown > 0) {
                        getString(R.string.gate_secret_cooldown_active, afterCooldown)
                    } else {
                        getString(R.string.gate_secret_wrong_code)
                    }
                }
            } finally {
                isSubmitting = false
                if (isAdded && _binding != null && !completed) {
                    setActionsEnabled(true)
                }
            }
        }
    }

    private fun handleEmergencyClicked() {
        if (!isAdded || completed || isSubmitting || _binding == null) return
        val type = SelfControlLockType.RANDOM_SECRET_CODE
        if (lockStore.isEmergencyRecoveryElapsed(type)) {
            isSubmitting = true
            setActionsEnabled(false)
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val ok = if (deferEmergencyCompletion) {
                        true
                    } else {
                        withContext(Dispatchers.IO + NonCancellable) {
                            lockStore.completeEmergencyRecovery(type)
                        }
                    }
                    if (!isAdded || _binding == null || completed) return@launch
                    if (!ok) {
                        HisnFeedback.show(
                            binding.root,
                            R.string.gate_emergency_unavailable,
                            HisnFeedback.Severity.WARNING
                        )
                        return@launch
                    }
                    completed = true
                    binding.etSecretCode.text?.clear()
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(
                            RESULT_KEY_VERIFIED to true,
                            RESULT_KEY_EMERGENCY_BYPASS to true
                        )
                    )
                    dismissGuard?.markCompletedAndDismiss()
                    onVerified?.invoke(true)
                } finally {
                    isSubmitting = false
                    if (isAdded && _binding != null && !completed) {
                        setActionsEnabled(true)
                    }
                }
            }
        } else if (!lockStore.isEmergencyRecoveryRequested(type)) {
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
            updateEmergencyStatusUi()
        }
    }

    private fun updateEmergencyStatusUi() {
        val b = _binding ?: return
        val ctx = context ?: return
        val type = SelfControlLockType.RANDOM_SECRET_CODE
        val isRequested = lockStore.isEmergencyRecoveryRequested(type)
        b.btnSecretCancelEmergency.isVisible = isRequested
        if (!isRequested) {
            b.tvSecretStatus.text = ctx.getString(
                when {
                    isLegacyPinMode -> R.string.gate_secret_legacy_pin_hint
                    isCaseInsensitiveMode -> R.string.gate_secret_unlock_subtitle
                    else -> R.string.gate_secret_unlock_subtitle_legacy_15
                }
            )
            b.progressSecretEmergency.isVisible = false
            b.btnSecretEmergency.setText(R.string.gate_secret_lost_emergency)
            return
        }
        val remainingMs = lockStore.getEmergencyRecoveryRemainingMs(type)
        if (remainingMs <= 0L) {
            b.tvSecretStatus.text = ctx.getString(R.string.gate_emergency_ready_message)
            b.progressSecretEmergency.isVisible = true
            b.progressSecretEmergency.setProgressCompat(100, true)
            b.btnSecretEmergency.setText(R.string.gate_emergency_complete_now)
        } else {
            val snapshotHours = lockStore.getEmergencyRecoverySnapshotDelayHours(type)
            val totalDelayMs = TimeUnit.HOURS.toMillis(snapshotHours.toLong()).coerceAtLeast(1L)
            val elapsedMs = (totalDelayMs - remainingMs).coerceIn(0L, totalDelayMs)
            val progress = ((elapsedMs * 100) / totalDelayMs).toInt().coerceIn(0, 100)
            b.tvSecretStatus.text = ctx.getString(
                R.string.gate_emergency_eta_countdown_status,
                LockTargetLabelResolver.formatUnlockEta(ctx, remainingMs),
                LockTargetLabelResolver.formatReadableDuration(ctx, remainingMs)
            )
            b.progressSecretEmergency.isVisible = true
            b.progressSecretEmergency.setProgressCompat(progress, true)
            b.btnSecretEmergency.setText(R.string.gate_secret_lost_emergency)
        }
    }

    private fun setActionsEnabled(enabled: Boolean) {
        val b = _binding ?: return
        b.btnSecretVerify.isEnabled = enabled
        b.btnSecretEmergency.isEnabled = enabled
        b.btnSecretCancelEmergency.isEnabled = enabled
        b.btnSecretCancel.isEnabled = enabled
        dismissGuard?.syncState()
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        countdownJob?.cancel()
        countdownJob = null
        unlockWatcher?.let { _binding?.etSecretCode?.removeTextChangedListener(it) }
        unlockWatcher = null
        _binding?.etSecretCode?.text?.clear()
        _binding = null
        super.onDestroyView()
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
        _binding?.etSecretCode?.text?.clear()
        emitCancelled()
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (activity?.isChangingConfigurations != true && !isStateSaved) {
            emitCancelled()
        }
        super.onDismiss(dialog)
    }

    private fun emitCancelled() {
        if (completed || cancelEmitted) return
        cancelEmitted = true
        if (isAdded) {
            parentFragmentManager.setFragmentResult(
                requestKey,
                bundleOf(RESULT_KEY_CANCELLED to true)
            )
        }
        onCancelled?.invoke()
    }

    companion object {
        const val TAG = "SecretCodeUnlockDialog"
        const val EXTRA_REQUEST_KEY = "request_key"
        const val EXTRA_DEFER_EMERGENCY_COMPLETION = "defer_emergency_completion"
        const val EXTRA_STEP_BADGE_TEXT = "step_badge_text"
        const val DEFAULT_REQUEST_KEY = "secret_code_unlock_result"
        const val RESULT_KEY_VERIFIED = "verified"
        const val RESULT_KEY_EMERGENCY_BYPASS = "emergency_bypass"
        const val RESULT_KEY_CANCELLED = "cancelled"
        private const val REQ_CONFIRM_EMERGENCY = "req_confirm_secret_emergency"
        private const val TAG_CONFIRM_EMERGENCY = "ConfirmSecretEmergencyDialog"

        fun newInstance(
            requestKey: String = DEFAULT_REQUEST_KEY,
            deferEmergencyCompletion: Boolean = false,
            stepBadgeText: String? = null
        ): SecretCodeUnlockDialog {
            return SecretCodeUnlockDialog().apply {
                arguments = bundleOf(
                    EXTRA_REQUEST_KEY to requestKey,
                    EXTRA_DEFER_EMERGENCY_COMPLETION to deferEmergencyCompletion,
                    EXTRA_STEP_BADGE_TEXT to stepBadgeText
                )
            }
        }
    }
}
