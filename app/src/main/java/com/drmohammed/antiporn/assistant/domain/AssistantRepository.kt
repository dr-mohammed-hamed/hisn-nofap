package com.drmohammed.antiporn.assistant.domain

import android.content.Context
import com.drmohammed.antiporn.assistant.data.local.AssistantDao
import com.drmohammed.antiporn.assistant.data.local.AssistantMemoryNoteEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantSessionEntity
import com.drmohammed.antiporn.assistant.data.remote.AssistantApiClient
import com.drmohammed.antiporn.assistant.data.remote.AssistantApiResult
import com.drmohammed.antiporn.assistant.data.remote.SuggestedMemoryNote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    data class ServicePaused(val message: String, val failedUserText: String = "") : SendMessageOutcome()
    data class RateLimited(val retryAfterSeconds: Int?, val message: String, val failedUserText: String = "") : SendMessageOutcome()
    data class Error(val statusCode: Int, val message: String, val failedUserText: String = "") : SendMessageOutcome()
}

/**
 * Coordinates [LocalSafetyGuard], [DeviceContextCollector], [ContextWindowAssembler],
 * [AssistantApiClient], and [AssistantDao].
 *
 * Incognito sessions (`isIncognito == true`) bypass Room persistence completely and live
 * strictly in an in-memory [MutableStateFlow] map for the lifetime of the session.
 */
class AssistantRepository(
    context: Context,
    private val dao: AssistantDao,
    private val apiClient: AssistantApiClient
) {
    private val appContext: Context = context.applicationContext

    companion object {
        private val ALLOWED_MEMORY_CATEGORIES = setOf(
            AssistantMemoryNoteEntity.CATEGORY_TRIGGER,
            AssistantMemoryNoteEntity.CATEGORY_HABIT,
            AssistantMemoryNoteEntity.CATEGORY_PREFERENCE,
            AssistantMemoryNoteEntity.CATEGORY_DEVICE_NOTE
        )
    }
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
            dao.deleteSessionWithMessages(sessionId)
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
        mode: String = "chat",
        preferences: AssistantResponsePreferences = AssistantResponsePreferences()
    ): SendMessageOutcome = withContext(Dispatchers.IO) {
        val trimmedInput = userText.trim()
        if (trimmedInput.isEmpty()) {
            return@withContext SendMessageOutcome.Error(400, "Empty message")
        }
        val now = System.currentTimeMillis()

        val createdNewSession = ensureSessionExists(sessionId, trimmedInput, isIncognito, now)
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

        try {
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
            val apiResult = apiClient.sendChat(
                sessionId = sessionId,
                userMessage = trimmedInput,
                mode = mode,
                contextWindow = window,
                deviceContext = deviceContext,
                preferences = preferences
            )
            currentCoroutineContext().ensureActive()

            when (apiResult) {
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
                    rollbackUserMessage(userMsg.id, sessionId, isIncognito, createdNewSession)
                    SendMessageOutcome.ServicePaused(apiResult.message, trimmedInput)
                }
                is AssistantApiResult.RateLimited -> {
                    rollbackUserMessage(userMsg.id, sessionId, isIncognito, createdNewSession)
                    SendMessageOutcome.RateLimited(apiResult.retryAfterSeconds, apiResult.message, trimmedInput)
                }
                is AssistantApiResult.Unauthorized -> {
                    rollbackUserMessage(userMsg.id, sessionId, isIncognito, createdNewSession)
                    SendMessageOutcome.Error(401, apiResult.message, trimmedInput)
                }
                is AssistantApiResult.Error -> {
                    rollbackUserMessage(userMsg.id, sessionId, isIncognito, createdNewSession)
                    SendMessageOutcome.Error(apiResult.statusCode, apiResult.message, trimmedInput)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { rollbackUserMessage(userMsg.id, sessionId, isIncognito, createdNewSession) }
            throw e
        }
    }

    suspend fun renameSession(sessionId: String, newTitle: String) {
        val cleanTitle = newTitle.trim().take(60)
        if (cleanTitle.isEmpty()) return
        dao.updateSessionTitleAndTimestamp(sessionId, cleanTitle, System.currentTimeMillis())
    }

    suspend fun deleteMessageById(messageId: Long, sessionId: String, isIncognito: Boolean) {
        deleteMessage(messageId, sessionId, isIncognito)
    }

    private suspend fun deleteMessage(messageId: Long, sessionId: String, isIncognito: Boolean) {
        if (isIncognito) {
            incognitoMessages[sessionId]?.update { list -> list.filterNot { it.id == messageId } }
        } else if (messageId > 0L) {
            dao.deleteMessageById(messageId)
        }
    }

    private suspend fun rollbackUserMessage(
        messageId: Long,
        sessionId: String,
        isIncognito: Boolean,
        createdNewSession: Boolean
    ) {
        deleteMessage(messageId, sessionId, isIncognito)
        if (createdNewSession && !isIncognito && dao.countMessagesInSession(sessionId) == 0) {
            dao.deleteSessionById(sessionId)
        }
    }

    private suspend fun ensureSessionExists(
        sessionId: String,
        firstMessage: String,
        isIncognito: Boolean,
        nowMs: Long
    ): Boolean {
        val defaultTitle = firstMessage.take(40).ifBlank { "Hisn AI" }
        if (isIncognito) {
            val prev = incognitoSessions.putIfAbsent(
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
            return prev == null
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
                return true
            } else if (dao.countMessagesInSession(sessionId) == 0) {
                dao.updateSessionTitleAndTimestamp(sessionId, defaultTitle, nowMs)
            }
            return false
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
            dao.updateSessionTimestamp(sessionId, message.createdAtMs)
            message.copy(id = rowId)
        }
    }

    private suspend fun persistSuggestedNotes(notes: List<SuggestedMemoryNote>) {
        if (notes.isEmpty()) return
        val existing = dao.getAllMemoryNotes().map { it.content.lowercase() }.toMutableSet()
        val now = System.currentTimeMillis()
        notes.take(3).forEach { note ->
            val trimmedContent = note.content.trim()
            val normalizedKey = trimmedContent.lowercase()
            if (trimmedContent.isNotEmpty() && existing.add(normalizedKey)) {
                val safeCategory = note.category.trim().uppercase()
                    .takeIf { it in ALLOWED_MEMORY_CATEGORIES }
                    ?: AssistantMemoryNoteEntity.CATEGORY_PREFERENCE
                dao.upsertMemoryNote(
                    AssistantMemoryNoteEntity(
                        category = safeCategory,
                        content = trimmedContent,
                        isUserEditable = true,
                        createdAtMs = now,
                        updatedAtMs = now
                    )
                )
            }
        }
    }
}
