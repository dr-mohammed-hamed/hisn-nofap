package com.drmohammed.antiporn.ui.control.gate.locks

import android.content.Context
import android.content.DialogInterface
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.ActionMode
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetMotivationalParagraphBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.control.gate.engine.createGateStepBadgeView
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import java.util.Locale

class MotivationalParagraphDialog : BottomSheetDialogFragment() {

    private var _binding: BottomSheetMotivationalParagraphBinding? = null
    private val binding get() = requireNotNull(_binding)

    private val repository: MotivationalParagraphRepository by inject()

    var onVerified: (() -> Unit)? = null
    var onCancelled: (() -> Unit)? = null

    private var targetParagraph: MotivationalParagraphItem? = null
    private var targetText: String = ""
    private var isRevertingPaste = false
    private var completed = false
    private var cancelEmitted = false
    private var dismissGuard: HisnSheetDismissGuard? = null

    private val requestKey: String by lazy {
        arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetMotivationalParagraphBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = true)
        applyBottomSheetInsets(view, includeIme = true)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
            isDirty = { !completed && _binding?.etParagraphInput?.text?.isNotBlank() == true },
            onConfirmDiscard = {
                emitCancelled()
                dismissAllowingStateLoss()
            }
        ).also { it.attach() }

        val ctx = requireContext()
        val restoredId = savedInstanceState?.getString(KEY_PARAGRAPH_ID)
        val restoredAr = savedInstanceState?.getString(KEY_PARAGRAPH_AR)
        val restoredEn = savedInstanceState?.getString(KEY_PARAGRAPH_EN)
        if (!restoredId.isNullOrBlank() && !restoredAr.isNullOrBlank() && !restoredEn.isNullOrBlank()) {
            targetParagraph = MotivationalParagraphItem(restoredId, restoredAr, restoredEn)
        }

        binding.containerParagraphStepBadge.removeAllViews()
        createGateStepBadgeView(ctx, arguments?.getString(EXTRA_STEP_BADGE_TEXT))?.let {
            binding.containerParagraphStepBadge.addView(it)
        }

        binding.etParagraphInput.apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }
            isLongClickable = false
            setTextIsSelectable(false)
            customSelectionActionModeCallback = NoOpActionModeCallback
            customInsertionActionModeCallback = NoOpActionModeCallback
            setOnDragListener { _, _ -> true }
        }

        val restoredTypedText = savedInstanceState?.getString(KEY_TYPED_TEXT)
        if (!restoredTypedText.isNullOrEmpty()) {
            binding.etParagraphInput.setText(restoredTypedText)
            binding.etParagraphInput.setSelection(restoredTypedText.length)
        }

        binding.etParagraphInput.addTextChangedListener(object : TextWatcher {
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
                if (isRevertingPaste || _binding == null) return
                val current = s?.toString().orEmpty()
                if (pasteDetected) {
                    pasteDetected = false
                    isRevertingPaste = true
                    s?.replace(0, s.length, previousText)
                    isRevertingPaste = false
                    binding.tilParagraphInput.error = getString(R.string.gate_paragraph_paste_blocked)
                    HisnFeedback.show(binding.root, R.string.gate_paragraph_paste_blocked, HisnFeedback.Severity.WARNING)
                    return
                }
                binding.tilParagraphInput.error = null
                updateProgress(current)
                dismissGuard?.syncState()
            }
        })

        binding.btnParagraphVerify.isEnabled = targetText.isNotEmpty()
        binding.btnParagraphVerify.setOnClickListener {
            if (completed || _binding == null) return@setOnClickListener
            val entered = binding.etParagraphInput.text?.toString().orEmpty()
            val normalizedExpected = repository.normalizeForComparison(targetText)
            val normalizedActual = repository.normalizeForComparison(entered)
            if (normalizedExpected.isNotEmpty() && normalizedActual == normalizedExpected) {
                completed = true
                binding.btnParagraphVerify.isEnabled = false
                parentFragmentManager.setFragmentResult(
                    requestKey,
                    bundleOf(RESULT_KEY_VERIFIED to true)
                )
                dismissGuard?.markCompletedAndDismiss()
                onVerified?.invoke()
            } else {
                binding.tilParagraphInput.error = getString(R.string.gate_paragraph_mismatch)
            }
        }

        binding.btnParagraphCancel.setOnClickListener {
            dismissGuard?.requestClose()
        }

        val lang = resources.configuration.locales.get(0)?.language
            ?: Locale.getDefault().language

        val existingItem = targetParagraph
        if (existingItem != null) {
            targetText = existingItem.textForLanguage(lang)
            binding.tvParagraphTarget.text = targetText
            binding.btnParagraphVerify.isEnabled = targetText.isNotEmpty()
            updateProgress(binding.etParagraphInput.text?.toString().orEmpty())
        } else {
            viewLifecycleOwner.lifecycleScope.launch {
                val item = repository.pickRandomParagraph(lang)
                if (!isAdded || _binding == null) return@launch
                targetParagraph = item
                targetText = item.textForLanguage(lang)
                binding.tvParagraphTarget.text = targetText
                binding.btnParagraphVerify.isEnabled = targetText.isNotEmpty()
                updateProgress(binding.etParagraphInput.text?.toString().orEmpty())
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        _binding?.etParagraphInput?.text?.toString()?.let {
            outState.putString(KEY_TYPED_TEXT, it)
        }
        targetParagraph?.let { item ->
            outState.putString(KEY_PARAGRAPH_ID, item.id)
            outState.putString(KEY_PARAGRAPH_AR, item.arabic)
            outState.putString(KEY_PARAGRAPH_EN, item.english)
        }
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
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

    private fun updateProgress(currentText: String) {
        val b = _binding ?: return
        val expected = repository.normalizeForComparison(targetText)
        val actual = repository.normalizeForComparison(currentText)
        val limit = minOf(expected.length, actual.length)
        var matched = 0
        while (matched < limit && expected[matched] == actual[matched]) {
            matched++
        }
        val total = expected.length
        b.tvParagraphProgress.text = getString(R.string.gate_paragraph_progress, matched, total)
        val pct = if (total > 0) ((matched * 100) / total).coerceIn(0, 100) else 0
        b.progressParagraphTyping.setProgressCompat(pct, true)
        b.tilParagraphInput.error = if (actual.length > matched) {
            getString(R.string.gate_paragraph_mismatch)
        } else {
            null
        }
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
        private const val KEY_TYPED_TEXT = "state_typed_text"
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
