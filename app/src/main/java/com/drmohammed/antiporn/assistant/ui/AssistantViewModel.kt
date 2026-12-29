package com.drmohammed.antiporn.assistant.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantPreferencesStore
import com.drmohammed.antiporn.assistant.data.remote.ImageProcessingResult
import com.drmohammed.antiporn.assistant.data.remote.MAX_IMAGES_PER_MESSAGE
import com.drmohammed.antiporn.assistant.domain.AssistantImageProcessor
import com.drmohammed.antiporn.assistant.domain.AssistantMode
import com.drmohammed.antiporn.assistant.domain.AssistantRepository
import com.drmohammed.antiporn.assistant.domain.AssistantResponsePreferences
import com.drmohammed.antiporn.assistant.domain.SafeAiAction
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.ui.common.HisnFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class AssistantViewModel(
    application: Application,
    private val repository: AssistantRepository,
    private val preferencesStore: AssistantPreferencesStore,
    private val plusEntitlementManager: PlusEntitlementManager? = null
) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "Hisn_AssistantVM"
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        Timber.tag(TAG).e(throwable, "Isolated AssistantViewModel coroutine failure")
        _uiState.update {
            it.copy(
                isLoading = false,
                errorBanner = getApplication<Application>().getString(R.string.assistant_error_generic)
            )
        }
    }

    private val safeContext = exceptionHandler

    private val _uiState = MutableStateFlow(
        AssistantUiState(
            sessionId = UUID.randomUUID().toString(),
            isArabic = isLocaleArabic(application),
            isPlusActive = plusEntitlementManager?.snapshot?.value?.isPlusActive == true
        )
    )
    val uiState: StateFlow<AssistantUiState> = _uiState.asStateFlow()

    private val _feedbackEvents = MutableSharedFlow<AssistantFeedbackEvent>(extraBufferCapacity = 8)
    val feedbackEvents: SharedFlow<AssistantFeedbackEvent> = _feedbackEvents.asSharedFlow()

    private val imageProcessor = AssistantImageProcessor(application)
    private var messageObserverJob: Job? = null
    private var sendJob: Job? = null
    private var attachImagesJob: Job? = null
    private var sessionInitJob: Job? = null
    private var sessionTransitionJob: Job? = null
    private var loadPreferencesJob: Job? = null
    private var reportUploadJob: Job? = null
    private val sendSequence = AtomicLong(0L)
    private val attachSequence = AtomicLong(0L)
    private val prefsWriteMutex = Mutex()
    @Volatile
    private var lastSentMode: String = AssistantMode.CHAT.wireName

    init {
        loadPreferencesJob = loadSavedPreferences()
        observeSessionsAndMemory()
        sessionInitJob = initializeSession()
    }

    private fun loadSavedPreferences(): Job = viewModelScope.launch(safeContext) {
        val prefs = withContext(Dispatchers.IO) {
            preferencesStore.getPreferences()
        }
        // Keep activeMode at CHAT (automatic intent detection on the AI backend).
        _uiState.update { it.copy(preferences = prefs, activeMode = AssistantMode.CHAT) }
    }

    private fun observeSessionsAndMemory() {
        viewModelScope.launch(safeContext) {
            repository.observeAllSessions()
                .catch { e -> Timber.tag(TAG).w(e, "Error observing sessions") }
                .collect { sessions ->
                    _uiState.update { state ->
                        val activeTitle = sessions.firstOrNull { it.id == state.sessionId }?.title
                            ?: state.sessionTitle
                        state.copy(sessions = sessions, sessionTitle = activeTitle)
                    }
                }
        }
        viewModelScope.launch(safeContext) {
            repository.observeMemoryNotes()
                .catch { e -> Timber.tag(TAG).w(e, "Error observing memory notes") }
                .collect { notes ->
                    _uiState.update { it.copy(memoryNotes = notes) }
                }
        }
        viewModelScope.launch(safeContext) {
            repository.thumbnailVersion
                .collect { version ->
                    _uiState.update { it.copy(thumbnailVersion = version) }
                }
        }
        plusEntitlementManager?.let { manager ->
            viewModelScope.launch(safeContext) {
                manager.snapshot.collect { snap ->
                    _uiState.update { it.withPlusEntitlement(snap.isPlusActive) }
                }
            }
        }
    }

    private fun initializeSession(): Job = viewModelScope.launch(safeContext) {
        try {
            val latestSession = repository.observeAllSessions().firstOrNull()?.firstOrNull()
            val initialId = latestSession?.id ?: UUID.randomUUID().toString()
            _uiState.update {
                it.copy(
                    sessionId = initialId,
                    sessionTitle = latestSession?.title.orEmpty(),
                    isIncognito = false,
                    isArabic = isLocaleArabic(getApplication())
                )
            }
            observeMessages(initialId, isIncognito = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed loading initial assistant session")
            observeMessages(_uiState.value.sessionId, isIncognito = false)
        }
    }

    private fun observeMessages(sessionId: String, isIncognito: Boolean) {
        messageObserverJob?.cancel()
        messageObserverJob = viewModelScope.launch(safeContext) {
            repository.observeActiveMessages(sessionId, isIncognito)
                .catch { e -> Timber.tag(TAG).w(e, "Error observing assistant messages") }
                .collect { msgs -> _uiState.update { it.copy(messages = msgs) } }
        }
    }

    fun attachImages(uris: List<Uri>) {
        if (uris.isEmpty() || _uiState.value.isLoading) return
        val app = getApplication<Application>()
        val remainingSlots = (MAX_IMAGES_PER_MESSAGE - _uiState.value.pendingImages.size).coerceAtLeast(0)
        if (remainingSlots == 0) {
            _feedbackEvents.tryEmit(
                AssistantFeedbackEvent(
                    message = app.getString(R.string.assistant_image_limit_reached),
                    severity = HisnFeedback.Severity.INFO
                )
            )
            return
        }
        if (uris.size > remainingSlots) {
            _feedbackEvents.tryEmit(
                AssistantFeedbackEvent(
                    message = app.getString(R.string.assistant_image_limit_reached),
                    severity = HisnFeedback.Severity.INFO
                )
            )
        }
        val urisToProcess = uris.take(remainingSlots)
        attachImagesJob?.cancel()
        val token = attachSequence.incrementAndGet()
        _uiState.update { it.copy(isProcessingImages = true) }

        attachImagesJob = viewModelScope.launch(safeContext) {
            try {
                for (uri in urisToProcess) {
                    if (attachSequence.get() != token) break
                    when (val result = imageProcessor.processUri(uri)) {
                        is ImageProcessingResult.Success -> {
                            if (attachSequence.get() == token) {
                                _uiState.update { state ->
                                    if (state.pendingImages.size >= MAX_IMAGES_PER_MESSAGE ||
                                        state.pendingImages.any { it.id == result.attachment.id }
                                    ) {
                                        state
                                    } else {
                                        state.copy(pendingImages = state.pendingImages + result.attachment)
                                    }
                                }
                            }
                        }

                        is ImageProcessingResult.TooLarge -> {
                            if (attachSequence.get() == token) {
                                _feedbackEvents.tryEmit(
                                    AssistantFeedbackEvent(
                                        message = app.getString(result.messageResId),
                                        severity = HisnFeedback.Severity.WARNING
                                    )
                                )
                            }
                        }

                        is ImageProcessingResult.UnsupportedOrInvalid -> {
                            if (attachSequence.get() == token) {
                                _feedbackEvents.tryEmit(
                                    AssistantFeedbackEvent(
                                        message = app.getString(result.messageResId),
                                        severity = HisnFeedback.Severity.WARNING
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (attachSequence.get() == token) {
                    _uiState.update { it.copy(isProcessingImages = false) }
                }
            }
        }
    }

    fun removePendingImage(id: String) {
        _uiState.update { state ->
            state.copy(pendingImages = state.pendingImages.filterNot { it.id == id })
        }
    }

    fun clearPendingImages() {
        cancelAndClearAttachments()
        _uiState.update { it.copy(pendingImages = emptyList(), isProcessingImages = false) }
    }

    fun consumeRestoredImages() {
        _uiState.update { state ->
            if (state.restoredImages.isEmpty()) return@update state
            val merged = (state.pendingImages + state.restoredImages)
                .distinctBy { it.id }
                .take(MAX_IMAGES_PER_MESSAGE)
            state.copy(pendingImages = merged, restoredImages = emptyList())
        }
    }

    fun getMessageThumbnails(sessionId: String, messageId: Long): List<ByteArray> =
        repository.getMessageThumbnails(sessionId, messageId)

    private fun cancelAndClearAttachments() {
        attachSequence.incrementAndGet()
        attachImagesJob?.cancel()
        attachImagesJob = null
    }

    fun sendMessage(
        rawText: String,
        mode: String = AssistantMode.CHAT.wireName,
        includePendingImages: Boolean = true
    ) {
        val trimmed = rawText.trim()
        val currentState = _uiState.value
        val imagesSnapshot = if (includePendingImages) currentState.pendingImages else emptyList()
        if ((trimmed.isEmpty() && imagesSnapshot.isEmpty()) || currentState.isLoading) return

        lastSentMode = mode
        val turnMode = AssistantMode.fromWireName(mode)
        cancelAndClearAttachments()
        val arabic = isLocaleArabic(getApplication())
        _uiState.update {
            it.copy(
                isLoading = true,
                activeMode = turnMode,
                errorBanner = null,
                restoredDraftText = null,
                restoredImages = emptyList(),
                isProcessingImages = false,
                pendingImages = if (includePendingImages) emptyList() else it.pendingImages,
                isArabic = arabic
            )
        }

        val token = sendSequence.incrementAndGet()
        sendJob = viewModelScope.launch(safeContext) {
            try {
                sessionInitJob?.join()
                sessionTransitionJob?.join()
                val stateSnapshot = _uiState.value
                val outcome = repository.sendMessage(
                    sessionId = stateSnapshot.sessionId,
                    userText = trimmed,
                    isArabic = arabic,
                    isIncognito = stateSnapshot.isIncognito,
                    mode = mode,
                    preferences = stateSnapshot.preferences,
                    images = imagesSnapshot
                )
                if (sendSequence.get() == token) {
                    _uiState.update { state ->
                        AssistantOutcomeReducer.reduce(getApplication(), state, outcome)
                    }
                }
            } catch (e: CancellationException) {
                if (sendSequence.get() == token) {
                    _uiState.update { it.copy(isLoading = false) }
                }
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "sendMessage failed")
                if (sendSequence.get() == token) {
                    _uiState.update {
                        val mergedImages = if (imagesSnapshot.isEmpty()) {
                            it.pendingImages
                        } else {
                            (it.pendingImages + imagesSnapshot)
                                .distinctBy { img -> img.id }
                                .take(MAX_IMAGES_PER_MESSAGE)
                        }
                        it.copy(
                            isLoading = false,
                            restoredDraftText = trimmed.ifBlank { null },
                            pendingImages = mergedImages,
                            restoredImages = emptyList(),
                            errorBanner = getApplication<Application>().getString(R.string.assistant_error_generic)
                        )
                    }
                }
            }
        }
    }

    fun consumeRestoredDraft() {
        _uiState.update { it.copy(restoredDraftText = null) }
    }

    fun stopGenerating() {
        if (!_uiState.value.isLoading) return
        sendSequence.incrementAndGet()
        sendJob?.cancel()
        _uiState.update { it.copy(isLoading = false) }
        _feedbackEvents.tryEmit(
            AssistantFeedbackEvent(
                message = getApplication<Application>().getString(R.string.assistant_generation_stopped),
                severity = HisnFeedback.Severity.INFO
            )
        )
    }

    fun regenerateLastResponse() {
        val state = _uiState.value
        if (state.isLoading) return
        val messages = state.messages
        val lastUserIdx = messages.indexOfLast { it.role == AssistantMessageEntity.ROLE_USER }
        if (lastUserIdx < 0) return
        val lastUserMsg = messages[lastUserIdx]
        val trailingAssistant = messages.subList(lastUserIdx + 1, messages.size)
            .lastOrNull { it.role == AssistantMessageEntity.ROLE_ASSISTANT }

        val targetSessionId = state.sessionId
        val targetIncognito = state.isIncognito
        val targetMode = lastSentMode
        val targetPrefs = state.preferences
        val arabic = isLocaleArabic(getApplication())

        val cachedAttachments = repository.getMessageAttachments(targetSessionId, lastUserMsg.id)
        val existingThumbnails = repository.getMessageThumbnails(targetSessionId, lastUserMsg.id)
        val isPlaceholder = isImageOnlyPlaceholder(lastUserMsg.content)
        if ((isPlaceholder || existingThumbnails.isNotEmpty()) && cachedAttachments.isEmpty()) {
            _feedbackEvents.tryEmit(
                AssistantFeedbackEvent(
                    message = getApplication<Application>().getString(R.string.assistant_regenerate_image_unavailable),
                    severity = HisnFeedback.Severity.WARNING
                )
            )
            return
        }
        val promptText = if (isPlaceholder) "" else lastUserMsg.content

        cancelAndClearAttachments()
        _uiState.update {
            it.copy(
                isLoading = true,
                errorBanner = null,
                restoredDraftText = null,
                restoredImages = emptyList(),
                isProcessingImages = false,
                isArabic = arabic
            )
        }

        val token = sendSequence.incrementAndGet()
        sendJob = viewModelScope.launch(safeContext) {
            try {
                if (trailingAssistant != null) {
                    repository.deleteMessageById(trailingAssistant.id, targetSessionId, targetIncognito)
                }
                repository.deleteMessageById(lastUserMsg.id, targetSessionId, targetIncognito)
                val outcome = repository.sendMessage(
                    sessionId = targetSessionId,
                    userText = promptText,
                    isArabic = arabic,
                    isIncognito = targetIncognito,
                    mode = targetMode,
                    preferences = targetPrefs,
                    images = cachedAttachments
                )
                if (sendSequence.get() == token) {
                    _uiState.update { current ->
                        AssistantOutcomeReducer.reduce(getApplication(), current, outcome)
                    }
                }
            } catch (e: CancellationException) {
                if (sendSequence.get() == token) {
                    _uiState.update { it.copy(isLoading = false) }
                }
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "regenerateLastResponse failed")
                if (sendSequence.get() == token) {
                    _uiState.update {
                        val mergedImages = if (cachedAttachments.isEmpty()) {
                            it.pendingImages
                        } else {
                            (it.pendingImages + cachedAttachments)
                                .distinctBy { img -> img.id }
                                .take(MAX_IMAGES_PER_MESSAGE)
                        }
                        it.copy(
                            isLoading = false,
                            restoredDraftText = if (isPlaceholder) null else lastUserMsg.content,
                            pendingImages = mergedImages,
                            restoredImages = emptyList(),
                            errorBanner = getApplication<Application>().getString(R.string.assistant_error_generic)
                        )
                    }
                }
            }
        }
    }

    fun toggleIncognito() {
        val prevState = _uiState.value
        val nextIncognito = !prevState.isIncognito
        val newSessionId = UUID.randomUUID().toString()
        sessionInitJob?.cancel()
        sessionTransitionJob?.cancel()
        cancelAndClearAttachments()
        sendSequence.incrementAndGet()
        sendJob?.cancel()
        lastSentMode = AssistantMode.CHAT.wireName

        _uiState.update {
            it.copy(
                sessionId = newSessionId,
                sessionTitle = "",
                isIncognito = nextIncognito,
                activeMode = AssistantMode.CHAT,
                isLoading = false,
                messages = emptyList(),
                pendingImages = emptyList(),
                isProcessingImages = false,
                restoredImages = emptyList(),
                errorBanner = null
            )
        }
        observeMessages(newSessionId, isIncognito = nextIncognito)
        if (prevState.isIncognito) {
            launchGuarded("toggleIncognitoCleanup") {
                repository.deleteSession(prevState.sessionId, isIncognito = true)
            }
        }
    }

    fun startNewSession() {
        val prevState = _uiState.value
        val isIncognito = prevState.isIncognito
        val newId = UUID.randomUUID().toString()
        sessionInitJob?.cancel()
        sessionTransitionJob?.cancel()
        cancelAndClearAttachments()
        sendSequence.incrementAndGet()
        sendJob?.cancel()
        lastSentMode = AssistantMode.CHAT.wireName

        _uiState.update {
            it.copy(
                sessionId = newId,
                sessionTitle = "",
                activeMode = AssistantMode.CHAT,
                isLoading = false,
                messages = emptyList(),
                pendingImages = emptyList(),
                isProcessingImages = false,
                restoredImages = emptyList(),
                errorBanner = null
            )
        }
        observeMessages(newId, isIncognito = isIncognito)
        if (isIncognito) {
            launchGuarded("startNewSessionCleanup") {
                repository.deleteSession(prevState.sessionId, isIncognito = true)
            }
        }
    }

    fun selectSession(sessionId: String) {
        val prevState = _uiState.value
        if (prevState.sessionId == sessionId && !prevState.isIncognito) return
        val title = prevState.sessions.firstOrNull { it.id == sessionId }?.title.orEmpty()
        sessionInitJob?.cancel()
        sessionTransitionJob?.cancel()
        cancelAndClearAttachments()
        sendSequence.incrementAndGet()
        sendJob?.cancel()
        lastSentMode = AssistantMode.CHAT.wireName

        _uiState.update {
            it.copy(
                sessionId = sessionId,
                sessionTitle = title,
                isIncognito = false,
                activeMode = AssistantMode.CHAT,
                isLoading = false,
                messages = emptyList(),
                pendingImages = emptyList(),
                isProcessingImages = false,
                restoredImages = emptyList(),
                errorBanner = null
            )
        }
        observeMessages(sessionId, isIncognito = false)
        if (prevState.isIncognito) {
            launchGuarded("selectSessionCleanup") {
                repository.deleteSession(prevState.sessionId, isIncognito = true)
            }
        }
    }

    fun renameSession(sessionId: String, newTitle: String) {
        launchGuarded("renameSession") {
            withContext(Dispatchers.IO) { repository.renameSession(sessionId, newTitle) }
        }
    }

    fun deleteSession(sessionId: String) {
        val isActive = _uiState.value.sessionId == sessionId && !_uiState.value.isIncognito
        val previousSend = if (isActive) {
            sendSequence.incrementAndGet()
            sendJob.also { it?.cancel() }
        } else {
            null
        }
        launchGuarded("deleteSession") {
            previousSend?.join()
            withContext(Dispatchers.IO) { repository.deleteSession(sessionId, isIncognito = false) }
            if (isActive) startNewSession()
            _feedbackEvents.tryEmit(
                AssistantFeedbackEvent(
                    message = getApplication<Application>().getString(R.string.assistant_session_deleted),
                    severity = HisnFeedback.Severity.INFO
                )
            )
        }
    }

    fun updatePreferences(prefs: AssistantResponsePreferences) {
        loadPreferencesJob?.cancel()
        _uiState.update { it.copy(preferences = prefs) }
        launchGuarded("updatePreferences") {
            prefsWriteMutex.withLock {
                withContext(Dispatchers.IO) { preferencesStore.savePreferences(prefs) }
            }
        }
    }

    fun saveMemoryNote(category: String, content: String, id: Long = 0L) {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return
        launchGuarded("saveMemoryNote") {
            withContext(Dispatchers.IO) {
                repository.upsertMemoryNote(category = category, content = trimmed, id = id)
            }
            _feedbackEvents.tryEmit(
                AssistantFeedbackEvent(
                    message = getApplication<Application>().getString(R.string.assistant_memory_saved),
                    severity = HisnFeedback.Severity.SUCCESS
                )
            )
        }
    }

    fun deleteMemoryNote(noteId: Long) {
        launchGuarded("deleteMemoryNote") {
            withContext(Dispatchers.IO) { repository.deleteMemoryNote(noteId) }
        }
    }

    fun clearCurrentChat() {
        val state = _uiState.value
        cancelAndClearAttachments()
        sendSequence.incrementAndGet()
        val previousSend = sendJob
        previousSend?.cancel()
        lastSentMode = AssistantMode.CHAT.wireName
        _uiState.update {
            it.copy(
                activeMode = AssistantMode.CHAT,
                pendingImages = emptyList(),
                isProcessingImages = false,
                restoredImages = emptyList()
            )
        }
        launchGuarded("clearCurrentChat") {
            previousSend?.join()
            repository.clearSessionMessages(state.sessionId, state.isIncognito)
            _uiState.update {
                if (it.sessionId == state.sessionId) {
                    it.copy(isLoading = false, errorBanner = null)
                } else {
                    it
                }
            }
        }
    }

    fun deleteAllMemoryAndChats() {
        sessionInitJob?.cancel()
        sessionTransitionJob?.cancel()
        cancelAndClearAttachments()
        sendSequence.incrementAndGet()
        sendJob?.cancel()
        lastSentMode = AssistantMode.CHAT.wireName
        _uiState.update {
            it.copy(
                activeMode = AssistantMode.CHAT,
                pendingImages = emptyList(),
                isProcessingImages = false,
                restoredImages = emptyList()
            )
        }
        sessionTransitionJob = launchGuarded("deleteAllMemoryAndChats") {
            repository.deleteAllAssistantData()
            val newSessionId = UUID.randomUUID().toString()
            _uiState.update {
                it.copy(
                    sessionId = newSessionId,
                    sessionTitle = "",
                    messages = emptyList(),
                    activeMode = AssistantMode.CHAT,
                    isIncognito = false,
                    isLoading = false,
                    pendingImages = emptyList(),
                    isProcessingImages = false,
                    restoredImages = emptyList(),
                    errorBanner = null
                )
            }
            observeMessages(newSessionId, isIncognito = false)
            _feedbackEvents.tryEmit(
                AssistantFeedbackEvent(
                    message = getApplication<Application>().getString(R.string.assistant_delete_all_done),
                    severity = HisnFeedback.Severity.SUCCESS
                )
            )
        }
    }

    fun executeAction(action: SafeAiAction, userNote: String? = null) {
        if (action == SafeAiAction.REPORT_BUG && reportUploadJob?.isActive == true) return
        val job = viewModelScope.launch(safeContext) {
            AssistantActionExecutor.execute(getApplication(), action, userNote) { event ->
                _feedbackEvents.tryEmit(event)
            }
        }
        if (action == SafeAiAction.REPORT_BUG) reportUploadJob = job
    }

    private fun launchGuarded(opName: String, block: suspend () -> Unit): Job {
        return viewModelScope.launch(safeContext) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "$opName failed")
            }
        }
    }

    fun dismissErrorBanner() {
        _uiState.update { it.copy(errorBanner = null) }
    }

    private fun isLocaleArabic(app: Application): Boolean {
        val locale = app.resources.configuration.locales.get(0) ?: Locale.getDefault()
        return locale.language.equals("ar", ignoreCase = true)
    }
}
