package com.drmohammed.antiporn.assistant.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.local.AssistantMemoryNoteEntity
import com.drmohammed.antiporn.assistant.domain.AssistantResponsePreferences
import com.drmohammed.antiporn.assistant.domain.AssistantTone
import com.drmohammed.antiporn.assistant.domain.AssistantVerbosity
import com.drmohammed.antiporn.databinding.BottomSheetAssistantMemoryBinding
import com.drmohammed.antiporn.databinding.ItemAssistantMemoryNoteBinding
import com.drmohammed.antiporn.ui.common.HisnEditableDialogGuard
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

class AssistantMemoryBottomSheet : BottomSheetDialogFragment() {

    companion object {
        private const val ARG_PREFILL_CONTENT = "arg_prefill_content"

        fun newInstance(prefillContent: String? = null): AssistantMemoryBottomSheet {
            return AssistantMemoryBottomSheet().apply {
                arguments = Bundle().apply {
                    if (!prefillContent.isNullOrBlank()) {
                        putString(ARG_PREFILL_CONTENT, prefillContent.trim().take(240))
                    }
                }
            }
        }
    }

    private var _binding: BottomSheetAssistantMemoryBinding? = null
    private val binding: BottomSheetAssistantMemoryBinding
        get() = _binding ?: throw IllegalStateException("Memory sheet binding accessed outside view lifecycle")

    private val viewModel: AssistantViewModel by viewModel(ownerProducer = { requireParentFragment() })
    private lateinit var adapter: MemoryNotesAdapter
    private var suppressChipCallbacks = false
    private var activeDialog: AlertDialog? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetAssistantMemoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = MemoryNotesAdapter { note ->
            viewModel.deleteMemoryNote(note.id)
        }
        binding.rvMemoryNotes.layoutManager = LinearLayoutManager(requireContext())
        binding.rvMemoryNotes.adapter = adapter

