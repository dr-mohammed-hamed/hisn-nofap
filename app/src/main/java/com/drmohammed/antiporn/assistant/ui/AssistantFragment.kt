package com.drmohammed.antiporn.assistant.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.PopupMenu
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.assistant.domain.AssistantMode
import com.drmohammed.antiporn.assistant.domain.SafeAiAction
import com.drmohammed.antiporn.databinding.FragmentAssistantBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * AI Assistant ("الخادم / AI") chat fragment.
 * Uses Koin [AssistantViewModel] with isolated error handling, editorial stream, and companion sheets.
 */
class AssistantFragment : Fragment() {

    private var _binding: FragmentAssistantBinding? = null
    private val binding: FragmentAssistantBinding
        get() = _binding ?: throw IllegalStateException("AssistantFragment binding accessed outside view lifecycle")

    private val viewModel: AssistantViewModel by viewModel()
    private lateinit var chatAdapter: AssistantChatAdapter
    private var lastRenderedSessionId: String? = null
    private var lastRenderedTailId: String? = null
    private var activeDialog: AlertDialog? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAssistantBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupRecyclerView()
        setupTopBar()
        setupQuickCards()
        setupInputBar()
        setupKeyboardInsets()
        observeViewModel()
    }

    private fun setupRecyclerView() {
        chatAdapter = AssistantChatAdapter(
            object : AssistantMessageCallbacks {
                override fun onActionClick(action: SafeAiAction) = viewModel.executeAction(action)

                override fun onCopyMessage(content: String) {
                    val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("Hisn AI", content))
                    HisnFeedback.show(
                        binding.layoutAssistantRoot,
                        R.string.assistant_action_copied,
                        HisnFeedback.Severity.SUCCESS
                    )
                }

                override fun onRegenerateLastMessage() = viewModel.regenerateLastResponse()

                override fun onSaveToMemory(content: String) {
                    showSheetIfNotOpen("assistant_memory_sheet") {
                        AssistantMemoryBottomSheet.newInstance(prefillContent = content)
                    }
                }
            }
        )

        binding.rvAssistantMessages.apply {
            layoutManager = LinearLayoutManager(requireContext()).apply {
                stackFromEnd = true
            }
            adapter = chatAdapter
            itemAnimator = null
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    val canScrollDown = recyclerView.canScrollVertically(1)
                    _binding?.btnScrollToBottom?.visibility = if (canScrollDown) View.VISIBLE else View.GONE
                }
            })
        }

        binding.btnScrollToBottom.setOnClickListener {
            val count = chatAdapter.itemCount
            if (count > 0) {
                binding.rvAssistantMessages.smoothScrollToPosition(count - 1)
            }
        }
    }

    private fun setupTopBar() {
        binding.btnHistory.setOnClickListener {
            showSheetIfNotOpen("assistant_sessions_sheet") { AssistantSessionsBottomSheet() }
        }
        binding.layoutModePill.setOnClickListener {
            showSheetIfNotOpen("assistant_tools_sheet") { AssistantToolsBottomSheet() }
        }
        binding.btnIncognitoToggle.setOnClickListener {
            viewModel.toggleIncognito()
        }
        binding.btnNewChat.setOnClickListener {
            viewModel.startNewSession()
        }
        binding.btnMoreOptions.setOnClickListener { anchor ->
            showOverflowMenu(anchor)
        }
        binding.btnDismissError.setOnClickListener {
            viewModel.dismissErrorBanner()
        }
    }

    private fun showOverflowMenu(anchor: View) {
        PopupMenu(requireContext(), anchor).apply {
            menu.add(0, 1, 0, R.string.assistant_memory_and_style)
            menu.add(0, 2, 1, R.string.assistant_clear_chat)
            menu.add(0, 3, 2, R.string.assistant_delete_all_memory)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> showSheetIfNotOpen("assistant_memory_sheet") {
                        AssistantMemoryBottomSheet.newInstance()
                    }
                    2 -> showClearChatConfirmation()
                    3 -> showDeleteAllConfirmation()
                }
                true
            }
            show()
        }
    }

    private fun setupQuickCards() {
        binding.cardQuickDo.setOnClickListener {
            viewModel.setMode(AssistantMode.DO_SETUP)
            viewModel.sendMessage(getString(R.string.assistant_chip_do_prompt), AssistantMode.DO_SETUP.wireName)
        }
        binding.cardQuickLoophole.setOnClickListener {
            viewModel.setMode(AssistantMode.LOOPHOLE_AUDIT)
            viewModel.sendMessage(
                getString(R.string.assistant_chip_loophole_prompt),
                AssistantMode.LOOPHOLE_AUDIT.wireName
            )
        }
        binding.cardQuickUrge.setOnClickListener {
            viewModel.setMode(AssistantMode.URGE)
            viewModel.sendMessage(getString(R.string.assistant_chip_urge_prompt), AssistantMode.URGE.wireName)
        }
        binding.cardQuickFeature.setOnClickListener {
            viewModel.setMode(AssistantMode.CHAT)
            viewModel.sendMessage(getString(R.string.assistant_chip_feature_prompt), AssistantMode.CHAT.wireName)
        }
    }

    private fun setupInputBar() {
        binding.btnSendOrStop.isEnabled = false

        binding.etAssistantInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val isLoading = viewModel.uiState.value.isLoading
                binding.btnSendOrStop.isEnabled = isLoading || !s.isNullOrBlank()
            }
        })

        binding.etAssistantInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND && !viewModel.uiState.value.isLoading) {
                submitCurrentInput()
                true
            } else {
                false
            }
        }

        binding.btnAssistantTools.setOnClickListener {
            showSheetIfNotOpen("assistant_tools_sheet") { AssistantToolsBottomSheet() }
        }
        binding.chipComposerMode.setOnClickListener {
            showSheetIfNotOpen("assistant_tools_sheet") { AssistantToolsBottomSheet() }
        }
        binding.chipComposerContextMode.setOnCloseIconClickListener {
            viewModel.setMode(AssistantMode.CHAT)
        }

        binding.btnSendOrStop.setOnClickListener {
            if (viewModel.uiState.value.isLoading) {
                viewModel.stopGenerating()
            } else {
                submitCurrentInput()
            }
        }
    }

    private fun submitCurrentInput() {
        val text = binding.etAssistantInput.text?.toString().orEmpty().trim()
        if (text.isEmpty() || viewModel.uiState.value.isLoading) return
        binding.etAssistantInput.setText("")
        viewModel.sendMessage(text)
    }

    private fun setupKeyboardInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { root, windowInsets ->
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val navBarHeight = activity?.findViewById<View>(R.id.bottomNavigationView)?.height ?: 0
            val bottomOffset = (imeInsets.bottom - navBarHeight).coerceAtLeast(0)
            root.setPadding(root.paddingLeft, root.paddingTop, root.paddingRight, bottomOffset)
            windowInsets
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state -> renderState(state) }
                }
                launch {
                    viewModel.feedbackEvents.collect { event ->
                        if (isAdded) {
                            HisnFeedback.show(binding.layoutAssistantRoot, event.message, event.severity)
                        }
                    }
                }
            }
        }
    }

    private fun renderState(state: AssistantUiState) {
        val context = requireContext()
        binding.tvAssistantHeaderTitle.text = state.sessionTitle.ifBlank {
            getString(R.string.assistant_title)
        }
        val modeLabel = getString(labelResForMode(state.activeMode))
        binding.tvActiveModeBadge.text = if (state.isIncognito) {
            getString(R.string.assistant_incognito)
        } else {
            modeLabel
        }
        binding.chipComposerMode.text = modeLabel

        if (state.activeMode != AssistantMode.CHAT) {
            binding.layoutComposerContextRail.visibility = View.VISIBLE
            binding.chipComposerContextMode.text = modeLabel
        } else {
            binding.layoutComposerContextRail.visibility = View.GONE
        }

        val incognitoTint = MaterialColors.getColor(
            context,
            if (state.isIncognito) {
                androidx.appcompat.R.attr.colorPrimary
            } else {
                com.google.android.material.R.attr.colorOnSurfaceVariant
            },
            0
        )
        binding.btnIncognitoToggle.setColorFilter(incognitoTint)
        binding.tvIncognitoBanner.visibility = if (state.isIncognito) View.VISIBLE else View.GONE

        val remaining = state.remainingToday
        if (remaining != null) {
            binding.tvQuotaBadge.visibility = View.VISIBLE
            binding.tvQuotaBadge.text = getString(R.string.assistant_quota_format, remaining)
        } else {
            binding.tvQuotaBadge.visibility = View.GONE
        }

        val err = state.errorBanner
        if (err.isNullOrBlank()) {
            binding.cardErrorBanner.visibility = View.GONE
        } else {
            binding.cardErrorBanner.visibility = View.VISIBLE
            binding.tvErrorBanner.text = err
        }

        // Draft recovery on transient errors
        val draft = state.restoredDraftText
        if (!draft.isNullOrBlank()) {
            if (binding.etAssistantInput.text.isNullOrBlank()) {
                binding.etAssistantInput.setText(draft)
                binding.etAssistantInput.setSelection(draft.length)
            }
            viewModel.consumeRestoredDraft()
        }

        // Send / Stop toggle
        val hasInput = !binding.etAssistantInput.text.isNullOrBlank()
        if (state.isLoading) {
            binding.btnSendOrStop.icon = ContextCompat.getDrawable(context, R.drawable.ic_stop)
            binding.btnSendOrStop.contentDescription = getString(R.string.assistant_stop_generation)
            binding.btnSendOrStop.isEnabled = true
        } else {
            binding.btnSendOrStop.icon = ContextCompat.getDrawable(context, R.drawable.ic_send)
            binding.btnSendOrStop.contentDescription = getString(R.string.assistant_send)
            binding.btnSendOrStop.isEnabled = hasInput
        }

        // Polymorphic chat stream
        if (state.messages.isEmpty() && !state.isLoading) {
            lastRenderedSessionId = state.sessionId
            lastRenderedTailId = null
            binding.layoutEmptyState.visibility = View.VISIBLE
            binding.rvAssistantMessages.visibility = View.GONE
            binding.btnScrollToBottom.visibility = View.GONE
            chatAdapter.submitList(emptyList())
        } else {
            binding.layoutEmptyState.visibility = View.GONE
            binding.rvAssistantMessages.visibility = View.VISIBLE
            val lastAssistantId = state.messages
                .lastOrNull { it.role == AssistantMessageEntity.ROLE_ASSISTANT }
                ?.id
            val items = buildList {
                state.messages.forEach { msg ->
                    when (msg.role) {
                        AssistantMessageEntity.ROLE_USER -> add(AssistantChatItem.UserMessage(msg))
                        AssistantMessageEntity.ROLE_SYSTEM_CARD -> add(AssistantChatItem.SystemCard(msg))
                        else -> add(
                            AssistantChatItem.AssistantMessage(
                                entity = msg,
                                isLatestAssistantMessage = msg.id == lastAssistantId
                            )
                        )
                    }
                }
                if (state.isLoading) {
                    val statusRes = if (state.activeMode == AssistantMode.URGE) {
                        R.string.assistant_thinking_urge
                    } else {
                        R.string.assistant_thinking_default
                    }
                    add(AssistantChatItem.ThinkingIndicator(getString(statusRes)))
                }
            }
            val latestTailId = items.lastOrNull()?.stableId
            val shouldScroll = state.sessionId != lastRenderedSessionId ||
                (latestTailId != null && latestTailId != lastRenderedTailId)
            lastRenderedSessionId = state.sessionId
            lastRenderedTailId = latestTailId
            chatAdapter.submitList(items) {
                if (_binding != null && shouldScroll && items.isNotEmpty()) {
                    binding.rvAssistantMessages.scrollToPosition(items.size - 1)
                }
            }
        }
    }

    private fun labelResForMode(mode: AssistantMode): Int = when (mode) {
        AssistantMode.CHAT -> R.string.assistant_mode_chat
        AssistantMode.URGE -> R.string.assistant_mode_urge
        AssistantMode.LOOPHOLE_AUDIT -> R.string.assistant_mode_loophole
        AssistantMode.DO_SETUP -> R.string.assistant_mode_do_setup
        AssistantMode.RECOVERY_COACH -> R.string.assistant_mode_recovery
    }

    private fun showSheetIfNotOpen(tag: String, factory: () -> DialogFragment) {
        if (childFragmentManager.isStateSaved || childFragmentManager.findFragmentByTag(tag) != null) {
            return
        }
        factory().show(childFragmentManager, tag)
    }

    private fun showClearChatConfirmation() {
        activeDialog?.dismiss()
        activeDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.assistant_clear_chat_title)
            .setMessage(R.string.assistant_clear_chat_message)
            .setPositiveButton(R.string.assistant_clear_chat) { _, _ ->
                viewModel.clearCurrentChat()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showDeleteAllConfirmation() {
        activeDialog?.dismiss()
        activeDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.assistant_delete_all_memory)
            .setMessage(R.string.assistant_delete_all_message)
            .setPositiveButton(R.string.assistant_delete_all_memory) { _, _ ->
                viewModel.deleteAllMemoryAndChats()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onDestroyView() {
        activeDialog?.dismiss()
        activeDialog = null
        _binding?.rvAssistantMessages?.clearOnScrollListeners()
        _binding?.rvAssistantMessages?.adapter = null
        lastRenderedSessionId = null
        lastRenderedTailId = null
        super.onDestroyView()
        _binding = null
    }
}
