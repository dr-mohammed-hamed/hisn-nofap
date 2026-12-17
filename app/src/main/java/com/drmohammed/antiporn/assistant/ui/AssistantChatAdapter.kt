package com.drmohammed.antiporn.assistant.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.assistant.domain.AiActionRegistry
import com.drmohammed.antiporn.assistant.domain.SafeAiAction
import com.drmohammed.antiporn.databinding.ItemChatAssistantBinding
import com.drmohammed.antiporn.databinding.ItemChatSystemCardBinding
import com.drmohammed.antiporn.databinding.ItemChatThinkingBinding
import com.drmohammed.antiporn.databinding.ItemChatUserBinding
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors

interface AssistantMessageCallbacks {
    fun onActionClick(action: SafeAiAction)
    fun onCopyMessage(content: String)
    fun onRegenerateLastMessage()
    fun onSaveToMemory(content: String)
}

class AssistantChatAdapter(
    private val callbacks: AssistantMessageCallbacks
) : ListAdapter<AssistantChatItem, RecyclerView.ViewHolder>(DIFF_CALLBACK) {

    companion object {
        private const val VIEW_TYPE_USER = 1
        private const val VIEW_TYPE_ASSISTANT = 2
        private const val VIEW_TYPE_SYSTEM_CARD = 3
        private const val VIEW_TYPE_THINKING = 4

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
            is AssistantChatItem.UserMessage -> (holder as UserMessageViewHolder).bind(item.entity)
            is AssistantChatItem.AssistantMessage -> (holder as AssistantMessageViewHolder).bind(item, callbacks)
            is AssistantChatItem.SystemCard -> (holder as SystemCardViewHolder).bind(item.entity, callbacks)
            is AssistantChatItem.ThinkingIndicator -> (holder as ThinkingViewHolder).bind(item.statusText)
        }
    }

    private class UserMessageViewHolder(
        private val binding: ItemChatUserBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: AssistantMessageEntity) {
            binding.tvUserMessage.autoLinkMask = 0
            binding.tvUserMessage.linksClickable = false
            binding.tvUserMessage.text = item.content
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
    val actions = AiActionRegistry.fromJsonArray(actionTagsJson)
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
    actions.forEach { action ->
        val chip = Chip(context).apply {
            text = labelForAction(context, action)
            isClickable = true
            isCheckable = false
            if (chipBg != 0) {
                chipBackgroundColor = ColorStateList.valueOf(chipBg)
            }
            setOnClickListener { callbacks.onActionClick(action) }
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
    }
    return context.getString(resId)
}
