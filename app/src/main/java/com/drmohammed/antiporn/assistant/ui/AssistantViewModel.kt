package com.drmohammed.antiporn.assistant.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.assistant.domain.ActionExecutionResult
import com.drmohammed.antiporn.assistant.domain.AiActionRegistry
import com.drmohammed.antiporn.assistant.domain.AssistantRepository
import com.drmohammed.antiporn.assistant.domain.SafeAiAction
import com.drmohammed.antiporn.assistant.domain.SendMessageOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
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
import timber.log.Timber
import java.util.Locale
import java.util.UUID

data class AssistantUiState(
    val sessionId: String = "",
    val messages: List<AssistantMessageEntity> = emptyList(),
    val isLoading: Boolean = false,
    val isIncognito: Boolean = false,
    val remainingToday: Int? = null,
    val errorBanner: String? = null,
    val isArabic: Boolean = true
)

class AssistantViewModel(
    application: Application,
    private val repository: AssistantRepository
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
            isArabic = isLocaleArabic(application)
        )
    )
    val uiState: StateFlow<AssistantUiState> = _uiState.asStateFlow()

    private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()

    private var messageObserverJob: Job? = null
    private var sendJob: Job? = null
    private var sessionInitJob: Job? = null
    private var reportUploadJob: Job? = null

    init {
        sessionInitJob = initializeSession()
    }

    private fun initializeSession(): Job = viewModelScope.launch(safeContext) {
        try {
            val latestSession = repository.observeAllSessions().firstOrNull()?.firstOrNull()
            val initialId = latestSession?.id ?: UUID.randomUUID().toString()
            _uiState.update {
                it.copy(
                    sessionId = initialId,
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
                .catch { e ->
                    Timber.tag(TAG).w(e, "Error observing assistant messages")
                }
                .collect { msgs ->
                    _uiState.update { it.copy(messages = msgs) }
                }
        }
    }

    fun sendMessage(rawText: String, mode: String = "chat") {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty() || _uiState.value.isLoading) return

        val arabic = isLocaleArabic(getApplication())
        _uiState.update { it.copy(isLoading = true, errorBanner = null, isArabic = arabic) }

        sendJob = viewModelScope.launch(safeContext) {
            try {
                sessionInitJob?.join()
                val stateSnapshot = _uiState.value
                val outcome = repository.sendMessage(
                    sessionId = stateSnapshot.sessionId,
                    userText = trimmed,
                    isArabic = arabic,
                    isIncognito = stateSnapshot.isIncognito,
                    mode = mode
                )
                handleSendOutcome(outcome)
            } catch (e: CancellationException) {
                _uiState.update { it.copy(isLoading = false) }
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "sendMessage failed")
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorBanner = getApplication<Application>().getString(R.string.assistant_error_generic)
                    )
                }
            }
        }
    }

    private fun handleSendOutcome(outcome: SendMessageOutcome) {
        val app = getApplication<Application>()
        when (outcome) {
            is SendMessageOutcome.Success -> {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorBanner = null,
                        remainingToday = outcome.remainingToday ?: it.remainingToday
                    )
                }
            }
            is SendMessageOutcome.CrisisOverride -> {
                _uiState.update { it.copy(isLoading = false, errorBanner = null) }
            }
            is SendMessageOutcome.OfflineFallback -> {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorBanner = app.getString(R.string.assistant_error_offline)
                    )
                }
            }
            is SendMessageOutcome.ServicePaused -> {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorBanner = outcome.message.ifBlank {
                            app.getString(R.string.assistant_error_paused)
                        }
                    )
                }
            }
            is SendMessageOutcome.RateLimited -> {
                val msg = outcome.retryAfterSeconds?.takeIf { it > 0 }?.let { seconds ->
                    app.getString(R.string.assistant_error_rate_limited, seconds)
                } ?: outcome.message.ifBlank {
                    app.getString(R.string.assistant_error_rate_limited_generic)
                }
                _uiState.update { it.copy(isLoading = false, errorBanner = msg) }
            }
            is SendMessageOutcome.Error -> {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorBanner = outcome.message.ifBlank {
                            app.getString(R.string.assistant_error_generic)
                        }
                    )
                }
            }
        }
    }

    fun toggleIncognito() {
        val prevState = _uiState.value
        val nextIncognito = !prevState.isIncognito
        sendJob?.cancel()
        viewModelScope.launch(safeContext) {
            try {
                if (prevState.isIncognito) {
                    repository.deleteSession(prevState.sessionId, isIncognito = true)
                }
                val newSessionId = UUID.randomUUID().toString()
                _uiState.update {
                    it.copy(
                        sessionId = newSessionId,
                        isIncognito = nextIncognito,
                        isLoading = false,
                        messages = emptyList(),
                        errorBanner = null
                    )
                }
                observeMessages(newSessionId, isIncognito = nextIncognito)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "toggleIncognito failed")
            }
        }
    }

    fun startNewSession() {
        val prevState = _uiState.value
        sendJob?.cancel()
        viewModelScope.launch(safeContext) {
            try {
                val isIncognito = prevState.isIncognito
                if (isIncognito) {
                    repository.deleteSession(prevState.sessionId, isIncognito = true)
                }
                val title = getApplication<Application>().getString(R.string.assistant_new_session)
                val session = repository.createSession(title = title, isIncognito = isIncognito)
                _uiState.update {
                    it.copy(
                        sessionId = session.id,
                        isLoading = false,
                        messages = emptyList(),
                        errorBanner = null
                    )
                }
                observeMessages(session.id, isIncognito = isIncognito)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "startNewSession failed")
            }
        }
    }

    fun clearCurrentChat() {
        val state = _uiState.value
        sendJob?.cancel()
        viewModelScope.launch(safeContext) {
            try {
                repository.clearSessionMessages(state.sessionId, state.isIncognito)
                _uiState.update { it.copy(isLoading = false, errorBanner = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "clearCurrentChat failed")
            }
        }
    }

    fun deleteAllMemoryAndChats() {
        sendJob?.cancel()
        viewModelScope.launch(safeContext) {
            try {
                repository.deleteAllAssistantData()
                val newSessionId = UUID.randomUUID().toString()
                _uiState.update {
                    it.copy(
                        sessionId = newSessionId,
                        messages = emptyList(),
                        isIncognito = false,
                        isLoading = false,
                        errorBanner = null
                    )
                }
                observeMessages(newSessionId, isIncognito = false)
                _toastEvents.tryEmit(getApplication<Application>().getString(R.string.assistant_delete_all_done))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "deleteAllMemoryAndChats failed")
            }
        }
    }

    fun executeAction(action: SafeAiAction) {
        if (action == SafeAiAction.REPORT_BUG && reportUploadJob?.isActive == true) {
            return
        }
        val app = getApplication<Application>()
        val job = viewModelScope.launch(safeContext) {
            try {
                if (action == SafeAiAction.REPORT_BUG) {
                    _toastEvents.tryEmit(app.getString(R.string.assistant_report_uploading))
                }
                when (val result = AiActionRegistry.executeAction(app, action)) {
                    ActionExecutionResult.Navigated -> Unit
                    is ActionExecutionResult.ReportUploaded -> {
                        _toastEvents.tryEmit(
                            app.getString(R.string.assistant_report_uploaded, result.referenceCode)
                        )
                    }
                    is ActionExecutionResult.Failed -> {
                        _toastEvents.tryEmit(
                            app.getString(R.string.assistant_report_failed, result.reason)
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "executeAction failed for $action")
                _toastEvents.tryEmit(
                    app.getString(R.string.assistant_report_failed, e.message ?: "Error")
                )
            }
        }
        if (action == SafeAiAction.REPORT_BUG) {
            reportUploadJob = job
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