        setupPreferenceListeners()
        binding.btnAddMemoryNote.setOnClickListener { showAddNoteDialog(prefill = null) }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    syncPreferencesUi(state.preferences)
                    adapter.submitList(state.memoryNotes)
                    val empty = state.memoryNotes.isEmpty()
                    binding.tvMemoryEmpty.visibility = if (empty) View.VISIBLE else View.GONE
                    binding.rvMemoryNotes.visibility = if (empty) View.GONE else View.VISIBLE
                }
            }
        }

        val prefill = arguments?.getString(ARG_PREFILL_CONTENT)
        if (!prefill.isNullOrBlank() && savedInstanceState == null) {
            showAddNoteDialog(prefill = prefill)
        }
    }

    private fun setupPreferenceListeners() {
        binding.chipGroupVerbosity.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressChipCallbacks) return@setOnCheckedStateChangeListener
            val verbosity = when (checkedIds.firstOrNull()) {
                R.id.chipVerbosityConcise -> AssistantVerbosity.CONCISE
                R.id.chipVerbosityDetailed -> AssistantVerbosity.DETAILED
                else -> AssistantVerbosity.BALANCED
            }
            val current = viewModel.uiState.value.preferences
            if (current.verbosity != verbosity) {
                viewModel.updatePreferences(current.copy(verbosity = verbosity))
            }
        }

        binding.chipGroupTone.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressChipCallbacks) return@setOnCheckedStateChangeListener
            val tone = when (checkedIds.firstOrNull()) {
                R.id.chipToneDirect -> AssistantTone.DIRECT
                R.id.chipToneStructured -> AssistantTone.STRUCTURED
                else -> AssistantTone.SUPPORTIVE
            }
            val current = viewModel.uiState.value.preferences
            if (current.tone != tone) {
                viewModel.updatePreferences(current.copy(tone = tone))
            }
        }
    }

    private fun syncPreferencesUi(prefs: AssistantResponsePreferences) {
        suppressChipCallbacks = true
        val verbosityId = when (prefs.verbosity) {
            AssistantVerbosity.CONCISE -> R.id.chipVerbosityConcise
            AssistantVerbosity.BALANCED -> R.id.chipVerbosityBalanced
            AssistantVerbosity.DETAILED -> R.id.chipVerbosityDetailed
        }
        if (binding.chipGroupVerbosity.checkedChipId != verbosityId) {
            binding.chipGroupVerbosity.check(verbosityId)
        }
        val toneId = when (prefs.tone) {
            AssistantTone.SUPPORTIVE -> R.id.chipToneSupportive
            AssistantTone.DIRECT -> R.id.chipToneDirect
            AssistantTone.STRUCTURED -> R.id.chipToneStructured
        }
        if (binding.chipGroupTone.checkedChipId != toneId) {
            binding.chipGroupTone.check(toneId)
        }
        suppressChipCallbacks = false
    }

    private fun showAddNoteDialog(prefill: String?) {
        val context = requireContext()
        val categories = listOf(
            AssistantMemoryNoteEntity.CATEGORY_PREFERENCE to R.string.assistant_memory_category_preference,
            AssistantMemoryNoteEntity.CATEGORY_TRIGGER to R.string.assistant_memory_category_trigger,
            AssistantMemoryNoteEntity.CATEGORY_HABIT to R.string.assistant_memory_category_habit,
            AssistantMemoryNoteEntity.CATEGORY_DEVICE_NOTE to R.string.assistant_memory_category_device
        )

        val chipGroup = ChipGroup(context).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        categories.forEachIndexed { index, (catKey, labelRes) ->
            val chip = Chip(context).apply {
                id = View.generateViewId()
                tag = catKey
                text = getString(labelRes)
                isCheckable = true
                isChecked = index == 0
            }
            chipGroup.addView(chip)
        }

        val input = EditText(context).apply {
            hint = getString(R.string.assistant_memory_note_hint)
            if (!prefill.isNullOrBlank()) {
                setText(prefill)
                setSelection(prefill.length)
            }
            maxLines = 4
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = (20 * resources.displayMetrics.density).toInt()
            val padV = (10 * resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padH, 0)
            addView(chipGroup)
            addView(input)
        }

        activeDialog?.dismiss()
        val initialText = prefill.orEmpty()
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.assistant_memory_add)
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        val initialCategory = categories.first().first
        val guard = HisnEditableDialogGuard(
            context = context,
            dialog = dialog,
            isDirty = {
                val cur = input.text?.toString().orEmpty()
                val checkedChip = chipGroup.findViewById<Chip>(chipGroup.checkedChipId)
                val currentCategory = (checkedChip?.tag as? String) ?: initialCategory
                (cur.isNotBlank() && cur != initialText) || currentCategory != initialCategory
            },
            onConfirmDiscard = { /* no-op */ }
        ).also { it.attach() }
        dialog.setOnDismissListener {
            guard.detach()
            if (activeDialog === dialog) activeDialog = null
        }
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val text = input.text?.toString().orEmpty().trim()
                val checkedChip = chipGroup.findViewById<Chip>(chipGroup.checkedChipId)
                val category = (checkedChip?.tag as? String)
                    ?: AssistantMemoryNoteEntity.CATEGORY_PREFERENCE
                guard.allowImmediateDismiss()
                if (text.isNotEmpty()) {
                    viewModel.saveMemoryNote(category = category, content = text)
                }
                dialog.dismiss()
            }
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener {
                guard.requestCancel()
            }
        }
        activeDialog = dialog
        dialog.show()
    }

    override fun onDestroyView() {
        activeDialog?.dismiss()
        activeDialog = null
        _binding?.rvMemoryNotes?.adapter = null
        super.onDestroyView()
        _binding = null
    }

    private class MemoryNotesAdapter(
        private val onDelete: (AssistantMemoryNoteEntity) -> Unit
    ) : ListAdapter<AssistantMemoryNoteEntity, MemoryNotesAdapter.NoteVH>(DIFF) {

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<AssistantMemoryNoteEntity>() {
                override fun areItemsTheSame(oldItem: AssistantMemoryNoteEntity, newItem: AssistantMemoryNoteEntity) =
                    oldItem.id == newItem.id

                override fun areContentsTheSame(oldItem: AssistantMemoryNoteEntity, newItem: AssistantMemoryNoteEntity) =
                    oldItem == newItem
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): NoteVH {
            val binding = ItemAssistantMemoryNoteBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return NoteVH(binding)
        }

        override fun onBindViewHolder(holder: NoteVH, position: Int) {
            holder.bind(getItem(position))
        }

        inner class NoteVH(private val binding: ItemAssistantMemoryNoteBinding) :
            RecyclerView.ViewHolder(binding.root) {

            fun bind(note: AssistantMemoryNoteEntity) {
                val context = binding.root.context
                val catRes = when (note.category.uppercase()) {
                    AssistantMemoryNoteEntity.CATEGORY_TRIGGER -> R.string.assistant_memory_category_trigger
                    AssistantMemoryNoteEntity.CATEGORY_HABIT -> R.string.assistant_memory_category_habit
                    AssistantMemoryNoteEntity.CATEGORY_DEVICE_NOTE -> R.string.assistant_memory_category_device
                    else -> R.string.assistant_memory_category_preference
                }
                binding.tvMemoryCategory.text = context.getString(catRes)
                binding.tvMemoryContent.text = note.content
                binding.btnDeleteMemoryNote.setOnClickListener { onDelete(note) }
            }
        }
    }
}
