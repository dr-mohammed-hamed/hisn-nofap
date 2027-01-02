package com.drmohammed.antiporn.assistant.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.assistant.data.remote.THUMBNAIL_MAX_DIMENSION_PX
import com.drmohammed.antiporn.assistant.domain.AiActionRegistry
import com.drmohammed.antiporn.assistant.domain.SafeAiAction
import com.drmohammed.antiporn.assistant.domain.decodeSampledBitmap
import com.drmohammed.antiporn.databinding.ItemChatAssistantBinding
import com.drmohammed.antiporn.databinding.ItemChatSystemCardBinding
import com.drmohammed.antiporn.databinding.ItemChatThinkingBinding
import com.drmohammed.antiporn.databinding.ItemChatUserBinding
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

interface AssistantMessageCallbacks {
    fun onActionClick(action: SafeAiAction, summary: String? = null)
    fun onCopyMessage(content: String)
    fun onRegenerateLastMessage()
    fun onSaveToMemory(content: String)
}

class AssistantChatAdapter(
    private val callbacks: AssistantMessageCallbacks
) : ListAdapter<AssistantChatItem, RecyclerView.ViewHolder>(DIFF_CALLBACK) {

    companion object {
        private const val TAG = "Hisn_AssistantAdapter"
        private const val VIEW_TYPE_USER = 1
        private const val VIEW_TYPE_ASSISTANT = 2
        private const val VIEW_TYPE_SYSTEM_CARD = 3
        private const val VIEW_TYPE_THINKING = 4
        private const val THUMBNAIL_CACHE_MAX_KB = 4 * 1024
        private const val THUMBNAIL_SIZE_DP = 104
        private const val THUMBNAIL_GAP_DP = 8
        private const val THUMBNAIL_CORNER_DP = 12
        private const val MESSAGE_TOP_PADDING_WITH_THUMB_DP = 2
        private const val MESSAGE_TOP_PADDING_DEFAULT_DP = 10
        private const val MESSAGE_HORIZONTAL_PADDING_DP = 14
        private const val MESSAGE_BOTTOM_PADDING_DP = 10

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<AssistantChatItem>() {
            override fun areItemsTheSame(
                oldItem: AssistantChatItem,
                newItem: AssistantChatItem
            ): Boolean = oldItem.stableId == newItem.stableId

            override fun areContentsTheSame(
                oldItem: AssistantChatItem,
                newItem: AssistantChatItem
            ): Boolean = oldItem == newItem
        }
    }

    private val thumbnailCache = object : LruCache<String, Bitmap>(THUMBNAIL_CACHE_MAX_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }
    private var decodeScope: CoroutineScope? = null

    fun clearThumbnailCache() {
        thumbnailCache.evictAll()
    }

    private fun ensureDecodeScope(): CoroutineScope {
        val current = decodeScope
        if (current != null && current.isActive) return current
        return CoroutineScope(SupervisorJob() + Dispatchers.Default).also {
            decodeScope = it
        }
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        ensureDecodeScope()
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        decodeScope?.cancel()
        decodeScope = null
        thumbnailCache.evictAll()
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        if (holder is UserMessageViewHolder) {
            holder.cancelPendingDecodes()
        }
    }

    private fun getCachedThumbnail(cacheKey: String): Bitmap? = thumbnailCache.get(cacheKey)

    private fun scheduleThumbnailDecode(
        cacheKey: String,
        bytes: ByteArray,
        onDecoded: (Bitmap?) -> Unit
    ): Job = ensureDecodeScope().launch {
        val bitmap = decodeSampledBitmap(bytes, THUMBNAIL_MAX_DIMENSION_PX, TAG)
        if (bitmap != null) {
            thumbnailCache.put(cacheKey, bitmap)
        }
        withContext(Dispatchers.Main.immediate) {
            onDecoded(bitmap)
        }
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is AssistantChatItem.UserMessage -> VIEW_TYPE_USER
        is AssistantChatItem.AssistantMessage -> VIEW_TYPE_ASSISTANT
        is AssistantChatItem.SystemCard -> VIEW_TYPE_SYSTEM_CARD
        is AssistantChatItem.ThinkingIndicator -> VIEW_TYPE_THINKING
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_USER -> UserMessageViewHolder(ItemChatUserBinding.inflate(inflater, parent, false))
            VIEW_TYPE_SYSTEM_CARD -> SystemCardViewHolder(ItemChatSystemCardBinding.inflate(inflater, parent, false))
            VIEW_TYPE_THINKING -> ThinkingViewHolder(ItemChatThinkingBinding.inflate(inflater, parent, false))
            else -> AssistantMessageViewHolder(ItemChatAssistantBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is AssistantChatItem.UserMessage -> (holder as UserMessageViewHolder).bind(
                item = item,
                getCachedThumbnail = ::getCachedThumbnail,
                scheduleDecode = ::scheduleThumbnailDecode
            )
            is AssistantChatItem.AssistantMessage -> (holder as AssistantMessageViewHolder).bind(item, callbacks)
            is AssistantChatItem.SystemCard -> (holder as SystemCardViewHolder).bind(item.entity, callbacks)
            is AssistantChatItem.ThinkingIndicator -> (holder as ThinkingViewHolder).bind(item.statusText)
        }
    }

    private class UserMessageViewHolder(
        private val binding: ItemChatUserBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        private val activeDecodeJobs = mutableListOf<Job>()

        fun cancelPendingDecodes() {
            activeDecodeJobs.forEach { it.cancel() }
            activeDecodeJobs.clear()
            for (i in 0 until binding.layoutUserThumbnails.childCount) {
                val card = binding.layoutUserThumbnails.getChildAt(i) as? ViewGroup ?: continue
                for (j in 0 until card.childCount) {
                    card.getChildAt(j)?.tag = null
                }
            }
        }

        fun bind(
            item: AssistantChatItem.UserMessage,
            getCachedThumbnail: (cacheKey: String) -> Bitmap?,
            scheduleDecode: (cacheKey: String, bytes: ByteArray, onDecoded: (Bitmap?) -> Unit) -> Job
        ) {
            cancelPendingDecodes()
            val context = binding.root.context
            val density = context.resources.displayMetrics.density
            val validThumbnails = item.thumbnails.mapIndexedNotNull { index, bytes ->
                if (bytes.isEmpty()) null else index to bytes
            }

            binding.layoutUserThumbnails.removeAllViews()
            val hasVisibleThumbnails = validThumbnails.isNotEmpty()
            if (hasVisibleThumbnails) {
                binding.layoutUserThumbnails.visibility = View.VISIBLE
                val sizePx = (THUMBNAIL_SIZE_DP * density).toInt()
                val gapPx = (THUMBNAIL_GAP_DP * density).toInt()
                val radiusPx = THUMBNAIL_CORNER_DP * density
                val placeholderBg = MaterialColors.getColor(
                    context,
                    com.google.android.material.R.attr.colorSurfaceContainerHighest,
                    0
                )
                validThumbnails.forEachIndexed { displayIndex, (index, bytes) ->
                    val cacheKey = "${item.entity.sessionId}:${item.entity.id}:$index"
                    val card = MaterialCardView(context).apply {
                        layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                            if (displayIndex > 0) marginStart = gapPx
                        }
                        radius = radiusPx
                        strokeWidth = 0
                        cardElevation = 0f
                        setCardBackgroundColor(placeholderBg)
                    }
                    val imageView = ImageView(context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        contentDescription = context.getString(R.string.assistant_attached_image_desc)
                        tag = cacheKey
                    }
                    val cached = getCachedThumbnail(cacheKey)
                    if (cached != null) {
                        imageView.setImageBitmap(cached)
                    } else {
                        activeDecodeJobs += scheduleDecode(cacheKey, bytes) { bitmap ->
                            if (imageView.tag == cacheKey && bitmap != null) {
                                imageView.setImageBitmap(bitmap)
                            }
                        }
                    }
                    card.addView(imageView)
                    binding.layoutUserThumbnails.addView(card)
                }
            } else {
                binding.layoutUserThumbnails.visibility = View.GONE
            }

            val hidePlaceholderText = hasVisibleThumbnails && isImageOnlyPlaceholder(item.entity.content)
            binding.tvUserMessage.visibility = if (hidePlaceholderText) View.GONE else View.VISIBLE
            if (!hidePlaceholderText) {
                val hPad = (MESSAGE_HORIZONTAL_PADDING_DP * density).toInt()
                val topPad = ((if (hasVisibleThumbnails) MESSAGE_TOP_PADDING_WITH_THUMB_DP else MESSAGE_TOP_PADDING_DEFAULT_DP) * density).toInt()
                val bottomPad = (MESSAGE_BOTTOM_PADDING_DP * density).toInt()
                binding.tvUserMessage.setPaddingRelative(hPad, topPad, hPad, bottomPad)
                binding.tvUserMessage.autoLinkMask = 0
                binding.tvUserMessage.linksClickable = false
                binding.tvUserMessage.text = item.entity.content
            }
        }
    }

    private class ThinkingViewHolder(
        private val binding: ItemChatThinkingBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(statusText: String) {
            binding.tvThinkingStatus.text = statusText
        }
    }

    private class SystemCardViewHolder(
        private val binding: ItemChatSystemCardBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(entity: AssistantMessageEntity, callbacks: AssistantMessageCallbacks) {
            val context = binding.root.context
            binding.tvSystemCardBody.autoLinkMask = 0
            binding.tvSystemCardBody.linksClickable = false
            binding.tvSystemCardBody.text = AssistantTextFormatter.format(entity.content, resolveCodeBgColor(context))
            bindActionChips(context, binding.chipGroupSystemActions, entity.actionTagsJson, callbacks)
        }
    }

    private class AssistantMessageViewHolder(
        private val binding: ItemChatAssistantBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: AssistantChatItem.AssistantMessage, callbacks: AssistantMessageCallbacks) {
            val entity = item.entity
            val context = binding.root.context
            binding.tvAssistantMessage.autoLinkMask = 0
            binding.tvAssistantMessage.linksClickable = false
            binding.tvAssistantMessage.text = AssistantTextFormatter.format(entity.content, resolveCodeBgColor(context))

            val isCrisis = entity.content.contains("16328") ||
                entity.content.contains("920033360") ||
                entity.content.contains("988")
            binding.layoutCrisisDialer.visibility = if (isCrisis) View.VISIBLE else View.GONE
            if (isCrisis) {
                binding.btnDialEgypt.setOnClickListener { dialHelpline(context, "16328") }
                binding.btnDialKsa.setOnClickListener { dialHelpline(context, "920033360") }
                binding.btnDialUs.setOnClickListener { dialHelpline(context, "988") }
            }

            bindActionChips(context, binding.chipGroupActions, entity.actionTagsJson, callbacks)

            binding.btnCopyMessage.setOnClickListener { callbacks.onCopyMessage(entity.content) }
            binding.btnSaveToMemory.setOnClickListener { callbacks.onSaveToMemory(entity.content) }
            binding.btnRegenerateMessage.visibility = if (item.isLatestAssistantMessage) View.VISIBLE else View.GONE
            binding.btnRegenerateMessage.setOnClickListener { callbacks.onRegenerateLastMessage() }
        }

        private fun dialHelpline(context: Context, number: String) {
            runCatching {
                val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }
    }
}

