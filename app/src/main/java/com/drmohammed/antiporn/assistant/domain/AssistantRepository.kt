package com.drmohammed.antiporn.assistant.domain

import android.content.Context
import com.drmohammed.antiporn.assistant.data.local.AssistantDao
import com.drmohammed.antiporn.assistant.data.local.AssistantMemoryNoteEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantSessionEntity
import com.drmohammed.antiporn.assistant.data.remote.AssistantApiClient
import com.drmohammed.antiporn.assistant.data.remote.AssistantApiResult
import com.drmohammed.antiporn.assistant.data.remote.SuggestedMemoryNote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

sealed class SendMessageOutcome {
    data class Success(
        val assistantMessage: AssistantMessageEntity,
        val actions: List<ParsedAction>,
        val remainingToday: Int? = null
    ) : SendMessageOutcome()

    data class CrisisOverride(
        val assistantMessage: AssistantMessageEntity
    ) : SendMessageOutcome()

    data class OfflineFallback(
        val assistantMessage: AssistantMessageEntity,
        val actions: List<ParsedAction>
    ) : SendMessageOutcome()

    data class ServicePaused(val message: String) : SendMessageOutcome()
    data class RateLimited(val retryAfterSeconds: Int?, val message: String) : SendMessageOutcome()
    data class Error(val statusCode: Int, val message: String) : SendMessageOutcome()
}

/**
 * Coordinates [LocalSafetyGuard], [DeviceContextCollector], [ContextWindowAssembler],
 * [AssistantApiClient], and [AssistantDao].
 *
 * Incognito sessions (`isIncognito == true`) bypass Room persistence completely and live
 * strictly in an in-memory [MutableStateFlow] map for the lifetime of the session.
 */
