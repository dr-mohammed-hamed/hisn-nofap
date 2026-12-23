package com.drmohammed.antiporn.ui.control.gate.locks

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.control.gate.engine.createGateStepBadgeView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import java.util.Locale

class MotivationalParagraphDialog : DialogFragment() {

    private val repository: MotivationalParagraphRepository by inject()

    var onVerified: (() -> Unit)? = null
    var onCancelled: (() -> Unit)? = null

    private var targetParagraph: MotivationalParagraphItem? = null
    private var targetText: String = ""
    private var isRevertingPaste = false
    private var completed = false
    private var cancelEmitted = false

    private val requestKey: String by lazy {
        arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val padH = (20 * resources.displayMetrics.density).toInt()
        val padV = (12 * resources.displayMetrics.density).toInt()

        val restoredId = savedInstanceState?.getString(KEY_PARAGRAPH_ID)
        val restoredAr = savedInstanceState?.getString(KEY_PARAGRAPH_AR)
        val restoredEn = savedInstanceState?.getString(KEY_PARAGRAPH_EN)
        if (!restoredId.isNullOrBlank() && !restoredAr.isNullOrBlank() && !restoredEn.isNullOrBlank()) {
            targetParagraph = MotivationalParagraphItem(restoredId, restoredAr, restoredEn)
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, 0)
        }

        createGateStepBadgeView(ctx, arguments?.getString(EXTRA_STEP_BADGE_TEXT))?.let {
            container.addView(it)
        }

        val subtitleView = TextView(ctx).apply {
            text = getString(R.string.gate_paragraph_subtitle)
            textSize = 13f
            alpha = 0.8f
        }

        val paragraphView = TextView(ctx).apply {
            setTextIsSelectable(false)
            isLongClickable = false
            textSize = 15f
            setPadding(0, padV, 0, padV)
        }

        val progressView = TextView(ctx).apply {
            textSize = 12f
            alpha = 0.75f
        }

        val inputLayout = TextInputLayout(ctx).apply {
            hint = getString(R.string.gate_paragraph_input_hint)
        }