// Match both clean placeholders and legacy paperclip-prefixed Room rows (\uD83D\uDCCE).
private val IMAGE_ONLY_PLACEHOLDER_REGEX = Regex(
    """^(?:\uD83D\uDCCE\s+)?(?:صورة مرفقة|\d+\s+صور\s+مرفقة|Attached image|\d+\s+attached images)$"""
)

internal fun isImageOnlyPlaceholder(content: String): Boolean =
    IMAGE_ONLY_PLACEHOLDER_REGEX.matches(content.trim())

private fun resolveCodeBgColor(context: Context): Int = MaterialColors.getColor(
    context,
    com.google.android.material.R.attr.colorSurfaceContainerHigh,
    0x1F808080
)

private fun bindActionChips(
    context: Context,
    chipGroup: com.google.android.material.chip.ChipGroup,
    actionTagsJson: String,
    callbacks: AssistantMessageCallbacks
) {
    val actions = AiActionRegistry.fromJsonArrayWithDetails(actionTagsJson)
    chipGroup.removeAllViews()
    if (actions.isEmpty()) {
        chipGroup.visibility = View.GONE
        return
    }
    chipGroup.visibility = View.VISIBLE
    val chipBg = MaterialColors.getColor(
        context,
        com.google.android.material.R.attr.colorSecondaryContainer,
        0
    )
    actions.forEach { parsed ->
        val chip = Chip(context).apply {
            text = labelForAction(context, parsed.action)
            isClickable = true
            isCheckable = false
            if (chipBg != 0) {
                chipBackgroundColor = ColorStateList.valueOf(chipBg)
            }
            setOnClickListener { callbacks.onActionClick(parsed.action, parsed.summary) }
        }
        chipGroup.addView(chip)
    }
}

