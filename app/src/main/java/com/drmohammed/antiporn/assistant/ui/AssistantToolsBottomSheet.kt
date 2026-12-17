package com.drmohammed.antiporn.assistant.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.domain.AssistantMode
import com.drmohammed.antiporn.assistant.domain.SafeAiAction
import com.drmohammed.antiporn.databinding.BottomSheetAssistantToolsBinding
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import org.koin.androidx.viewmodel.ext.android.viewModel

class AssistantToolsBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetAssistantToolsBinding? = null
    private val binding: BottomSheetAssistantToolsBinding
        get() = _binding ?: throw IllegalStateException("Tools sheet binding accessed outside view lifecycle")

    private val viewModel: AssistantViewModel by viewModel(ownerProducer = { requireParentFragment() })

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetAssistantToolsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val currentMode = viewModel.uiState.value.activeMode
        val checkedId = when (currentMode) {
            AssistantMode.CHAT -> R.id.chipModeChat
            AssistantMode.URGE -> R.id.chipModeUrge
            AssistantMode.LOOPHOLE_AUDIT -> R.id.chipModeLoophole
            AssistantMode.DO_SETUP -> R.id.chipModeDoSetup
            AssistantMode.RECOVERY_COACH -> R.id.chipModeRecovery
        }
        binding.chipGroupModes.check(checkedId)

        binding.chipGroupModes.setOnCheckedStateChangeListener { _, checkedIds ->
            val mode = when (checkedIds.firstOrNull()) {
                R.id.chipModeUrge -> AssistantMode.URGE
                R.id.chipModeLoophole -> AssistantMode.LOOPHOLE_AUDIT
                R.id.chipModeDoSetup -> AssistantMode.DO_SETUP
                R.id.chipModeRecovery -> AssistantMode.RECOVERY_COACH
                else -> AssistantMode.CHAT
            }
            if (mode != currentMode) {
                viewModel.setMode(mode)
                dismiss()
            }
        }

        binding.cardToolAudit.setOnClickListener {
            viewModel.setMode(AssistantMode.LOOPHOLE_AUDIT)
            viewModel.sendMessage(
                getString(R.string.assistant_chip_loophole_prompt),
                mode = AssistantMode.LOOPHOLE_AUDIT.wireName
            )
            dismiss()
        }

        binding.cardToolMemory.setOnClickListener {
            val parent = parentFragmentManager
            dismiss()
            if (!parent.isStateSaved && parent.findFragmentByTag("assistant_memory_sheet") == null) {
                AssistantMemoryBottomSheet.newInstance().show(parent, "assistant_memory_sheet")
            }
        }

        binding.cardToolReport.setOnClickListener {
            viewModel.executeAction(SafeAiAction.REPORT_BUG)
            dismiss()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
