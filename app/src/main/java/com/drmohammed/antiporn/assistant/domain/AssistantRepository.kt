package com.drmohammed.antiporn.assistant.domain

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.local.AssistantDao
import com.drmohammed.antiporn.assistant.data.local.AssistantMemoryNoteEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantSessionEntity
import com.drmohammed.antiporn.assistant.data.remote.AssistantApiClient
import com.drmohammed.antiporn.assistant.data.remote.AssistantApiResult
import com.drmohammed.antiporn.assistant.data.remote.AssistantImageAttachment
import com.drmohammed.antiporn.assistant.data.remote.MAX_IMAGES_PER_MESSAGE
import com.drmohammed.antiporn.assistant.data.remote.SuggestedMemoryNote
import com.drmohammed.antiporn.core.security.SensitiveTextFieldCipher
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

sealed class SendMessageOutcome {
    data class Success(
        val assistantMessage: AssistantMessageEntity,
        val actions: List<ParsedAction>,
        val remainingToday: Int? = null,
        val imageRemainingToday: Int? = null
    ) : SendMessageOutcome()

    data class CrisisOverride(
        val assistantMessage: AssistantMessageEntity
    ) : SendMessageOutcome()

    data class OfflineFallback(
        val assistantMessage: AssistantMessageEntity,
        val actions: List<ParsedAction>
    ) : SendMessageOutcome()

    data class ServicePaused(
        val message: String,
        val failedUserText: String = "",
        val failedImages: List<AssistantImageAttachment> = emptyList(),
        val errorCode: String = ""
    ) : SendMessageOutcome()

    data class RateLimited(
        val retryAfterSeconds: Int?,
        val message: String,
        val failedUserText: String = "",
        val failedImages: List<AssistantImageAttachment> = emptyList(),
        val errorCode: String = "",
        val remainingToday: Int? = null,
        val imageRemainingToday: Int? = null
    ) : SendMessageOutcome()

    data class Error(
        val statusCode: Int,
        val message: String,
        val failedUserText: String = "",
        val failedImages: List<AssistantImageAttachment> = emptyList(),
        val errorCode: String = ""
    ) : SendMessageOutcome()
}

