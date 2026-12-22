package com.drmohammed.antiporn.assistant.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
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
import com.drmohammed.antiporn.assistant.data.remote.AssistantImageAttachment
import com.drmohammed.antiporn.assistant.data.remote.MAX_IMAGES_PER_MESSAGE
import com.drmohammed.antiporn.assistant.data.remote.THUMBNAIL_MAX_DIMENSION_PX
import com.drmohammed.antiporn.assistant.domain.AssistantMode
import com.drmohammed.antiporn.assistant.domain.SafeAiAction
import com.drmohammed.antiporn.assistant.domain.decodeSampledBitmap
import com.drmohammed.antiporn.databinding.FragmentAssistantBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.main.MainViewModel
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * AI Assistant ("الخادم / AI") chat fragment.
 * Uses Koin [AssistantViewModel] with isolated error handling, editorial stream, and companion sheets.
 */
class AssistantFragment : Fragment() {

    companion object {
        private const val TAG = "Hisn_AssistantFrag"
        private const val PENDING_PREVIEW_CACHE_MAX_KB = 1 * 1024
        private const val SEND_STOP_DEBOUNCE_MS = 400L
    }

    private var _binding: FragmentAssistantBinding? = null
    private val binding: FragmentAssistantBinding
        get() = _binding ?: throw IllegalStateException("AssistantFragment binding accessed outside view lifecycle")

    private val viewModel: AssistantViewModel by viewModel()
    private val mainViewModel: MainViewModel by activityViewModel()
    private var currentImeBottomPx: Int = 0
    private var currentNavClearancePx: Int = 0
    private lateinit var chatAdapter: AssistantChatAdapter
    private var lastRenderedSessionId: String? = null
    private var lastRenderedTailId: String? = null
    private var lastRenderedPendingImageIds: List<String> = emptyList()
    private var lastRenderedProcessingImages: Boolean = false
    private var lastSendClickElapsedMs = 0L
    private val pendingPreviewCache = object : LruCache<String, Bitmap>(PENDING_PREVIEW_CACHE_MAX_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }
    private var activeDialog: AlertDialog? = null