class AssistantRepository(
    private val appContext: Context,
    private val dao: AssistantDao,
    private val apiClient: AssistantApiClient
) {
    private val incognitoMessages = ConcurrentHashMap<String, MutableStateFlow<List<AssistantMessageEntity>>>()
    private val incognitoSessions = ConcurrentHashMap<String, AssistantSessionEntity>()
    private var incognitoSeqId = 1L

    fun observeAllSessions(): Flow<List<AssistantSessionEntity>> = dao.observeAllSessions()

    fun observeMemoryNotes(): Flow<List<AssistantMemoryNoteEntity>> = dao.observeMemoryNotes()

    fun observeActiveMessages(sessionId: String, isIncognito: Boolean): Flow<List<AssistantMessageEntity>> {
        return if (isIncognito) {
            incognitoMessages.getOrPut(sessionId) { MutableStateFlow(emptyList()) }.asStateFlow()
        } else {
            dao.observeActiveMessages(sessionId)
        }
    }

    suspend fun createSession(title: String, isIncognito: Boolean): AssistantSessionEntity {
        val now = System.currentTimeMillis()
        val session = AssistantSessionEntity(
            id = UUID.randomUUID().toString(),
            title = title,
            rollingSummary = "",
            isIncognito = isIncognito,
            createdAtMs = now,
            updatedAtMs = now
        )
        if (isIncognito) {
            incognitoSessions[session.id] = session
            incognitoMessages.putIfAbsent(session.id, MutableStateFlow(emptyList()))
        } else {
            dao.upsertSession(session)
        }
        return session
    }

    suspend fun upsertMemoryNote(
        category: String,
        content: String,
        id: Long = 0L,
        isUserEditable: Boolean = true
    ): Long {
        val now = System.currentTimeMillis()
        return dao.upsertMemoryNote(
            AssistantMemoryNoteEntity(
                id = id,
                category = category,
                content = content.trim(),
                isUserEditable = isUserEditable,
                createdAtMs = now,
                updatedAtMs = now
            )
        )
    }

    suspend fun deleteMemoryNote(noteId: Long) {
        dao.deleteMemoryNote(noteId)
    }

    suspend fun clearSessionMessages(sessionId: String, isIncognito: Boolean) {
        if (isIncognito) {
            incognitoMessages[sessionId]?.value = emptyList()
        } else {
            dao.clearSessionMessages(sessionId)
        }
    }

    suspend fun deleteSession(sessionId: String, isIncognito: Boolean) {
        if (isIncognito) {
            incognitoMessages.remove(sessionId)
            incognitoSessions.remove(sessionId)
        } else {
            dao.clearSessionMessages(sessionId)
            dao.deleteSessionById(sessionId)
        }
    }

    suspend fun deleteAllAssistantData() {
        incognitoMessages.clear()
        incognitoSessions.clear()
        dao.deleteAllAssistantData()
    }

    suspend fun sendMessage(
        sessionId: String,
        userText: String,
        isArabic: Boolean,
        isIncognito: Boolean = false,
        mode: String = "chat"
    ): SendMessageOutcome = withContext(Dispatchers.IO) {
        val trimmedInput = userText.trim()
        val now = System.currentTimeMillis()

        ensureSessionExists(sessionId, trimmedInput, isIncognito, now)
        val userMsg = appendMessage(
            sessionId = sessionId,
            isIncognito = isIncognito,
            message = AssistantMessageEntity(
                sessionId = sessionId,
                role = AssistantMessageEntity.ROLE_USER,
                content = trimmedInput,
                createdAtMs = now
            )
        )

        // 1. Deterministic on-device safety guard BEFORE any network call.
        when (val guardResult = LocalSafetyGuard.evaluate(trimmedInput, isArabic)) {
            is LocalSafetyGuard.SafetyPrecheckResult.CrisisOverride -> {
                val crisisMsg = appendMessage(
                    sessionId = sessionId,
                    isIncognito = isIncognito,
                    message = AssistantMessageEntity(
                        sessionId = sessionId,
                        role = AssistantMessageEntity.ROLE_ASSISTANT,
                        content = guardResult.displayMessage,
                        actionTagsJson = "[]",
                        createdAtMs = System.currentTimeMillis()
                    )
                )
                return@withContext SendMessageOutcome.CrisisOverride(crisisMsg)
            }
            LocalSafetyGuard.SafetyPrecheckResult.Allow -> Unit
        }

        // 2. Collect strict allowlist-only device diagnostics & bounded context window.
        val deviceContext = DeviceContextCollector.collect(appContext)
        val rollingSummary = if (isIncognito) "" else dao.getSessionById(sessionId)?.rollingSummary.orEmpty()
        val memoryNotes = if (isIncognito) emptyList() else dao.getAllMemoryNotes()
        val recentHistory = if (isIncognito) {
            incognitoMessages[sessionId]?.value.orEmpty()
        } else {
            dao.getRecentActiveMessages(sessionId, ContextWindowAssembler.MAX_RECENT_MESSAGES)
        }.let { history ->
            // Exclude the just-inserted current user turn so apiClient.sendChat does not receive it in both history and userMessage.
            if (userMsg.id > 0L) {
                history.filter { it.id != userMsg.id }
            } else if (history.lastOrNull()?.id == userMsg.id) {
                history.dropLast(1)
            } else {
                history
            }
        }
        val window = ContextWindowAssembler.assemble(
            rollingSummary = rollingSummary,
            memoryNotes = memoryNotes,
            activeMessages = recentHistory
        )

        // 3. Call remote assistant API.
        when (
            val apiResult = apiClient.sendChat(
                sessionId = sessionId,
                userMessage = trimmedInput,
                mode = mode,
                contextWindow = window,
                deviceContext = deviceContext
            )
        ) {
            is AssistantApiResult.Success -> {
                val (cleanText, parsedActions) = AiActionRegistry.parseTags(apiResult.reply)
                val savedMsg = appendMessage(
                    sessionId = sessionId,
                    isIncognito = isIncognito,
                    message = AssistantMessageEntity(
                        sessionId = sessionId,
                        role = AssistantMessageEntity.ROLE_ASSISTANT,
                        content = cleanText,
                        actionTagsJson = AiActionRegistry.toJsonArray(parsedActions),
                        createdAtMs = System.currentTimeMillis()
                    )
                )

                if (!isIncognito) {
                    apiResult.updatedSummary?.let { summary ->
                        dao.updateRollingSummary(sessionId, summary, System.currentTimeMillis())
                    }
                    persistSuggestedNotes(apiResult.suggestedMemoryNotes)
                }
                SendMessageOutcome.Success(savedMsg, parsedActions, apiResult.remainingToday)
            }

            is AssistantApiResult.Offline,
            AssistantApiResult.NotConfigured -> {
                val isUrge = LocalSafetyGuard.isUrgeMessage(trimmedInput) || mode == "urge"
                val fallbackText = LocalSafetyGuard.buildOfflineFallbackResponse(isArabic, isUrge)
                val actions = if (isUrge) {
                    listOf(ParsedAction(SafeAiAction.OPEN_FORTRESS, "[[ACTION:OPEN_FORTRESS]]"))
                } else {
                    emptyList()
                }
                val savedMsg = appendMessage(
                    sessionId = sessionId,
                    isIncognito = isIncognito,
                    message = AssistantMessageEntity(
                        sessionId = sessionId,
                        role = AssistantMessageEntity.ROLE_ASSISTANT,
                        content = fallbackText,
                        actionTagsJson = AiActionRegistry.toJsonArray(actions),
                        createdAtMs = System.currentTimeMillis()
                    )
                )
                SendMessageOutcome.OfflineFallback(savedMsg, actions)
            }

            is AssistantApiResult.ServicePaused -> {
                deleteMessage(userMsg.id, sessionId, isIncognito)
                SendMessageOutcome.ServicePaused(apiResult.message)
            }
            is AssistantApiResult.RateLimited -> {
                deleteMessage(userMsg.id, sessionId, isIncognito)
                SendMessageOutcome.RateLimited(apiResult.retryAfterSeconds, apiResult.message)
            }
            is AssistantApiResult.Unauthorized -> {
                deleteMessage(userMsg.id, sessionId, isIncognito)
                SendMessageOutcome.Error(401, apiResult.message)
            }
            is AssistantApiResult.Error -> {
                deleteMessage(userMsg.id, sessionId, isIncognito)
                SendMessageOutcome.Error(apiResult.statusCode, apiResult.message)
            }
        }
    }

    private suspend fun deleteMessage(messageId: Long, sessionId: String, isIncognito: Boolean) {
        if (isIncognito) {
            incognitoMessages[sessionId]?.update { list -> list.filterNot { it.id == messageId } }
        } else if (messageId > 0L) {
            dao.deleteMessageById(messageId)
        }
    }

    private suspend fun ensureSessionExists(
        sessionId: String,
        firstMessage: String,
        isIncognito: Boolean,
        nowMs: Long
    ) {
        val defaultTitle = firstMessage.take(40).ifBlank { "Hisn AI" }
        if (isIncognito) {
            incognitoSessions.putIfAbsent(
                sessionId,
                AssistantSessionEntity(
                    id = sessionId,
                    title = defaultTitle,
                    isIncognito = true,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs
                )
            )
            incognitoMessages.putIfAbsent(sessionId, MutableStateFlow(emptyList()))
        } else {
            val existing = dao.getSessionById(sessionId)
            if (existing == null) {
                dao.upsertSession(
                    AssistantSessionEntity(
                        id = sessionId,
                        title = defaultTitle,
                        isIncognito = false,
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs
                    )
                )
            }
        }
    }

    private suspend fun appendMessage(
        sessionId: String,
        isIncognito: Boolean,
        message: AssistantMessageEntity
    ): AssistantMessageEntity {
        return if (isIncognito) {
            val assigned = message.copy(id = synchronized(this) { incognitoSeqId++ })
            val flow = incognitoMessages.getOrPut(sessionId) { MutableStateFlow(emptyList()) }
            flow.update { it + assigned }
            assigned
        } else {
            val rowId = dao.insertMessage(message)
            message.copy(id = rowId)
        }
    }

    private suspend fun persistSuggestedNotes(notes: List<SuggestedMemoryNote>) {
        if (notes.isEmpty()) return
        val existing = dao.getAllMemoryNotes().map { it.content.lowercase() }.toSet()
        val now = System.currentTimeMillis()
        notes.take(3).forEach { note ->
            if (!existing.contains(note.content.trim().lowercase())) {
                dao.upsertMemoryNote(
                    AssistantMemoryNoteEntity(
                        category = note.category,
                        content = note.content.trim(),
                        isUserEditable = true,
                        createdAtMs = now,
                        updatedAtMs = now
                    )
                )
            }
        }
    }
}
