package com.drmohammed.antiporn.ui.control.gate.locks

import android.app.Dialog
import android.content.DialogInterface
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlLockSettingsViewModel
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import timber.log.Timber

class SecretCodeSetupDialog : DialogFragment() {

    private val lockStore: SelfControlLockStore by inject()
    private val settingsViewModel: SelfControlLockSettingsViewModel by activityViewModel()

    var onConfigured: (() -> Unit)? = null
    var onCancelled: (() -> Unit)? = null

    private var generatedCode: String = ""
    private var isConfirmStep: Boolean = false
    private var completed: Boolean = false
    private var confirmInputRef: MotivationalParagraphDialog.NoPasteTextInputEditText? = null

    private val requestKey: String by lazy {
        arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        // Never persist plaintext secret code into savedInstanceState Bundle; keep in ViewModel memory across rotation
        generatedCode = settingsViewModel.getOrCreatePendingSecretCode { RandomSecretCodeGenerator.generate() }
        isConfirmStep = settingsViewModel.pendingSecretConfirmStep

        val ctx = requireContext()
        val padH = (20 * resources.displayMetrics.density).toInt()
        val padV = (12 * resources.displayMetrics.density).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, 0)
        }

        val step1Group = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (isConfirmStep) View.GONE else View.VISIBLE
        }
        val warningView = TextView(ctx).apply {
            text = getString(R.string.gate_secret_setup_warning)
            textSize = 13f
            setPadding(0, 0, 0, padV)
        }
        val codeBox = TextView(ctx).apply {
            text = RandomSecretCodeGenerator.formatForDisplay(generatedCode)
            textSize = 20f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            textDirection = View.TEXT_DIRECTION_LTR
            setTextIsSelectable(false)
            isLongClickable = false
            setPadding(padH, padV, padH, padV)
        }
        val ackCheck = MaterialCheckBox(ctx).apply {
            text = getString(R.string.gate_secret_setup_ack)
        }
        step1Group.addView(warningView)
        step1Group.addView(codeBox)
        step1Group.addView(ackCheck)

        val step2Group = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (isConfirmStep) View.VISIBLE else View.GONE
        }
        val confirmHint = TextView(ctx).apply {
            text = getString(R.string.gate_secret_confirm_subtitle)
            textSize = 13f
            setPadding(0, 0, 0, padV)
        }

        val confirmInputLayout = TextInputLayout(ctx).apply {
            hint = getString(R.string.gate_secret_input_hint)
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        }
        val confirmInput = MotivationalParagraphDialog.NoPasteTextInputEditText(confirmInputLayout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            typeface = Typeface.MONOSPACE
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            textDirection = View.TEXT_DIRECTION_LTR
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            isLongClickable = false
            setTextIsSelectable(false)
            customSelectionActionModeCallback = NoOpActionModeCallback
            customInsertionActionModeCallback = NoOpActionModeCallback
            setOnDragListener { _, _ -> true }
        }
        confirmInputRef = confirmInput
        confirmInputLayout.addView(confirmInput)
        step2Group.addView(confirmHint)
        step2Group.addView(confirmInputLayout)

        container.addView(step1Group)
        container.addView(step2Group)

        val scrollWrapper = ScrollView(ctx).apply {
            isFillViewport = true
            addView(container)
        }

        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.gate_secret_setup_title)
            .setView(scrollWrapper)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                confirmInput.text?.clear()
                emitCancelled()
            }
            .setPositiveButton(R.string.gate_secret_setup_next, null)
            .create()

        dialog.setOnShowListener {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val positive = dialog.getButton(Dialog.BUTTON_POSITIVE)
            if (isConfirmStep) {
                positive.text = getString(R.string.gate_secret_setup_activate)
                positive.isEnabled = true
            } else {
                positive.isEnabled = ackCheck.isChecked
            }
            ackCheck.setOnCheckedChangeListener { _, checked ->
                if (!isConfirmStep) {
                    positive.isEnabled = checked
                }
            }
            positive.setOnClickListener {
                if (completed) return@setOnClickListener
                if (!isConfirmStep) {
                    isConfirmStep = true
                    settingsViewModel.setPendingSecretConfirmStep(true)
                    step1Group.visibility = View.GONE
                    step2Group.visibility = View.VISIBLE
                    positive.text = getString(R.string.gate_secret_setup_activate)
                    positive.isEnabled = true
                } else {
                    val entered = RandomSecretCodeGenerator.normalizeInput(confirmInput.text?.toString().orEmpty())
                    if (entered == generatedCode && generatedCode.isNotEmpty()) {
                        positive.isEnabled = false
                        val codeToSave = generatedCode
                        confirmInput.text?.clear()
                        lifecycleScope.launch {
                            val saved = try {
                                val codeSaved = lockStore.saveSecretCode(codeToSave)
                                if (!isAdded || completed) return@launch
                                if (!codeSaved) {
                                    false
                                } else if (!lockStore.isV3Authoritative()) {
                                    lockStore.trySetLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE, true)
                                } else {
                                    true
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Timber.tag(TAG).e(e, "Failed to save secret code")
                                false
                            }
                            if (!isAdded) return@launch
                            if (saved) {
                                completed = true
                                settingsViewModel.clearPendingSecretSetup()
                                parentFragmentManager.setFragmentResult(
                                    requestKey,
                                    bundleOf(RESULT_KEY_CONFIGURED to true)
                                )
                                dismissAllowingStateLoss()
                                onConfigured?.invoke()
                            } else {
                                positive.isEnabled = true
                                confirmInputLayout.error = getString(R.string.gate_secret_save_failed)
                            }
                        }
                    } else {
                        confirmInputLayout.error = getString(R.string.gate_secret_confirm_mismatch)
                    }
                }
            }
        }

        return dialog
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (activity?.isChangingConfigurations != true) {
            settingsViewModel.clearPendingSecretSetup()
        }
        super.onDismiss(dialog)
    }

    override fun onDestroy() {
        confirmInputRef?.text?.clear()
        confirmInputRef = null
        generatedCode = ""
        super.onDestroy()
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        confirmInputRef?.text?.clear()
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
