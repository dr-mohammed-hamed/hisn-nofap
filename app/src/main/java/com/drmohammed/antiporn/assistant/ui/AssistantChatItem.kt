package com.drmohammed.antiporn.assistant.ui

import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity

sealed interface AssistantChatItem {
    val stableId: String

    data class UserMessage(val entity: AssistantMessageEntity) : AssistantChatItem {
        override val stableId: String = "user_${entity.id}_${entity.createdAtMs}"
    }

    data class AssistantMessage(
        val entity: AssistantMessageEntity,
        val isLatestAssistantMessage: Boolean
    ) : AssistantChatItem {
        override val stableId: String = "asst_${entity.id}_${entity.createdAtMs}"
    }

    data class SystemCard(val entity: AssistantMessageEntity) : AssistantChatItem {
        override val stableId: String = "sys_${entity.id}_${entity.createdAtMs}"
    }

    data class ThinkingIndicator(val statusText: String) : AssistantChatItem {
        override val stableId: String = "thinking_active"
    }
}
