package com.drmohammed.antiporn.waqfa.ui.gate

import android.app.Application
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.apptimer.model.AppTimerRemainingProvider
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.waqfa.data.WaqfaDailyOpenStatsStore
import com.drmohammed.antiporn.waqfa.data.WaqfaRetreatStatsStore
import com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaIntentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

data class WaqfaGateUiState(
    val packageName: String = "",
    val appName: String = "",
    val intentType: WaqfaIntentType = WaqfaIntentType.PURPOSEFUL,
    val reasonText: String = "",
    val selectedDurationMinutes: Int = 15,
    val availableDurations: List<Int> = listOf(10, 15, 30),
    val isReasonRequired: Boolean = false,
    val reasonError: String? = null,
    val isSubmitting: Boolean = false,
    val isSessionStarted: Boolean = false,
    val isRetreated: Boolean = false,
    val allowOpenSession: Boolean = false,
    val allowCustomDuration: Boolean = true,
    val isOpenSession: Boolean = false,
    val customDurationMinutes: Int? = null,
    val dailyLimitMinutes: Int? = null,
    val dailyRemainingMinutes: Int? = null,
    val isBreathingComplete: Boolean = false,
    val isBreathingReady: Boolean = false,
    val breathingSecondsRemaining: Int = WaqfaGateViewModel.BREATHING_DURATION_SECONDS,
    val breathingTotalSeconds: Int = WaqfaGateViewModel.BREATHING_DURATION_SECONDS,
    val dailyOpenCount: Int = 0,
    val isDetailsRevealed: Boolean = false,
    val weeklyRetreatCount: Int = 0,
    val isPreviewMode: Boolean = false
)

