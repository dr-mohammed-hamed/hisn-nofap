package com.drmohammed.antiporn.assistant.ui

import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity

sealed interface AssistantChatItem {
    val stableId: String

    data class UserMessage(
        val entity: AssistantMessageEntity,
        val thumbnails: List<ByteArray> = emptyList()
    ) : AssistantChatItem {
        override val stableId: String = "user_${entity.id}_${entity.createdAtMs}"

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is UserMessage) return false
            if (entity != other.entity) return false
            if (thumbnails.size != other.thumbnails.size) return false
            for (i in thumbnails.indices) {
                if (!thumbnails[i].contentEquals(other.thumbnails[i])) return false
            }
            return true
        }

        override fun hashCode(): Int {
            var result = entity.hashCode()
            for (bytes in thumbnails) {
                result = 31 * result + bytes.contentHashCode()
            }
            return result
        }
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
