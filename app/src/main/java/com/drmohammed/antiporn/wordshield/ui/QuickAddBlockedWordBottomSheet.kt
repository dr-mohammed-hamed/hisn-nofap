package com.drmohammed.antiporn.wordshield.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.BottomSheetQuickAddBlockedWordBinding
import com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

/**
 * 1-tap quick tightening sheet to append a blocked word directly into Word Shield.
 * Pure tightening: never weakens existing policy or requires lock verification.
 */
class QuickAddBlockedWordBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetQuickAddBlockedWordBinding? = null
    private val binding get() = _binding ?: error("View binding accessed outside lifecycle")

    private val policyRepository: PolicyRepository by inject()
    private var isSaving = false
    private var dismissGuard: HisnSheetDismissGuard? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetQuickAddBlockedWordBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = true)
        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = { _binding?.etQuickBlockedWord?.text?.isNotBlank() == true },
            isBusy = { isSaving }
        ).also { it.attach() }

        binding.etQuickBlockedWord.doAfterTextChanged {
            dismissGuard?.syncState()
        }
        binding.etQuickBlockedWord.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitWord()
                true
            } else {
                false
            }
        }
        binding.btnQuickBlockWordSave.setOnClickListener { submitWord() }
    }

    private fun submitWord() {
        if (isSaving) return
        val ctx = context ?: return
        val raw = binding.etQuickBlockedWord.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) {
            binding.tilQuickBlockedWord.error = getString(R.string.quick_block_word_error_empty)
            return
        }
        if (!SelfControlAccessGateRegistry.isSectionPermitted(ctx, SelfControlSection.WORD_SHIELD)) {
            HisnFeedback.show(binding.root, R.string.self_control_section_locked_by_guardian, HisnFeedback.Severity.WARNING)
            return
        }
        val act = activity ?: return
        if (!DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(act)) {
            return
        }

        binding.tilQuickBlockedWord.error = null
        isSaving = true
        dismissGuard?.syncState()
        binding.btnQuickBlockWordSave.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            var addResult = WordShieldSettingsViewModel.AddWordsResult(0, 0, 0)
            val saved = try {
                val preview = WordShieldSettingsDataHelper.applyQuickAdd(
                    policyRepository.getCurrentPolicy().wordShieldConfig,
                    raw
                )
                addResult = preview.result
                if (preview.result.addedCount == 0) {
                    policyRepository.getCurrentPolicy()
                } else {
                    withContext(NonCancellable) {
                        policyRepository.mergeAndSaveSelfPolicyPatch { base ->
                            val outcome = WordShieldSettingsDataHelper.applyQuickAdd(base.wordShieldConfig, raw)
                            addResult = outcome.result
                            if (outcome.result.addedCount == 0) {
                                base
                            } else {
                                base.copy(
                                    wordShieldConfig = outcome.updatedConfig.copy(isEnabled = true).normalized()
                                )
                            }
                        }
                    }
                }
            } finally {
                withContext(Dispatchers.Main + NonCancellable) {
                    isSaving = false
                    dismissGuard?.syncState()
                    _binding?.btnQuickBlockWordSave?.isEnabled = true
                }
            }
            withContext(Dispatchers.Main) {
                val b = _binding ?: return@withContext
                when {
                    saved == null -> HisnFeedback.show(b.root, R.string.quick_block_word_error_save, HisnFeedback.Severity.ERROR)
                    addResult.addedCount > 0 -> {
                        parentFragmentManager.setFragmentResult(
                            REQUEST_KEY,
                            Bundle().apply { putString(RESULT_ADDED_WORD, raw) }
                        )
                        dismissGuard?.markCompletedAndDismiss()
                    }
                    addResult.duplicateCount > 0 ->
                        b.tilQuickBlockedWord.error = getString(R.string.quick_block_word_error_duplicate)
                    else ->
                        b.tilQuickBlockedWord.error = getString(R.string.quick_block_word_error_invalid)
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
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "QuickAddBlockedWordBottomSheet"
        const val REQUEST_KEY = "req_quick_add_blocked_word"
        const val RESULT_ADDED_WORD = "result_added_word"

        fun newInstance(): QuickAddBlockedWordBottomSheet = QuickAddBlockedWordBottomSheet()
    }
}
