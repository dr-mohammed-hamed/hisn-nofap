package com.drmohammed.antiporn.assistant.ui

import android.content.Context
import android.content.Intent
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
import com.drmohammed.antiporn.databinding.ItemChatUserBinding
import com.google.android.material.chip.Chip

class AssistantChatAdapter(
    private val onActionClick: (SafeAiAction) -> Unit
) : ListAdapter<AssistantMessageEntity, RecyclerView.ViewHolder>(DIFF_CALLBACK) {

    companion object {
        private const val VIEW_TYPE_USER = 1
        private const val VIEW_TYPE_ASSISTANT = 2

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<AssistantMessageEntity>() {
            override fun areItemsTheSame(
                oldItem: AssistantMessageEntity,
                newItem: AssistantMessageEntity
            ): Boolean = oldItem.id == newItem.id && oldItem.createdAtMs == newItem.createdAtMs

            override fun areContentsTheSame(
                oldItem: AssistantMessageEntity,
                newItem: AssistantMessageEntity
            ): Boolean = oldItem == newItem
        }
    }

    override fun getItemViewType(position: Int): Int {
        return if (getItem(position).role == AssistantMessageEntity.ROLE_USER) {
            VIEW_TYPE_USER
        } else {
            VIEW_TYPE_ASSISTANT
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_USER) {
            UserMessageViewHolder(ItemChatUserBinding.inflate(inflater, parent, false))
        } else {
            AssistantMessageViewHolder(ItemChatAssistantBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val item = getItem(position)
        when (holder) {
            is UserMessageViewHolder -> holder.bind(item)
            is AssistantMessageViewHolder -> holder.bind(item, onActionClick)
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

    private class AssistantMessageViewHolder(
        private val binding: ItemChatAssistantBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: AssistantMessageEntity, onActionClick: (SafeAiAction) -> Unit) {
            val context = binding.root.context
            binding.tvAssistantMessage.autoLinkMask = 0
            binding.tvAssistantMessage.linksClickable = false
            binding.tvAssistantMessage.text = AssistantTextFormatter.format(item.content)

            // Show 1-tap crisis dialer buttons when a crisis override message is displayed
            val isCrisis = item.content.contains("16328") ||
                item.content.contains("920033360") ||
                item.content.contains("988")
            binding.layoutCrisisDialer.visibility = if (isCrisis) View.VISIBLE else View.GONE
            if (isCrisis) {
                binding.btnDialEgypt.setOnClickListener { dialHelpline(context, "16328") }
                binding.btnDialKsa.setOnClickListener { dialHelpline(context, "920033360") }
                binding.btnDialUs.setOnClickListener { dialHelpline(context, "988") }
            }

            // Render whitelisted action chips
            val actions = AiActionRegistry.fromJsonArray(item.actionTagsJson)
            binding.chipGroupActions.removeAllViews()
            if (actions.isEmpty()) {
                binding.chipGroupActions.visibility = View.GONE
            } else {
                binding.chipGroupActions.visibility = View.VISIBLE
                actions.forEach { action ->
                    val chip = Chip(context).apply {
                        text = labelForAction(context, action)
                        isClickable = true
                        isCheckable = false
                        setOnClickListener { onActionClick(action) }
                    }
                    binding.chipGroupActions.addView(chip)
                }
            }
        }

        private fun dialHelpline(context: Context, number: String) {
            runCatching {
                val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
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
    }
}
