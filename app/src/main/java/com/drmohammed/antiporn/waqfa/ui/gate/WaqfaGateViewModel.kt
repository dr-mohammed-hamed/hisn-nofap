package com.drmohammed.antiporn.waqfa.ui.gate

import android.app.Application
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.apptimer.model.AppTimerRemainingProvider
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.waqfa.data.WaqfaDailyOpenStatsStore
import com.drmohammed.antiporn.waqfa.data.WaqfaDhikrStats
import com.drmohammed.antiporn.waqfa.data.WaqfaDhikrStatsStore
import com.drmohammed.antiporn.waqfa.data.WaqfaRetreatStatsStore
import com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaDhikrOption
import com.drmohammed.antiporn.waqfa.model.WaqfaIntentType
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.drmohammed.antiporn.waqfa.model.WaqfaRapidTapAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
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
    val isPreviewMode: Boolean = false,
    val pauseMode: WaqfaPauseMode = WaqfaPauseMode.DHIKR_COUNTER,
    val dhikrPhrase: String = "",
    val dhikrCurrentCount: Int = 0,
    val dhikrTargetCount: Int = WaqfaConfig.DEFAULT_DHIKR_TARGET_COUNT,
    val showDhikrSlowDownHint: Boolean = false,
    val dhikrWarningToken: Int = 0,
    val dhikrHapticEnabled: Boolean = true,
    val dhikrRapidTapAction: WaqfaRapidTapAction = WaqfaRapidTapAction.IGNORE_RAPID_TAP,
    val dhikrRapidTapMessage: String = "",
    val showGateStatsDuringPause: Boolean = false,
    val dhikrLastTapIgnored: Boolean = false,
    val dhikrResetToken: Int = 0,
    val pendingRapidTapRetreat: Boolean = false
)

