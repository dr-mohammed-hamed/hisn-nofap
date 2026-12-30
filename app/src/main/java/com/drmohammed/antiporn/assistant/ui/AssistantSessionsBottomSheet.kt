package com.drmohammed.antiporn.assistant.ui

import android.content.DialogInterface
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.local.AssistantSessionEntity
import com.drmohammed.antiporn.databinding.BottomSheetAssistantSessionsBinding
import com.drmohammed.antiporn.databinding.ItemAssistantSessionBinding
import com.drmohammed.antiporn.ui.common.HisnEditableDialogGuard
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

class AssistantSessionsBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetAssistantSessionsBinding? = null
    private val binding: BottomSheetAssistantSessionsBinding
        get() = _binding ?: throw IllegalStateException("Sessions sheet binding accessed outside view lifecycle")

    private val viewModel: AssistantViewModel by viewModel(ownerProducer = { requireParentFragment() })
    private lateinit var adapter: SessionsAdapter
    private var activeDialog: AlertDialog? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetAssistantSessionsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        adapter = SessionsAdapter(
            onSelect = { session ->
                viewModel.selectSession(session.id)
                dismiss()
            },
            onRename = { session -> showRenameDialog(session) },
            onDelete = { session -> viewModel.deleteSession(session.id) }
        )

        binding.rvSessions.layoutManager = LinearLayoutManager(requireContext())
        binding.rvSessions.adapter = adapter

        binding.btnSheetNewChat.setOnClickListener {
            viewModel.startNewSession()
            dismiss()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    val activeId = if (state.isIncognito) "" else state.sessionId
                    adapter.submitList(state.sessions.map { SessionUiItem(it, it.id == activeId) })
                    val empty = state.sessions.isEmpty()
                    binding.tvSessionsEmpty.visibility = if (empty) View.VISIBLE else View.GONE
                    binding.rvSessions.visibility = if (empty) View.GONE else View.VISIBLE
                }
            }
        }
    }

    private fun showRenameDialog(session: AssistantSessionEntity) {
        val context = requireContext()
        val input = EditText(context).apply {
            setText(session.title)
            setSelection(session.title.length)
            hint = getString(R.string.assistant_session_rename_hint)
            maxLines = 1
        }
        val container = FrameLayout(context).apply {
            val padH = (20 * resources.displayMetrics.density).toInt()
            val padV = (8 * resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padH, 0)
            addView(input)
        }
        activeDialog?.dismiss()
        val originalTitle = session.title
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.assistant_session_rename)
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        val guard = HisnEditableDialogGuard(
            context = context,
            dialog = dialog,
            isDirty = { input.text?.toString()?.trim() != originalTitle.trim() },
            onConfirmDiscard = { /* no-op */ }
        ).also { it.attach() }
        dialog.setOnDismissListener {
            guard.detach()
            if (activeDialog === dialog) activeDialog = null
        }
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val newTitle = input.text?.toString().orEmpty().trim()
                guard.allowImmediateDismiss()
                if (newTitle.isNotEmpty()) {
                    viewModel.renameSession(session.id, newTitle)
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
        _binding?.rvSessions?.adapter = null
        super.onDestroyView()
        _binding = null
    }

    private data class SessionUiItem(
        val entity: AssistantSessionEntity,
        val isActive: Boolean
    )

    private class SessionsAdapter(
        private val onSelect: (AssistantSessionEntity) -> Unit,
        private val onRename: (AssistantSessionEntity) -> Unit,
        private val onDelete: (AssistantSessionEntity) -> Unit
    ) : ListAdapter<SessionUiItem, SessionsAdapter.SessionVH>(DIFF) {

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<SessionUiItem>() {
                override fun areItemsTheSame(oldItem: SessionUiItem, newItem: SessionUiItem) =
                    oldItem.entity.id == newItem.entity.id

                override fun areContentsTheSame(oldItem: SessionUiItem, newItem: SessionUiItem) =
                    oldItem == newItem
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SessionVH {
            val binding = ItemAssistantSessionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return SessionVH(binding)
        }

        override fun onBindViewHolder(holder: SessionVH, position: Int) {
            val item = getItem(position)
            holder.bind(item.entity, item.isActive)
        }

        inner class SessionVH(private val binding: ItemAssistantSessionBinding) :
            RecyclerView.ViewHolder(binding.root) {

            fun bind(item: AssistantSessionEntity, isActive: Boolean) {
                val context = binding.root.context
                binding.tvSessionTitle.text = item.title
                binding.tvSessionUpdatedAt.text = DateUtils.getRelativeTimeSpanString(
                    item.updatedAtMs,
                    System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS
                )
                val bgAttr = if (isActive) {
                    com.google.android.material.R.attr.colorPrimaryContainer
                } else {
                    com.google.android.material.R.attr.colorSurfaceContainer
                }
                val strokeAttr = if (isActive) {
                    androidx.appcompat.R.attr.colorPrimary
                } else {
                    com.google.android.material.R.attr.colorOutlineVariant
                }
                binding.cardSessionItem.setCardBackgroundColor(MaterialColors.getColor(context, bgAttr, 0))
                binding.cardSessionItem.strokeColor = MaterialColors.getColor(context, strokeAttr, 0)

                binding.cardSessionItem.setOnClickListener { onSelect(item) }
                binding.btnRenameSession.setOnClickListener { onRename(item) }
                binding.btnDeleteSession.setOnClickListener { onDelete(item) }
            }
        }
    }
}