internal fun buildImageOnlyPlaceholder(imageCount: Int, isArabic: Boolean): String {
    return if (isArabic) {
        if (imageCount <= 1) "صورة مرفقة" else "$imageCount صور مرفقة"
    } else {
        if (imageCount <= 1) "Attached image" else "$imageCount attached images"
    }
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
    private val apiClient: AssistantApiClient,
    private val selfControlLockStore: SelfControlLockStore? = null,
    private val plusEntitlementManager: PlusEntitlementManager? = null,
    private val plusAppearanceStore: PlusAppearanceStore? = null
) {
    private val appContext: Context = context.applicationContext

    companion object {
        private const val MAX_CACHED_THUMBNAIL_ENTRIES = 40
        private const val MAX_CACHED_ATTACHMENT_ENTRIES = 10
        private val ALLOWED_MEMORY_CATEGORIES = setOf(
            AssistantMemoryNoteEntity.CATEGORY_TRIGGER,
            AssistantMemoryNoteEntity.CATEGORY_HABIT,
            AssistantMemoryNoteEntity.CATEGORY_PREFERENCE,
            AssistantMemoryNoteEntity.CATEGORY_DEVICE_NOTE
        )
    }
    private val incognitoMessages = ConcurrentHashMap<String, MutableStateFlow<List<AssistantMessageEntity>>>()
    private val incognitoSessions = ConcurrentHashMap<String, AssistantSessionEntity>()
    private val thumbnailLock = Any()
    private val sessionThumbnails = object : LinkedHashMap<String, List<ByteArray>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<ByteArray>>?): Boolean {
            return size > MAX_CACHED_THUMBNAIL_ENTRIES
        }
    }
    private val recentMessageAttachments =
        object : LinkedHashMap<String, List<AssistantImageAttachment>>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, List<AssistantImageAttachment>>?
            ): Boolean {
                return size > MAX_CACHED_ATTACHMENT_ENTRIES
            }
        }
    private val _thumbnailVersion = MutableStateFlow(0L)
    val thumbnailVersion: StateFlow<Long> = _thumbnailVersion.asStateFlow()
    private var incognitoSeqId = 1L

    fun getMessageThumbnails(sessionId: String, messageId: Long): List<ByteArray> {
        if (messageId <= 0L) return emptyList()
        return synchronized(thumbnailLock) {
            sessionThumbnails[thumbnailKey(sessionId, messageId)]?.toList().orEmpty()
        }
    }

    fun getMessageAttachments(sessionId: String, messageId: Long): List<AssistantImageAttachment> {
        if (messageId <= 0L) return emptyList()
        return synchronized(thumbnailLock) {
            recentMessageAttachments[thumbnailKey(sessionId, messageId)]?.toList().orEmpty()
        }
    }

    fun observeAllSessions(): Flow<List<AssistantSessionEntity>> =
        dao.observeAllSessions().map { list -> list.map { it.decrypted() } }

    fun observeMemoryNotes(): Flow<List<AssistantMemoryNoteEntity>> =
        dao.observeMemoryNotes().map { list -> list.map { it.decrypted() } }

    fun observeActiveMessages(sessionId: String, isIncognito: Boolean): Flow<List<AssistantMessageEntity>> {
        return if (isIncognito) {
            incognitoMessages.getOrPut(sessionId) { MutableStateFlow(emptyList()) }.asStateFlow()
        } else {
            dao.observeActiveMessages(sessionId).map { list -> list.map { it.decrypted() } }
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
            dao.upsertSession(session.encrypted())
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
                content = encryptText(content.trim()),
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
        clearSessionThumbnails(sessionId)
        if (isIncognito) {
            incognitoMessages[sessionId]?.value = emptyList()
        } else {
            dao.clearSessionMessages(sessionId)
        }
    }

    suspend fun deleteSession(sessionId: String, isIncognito: Boolean) {
        clearSessionThumbnails(sessionId)
        if (isIncognito) {
            incognitoMessages.remove(sessionId)
            incognitoSessions.remove(sessionId)
        } else {
            dao.deleteSessionWithMessages(sessionId)
        }
    }

    suspend fun deleteAllAssistantData() {
        clearAllThumbnails()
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
        preferences: AssistantResponsePreferences = AssistantResponsePreferences(),
        images: List<AssistantImageAttachment> = emptyList()
    ): SendMessageOutcome = withContext(Dispatchers.IO) {
        val trimmedInput = userText.trim()
        if (trimmedInput.isEmpty() && images.isEmpty()) {
            return@withContext SendMessageOutcome.Error(400, "Empty message")
        }
        if (images.size > MAX_IMAGES_PER_MESSAGE) {
            val msg = appContext.getString(R.string.assistant_image_limit_reached)
            return@withContext SendMessageOutcome.Error(400, msg, trimmedInput, images)
        }
        val now = System.currentTimeMillis()
        val displayContent = if (trimmedInput.isNotEmpty()) {
            trimmedInput
        } else {
            if (images.size <= 1) {
                appContext.getString(R.string.assistant_image_only_singular)
            } else {
                appContext.getString(R.string.assistant_image_only_plural, images.size)
            }
        }

        val createdNewSession = ensureSessionExists(sessionId, displayContent, isIncognito, now)
        val userMsg = appendMessage(
            sessionId = sessionId,
            isIncognito = isIncognito,
            message = AssistantMessageEntity(
                sessionId = sessionId,
                role = AssistantMessageEntity.ROLE_USER,
                content = displayContent,
                createdAtMs = now
            ),
            attachments = images
        )

        try {
            // 1. Deterministic on-device safety guard BEFORE any network call (when text is present).
            if (trimmedInput.isNotEmpty()) {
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
            }

            // 2. Collect strict allowlist-only device diagnostics & bounded context window.
            try {
                PolicyRepository.getInstance(appContext).awaitInitialPolicy()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("Hisn_AssistantRepo").w(e, "Failed awaiting initial policy snapshot")
            }
            val hasLocks = try {
                selfControlLockStore?.let { store ->
                    store.clearExpiredTimeLockIfElapsed()
                    store.hasAnyActiveLock()
                } ?: false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("Hisn_AssistantRepo").w(e, "Failed reading self-control lock state")
                false
            }
            val deviceContext = DeviceContextCollector.collect(
                context = appContext,
                hasAnySelfControlLock = hasLocks,
                selfControlLockStore = selfControlLockStore,
                plusEntitlementManager = plusEntitlementManager,
                plusAppearanceStore = plusAppearanceStore
            )
            val rollingSummary = if (isIncognito) {
                ""
            } else {
                dao.getSessionById(sessionId)?.rollingSummary?.let(::decryptText).orEmpty()
            }
            val memoryNotes = if (isIncognito) {
                emptyList()
            } else {
                dao.getAllMemoryNotes().map { it.decrypted() }
            }
            val recentHistory = if (isIncognito) {
                incognitoMessages[sessionId]?.value.orEmpty()
            } else {
                dao.getRecentActiveMessages(sessionId, ContextWindowAssembler.MAX_RECENT_MESSAGES)
                    .map { it.decrypted() }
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
                preferences = preferences,
                images = images,
                isArabic = isArabic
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
                            dao.updateRollingSummary(sessionId, encryptText(summary), System.currentTimeMillis())
                        }
                        persistSuggestedNotes(apiResult.suggestedMemoryNotes)
                    }
                    SendMessageOutcome.Success(
                        assistantMessage = savedMsg,
                        actions = parsedActions,
                        remainingToday = apiResult.remainingToday,
                        imageRemainingToday = apiResult.imageRemainingToday
                    )
                }

                is AssistantApiResult.Offline,
                AssistantApiResult.NotConfigured -> {
                    val isUrge = (trimmedInput.isNotEmpty() && LocalSafetyGuard.isUrgeMessage(trimmedInput)) ||
                        mode == "urge"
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
                    SendMessageOutcome.ServicePaused(
                        message = apiResult.message,
                        failedUserText = trimmedInput,
                        failedImages = images,
                        errorCode = apiResult.errorCode
                    )
                }
                is AssistantApiResult.RateLimited -> {
                    rollbackUserMessage(userMsg.id, sessionId, isIncognito, createdNewSession)
                    SendMessageOutcome.RateLimited(
                        retryAfterSeconds = apiResult.retryAfterSeconds,
                        message = apiResult.message,
                        failedUserText = trimmedInput,
                        failedImages = images,
                        errorCode = apiResult.errorCode,
                        remainingToday = apiResult.remainingToday,
                        imageRemainingToday = apiResult.imageRemainingToday
                    )
                }
                is AssistantApiResult.Unauthorized -> {
                    rollbackUserMessage(userMsg.id, sessionId, isIncognito, createdNewSession)
                    SendMessageOutcome.Error(401, apiResult.message, trimmedInput, images)
                }
                is AssistantApiResult.Error -> {
                    rollbackUserMessage(userMsg.id, sessionId, isIncognito, createdNewSession)
                    SendMessageOutcome.Error(
                        statusCode = apiResult.statusCode,
                        message = apiResult.message,
                        failedUserText = trimmedInput,
                        failedImages = images,
                        errorCode = apiResult.errorCode
                    )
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
        dao.updateSessionTitleAndTimestamp(sessionId, encryptText(cleanTitle), System.currentTimeMillis())
    }

    suspend fun deleteMessageById(messageId: Long, sessionId: String, isIncognito: Boolean) {
        deleteMessage(messageId, sessionId, isIncognito)
    }

    private suspend fun deleteMessage(messageId: Long, sessionId: String, isIncognito: Boolean) {
        removeMessageThumbnails(sessionId, messageId)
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
                        title = encryptText(defaultTitle),
                        isIncognito = false,
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs
                    )
                )
                return true
            } else if (dao.countMessagesInSession(sessionId) == 0) {
                dao.updateSessionTitleAndTimestamp(sessionId, encryptText(defaultTitle), nowMs)
            }
            return false
        }
    }

    private suspend fun appendMessage(
        sessionId: String,
        isIncognito: Boolean,
        message: AssistantMessageEntity,
        attachments: List<AssistantImageAttachment> = emptyList()
    ): AssistantMessageEntity {
        return if (isIncognito) {
            val assigned = message.copy(id = synchronized(this) { incognitoSeqId++ })
            if (attachments.isNotEmpty()) {
                putMessageMedia(sessionId, assigned.id, attachments)
            }
            val flow = incognitoMessages.getOrPut(sessionId) { MutableStateFlow(emptyList()) }
            flow.update { it + assigned }
            assigned
        } else {
            val rowId = dao.insertMessage(message.encrypted())
            if (attachments.isNotEmpty()) {
                putMessageMedia(sessionId, rowId, attachments)
            }
            dao.updateSessionTimestamp(sessionId, message.createdAtMs)
            message.copy(id = rowId)
        }
    }

    private fun thumbnailKey(sessionId: String, messageId: Long): String = "$sessionId:$messageId"

    private fun putMessageMedia(
        sessionId: String,
        messageId: Long,
        attachments: List<AssistantImageAttachment>
    ) {
        if (messageId <= 0L || attachments.isEmpty()) return
        val key = thumbnailKey(sessionId, messageId)
        val thumbnails = attachments.map { it.previewBytes }
        synchronized(thumbnailLock) {
            sessionThumbnails[key] = thumbnails
            recentMessageAttachments[key] = attachments.toList()
        }
        _thumbnailVersion.update { it + 1L }
    }

    private fun removeMessageThumbnails(sessionId: String, messageId: Long) {
        if (messageId <= 0L) return
        val key = thumbnailKey(sessionId, messageId)
        val changed = synchronized(thumbnailLock) {
            val removedThumb = sessionThumbnails.remove(key) != null
            val removedAttachment = recentMessageAttachments.remove(key) != null
            removedThumb || removedAttachment
        }
        if (changed) {
            _thumbnailVersion.update { it + 1L }
        }
    }

    private fun clearSessionThumbnails(sessionId: String) {
        val prefix = "$sessionId:"
        val changed = synchronized(thumbnailLock) {
            var removed = false
            val thumbIterator = sessionThumbnails.keys.iterator()
            while (thumbIterator.hasNext()) {
                if (thumbIterator.next().startsWith(prefix)) {
                    thumbIterator.remove()
                    removed = true
                }
            }
            val attachmentIterator = recentMessageAttachments.keys.iterator()
            while (attachmentIterator.hasNext()) {
                if (attachmentIterator.next().startsWith(prefix)) {
                    attachmentIterator.remove()
                    removed = true
                }
            }
            removed
        }
        if (changed) {
            _thumbnailVersion.update { it + 1L }
        }
    }

    private fun clearAllThumbnails() {
        val changed = synchronized(thumbnailLock) {
            val hadEntries = sessionThumbnails.isNotEmpty() || recentMessageAttachments.isNotEmpty()
            sessionThumbnails.clear()
            recentMessageAttachments.clear()
            hadEntries
        }
        if (changed) {
            _thumbnailVersion.update { it + 1L }
        }
    }

    private suspend fun persistSuggestedNotes(notes: List<SuggestedMemoryNote>) {
        if (notes.isEmpty()) return
        val existing = dao.getAllMemoryNotes().map { decryptText(it.content).lowercase() }.toMutableSet()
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
                        content = encryptText(trimmedContent),
                        isUserEditable = true,
                        createdAtMs = now,
                        updatedAtMs = now
                    )
                )
            }
        }
    }

    private fun encryptText(value: String): String =
        SensitiveTextFieldCipher.encrypt(appContext, value)

    private fun decryptText(value: String): String =
        SensitiveTextFieldCipher.decrypt(appContext, value)

    private fun AssistantSessionEntity.encrypted(): AssistantSessionEntity = copy(
        title = encryptText(title),
        rollingSummary = encryptText(rollingSummary)
    )

    private fun AssistantSessionEntity.decrypted(): AssistantSessionEntity = copy(
        title = decryptText(title),
        rollingSummary = decryptText(rollingSummary)
    )

    private fun AssistantMessageEntity.encrypted(): AssistantMessageEntity = copy(
        content = encryptText(content)
    )

    private fun AssistantMessageEntity.decrypted(): AssistantMessageEntity = copy(
        content = decryptText(content)
    )

    private fun AssistantMemoryNoteEntity.decrypted(): AssistantMemoryNoteEntity = copy(
        content = decryptText(content)
    )
}