class WaqfaGateViewModel(
    application: Application,
    private val sessionManager: WaqfaSessionManager? = WaqfaSessionManager.getInstance(application),
    private val policyRepository: PolicyRepository? = PolicyRepository.getInstance(application),
    private val appTimerRemainingProvider: AppTimerRemainingProvider? = AppTimerRepository.getInstance(application),
    private val retreatStatsStore: WaqfaRetreatStatsStore? = WaqfaRetreatStatsStore(application),
    private val dailyOpenStatsStore: WaqfaDailyOpenStatsStore? = WaqfaDailyOpenStatsStore(application),
    private val dhikrStatsStore: WaqfaDhikrStatsStore? = WaqfaDhikrStatsStore(application)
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
    private val dhikrPaceLock = Any()
    private val dhikrPaceGuard = WaqfaDhikrPaceGuard()
    private val dhikrStatsLock = Any()
    private var recordedDhikrCount: Int = 0
    private var dhikrFlushJob: Job? = null
    private val dhikrFlushScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var dhikrSlowDownHideJob: Job? = null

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

    @VisibleForTesting
    internal var elapsedRealtimeProvider: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    @VisibleForTesting
    internal var dhikrRandomIndexProvider: (() -> Int)? = null

    @VisibleForTesting
    internal var addDhikrCountOverride: (suspend (Int) -> WaqfaDhikrStats)? = null

    @VisibleForTesting
    internal var dhikrSlowDownHideDelayMs: Long = 2500L

    @VisibleForTesting
    internal var dhikrPhraseResolver: ((WaqfaDhikrOption) -> String)? = null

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
        val previous = _uiState.value
        if (!previous.isPreviewMode && previous.pauseMode == WaqfaPauseMode.DHIKR_COUNTER) {
            flushPendingDhikrStats(previous.dhikrCurrentCount)
        }
        val generation = ++initGeneration
        initializedPackageName = packageName
        isRetreating = false
        statsJob?.cancel()
        timerJob?.cancel()
        submitJob?.cancel()
        dhikrSlowDownHideJob?.cancel()
        dhikrSlowDownHideJob = null
        synchronized(dhikrPaceLock) {
            dhikrPaceGuard.reset()
        }
        synchronized(dhikrStatsLock) {
            recordedDhikrCount = 0
        }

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
        val pauseMode = config.pauseMode
        val dhikrTarget = config.dhikrTargetCount.coerceIn(
            WaqfaConfig.MIN_DHIKR_TARGET_COUNT,
            WaqfaConfig.MAX_DHIKR_TARGET_COUNT
        )
        val resolvedDhikrPhrase = if (pauseMode == WaqfaPauseMode.DHIKR_COUNTER) {
            WaqfaDhikrOption.resolvePhrase(
                optionId = config.dhikrOptionId,
                customPhrase = config.dhikrCustomPhrase,
                randomIndex = dhikrRandomIndexProvider?.invoke(),
                resolver = dhikrPhraseResolver ?: ::resolveLocalizedDhikrPreset
            )
        } else {
            ""
        }
        if (pauseMode == WaqfaPauseMode.DHIKR_COUNTER) {
            synchronized(dhikrPaceLock) {
                dhikrPaceGuard.updateForPhrase(resolvedDhikrPhrase)
            }
        }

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
                isBreathingReady = pauseMode == WaqfaPauseMode.DHIKR_COUNTER,
                breathingTotalSeconds = BREATHING_DURATION_SECONDS,
                breathingSecondsRemaining = BREATHING_DURATION_SECONDS,
                dailyOpenCount = 0,
                isDetailsRevealed = false,
                weeklyRetreatCount = if (previewMode) 0 else it.weeklyRetreatCount,
                isPreviewMode = previewMode,
                pauseMode = pauseMode,
                dhikrPhrase = resolvedDhikrPhrase,
                dhikrCurrentCount = 0,
                dhikrTargetCount = dhikrTarget,
                showDhikrSlowDownHint = false,
                dhikrWarningToken = 0,
                dhikrHapticEnabled = config.dhikrHapticEnabled,
                dhikrRapidTapAction = config.dhikrRapidTapAction,
                dhikrRapidTapMessage = config.dhikrRapidTapMessage,
                showGateStatsDuringPause = config.showGateStatsDuringPause,
                dhikrLastTapIgnored = false,
                dhikrResetToken = 0,
                pendingRapidTapRetreat = false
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

            if (pauseMode == WaqfaPauseMode.DHIKR_COUNTER) {
                _uiState.update { current ->
                    if (initGeneration != generation || current.packageName != packageName) {
                        current
                    } else {
                        current.copy(
                            dailyOpenCount = openCount,
                            isBreathingReady = true
                        )
                    }
                }
                return@launch
            }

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

    fun onDhikrTap() {
        val snapshot = _uiState.value
        if (isRetreating ||
            snapshot.pendingRapidTapRetreat ||
            snapshot.isRetreated ||
            snapshot.isSessionStarted ||
            snapshot.isBreathingComplete ||
            snapshot.pauseMode != WaqfaPauseMode.DHIKR_COUNTER ||
            snapshot.dhikrCurrentCount >= snapshot.dhikrTargetCount
        ) {
            return
        }

        val generation = initGeneration
        val tapElapsedMs = elapsedRealtimeProvider()
        var appliedCount = -1
        var didComplete = false
        var didWarn = false
        var didTriggerRetreat = false
        var isPreview = snapshot.isPreviewMode

        synchronized(dhikrPaceLock) {
            val current = _uiState.value
            if (initGeneration != generation ||
                isRetreating ||
                current.pendingRapidTapRetreat ||
                current.isRetreated ||
                current.isSessionStarted ||
                current.isBreathingComplete ||
                current.pauseMode != WaqfaPauseMode.DHIKR_COUNTER ||
                current.dhikrCurrentCount >= current.dhikrTargetCount
            ) {
                return
            }

            val pace = dhikrPaceGuard.evaluateTap(tapElapsedMs)
            isPreview = current.isPreviewMode

            var nextCount = current.dhikrCurrentCount
            var nextCompleted = current.isBreathingComplete
            var nextLastIgnored = current.dhikrLastTapIgnored
            var nextResetToken = current.dhikrResetToken
            var nextPendingRetreat = current.pendingRapidTapRetreat
            var nextShowHint = current.showDhikrSlowDownHint
            var nextWarningToken = current.dhikrWarningToken

            when (current.dhikrRapidTapAction) {
                WaqfaRapidTapAction.WARN_ONLY -> {
                    nextCount = current.dhikrCurrentCount + 1
                    nextCompleted = nextCount >= current.dhikrTargetCount
                    nextLastIgnored = false
                    nextShowHint = when {
                        nextCompleted -> false
                        pace.shouldWarn -> true
                        else -> current.showDhikrSlowDownHint
                    }
                    if (pace.shouldWarn && !nextCompleted) {
                        nextWarningToken = current.dhikrWarningToken + 1
                    }
                    appliedCount = nextCount
                    didComplete = nextCompleted
                    didWarn = pace.shouldWarn && !nextCompleted
                }

                WaqfaRapidTapAction.IGNORE_RAPID_TAP -> {
                    if (pace.isRapid) {
                        val shouldBumpToken = pace.shouldWarn || !current.dhikrLastTapIgnored
                        nextLastIgnored = true
                        nextShowHint = true
                        if (shouldBumpToken) {
                            nextWarningToken = current.dhikrWarningToken + 1
                        }
                        appliedCount = current.dhikrCurrentCount
                        didComplete = false
                        didWarn = true
                    } else {
                        nextCount = current.dhikrCurrentCount + 1
                        nextCompleted = nextCount >= current.dhikrTargetCount
                        nextLastIgnored = false
                        if (nextCompleted) nextShowHint = false
                        appliedCount = nextCount
                        didComplete = nextCompleted
                        didWarn = false
                    }
                }

                WaqfaRapidTapAction.RESET_COUNT -> {
                    if (pace.shouldWarn) {
                        dhikrPaceGuard.reset()
                        nextCount = 0
                        nextLastIgnored = false
                        nextResetToken = current.dhikrResetToken + 1
                        nextShowHint = true
                        nextWarningToken = current.dhikrWarningToken + 1
                        appliedCount = 0
                        didComplete = false
                        didWarn = true
                    } else {
                        nextCount = current.dhikrCurrentCount + 1
                        nextCompleted = nextCount >= current.dhikrTargetCount
                        nextLastIgnored = false
                        if (nextCompleted) nextShowHint = false
                        appliedCount = nextCount
                        didComplete = nextCompleted
                        didWarn = false
                    }
                }

                WaqfaRapidTapAction.RETREAT_HOME -> {
                    if (pace.shouldWarn) {
                        nextLastIgnored = false
                        nextPendingRetreat = true
                        nextShowHint = true
                        nextWarningToken = current.dhikrWarningToken + 1
                        appliedCount = current.dhikrCurrentCount
                        didComplete = false
                        didWarn = true
                        didTriggerRetreat = true
                    } else {
                        nextCount = current.dhikrCurrentCount + 1
                        nextCompleted = nextCount >= current.dhikrTargetCount
                        nextLastIgnored = false
                        if (nextCompleted) nextShowHint = false
                        appliedCount = nextCount
                        didComplete = nextCompleted
                        didWarn = false
                    }
                }
            }

            _uiState.update { latest ->
                if (initGeneration != generation ||
                    isRetreating ||
                    latest.isSessionStarted ||
                    latest.isRetreated
                ) {
                    latest
                } else {
                    latest.copy(
                        dhikrCurrentCount = nextCount,
                        isBreathingComplete = nextCompleted,
                        dhikrLastTapIgnored = nextLastIgnored,
                        dhikrResetToken = nextResetToken,
                        pendingRapidTapRetreat = nextPendingRetreat,
                        showDhikrSlowDownHint = nextShowHint,
                        dhikrWarningToken = nextWarningToken
                    )
                }
            }
        }

        if (appliedCount < 0) return

        if (didComplete) {
            dhikrSlowDownHideJob?.cancel()
            dhikrSlowDownHideJob = null
            if (!isPreview) {
                flushPendingDhikrStats(appliedCount)
            }
        } else if (didWarn && !didTriggerRetreat) {
            dhikrSlowDownHideJob?.cancel()
            dhikrSlowDownHideJob = activeScope.launch {
                delay(dhikrSlowDownHideDelayMs)
                if (initGeneration == generation) {
                    _uiState.update { current ->
                        if (initGeneration == generation) {
                            current.copy(showDhikrSlowDownHint = false)
                        } else {
                            current
                        }
                    }
                }
            }
        }
    }

    /**
     * Flushes any unpersisted dhikr taps for the current non-preview DHIKR_COUNTER session.
     * Safe to invoke from `onStop()` (when not changing configurations) and `onCleared()`.
     */
    fun flushPendingDhikrStatsIfNeeded() {
        val snapshot = _uiState.value
        if (snapshot.isPreviewMode || snapshot.pauseMode != WaqfaPauseMode.DHIKR_COUNTER) return
        flushPendingDhikrStats(snapshot.dhikrCurrentCount)
    }

    private fun computePendingDhikrDelta(currentCount: Int): Int = synchronized(dhikrStatsLock) {
        val delta = (currentCount - recordedDhikrCount).coerceAtLeast(0)
        if (delta > 0) {
            recordedDhikrCount = currentCount
        }
        delta
    }

    private fun rollbackDhikrDelta(generation: Long, delta: Int) {
        if (delta <= 0) return
        synchronized(dhikrStatsLock) {
            if (initGeneration == generation) {
                recordedDhikrCount = (recordedDhikrCount - delta).coerceAtLeast(0)
            }
        }
    }

    private fun flushPendingDhikrStats(currentCount: Int) {
        val generation = initGeneration
        val delta = computePendingDhikrDelta(currentCount)
        if (delta <= 0) return
        val override = addDhikrCountOverride
        val store = dhikrStatsStore
        if (override == null && store == null) return
        val previousFlush = dhikrFlushJob
        val flushScope = coroutineScopeOverride ?: dhikrFlushScope
        dhikrFlushJob = flushScope.launch {
            previousFlush?.join()
            val succeeded = try {
                withContext(NonCancellable) {
                    val result = withTimeoutOrNull(250L) {
                        override?.invoke(delta) ?: store?.addCount(delta)
                    }
                    if (result == null) {
                        Timber.tag(TAG).w("Timed out recording Waqfa dhikr stats (delta=%d)", delta)
                    }
                    result != null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed recording Waqfa dhikr stats")
                false
            }
            if (!succeeded) {
                rollbackDhikrDelta(generation, delta)
            }
        }
    }

    private fun resolveLocalizedDhikrPreset(option: WaqfaDhikrOption): String {
        val resId = when (option) {
            WaqfaDhikrOption.SUBHANALLAH -> R.string.waqfa_dhikr_preset_subhanallah
            WaqfaDhikrOption.ALHAMDULILLAH -> R.string.waqfa_dhikr_preset_alhamdulillah
            WaqfaDhikrOption.LA_ILAHA_ILLALLAH -> R.string.waqfa_dhikr_preset_la_ilaha_illallah
            WaqfaDhikrOption.ALLAHU_AKBAR -> R.string.waqfa_dhikr_preset_allahu_akbar
            WaqfaDhikrOption.SALAWAT -> R.string.waqfa_dhikr_preset_salawat
            WaqfaDhikrOption.RANDOM,
            WaqfaDhikrOption.CUSTOM -> R.string.waqfa_dhikr_preset_subhanallah
        }
        return try {
            getApplication<Application>().getString(resId)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving localized dhikr string for %s", option.id)
            option.defaultPhrase.ifBlank { WaqfaDhikrOption.SUBHANALLAH.defaultPhrase }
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
        dhikrSlowDownHideJob?.cancel()
        dhikrSlowDownHideJob = null
        val stateSnapshot = _uiState.value
        if (stateSnapshot.isPreviewMode) {
            if (initGeneration == generation) {
                _uiState.update { it.copy(isRetreated = true) }
                onDone()
            }
            return
        }
        val dhikrDelta = if (stateSnapshot.pauseMode == WaqfaPauseMode.DHIKR_COUNTER) {
            computePendingDhikrDelta(stateSnapshot.dhikrCurrentCount)
        } else {
            0
        }
        val dhikrOverride = addDhikrCountOverride
        val dhikrStore = dhikrStatsStore
        val pendingFlush = dhikrFlushJob
        activeScope.launch {
            try {
                withContext(NonCancellable) {
                    if (pendingFlush != null) {
                        withTimeoutOrNull(250L) { pendingFlush.join() }
                    }
                    if (dhikrDelta > 0 && (dhikrOverride != null || dhikrStore != null)) {
                        val dhikrSaved = try {
                            val res = withTimeoutOrNull(250L) {
                                dhikrOverride?.invoke(dhikrDelta) ?: dhikrStore?.addCount(dhikrDelta)
                            }
                            if (res == null) {
                                Timber.tag(TAG).w("Timed out recording partial Waqfa dhikr stats on retreat")
                            }
                            res != null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.tag(TAG).w(e, "Failed recording partial Waqfa dhikr stats on retreat")
                            false
                        }
                        if (!dhikrSaved) {
                            rollbackDhikrDelta(generation, dhikrDelta)
                        }
                    }
                    val retreatRes = withTimeoutOrNull(250L) {
                        recordRetreatOverride?.invoke() ?: retreatStatsStore?.recordRetreat()
                    }
                    if (retreatRes == null) {
                        Timber.tag(TAG).w("Timed out recording Waqfa retreat stat")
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
                dhikrFlushJob?.let { pendingFlush ->
                    withTimeoutOrNull(250L) { pendingFlush.join() }
                }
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

    override fun onCleared() {
        flushPendingDhikrStatsIfNeeded()
        super.onCleared()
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