    private val pickImagesLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES_PER_MESSAGE)
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.attachImages(uris)
        }
    }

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
            viewModel.sendMessage(
                getString(R.string.assistant_chip_do_prompt),
                AssistantMode.DO_SETUP.wireName,
                includePendingImages = false
            )
        }
        binding.cardQuickLoophole.setOnClickListener {
            viewModel.setMode(AssistantMode.LOOPHOLE_AUDIT)
            viewModel.sendMessage(
                getString(R.string.assistant_chip_loophole_prompt),
                AssistantMode.LOOPHOLE_AUDIT.wireName,
                includePendingImages = false
            )
        }
        binding.cardQuickUrge.setOnClickListener {
            viewModel.setMode(AssistantMode.URGE)
            viewModel.sendMessage(
                getString(R.string.assistant_chip_urge_prompt),
                AssistantMode.URGE.wireName,
                includePendingImages = false
            )
        }
        binding.cardQuickFeature.setOnClickListener {
            viewModel.setMode(AssistantMode.CHAT)
            viewModel.sendMessage(
                getString(R.string.assistant_chip_feature_prompt),
                AssistantMode.CHAT.wireName,
                includePendingImages = false
            )
        }
    }

    private fun setupInputBar() {
        binding.btnSendOrStop.isEnabled = false

        binding.etAssistantInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val state = viewModel.uiState.value
                binding.btnSendOrStop.isEnabled =
                    state.isLoading || !s.isNullOrBlank() || state.pendingImages.isNotEmpty()
            }
        })

        binding.etAssistantInput.setOnEditorActionListener { _, actionId, _ ->
            val state = viewModel.uiState.value
            val hasContent = !binding.etAssistantInput.text.isNullOrBlank() || state.pendingImages.isNotEmpty()
            if (actionId == EditorInfo.IME_ACTION_SEND && !state.isLoading && hasContent) {
                submitCurrentInput()
                true
            } else {
                false
            }
        }

        binding.btnAssistantTools.setOnClickListener {
            showSheetIfNotOpen("assistant_tools_sheet") { AssistantToolsBottomSheet() }
        }
        binding.btnAttachImage.setOnClickListener {
            val state = viewModel.uiState.value
            if (!state.isLoading &&
                !state.isProcessingImages &&
                state.pendingImages.size < MAX_IMAGES_PER_MESSAGE &&
                state.imageRemainingToday != 0
            ) {
                runCatching {
                    pickImagesLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }.onFailure { e ->
                    Timber.tag(TAG).w(e, "Failed to launch assistant image picker")
                    HisnFeedback.show(
                        binding.layoutAssistantRoot,
                        R.string.assistant_error_generic,
                        HisnFeedback.Severity.WARNING
                    )
                }
            }
        }
        binding.chipComposerMode.setOnClickListener {
            showSheetIfNotOpen("assistant_tools_sheet") { AssistantToolsBottomSheet() }
        }
        binding.chipComposerContextMode.setOnCloseIconClickListener {
            viewModel.setMode(AssistantMode.CHAT)
        }

        binding.btnSendOrStop.setOnClickListener {
            if (viewModel.uiState.value.isLoading) {
                if (SystemClock.elapsedRealtime() - lastSendClickElapsedMs >= SEND_STOP_DEBOUNCE_MS) {
                    viewModel.stopGenerating()
                }
            } else {
                submitCurrentInput()
            }
        }
    }

    private fun submitCurrentInput() {
        val state = viewModel.uiState.value
        val text = binding.etAssistantInput.text?.toString().orEmpty().trim()
        if ((text.isEmpty() && state.pendingImages.isEmpty()) || state.isLoading) return
        lastSendClickElapsedMs = SystemClock.elapsedRealtime()
        binding.etAssistantInput.setText("")
        viewModel.sendMessage(text)
    }

    private fun setupKeyboardInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            currentImeBottomPx = windowInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            applyAssistantBottomPadding()
            windowInsets
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                mainViewModel.bottomNavClearancePx.collect { clearancePx ->
                    currentNavClearancePx = clearancePx
                    applyAssistantBottomPadding()
                }
            }
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun applyAssistantBottomPadding() {
        val root = _binding?.root ?: return
        // When keyboard is open, composer sits flush above IME (never dipping below dock clearance
        // on close so there is no snap-jump); when closed, it rests cleanly above the floating dock.
        val bottomPadding = if (currentImeBottomPx > 0) {
            if (currentNavClearancePx > 0) maxOf(currentImeBottomPx, currentNavClearancePx) else currentImeBottomPx
        } else {
            currentNavClearancePx
        }
        if (root.paddingBottom != bottomPadding) {
            root.setPadding(root.paddingLeft, root.paddingTop, root.paddingRight, bottomPadding)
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

        val lowQuotaRes = lowQuotaMessageResId(state.remainingToday)
        if (lowQuotaRes != null) {
            binding.tvQuotaLowNotice.visibility = View.VISIBLE
            binding.tvQuotaLowNotice.text = getString(lowQuotaRes)
        } else {
            binding.tvQuotaLowNotice.visibility = View.GONE
        }

        val err = state.errorBanner
        if (err.isNullOrBlank()) {
            binding.cardErrorBanner.visibility = View.GONE
        } else {
            binding.cardErrorBanner.visibility = View.VISIBLE
            binding.tvErrorBanner.text = err
        }

        // Draft recovery on transient errors (images are merged directly into pendingImages by the reducer)
        val draft = state.restoredDraftText
        if (!draft.isNullOrBlank()) {
            if (binding.etAssistantInput.text.isNullOrBlank()) {
                binding.etAssistantInput.setText(draft)
                binding.etAssistantInput.setSelection(draft.length)
            }
            viewModel.consumeRestoredDraft()
        }

        // Attach button state & pending image previews
        val canAttach = !state.isLoading &&
            !state.isProcessingImages &&
            state.pendingImages.size < MAX_IMAGES_PER_MESSAGE &&
            state.imageRemainingToday != 0
        binding.btnAttachImage.isEnabled = canAttach
        binding.btnAttachImage.alpha = if (canAttach) 1f else 0.4f
        renderPendingImagesRail(state.pendingImages, state.isProcessingImages)

        // Send / Stop toggle
        val hasInput = !binding.etAssistantInput.text.isNullOrBlank() || state.pendingImages.isNotEmpty()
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
        val sessionChanged = lastRenderedSessionId != null && state.sessionId != lastRenderedSessionId
        if (sessionChanged) {
            chatAdapter.clearThumbnailCache()
        }
        if (state.messages.isEmpty() && !state.isLoading) {
            lastRenderedSessionId = state.sessionId
            lastRenderedTailId = null
            chatAdapter.clearThumbnailCache()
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
                        AssistantMessageEntity.ROLE_USER -> add(
                            AssistantChatItem.UserMessage(
                                entity = msg,
                                thumbnails = viewModel.getMessageThumbnails(state.sessionId, msg.id)
                            )
                        )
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

    private fun renderPendingImagesRail(
        pendingImages: List<AssistantImageAttachment>,
        isProcessingImages: Boolean
    ) {
        val currentIds = pendingImages.map { it.id }
        if (currentIds == lastRenderedPendingImageIds && isProcessingImages == lastRenderedProcessingImages) {
            return
        }
        lastRenderedPendingImageIds = currentIds
        lastRenderedProcessingImages = isProcessingImages

        val rail = binding.layoutPendingImagesRail
        rail.removeAllViews()
        if (pendingImages.isEmpty() && !isProcessingImages) {
            rail.visibility = View.GONE
            pendingPreviewCache.evictAll()
            return
        }

        rail.visibility = View.VISIBLE
        val context = requireContext()
        val density = context.resources.displayMetrics.density
        val thumbSizePx = (64 * density).toInt()
        val gapPx = (8 * density).toInt()
        val radiusPx = 12 * density
        val removeTargetPx = (48 * density).toInt()
        val removeCirclePx = (20 * density).toInt()
        val removeBadgeMarginPx = (4 * density).toInt()
        val removeIconPx = (12 * density).toInt()
        val placeholderBg = MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorSurfaceContainerHighest,
            0
        )
        val badgeBgColor = ColorUtils.setAlphaComponent(
            MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurfaceInverse, 0),
            190
        )
        val badgeIconColor = MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorOnSurfaceInverse,
            0
        )

        pendingImages.forEach { attachment ->
            val card = MaterialCardView(context).apply {
                layoutParams = LinearLayout.LayoutParams(thumbSizePx, thumbSizePx).apply {
                    marginEnd = gapPx
                }
                radius = radiusPx
                strokeWidth = 0
                cardElevation = 0f
                setCardBackgroundColor(placeholderBg)
            }

            val container = FrameLayout(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }

            val imageView = ImageView(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = getString(R.string.assistant_attached_image_desc)
                val bitmap = getOrDecodePendingPreview(attachment)
                if (bitmap != null) {
                    setImageBitmap(bitmap)
                }
            }
            container.addView(imageView)

            val removeButton = FrameLayout(context).apply {
                layoutParams = FrameLayout.LayoutParams(removeTargetPx, removeTargetPx, Gravity.TOP or Gravity.END)
                isClickable = true
                isFocusable = true
                contentDescription = getString(R.string.assistant_remove_image_desc)
                setOnClickListener { viewModel.removePendingImage(attachment.id) }
            }
            val circleBadge = FrameLayout(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    removeCirclePx,
                    removeCirclePx,
                    Gravity.TOP or Gravity.END
                ).apply {
                    topMargin = removeBadgeMarginPx
                    marginEnd = removeBadgeMarginPx
                }
                background = ContextCompat.getDrawable(context, R.drawable.bg_circle_soft)?.mutate()?.apply {
                    setTint(badgeBgColor)
                }
            }
            val closeIcon = ImageView(context).apply {
                layoutParams = FrameLayout.LayoutParams(removeIconPx, removeIconPx, Gravity.CENTER)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setImageResource(R.drawable.ic_close)
                setColorFilter(badgeIconColor)
            }
            circleBadge.addView(closeIcon)
            removeButton.addView(circleBadge)
            container.addView(removeButton)

            card.addView(container)
            rail.addView(card)
        }

        if (isProcessingImages) {
            val spinnerSizePx = (24 * density).toInt()
            val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
                layoutParams = LinearLayout.LayoutParams(spinnerSizePx, spinnerSizePx).apply {
                    marginStart = (4 * density).toInt()
                }
                isIndeterminate = true
                contentDescription = getString(R.string.assistant_image_processing_desc)
            }
            rail.addView(progressBar)
        }
    }

    private fun getOrDecodePendingPreview(attachment: AssistantImageAttachment): Bitmap? {
        if (attachment.previewBytes.isEmpty()) return null
        pendingPreviewCache.get(attachment.id)?.let { return it }
        val bitmap = decodeSampledBitmap(attachment.previewBytes, THUMBNAIL_MAX_DIMENSION_PX, TAG) ?: return null
        pendingPreviewCache.put(attachment.id, bitmap)
        return bitmap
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
        pendingPreviewCache.evictAll()
        lastRenderedPendingImageIds = emptyList()
        lastRenderedProcessingImages = false
        lastRenderedSessionId = null
        lastRenderedTailId = null
        currentImeBottomPx = 0
        currentNavClearancePx = 0
        super.onDestroyView()
        _binding = null
    }
}
