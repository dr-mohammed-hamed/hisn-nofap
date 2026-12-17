package com.drmohammed.antiporn.assistant.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * Room DAO for Hisn AI Assistant sessions, messages, and long-term memory notes.
 */
@Dao
interface AssistantDao {

    @Query("SELECT * FROM assistant_sessions ORDER BY updated_at_ms DESC")
    fun observeAllSessions(): Flow<List<AssistantSessionEntity>>

    @Query("SELECT * FROM assistant_sessions WHERE id = :sessionId LIMIT 1")
    fun observeSession(sessionId: String): Flow<AssistantSessionEntity?>

    @Query("SELECT * FROM assistant_sessions WHERE id = :sessionId LIMIT 1")
    suspend fun getSessionById(sessionId: String): AssistantSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: AssistantSessionEntity)

    @Query("UPDATE assistant_sessions SET title = :title, updated_at_ms = :updatedAtMs WHERE id = :sessionId")
    suspend fun updateSessionTitleAndTimestamp(sessionId: String, title: String, updatedAtMs: Long)

    @Query("UPDATE assistant_sessions SET updated_at_ms = :updatedAtMs WHERE id = :sessionId")
    suspend fun updateSessionTimestamp(sessionId: String, updatedAtMs: Long)

    @Query("SELECT COUNT(*) FROM assistant_messages WHERE session_id = :sessionId")
    suspend fun countMessagesInSession(sessionId: String): Int

    @Query("UPDATE assistant_sessions SET rolling_summary = :summary, updated_at_ms = :updatedAtMs WHERE id = :sessionId")
    suspend fun updateRollingSummary(sessionId: String, summary: String, updatedAtMs: Long)

    @Query("DELETE FROM assistant_sessions WHERE id = :sessionId")
    suspend fun deleteSessionById(sessionId: String)

    @Transaction
    suspend fun deleteSessionWithMessages(sessionId: String) {
        clearSessionMessages(sessionId)
        deleteSessionById(sessionId)
    }

    @Query(
        "SELECT * FROM assistant_messages WHERE session_id = :sessionId AND is_compacted = 0 ORDER BY created_at_ms ASC, id ASC"
    )
    fun observeActiveMessages(sessionId: String): Flow<List<AssistantMessageEntity>>

    @Query("SELECT * FROM assistant_messages WHERE session_id = :sessionId ORDER BY created_at_ms ASC, id ASC")
    fun observeAllMessages(sessionId: String): Flow<List<AssistantMessageEntity>>

    @Query(
        "SELECT * FROM (SELECT * FROM assistant_messages WHERE session_id = :sessionId AND is_compacted = 0 ORDER BY created_at_ms DESC, id DESC LIMIT :limit) ORDER BY created_at_ms ASC, id ASC"
    )
    suspend fun getRecentActiveMessages(sessionId: String, limit: Int = 12): List<AssistantMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: AssistantMessageEntity): Long

    @Query("UPDATE assistant_messages SET is_compacted = 1 WHERE session_id = :sessionId AND id <= :beforeOrAtId")
    suspend fun softCompactMessages(sessionId: String, beforeOrAtId: Long)

    @Query("DELETE FROM assistant_messages WHERE session_id = :sessionId")
    suspend fun clearSessionMessages(sessionId: String)

    @Query("DELETE FROM assistant_messages WHERE id = :messageId")
    suspend fun deleteMessageById(messageId: Long)

    @Query("SELECT * FROM assistant_memory_notes ORDER BY updated_at_ms DESC")
    fun observeMemoryNotes(): Flow<List<AssistantMemoryNoteEntity>>

    @Query("SELECT * FROM assistant_memory_notes ORDER BY updated_at_ms DESC")
    suspend fun getAllMemoryNotes(): List<AssistantMemoryNoteEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemoryNote(note: AssistantMemoryNoteEntity): Long

    @Query("DELETE FROM assistant_memory_notes WHERE id = :noteId")
    suspend fun deleteMemoryNote(noteId: Long)

    @Query("DELETE FROM assistant_sessions")
    suspend fun deleteAllSessions()

    @Query("DELETE FROM assistant_messages")
    suspend fun deleteAllMessages()

    @Query("DELETE FROM assistant_memory_notes")
    suspend fun deleteAllMemoryNotes()

    @Transaction
    suspend fun deleteAllAssistantData() {
        deleteAllMessages()
        deleteAllSessions()
        deleteAllMemoryNotes()
    }
}