private fun labelForAction(context: Context, action: SafeAiAction): String {
    val resId = when (action) {
        SafeAiAction.OPEN_DO_WIZARD -> R.string.assistant_action_do_wizard
        SafeAiAction.OPEN_WEB_FILTER -> R.string.assistant_action_web_filter
        SafeAiAction.OPEN_CURFEW -> R.string.assistant_action_curfew
        SafeAiAction.OPEN_FORTRESS -> R.string.assistant_action_fortress
        SafeAiAction.OPEN_WAQFA -> R.string.assistant_action_waqfa
        SafeAiAction.OPEN_WORD_SHIELD -> R.string.assistant_action_word_shield
        SafeAiAction.OPEN_PAGE_SHIELD -> R.string.assistant_action_page_shield
        SafeAiAction.OPEN_OTHER_SETTINGS -> R.string.assistant_action_other_settings
        SafeAiAction.OPEN_APP_GUIDE -> R.string.assistant_action_app_guide
        SafeAiAction.OPEN_APP_MANAGER -> R.string.assistant_action_app_manager
        SafeAiAction.OPEN_ACCOUNTABILITY -> R.string.assistant_action_accountability
        SafeAiAction.OPEN_BANKING_APPS -> R.string.assistant_action_banking
        SafeAiAction.OPEN_VISION_AI -> R.string.assistant_action_vision_ai
        SafeAiAction.REPORT_BUG -> R.string.assistant_action_report_bug
        SafeAiAction.OPEN_HISN_PLUS -> R.string.assistant_action_hisn_plus
        SafeAiAction.OPEN_PLUS_STUDIO -> R.string.assistant_action_plus_studio
        SafeAiAction.OPEN_LOCK_VAULT -> R.string.assistant_action_lock_vault
        SafeAiAction.OPEN_HIDDEN_BROWSER -> R.string.assistant_action_hidden_browser
        SafeAiAction.OPEN_APP_GROUPS -> R.string.assistant_action_app_groups
        SafeAiAction.OPEN_SCREEN_TIME -> R.string.assistant_action_screen_time
        SafeAiAction.OPEN_NOTIFICATION_SETTINGS -> R.string.assistant_action_notification_settings
        SafeAiAction.OPEN_OTA_UPDATES -> R.string.assistant_action_ota_updates
        SafeAiAction.OPEN_DIAGNOSTIC_LOGS -> R.string.assistant_action_diagnostic_logs
        SafeAiAction.OPEN_APP_INFO_SETTINGS -> R.string.assistant_action_app_info_settings
        SafeAiAction.OPEN_TELEGRAM_COMMUNITY -> R.string.assistant_action_telegram_community
    }
    return context.getString(resId)
}