        val editText = NoPasteTextInputEditText(inputLayout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = imeOptions or if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            } else {
                0
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }
            minLines = 3
            maxLines = 6
            isLongClickable = false
            setTextIsSelectable(false)
            customSelectionActionModeCallback = NoOpActionModeCallback
            customInsertionActionModeCallback = NoOpActionModeCallback
            setOnDragListener { _, _ -> true }
        }
        inputLayout.addView(editText)

        container.addView(subtitleView)
        container.addView(paragraphView)
        container.addView(progressView)
        container.addView(inputLayout)

        val scrollWrapper = ScrollView(ctx).apply {
            isFillViewport = true
            addView(container)
        }

        editText.addTextChangedListener(object : TextWatcher {
            private var previousText = ""
            private var pasteDetected = false

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                if (!isRevertingPaste) {
                    previousText = s?.toString().orEmpty()
                }
            }

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val netAdded = count - before
                if (!isRevertingPaste && netAdded > MAX_NET_INSERT_CHARS) {
                    pasteDetected = true
                }
            }

            override fun afterTextChanged(s: Editable?) {
                if (isRevertingPaste) return
                val current = s?.toString().orEmpty()
                if (pasteDetected) {
                    pasteDetected = false
                    isRevertingPaste = true
                    s?.replace(0, s.length, previousText)
                    isRevertingPaste = false
                    inputLayout.error = getString(R.string.gate_paragraph_paste_blocked)
                    return
                }
                inputLayout.error = null
                updateProgress(progressView, current)
            }
        })

        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.gate_paragraph_title)
            .setView(scrollWrapper)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                emitCancelled()
            }
            .setPositiveButton(R.string.gate_paragraph_verify_action, null)
            .create()

        val lang = resources.configuration.locales.get(0)?.language
            ?: Locale.getDefault().language

        dialog.setOnShowListener {
            val positive = dialog.getButton(Dialog.BUTTON_POSITIVE)
            positive.isEnabled = targetText.isNotEmpty()
            positive.setOnClickListener {
                if (completed) return@setOnClickListener
                val entered = editText.text?.toString().orEmpty()
                val normalizedExpected = repository.normalizeForComparison(targetText)
                val normalizedActual = repository.normalizeForComparison(entered)
                if (normalizedExpected.isNotEmpty() && normalizedActual == normalizedExpected) {
                    completed = true
                    positive.isEnabled = false
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(RESULT_KEY_VERIFIED to true)
                    )
                    dismissAllowingStateLoss()
                    onVerified?.invoke()
                } else {
                    inputLayout.error = getString(R.string.gate_paragraph_mismatch)
                }
            }
        }

        val existingItem = targetParagraph
        if (existingItem != null) {
            targetText = existingItem.textForLanguage(lang)
            paragraphView.text = targetText
            updateProgress(progressView, editText.text?.toString().orEmpty())
        } else {
            lifecycleScope.launch {
                val item = repository.pickRandomParagraph(lang)
                if (!isAdded) return@launch
                targetParagraph = item
                targetText = item.textForLanguage(lang)
                paragraphView.text = targetText
                updateProgress(progressView, editText.text?.toString().orEmpty())
                (dialog as? androidx.appcompat.app.AlertDialog)
                    ?.getButton(Dialog.BUTTON_POSITIVE)
                    ?.isEnabled = targetText.isNotEmpty()
            }
        }

        return dialog
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        targetParagraph?.let { item ->
            outState.putString(KEY_PARAGRAPH_ID, item.id)
            outState.putString(KEY_PARAGRAPH_AR, item.arabic)
            outState.putString(KEY_PARAGRAPH_EN, item.english)
        }
    }

    override fun onCancel(dialog: DialogInterface) {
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

    private fun updateProgress(view: TextView, currentText: String) {
        val typed = repository.normalizeForComparison(currentText).length
        val total = repository.normalizeForComparison(targetText).length
        view.text = getString(R.string.gate_paragraph_progress, typed, total)
    }

    internal class NoPasteTextInputEditText @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null
    ) : TextInputEditText(context, attrs) {
        override fun onTextContextMenuItem(id: Int): Boolean {
            if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
                return false
            }
            return super.onTextContextMenuItem(id)
        }

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
            val base = super.onCreateInputConnection(outAttrs) ?: return null
            return object : InputConnectionWrapper(base, true) {
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    if (text != null && text.length > MAX_NET_INSERT_CHARS) {
                        return false
                    }
                    return super.commitText(text, newCursorPosition)
                }
            }
        }
    }

    private object NoOpActionModeCallback : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
        override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
        override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?): Boolean = false
        override fun onDestroyActionMode(mode: ActionMode?) = Unit
    }

    companion object {
        const val TAG = "MotivationalParagraphDialog"
        const val EXTRA_REQUEST_KEY = "request_key"
        const val EXTRA_STEP_BADGE_TEXT = "step_badge_text"
        const val DEFAULT_REQUEST_KEY = "motivational_paragraph_result"
        const val RESULT_KEY_VERIFIED = "verified"
        const val RESULT_KEY_CANCELLED = "cancelled"
        private const val KEY_PARAGRAPH_ID = "state_paragraph_id"
        private const val KEY_PARAGRAPH_AR = "state_paragraph_ar"
        private const val KEY_PARAGRAPH_EN = "state_paragraph_en"
        private const val MAX_NET_INSERT_CHARS = 6

        fun newInstance(
            requestKey: String = DEFAULT_REQUEST_KEY,
            stepBadgeText: String? = null
        ): MotivationalParagraphDialog {
            return MotivationalParagraphDialog().apply {
                arguments = bundleOf(
                    EXTRA_REQUEST_KEY to requestKey,
                    EXTRA_STEP_BADGE_TEXT to stepBadgeText
                )
            }
        }
    }
}
