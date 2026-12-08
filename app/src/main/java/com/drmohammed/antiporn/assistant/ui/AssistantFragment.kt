package com.drmohammed.antiporn.assistant.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.FragmentAssistantBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * AI Assistant ("الخادم / AI") chat fragment.
 * Uses Koin [AssistantViewModel] with isolated error handling and zero-agency action chips.
 */
class AssistantFragment : Fragment() {

    private var _binding: FragmentAssistantBinding? = null
    private val binding: FragmentAssistantBinding
        get() = _binding ?: throw IllegalStateException("AssistantFragment binding accessed outside view lifecycle")

    private val viewModel: AssistantViewModel by viewModel()
    private lateinit var chatAdapter: AssistantChatAdapter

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
        setupQuickChips()
        setupInputBar()
        setupKeyboardInsets()
        observeViewModel()
    }

    private fun setupRecyclerView() {
        chatAdapter = AssistantChatAdapter { action ->
            viewModel.executeAction(action)
        }
        binding.rvAssistantMessages.apply {
            layoutManager = LinearLayoutManager(requireContext()).apply {
                stackFromEnd = true
            }
            adapter = chatAdapter
            itemAnimator = null
        }
    }

    private fun setupTopBar() {
        binding.chipIncognito.setOnClickListener {
            viewModel.toggleIncognito()
        }
        binding.btnNewChat.setOnClickListener {
            viewModel.startNewSession()
        }
        binding.btnClearChat.setOnClickListener {
            showClearChatConfirmation()
        }
        binding.btnDismissError.setOnClickListener {
            viewModel.dismissErrorBanner()
        }
    }

    private fun setupQuickChips() {
        binding.chipQuickDo.setOnClickListener {
            viewModel.sendMessage(getString(R.string.assistant_chip_do_prompt))
        }
        binding.chipQuickLoophole.setOnClickListener {
            viewModel.sendMessage(getString(R.string.assistant_chip_loophole_prompt))
        }
        binding.chipQuickUrge.setOnClickListener {
            viewModel.sendMessage(getString(R.string.assistant_chip_urge_prompt), mode = "urge")
        }
        binding.chipQuickFeature.setOnClickListener {
            viewModel.sendMessage(getString(R.string.assistant_chip_feature_prompt))
        }
    }

    private fun setupInputBar() {
        binding.btnSendMessage.isEnabled = false

        binding.etAssistantInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val isLoading = viewModel.uiState.value.isLoading
                binding.btnSendMessage.isEnabled = !isLoading && !s.isNullOrBlank()
            }
        })

        binding.etAssistantInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitCurrentInput()
                true
            } else {
                false
            }
        }

        binding.btnSendMessage.setOnClickListener {
            submitCurrentInput()
        }
    }

    private fun submitCurrentInput() {
        val text = binding.etAssistantInput.text?.toString().orEmpty().trim()
        if (text.isEmpty() || viewModel.uiState.value.isLoading) return
        binding.etAssistantInput.setText("")
        viewModel.sendMessage(text)
    }

    private fun setupKeyboardInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutAssistantRoot) { root, windowInsets ->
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
                    viewModel.uiState.collect { state ->
                        renderState(state)
                    }
                }
                launch {
                    viewModel.toastEvents.collect { message ->
                        if (isAdded) {
                            Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    private fun renderState(state: AssistantUiState) {
        // Incognito visual state
        if (binding.chipIncognito.isChecked != state.isIncognito) {
            binding.chipIncognito.isChecked = state.isIncognito
        }
        binding.tvIncognitoBanner.visibility = if (state.isIncognito) View.VISIBLE else View.GONE
        binding.tvAssistantHeaderSubtitle.setText(
            if (state.isIncognito) R.string.assistant_subtitle_incognito else R.string.assistant_subtitle_normal
        )

        // Optional remaining quota badge
        val remaining = state.remainingToday
        if (remaining != null) {
            binding.tvQuotaBadge.visibility = View.VISIBLE
            binding.tvQuotaBadge.text = getString(R.string.assistant_quota_format, remaining)
        } else {
            binding.tvQuotaBadge.visibility = View.GONE
        }

        // Error banner
        val err = state.errorBanner
        if (err.isNullOrBlank()) {
            binding.cardErrorBanner.visibility = View.GONE
        } else {
            binding.cardErrorBanner.visibility = View.VISIBLE
            binding.tvErrorBanner.text = err
        }

        // Loading indicator & send button
        binding.progressAssistantLoading.visibility = if (state.isLoading) View.VISIBLE else View.GONE
        val hasInput = !binding.etAssistantInput.text.isNullOrBlank()
        binding.btnSendMessage.isEnabled = !state.isLoading && hasInput

        // Messages vs empty state
        val previousCount = chatAdapter.itemCount
        if (state.messages.isEmpty()) {
            binding.layoutEmptyState.visibility = View.VISIBLE
            binding.rvAssistantMessages.visibility = View.GONE
            chatAdapter.submitList(emptyList())
        } else {
            binding.layoutEmptyState.visibility = View.GONE
            binding.rvAssistantMessages.visibility = View.VISIBLE
            val shouldScroll = state.messages.size > previousCount
            chatAdapter.submitList(state.messages) {
                if (_binding != null && shouldScroll && state.messages.isNotEmpty()) {
                    binding.rvAssistantMessages.scrollToPosition(state.messages.size - 1)
                }
            }
        }
    }

    private fun showClearChatConfirmation() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.assistant_clear_chat_title)
            .setMessage(R.string.assistant_clear_chat_message)
            .setPositiveButton(R.string.assistant_clear_chat) { _, _ ->
                viewModel.clearCurrentChat()
            }
            .setNeutralButton(R.string.assistant_delete_all_memory) { _, _ ->
                viewModel.deleteAllMemoryAndChats()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onDestroyView() {
        _binding?.rvAssistantMessages?.adapter = null
        super.onDestroyView()
        _binding = null
    }
}
