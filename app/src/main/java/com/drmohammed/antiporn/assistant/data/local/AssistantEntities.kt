package com.drmohammed.antiporn.assistant.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Represents a conversation session with the Hisn AI Assistant ("الخادم / AI").
 * Incognito sessions are kept in memory only and never persisted to this table.
 */
@Entity(tableName = "assistant_sessions")
data class AssistantSessionEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,

    @ColumnInfo(name = "title")
    val title: String,

    @ColumnInfo(name = "rolling_summary", defaultValue = "")
    val rollingSummary: String = "",

    @ColumnInfo(name = "is_incognito", defaultValue = "0")
    val isIncognito: Boolean = false,

    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,

    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long
)

/**
 * Represents a single message inside an [AssistantSessionEntity].
 * `role` is one of: 'user', 'assistant', or 'system_card'.
 */
@Entity(
    tableName = "assistant_messages",
    indices = [
        Index(value = ["session_id"], name = "idx_assistant_messages_session_id")
    ]
)
data class AssistantMessageEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,

    @ColumnInfo(name = "session_id")
    val sessionId: String,

    @ColumnInfo(name = "role")
    val role: String,

    @ColumnInfo(name = "content")
    val content: String,

    @ColumnInfo(name = "action_tags_json", defaultValue = "[]")
    val actionTagsJson: String = "[]",

    @ColumnInfo(name = "is_compacted", defaultValue = "0")
    val isCompacted: Boolean = false,

    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long
) {
    companion object {
        const val ROLE_USER = "user"
        const val ROLE_ASSISTANT = "assistant"
        const val ROLE_SYSTEM_CARD = "system_card"
    }
}

/**
 * Long-term structured memory notes for the assistant (Hermes/OpenClaw-inspired).
 * `category` is one of: 'TRIGGER', 'HABIT', 'PREFERENCE', 'DEVICE_NOTE'.
 */
@Entity(tableName = "assistant_memory_notes")
data class AssistantMemoryNoteEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,

    @ColumnInfo(name = "category")
    val category: String,

    @ColumnInfo(name = "content")
    val content: String,

    @ColumnInfo(name = "is_user_editable", defaultValue = "1")
    val isUserEditable: Boolean = true,

    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,

    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long
) {
    companion object {
        const val CATEGORY_TRIGGER = "TRIGGER"
        const val CATEGORY_HABIT = "HABIT"
        const val CATEGORY_PREFERENCE = "PREFERENCE"
        const val CATEGORY_DEVICE_NOTE = "DEVICE_NOTE"
    }
}
