package com.drmohammed.antiporn.ui.control.gate.locks

import android.app.Dialog
import android.content.DialogInterface
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.engine.createGateStepBadgeView
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.concurrent.TimeUnit

class SecretCodeUnlockDialog : DialogFragment() {

    private val lockStore: SelfControlLockStore by inject()

    var onVerified: ((isEmergencyBypass: Boolean) -> Unit)? = null
    var onCancelled: (() -> Unit)? = null

    private var completed = false
    private var cancelEmitted = false
    private var editTextRef: TextInputEditText? = null
    private var statusViewRef: TextView? = null
    private var neutralButtonRef: Button? = null
    private var cancelEmergencyBtnRef: MaterialButton? = null
    private var isLegacyPinMode: Boolean = false
    private var countdownJob: Job? = null

    private val requestKey: String by lazy {
        arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
    }

    private val deferEmergencyCompletion: Boolean by lazy {
        arguments?.getBoolean(EXTRA_DEFER_EMERGENCY_COMPLETION, false) ?: false
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val isLegacyPin = lockStore.isLegacyPinMode()
        isLegacyPinMode = isLegacyPin
        val padH = (20 * resources.displayMetrics.density).toInt()
        val padV = (12 * resources.displayMetrics.density).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, 0)
        }

        createGateStepBadgeView(ctx, arguments?.getString(EXTRA_STEP_BADGE_TEXT))?.let {
            container.addView(it)
        }

        val statusView = TextView(ctx).apply {
            textSize = 13f
            setPadding(0, 0, 0, padV)
        }
        statusViewRef = statusView

        val cancelEmergencyBtn = MaterialButton(
            ctx,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = getString(R.string.gate_emergency_cancel_action)
            setOnClickListener {
                lockStore.cancelEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE)
                updateEmergencyStatusText(statusView, neutralButtonRef, this, isLegacyPin)
            }
        }
        cancelEmergencyBtnRef = cancelEmergencyBtn
        updateEmergencyStatusText(statusView, neutralButton = null, cancelEmergencyBtn = cancelEmergencyBtn, isLegacyPin = isLegacyPin)

        val inputLayout = TextInputLayout(ctx).apply {
            hint = getString(
                if (isLegacyPin) R.string.gate_secret_legacy_pin_hint else R.string.gate_secret_input_hint
            )
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        }
        val editText = TextInputEditText(inputLayout.context).apply {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            }
            if (isLegacyPin) {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            } else {
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
                typeface = Typeface.MONOSPACE
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                textDirection = View.TEXT_DIRECTION_LTR
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            }
        }
        editTextRef = editText
        inputLayout.addView(editText)
        container.addView(statusView)
        container.addView(cancelEmergencyBtn)
        container.addView(inputLayout)

        val scrollWrapper = ScrollView(ctx).apply {
            isFillViewport = true
            addView(container)
        }

        val neutralText = if (lockStore.isEmergencyRecoveryElapsed(SelfControlLockType.RANDOM_SECRET_CODE)) {
            R.string.gate_emergency_complete_now
        } else {
            R.string.gate_secret_lost_emergency
        }

        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (isLegacyPin) R.string.gate_secret_legacy_pin_title else R.string.gate_secret_unlock_title)
            .setView(scrollWrapper)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                editText.text?.clear()
                emitCancelled()
            }
            .setNeutralButton(neutralText, null)
            .setPositiveButton(R.string.gate_secret_verify_action, null)
            .create()

        childFragmentManager.setFragmentResultListener(REQ_CONFIRM_EMERGENCY, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                val type = SelfControlLockType.RANDOM_SECRET_CODE
                val started = lockStore.requestEmergencyRecovery(type)
                updateEmergencyStatusText(statusView, neutralButtonRef, cancelEmergencyBtn, isLegacyPin)
                val appCtx = context?.applicationContext ?: return@setFragmentResultListener
                val msg = if (started) {
                    getString(R.string.gate_emergency_started_hours, lockStore.getEmergencyDelayHours())
                } else {
                    getString(R.string.gate_emergency_unavailable)
                }
                Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
            }
        }

        dialog.setOnShowListener {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val positive = dialog.getButton(Dialog.BUTTON_POSITIVE)
            val neutral = dialog.getButton(Dialog.BUTTON_NEUTRAL)
            neutralButtonRef = neutral
            updateEmergencyStatusText(statusView, neutral, cancelEmergencyBtn, isLegacyPin)

            positive.setOnClickListener {
                if (completed) return@setOnClickListener
                val cooldown = lockStore.getSecretCodeCooldownSeconds()
                if (cooldown > 0) {
                    inputLayout.error = getString(R.string.gate_secret_cooldown_active, cooldown)
                    return@setOnClickListener
                }
                val raw = editText.text?.toString().orEmpty()
                val candidate = if (isLegacyPin) raw.trim() else RandomSecretCodeGenerator.normalizeInput(raw)
                positive.isEnabled = false
                lifecycleScope.launch {
                    val ok = try {
                        lockStore.verifySecretCode(candidate)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "Secret code verification failed")
                        false
                    } finally {
                        if (isAdded && !completed) {
                            positive.isEnabled = true
                        }
                    }
                    if (!isAdded || completed) return@launch
                    if (ok) {
                        completed = true
                        positive.isEnabled = false
                        editText.text?.clear()
                        parentFragmentManager.setFragmentResult(
                            requestKey,
                            bundleOf(
                                RESULT_KEY_VERIFIED to true,
                                RESULT_KEY_EMERGENCY_BYPASS to false
                            )
                        )
                        dismissAllowingStateLoss()
                        onVerified?.invoke(false)
                    } else {
                        val afterCooldown = lockStore.getSecretCodeCooldownSeconds()
                        inputLayout.error = if (afterCooldown > 0) {
                            getString(R.string.gate_secret_cooldown_active, afterCooldown)
                        } else {
                            getString(R.string.gate_secret_wrong_code)
                        }
                    }
                }
            }

            neutral.setOnClickListener {
                if (!isAdded || completed) return@setOnClickListener
                val type = SelfControlLockType.RANDOM_SECRET_CODE
                if (lockStore.isEmergencyRecoveryElapsed(type)) {
                    if (!deferEmergencyCompletion && !lockStore.completeEmergencyRecovery(type)) {
                        return@setOnClickListener
                    }
                    completed = true
                    neutral.isEnabled = false
                    positive.isEnabled = false
                    editText.text?.clear()
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(
                            RESULT_KEY_VERIFIED to true,
                            RESULT_KEY_EMERGENCY_BYPASS to true
                        )
                    )
                    dismissAllowingStateLoss()
                    onVerified?.invoke(true)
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
                    updateEmergencyStatusText(statusView, neutral, cancelEmergencyBtn, isLegacyPin)
                }
            }
        }

        return dialog
    }

    override fun onStart() {
        super.onStart()
        countdownJob?.cancel()
        countdownJob = lifecycleScope.launch {
            while (isActive) {
                delay(30_000L)
                if (!isAdded || completed) break
                statusViewRef?.let { statusView ->
                    updateEmergencyStatusText(statusView, neutralButtonRef, cancelEmergencyBtnRef, isLegacyPinMode)
                }
            }
        }
    }

    override fun onStop() {
        countdownJob?.cancel()
        countdownJob = null
        super.onStop()
    }

    private fun updateEmergencyStatusText(
        view: TextView,
        neutralButton: Button?,
        cancelEmergencyBtn: MaterialButton?,
        isLegacyPin: Boolean
    ) {
        val type = SelfControlLockType.RANDOM_SECRET_CODE
        val isRequested = lockStore.isEmergencyRecoveryRequested(type)
        cancelEmergencyBtn?.visibility = if (isRequested) View.VISIBLE else View.GONE
        if (!isRequested) {
            view.text = getString(
                if (isLegacyPin) R.string.gate_secret_legacy_pin_hint else R.string.gate_secret_unlock_subtitle
            )
            neutralButton?.setText(R.string.gate_secret_lost_emergency)
            return
        }
        val remainingMs = lockStore.getEmergencyRecoveryRemainingMs(type)
        if (remainingMs <= 0L) {
            view.text = getString(R.string.gate_emergency_ready_message)
            neutralButton?.setText(R.string.gate_emergency_complete_now)
        } else {
            val hours = TimeUnit.MILLISECONDS.toHours(remainingMs)
            val mins = TimeUnit.MILLISECONDS.toMinutes(remainingMs) % 60
            view.text = getString(R.string.gate_emergency_countdown_status, hours, mins)
            neutralButton?.setText(R.string.gate_secret_lost_emergency)
        }
    }

    override fun onDestroy() {
        countdownJob?.cancel()
        countdownJob = null
        editTextRef?.text?.clear()
        editTextRef = null
        statusViewRef = null
        neutralButtonRef = null
        cancelEmergencyBtnRef = null
        super.onDestroy()
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        editTextRef?.text?.clear()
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
