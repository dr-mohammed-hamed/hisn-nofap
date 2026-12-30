package com.drmohammed.antiporn.ui.control.gate.locks

import android.app.Dialog
import android.content.DialogInterface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.ActionMode
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetSecretCodeSetupBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlLockSettingsViewModel
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import timber.log.Timber

class SecretCodeSetupDialog : BottomSheetDialogFragment() {

    private var _binding: BottomSheetSecretCodeSetupBinding? = null
    private val binding get() = requireNotNull(_binding)

    private val lockStore: SelfControlLockStore by inject()
    private val settingsViewModel: SelfControlLockSettingsViewModel by activityViewModel()

    var onConfigured: (() -> Unit)? = null
    var onCancelled: (() -> Unit)? = null

    private var generatedCode: String = ""
    private var isConfirmStep: Boolean = false
    private var completed: Boolean = false
    private var isSubmitting: Boolean = false
    private var confirmWatcher: android.text.TextWatcher? = null
    private var dismissGuard: HisnSheetDismissGuard? = null

    private val requestKey: String by lazy {
        arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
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
        _binding = BottomSheetSecretCodeSetupBinding.inflate(inflater, container, false)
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
            isDirty = {
                !completed && (
                    isConfirmStep ||
                        _binding?.etSecretConfirm?.text?.isNotBlank() == true
                    )
            },
            isBusy = { isSubmitting },
            onConfirmDiscard = {
                _binding?.etSecretConfirm?.text?.clear()
                emitCancelled()
                dismissAllowingStateLoss()
            }
        ).also { it.attach() }

        // Never persist plaintext secret code into savedInstanceState Bundle; keep in ViewModel memory across rotation
        generatedCode = settingsViewModel.getOrCreatePendingSecretCode { RandomSecretCodeGenerator.generate() }
        isConfirmStep = settingsViewModel.pendingSecretConfirmStep