class WaqfaGateViewModel(
    application: Application,
    private val sessionManager: WaqfaSessionManager? = WaqfaSessionManager.getInstance(application),
    private val policyRepository: PolicyRepository? = PolicyRepository.getInstance(application),
    private val appTimerRemainingProvider: AppTimerRemainingProvider? = AppTimerRepository.getInstance(application),
    private val retreatStatsStore: WaqfaRetreatStatsStore? = WaqfaRetreatStatsStore(application),
    private val dailyOpenStatsStore: WaqfaDailyOpenStatsStore? = WaqfaDailyOpenStatsStore(application)
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(WaqfaGateUiState())
    val uiState: StateFlow<WaqfaGateUiState> = _uiState.asStateFlow()

    private var initializedPackageName: String? = null
    private var breathingJob: Job? = null
    private var statsJob: Job? = null
    private var timerJob: Job? = null
    private var submitJob: Job? = null
    @Volatile
    private var initGeneration: Long = 0L
    private var isRetreating: Boolean = false
    private var inFlightOpenPackage: String? = null
    private var inFlightOpenGeneration: Long = -1L

    @VisibleForTesting
    internal var breathingTickMs: Long = 1000L

    @VisibleForTesting
    internal var coroutineScopeOverride: CoroutineScope? = null

    @VisibleForTesting
    internal var configLoaderOverride: (() -> WaqfaConfig)? = null

    @VisibleForTesting
    internal var recordRetreatOverride: (suspend () -> Int)? = null

    @VisibleForTesting
    internal var weeklyRetreatCountOverride: (suspend () -> Int)? = null

    @VisibleForTesting
    internal var recordDailyOpenOverride: (suspend (String) -> Int)? = null

    private val activeScope: CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    fun init(
        packageName: String,
        appName: String,
        forceReset: Boolean = false,
        previewMode: Boolean = false,
        previewConfig: WaqfaConfig? = null
    ) {
        if (!forceReset && initializedPackageName == packageName && _uiState.value.isPreviewMode == previewMode) {
            return
        }
        val generation = ++initGeneration
        initializedPackageName = packageName
        isRetreating = false
        statsJob?.cancel()
        timerJob?.cancel()
        submitJob?.cancel()

        val config = (if (previewMode) previewConfig else null)
            ?: configLoaderOverride?.invoke()
            ?: try {
                policyRepository?.getCurrentPolicy()?.waqfaConfig ?: sessionManager?.getConfig() ?: WaqfaConfig()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed reading policy for gate, falling back to cached config")
                sessionManager?.getConfig() ?: WaqfaConfig()
            }

        val durations = if (config.quickDurationsMinutes.isNotEmpty()) {
            config.quickDurationsMinutes
        } else {
            WaqfaConfig.DEFAULT_DURATIONS
        }

        val defaultDuration = durations.getOrNull(1) ?: durations.firstOrNull() ?: 15

        _uiState.update {
            it.copy(
                packageName = packageName,
                appName = appName,
                intentType = WaqfaIntentType.PURPOSEFUL,
                reasonText = "",
                reasonError = null,
                availableDurations = durations,
                selectedDurationMinutes = defaultDuration,
                isReasonRequired = config.isReasonRequired,
                isSubmitting = false,
                isSessionStarted = false,
                isRetreated = false,
                allowOpenSession = config.allowOpenSession,
                allowCustomDuration = config.allowCustomDuration,
                isOpenSession = false,
                customDurationMinutes = null,
                dailyLimitMinutes = null,
                dailyRemainingMinutes = null,
                isBreathingComplete = false,
                isBreathingReady = false,
                breathingTotalSeconds = BREATHING_DURATION_SECONDS,
                breathingSecondsRemaining = BREATHING_DURATION_SECONDS,
                dailyOpenCount = 0,
                isDetailsRevealed = false,
                weeklyRetreatCount = if (previewMode) 0 else it.weeklyRetreatCount,
                isPreviewMode = previewMode
            )
        }

        val skipDuplicateIncrement = !previewMode && forceReset && inFlightOpenPackage == packageName
        if (previewMode) {
            inFlightOpenPackage = null
            inFlightOpenGeneration = -1L
        } else if (!skipDuplicateIncrement) {
            inFlightOpenPackage = packageName
            inFlightOpenGeneration = generation
        }
        breathingJob?.cancel()
        val openRecorder = recordDailyOpenOverride
        val openStore = dailyOpenStatsStore
        breathingJob = activeScope.launch {
            val openCount = try {
                if (previewMode) {
                    0
                } else if (skipDuplicateIncrement) {
                    if (openStore != null) {
                        try {
                            openStore.getTodayOpenCount(packageName)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.tag(TAG).w(e, "Failed reading Waqfa daily open count")
                            0
                        }
                    } else {
                        0
                    }
                } else if (openRecorder != null || openStore != null) {
                    try {
                        openRecorder?.invoke(packageName) ?: openStore?.recordOpenAttempt(packageName) ?: 0
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Failed recording Waqfa daily open attempt")
                        0
                    }
                } else {
                    0
                }
            } finally {
                if (!previewMode && inFlightOpenGeneration == generation && inFlightOpenPackage == packageName) {
                    inFlightOpenPackage = null
                    inFlightOpenGeneration = -1L
                }
            }
            if (initGeneration != generation) return@launch

            val delayCount = if (previewMode) 1 else openCount
            val totalSeconds = computeBreathingDurationSeconds(delayCount, config.isProgressiveDelayEnabled)
            _uiState.update { current ->
                if (initGeneration != generation || current.packageName != packageName) {
                    current
                } else {
                    current.copy(
                        dailyOpenCount = openCount,
                        breathingTotalSeconds = totalSeconds,
                        breathingSecondsRemaining = totalSeconds,
                        isBreathingReady = true,
                        isBreathingComplete = false
                    )
                }
            }

            for (remaining in totalSeconds downTo 1) {
                if (initGeneration != generation) return@launch
                _uiState.update { it.copy(breathingSecondsRemaining = remaining, isBreathingComplete = false) }
                delay(breathingTickMs)
            }
            if (initGeneration == generation) {
                _uiState.update { it.copy(breathingSecondsRemaining = 0, isBreathingComplete = true) }
            }
        }

        if (previewMode) {
            return
        }

        val store = retreatStatsStore
        val countLoader = weeklyRetreatCountOverride
        if (store != null || countLoader != null) {
            statsJob = activeScope.launch {
                val count = try {
                    countLoader?.invoke() ?: store?.getWeeklyRetreatCount() ?: 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed loading weekly retreat count")
                    0
                }
                _uiState.update { current ->
                    if (initGeneration != generation || current.packageName != packageName) {
                        current
                    } else {
                        current.copy(weeklyRetreatCount = count)
                    }
                }
            }
        }

        val provider = appTimerRemainingProvider
        if (provider != null && packageName.isNotBlank()) {
            timerJob = activeScope.launch(Dispatchers.IO) {
                val summary = try {
                    provider.getRemainingSummaryBlocking(packageName)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed reading app timer remaining summary for %s", packageName)
                    null
                }
                if (summary != null && summary.limitMinutes != null) {
                    _uiState.update { current ->
                        if (initGeneration != generation || current.packageName != packageName) {
                            current
                        } else {
                            current.copy(
                                dailyLimitMinutes = summary.limitMinutes,
                                dailyRemainingMinutes = summary.remainingMinutesCeil
                            )
                        }
                    }
                }
            }
        }
    }

    fun revealSessionOptions() {
        if (!_uiState.value.isBreathingComplete) return
        _uiState.update { it.copy(isDetailsRevealed = true) }
    }

    fun recordRetreatAndFinish(onDone: () -> Unit) {
        if (isRetreating || _uiState.value.isSessionStarted) return
        isRetreating = true
        val generation = initGeneration
        breathingJob?.cancel()
        submitJob?.cancel()
        if (_uiState.value.isPreviewMode) {
            if (initGeneration == generation) {
                _uiState.update { it.copy(isRetreated = true) }
                onDone()
            }
            return
        }
        activeScope.launch {
            try {
                withContext(NonCancellable) {
                    withTimeoutOrNull(250L) {
                        recordRetreatOverride?.invoke() ?: retreatStatsStore?.recordRetreat()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed recording Waqfa retreat")
            } finally {
                if (initGeneration == generation) {
                    _uiState.update { it.copy(isRetreated = true) }
                    onDone()
                }
            }
        }
    }

    fun setIntentType(type: WaqfaIntentType) {
        _uiState.update { it.copy(intentType = type, isDetailsRevealed = true) }
    }

    fun setReasonText(text: String) {
        val bounded = text.take(MAX_REASON_LENGTH)
        _uiState.update {
            it.copy(
                reasonText = bounded,
                reasonError = if (it.isReasonRequired && bounded.isNotBlank()) null else it.reasonError
            )
        }
    }

    fun setDurationMinutes(minutes: Int) {
        _uiState.update {
            it.copy(
                selectedDurationMinutes = minutes,
                isOpenSession = false
            )
        }
    }

    fun setOpenSession() {
        _uiState.update {
            it.copy(
                selectedDurationMinutes = 0,
                isOpenSession = true
            )
        }
    }

    fun setCustomDuration(minutes: Int) {
        val valid = minutes.coerceIn(1, 180)
        _uiState.update {
            it.copy(
                selectedDurationMinutes = valid,
                customDurationMinutes = valid,
                isOpenSession = false
            )
        }
    }

    fun submitSession(onSuccess: () -> Unit) {
        val state = _uiState.value
        if (!state.isBreathingComplete ||
            state.isSubmitting ||
            isRetreating ||
            state.isRetreated ||
            state.isSessionStarted ||
            state.packageName.isBlank()
        ) {
            return
        }

        if (state.isReasonRequired && state.reasonText.trim().isBlank()) {
            val errorMsg = getApplication<Application>().getString(com.drmohammed.antiporn.R.string.waqfa_reason_required_error)
            _uiState.update { it.copy(reasonError = errorMsg) }
            return
        }

        if (state.isPreviewMode) {
            _uiState.update { it.copy(isSubmitting = false, reasonError = null, isSessionStarted = true) }
            onSuccess()
            return
        }

        _uiState.update { it.copy(isSubmitting = true, reasonError = null) }
        val generation = initGeneration

        submitJob?.cancel()
        submitJob = activeScope.launch {
            try {
                val manager = sessionManager ?: throw IllegalStateException("WaqfaSessionManager unavailable")
                manager.startSession(
                    packageName = state.packageName,
                    appName = state.appName,
                    intentType = state.intentType,
                    reasonOrFeeling = state.reasonText.trim(),
                    durationMinutes = state.selectedDurationMinutes
                )
                if (initGeneration != generation || isRetreating) return@launch
                _uiState.update { it.copy(isSubmitting = false, isSessionStarted = true) }
                onSuccess()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed starting Waqfa session for %s", state.packageName)
                if (initGeneration == generation) {
                    _uiState.update { it.copy(isSubmitting = false) }
                }
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_WaqfaGateVM"
        const val BREATHING_DURATION_SECONDS = 4
        const val MAX_REASON_LENGTH = 500

        internal fun computeBreathingDurationSeconds(
            dailyOpenCount: Int,
            isProgressiveDelayEnabled: Boolean
        ): Int {
            if (!isProgressiveDelayEnabled || dailyOpenCount <= 1) {
                return BREATHING_DURATION_SECONDS
            }
            return when (dailyOpenCount) {
                2 -> 7
                3 -> 10
                4 -> 12
                else -> 15
            }
        }
    }
}