        binding.tvGeneratedSecretCode.text = RandomSecretCodeGenerator.formatForDisplay(generatedCode)
        binding.etSecretConfirm.apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            }
            isLongClickable = false
            setTextIsSelectable(false)
            customSelectionActionModeCallback = NoOpActionModeCallback
            customInsertionActionModeCallback = NoOpActionModeCallback
            setOnDragListener { _, _ -> true }
        }

        confirmWatcher = SecretCodeInputFormatter.attach(binding.etSecretConfirm) { cleanLength ->
            _binding?.tvSecretConfirmCounter?.apply {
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
                _binding?.tilSecretConfirm?.error = null
            }
            dismissGuard?.syncState()
        }

        renderStep()

        binding.btnSecretRegenerate.setOnClickListener {
            if (completed || isSubmitting || isConfirmStep) return@setOnClickListener
            generatedCode = settingsViewModel.regeneratePendingSecretCode { RandomSecretCodeGenerator.generate() }
            binding.tvGeneratedSecretCode.text = RandomSecretCodeGenerator.formatForDisplay(generatedCode)
            binding.cbSecretSetupAck.isChecked = false
            binding.etSecretConfirm.text?.clear()
            binding.tilSecretConfirm.error = null
            renderStep()
        }

        binding.btnSecretSetupBack.setOnClickListener {
            if (completed || isSubmitting || !isConfirmStep) return@setOnClickListener
            isConfirmStep = false
            settingsViewModel.setPendingSecretConfirmStep(false)
            binding.tilSecretConfirm.error = null
            renderStep()
        }

        binding.cbSecretSetupAck.setOnCheckedChangeListener { _, checked ->
            if (!isConfirmStep && !isSubmitting) {
                binding.btnSecretSetupPrimary.isEnabled = checked
            }
        }

        binding.btnSecretSetupPrimary.setOnClickListener {
            if (completed || isSubmitting) return@setOnClickListener
            if (!isConfirmStep) {
                isConfirmStep = true
                settingsViewModel.setPendingSecretConfirmStep(true)
                renderStep()
            } else {
                saveConfirmedSecretCode()
            }
        }

        binding.btnSecretSetupCancel.setOnClickListener {
            if (isSubmitting) return@setOnClickListener
            dismissGuard?.requestClose()
        }
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun renderStep() {
        val b = _binding ?: return
        b.groupSecretStep1.isVisible = !isConfirmStep
        b.groupSecretStep2.isVisible = isConfirmStep
        b.btnSecretRegenerate.isEnabled = !isSubmitting
        b.btnSecretSetupBack.isEnabled = !isSubmitting
        if (isConfirmStep) {
            b.btnSecretSetupPrimary.setText(R.string.gate_secret_setup_activate)
            b.btnSecretSetupPrimary.isEnabled = !isSubmitting
        } else {
            b.btnSecretSetupPrimary.setText(R.string.gate_secret_setup_next)
            b.btnSecretSetupPrimary.isEnabled = b.cbSecretSetupAck.isChecked && !isSubmitting
        }
        b.btnSecretSetupCancel.isEnabled = !isSubmitting
        dismissGuard?.syncState()
    }

    private fun saveConfirmedSecretCode() {
        val b = _binding ?: return
        val entered = RandomSecretCodeGenerator.normalizeInput(b.etSecretConfirm.text?.toString().orEmpty())
        if (entered != generatedCode || generatedCode.isEmpty()) {
            b.tilSecretConfirm.error = getString(R.string.gate_secret_confirm_mismatch)
            return
        }
        b.tilSecretConfirm.error = null
        isSubmitting = true
        renderStep()
        val codeToSave = generatedCode

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val saved = try {
                    withContext(Dispatchers.IO + NonCancellable) {
                        val codeSaved = lockStore.saveSecretCode(codeToSave)
                        if (!codeSaved) {
                            false
                        } else if (!lockStore.isV3Authoritative()) {
                            lockStore.trySetLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE, true)
                        } else {
                            true
                        }
                    }.also { ok ->
                        if (ok) {
                            withContext(Dispatchers.Main.immediate + NonCancellable) {
                                settingsViewModel.clearPendingSecretSetup()
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Failed to save secret code")
                    false
                }
                if (!isAdded || _binding == null) return@launch
                if (saved) {
                    completed = true
                    binding.etSecretConfirm.text?.clear()
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(RESULT_KEY_CONFIGURED to true)
                    )
                    dismissGuard?.markCompletedAndDismiss()
                    onConfigured?.invoke()
                } else {
                    binding.tilSecretConfirm.error = getString(R.string.gate_secret_save_failed)
                    HisnFeedback.show(binding.root, R.string.gate_secret_save_failed, HisnFeedback.Severity.ERROR)
                }
            } finally {
                isSubmitting = false
                if (isAdded && _binding != null && !completed) {
                    renderStep()
                }
            }
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (activity?.isChangingConfigurations != true) {
            settingsViewModel.clearPendingSecretSetup()
        }
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        confirmWatcher?.let { _binding?.etSecretConfirm?.removeTextChangedListener(it) }
        confirmWatcher = null
        _binding?.etSecretConfirm?.text?.clear()
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        generatedCode = ""
        super.onDestroy()
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
        _binding?.etSecretConfirm?.text?.clear()
        emitCancelled()
    }

    private fun emitCancelled() {
        settingsViewModel.clearPendingSecretSetup()
        if (!completed && isAdded) {
            parentFragmentManager.setFragmentResult(
                requestKey,
                bundleOf(RESULT_KEY_CANCELLED to true)
            )
        }
        onCancelled?.invoke()
    }

    private object NoOpActionModeCallback : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
        override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
        override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?): Boolean = false
        override fun onDestroyActionMode(mode: ActionMode?) = Unit
    }

    companion object {
        const val TAG = "SecretCodeSetupDialog"
        const val EXTRA_REQUEST_KEY = "request_key"
        const val DEFAULT_REQUEST_KEY = "secret_code_setup_result"
        const val RESULT_KEY_CONFIGURED = "configured"
        const val RESULT_KEY_CANCELLED = "cancelled"

        fun newInstance(requestKey: String = DEFAULT_REQUEST_KEY): SecretCodeSetupDialog {
            return SecretCodeSetupDialog().apply {
                arguments = bundleOf(EXTRA_REQUEST_KEY to requestKey)
            }
        }
    }
}
