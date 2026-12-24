package com.drmohammed.antiporn.ui.settings

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorDecision
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorPolicyStore
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.service.AiAcceleratorProbeCoordinator
import com.drmohammed.antiporn.ai.service.AiInferenceCoordinator
import com.drmohammed.antiporn.ai.service.ScreenAiProjectionService
import com.drmohammed.antiporn.cloud.auth.GoogleAuthManager
import com.drmohammed.antiporn.core.engine.DeactivationDelayTier
import com.drmohammed.antiporn.core.engine.DeactivationSafetyConfigSnapshot
import com.drmohammed.antiporn.core.engine.DeactivationSafetyPolicy
import com.drmohammed.antiporn.core.engine.DeactivationSafetyStore
import com.drmohammed.antiporn.core.engine.DeactivationWindowPhase
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.engine.TierChangeDecision
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ota.channel.OtaChannelManager
import com.drmohammed.antiporn.ota.model.OtaUpdateState
import com.drmohammed.antiporn.ota.model.OtaVersionInfo
import com.drmohammed.antiporn.ota.repository.OtaRepository
import com.drmohammed.antiporn.waqf.repository.WaqfRepository
import com.drmohammed.antiporn.work.BetaTelemetryUploadWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ViewModel for SettingsFragment.
 * Manages Screen AI status, OTA updates, Device Owner state, and Google account authentication.
 */
class SettingsViewModel(
    application: Application,
    private val otaRepository: OtaRepository? = OtaRepository.getInstance(application),
    private val googleAuthManager: GoogleAuthManager? = GoogleAuthManager.getInstance(application),
    private val accountabilityRepo: AccountabilityRepository? = AccountabilityRepository.getInstance(application),
    private val policyRepository: PolicyRepository = PolicyRepository.getInstance(application),
    private val waqfRepository: WaqfRepository? = WaqfRepository.getInstance(application),
    private val coroutineScopeOverride: CoroutineScope? = null
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private val activeScope: CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    private val aiRefreshMutex = Mutex()
    private val aiTickerLock = Any()
    private var aiTickerObserverCount = 0
    private var aiMetricsTickerJob: Job? = null
    private val gpuReprobeInFlight = AtomicBoolean(false)
    private val autoExpireInFlight = AtomicBoolean(false)

    @VisibleForTesting
    internal var deactivationSafetySnapshotProvider: (Long) -> DeactivationSafetyConfigSnapshot = { nowMs ->
        DeactivationSafetyStore(getApplication()).getSnapshot(nowMs)
    }

    @VisibleForTesting
    internal var deactivationTierChangeHandler: (DeactivationDelayTier, Long) -> TierChangeDecision = { target, nowMs ->
        DeactivationSafetyStore(getApplication()).requestTierChange(target, nowMs)
    }

    @VisibleForTesting
    internal var deactivationReductionCanceller: () -> Unit = {
        DeactivationSafetyStore(getApplication()).cancelPendingReduction()
    }

    @VisibleForTesting
    internal var deactivationAutoCanceller: suspend () -> Result<Unit> = {
        policyRepository.cancelDeviceOwnerDeactivation()
    }

    @VisibleForTesting
    internal var trustedTimeReadyProvider: () -> Boolean = { TrustedTimeProvider.isTrusted() }

    @VisibleForTesting
    internal var trustedTimeSyncer: suspend (Application) -> Unit = { app ->
        TrustedTimeProvider.syncNow(app, force = true)
    }

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var mainDispatcher: CoroutineDispatcher = Dispatchers.Main

    @VisibleForTesting
    internal var currentPolicyProvider: () -> DevicePolicyBundle = { policyRepository.getCurrentPolicy() }

    @VisibleForTesting
    internal var policyFlowProvider: () -> Flow<DevicePolicyBundle> = { policyRepository.currentPolicyFlow }

    @VisibleForTesting
    internal var selfPolicyPatcher: suspend ((DevicePolicyBundle) -> DevicePolicyBundle) -> DevicePolicyBundle? = { transform ->
        policyRepository.mergeAndSaveSelfPolicyPatch(requireDeviceOwner = false, transform = transform)
    }

    @VisibleForTesting
    internal var isDeviceOwnerProvider: (Context) -> Boolean = { ProtectionEngine.isDeviceOwner(it) }

    @VisibleForTesting
    internal var trustedTimeProvider: (Context) -> Long = { TrustedTimeProvider.currentTimeMillis(it) }

    @VisibleForTesting
    internal var projectionRunningProvider: () -> Boolean = { ScreenAiProjectionService.isRunning }

    @VisibleForTesting
    internal var standaloneActiveProvider: () -> Boolean = { HisnAccessibilityService.isStandaloneAiActive }

    @VisibleForTesting
    internal var projectionInitErrorProvider: () -> String = { ScreenAiProjectionService.initError }

    @VisibleForTesting
    internal var standaloneInitErrorProvider: () -> String = { HisnAccessibilityService.standaloneAiInitError }

    @VisibleForTesting
    internal var projectionFpsProvider: () -> Float = { ScreenAiProjectionService.currentFps }

    @VisibleForTesting
    internal var standaloneFpsProvider: () -> Float = { HisnAccessibilityService.standaloneFps }

    @VisibleForTesting
    internal var projectionLastDetectionProvider: () -> ScreenAiProjectionService.Companion.LastDetection =
        { ScreenAiProjectionService.lastDetection }

    @VisibleForTesting
    internal var standaloneLastDetectionProvider: () -> ScreenAiProjectionService.Companion.LastDetection =
        { HisnAccessibilityService.standaloneLastDetection }

    @VisibleForTesting
    internal var modelNameProvider: () -> String = { ScreenAiProjectionService.modelName }

    @VisibleForTesting
    internal var standbyHealthyProvider: (Context) -> Boolean = { OnDemandA11yController.isStandbyHealthy(it) }

    @VisibleForTesting
    internal var metricsSnapshotProvider: () -> VisionAiMetricsSnapshot = {
        AiInferenceCoordinator.activeInstance?.getMetricsSnapshot()
            ?: HisnAccessibilityService.standaloneMetricsSnapshot
    }

    @VisibleForTesting
    internal var acceleratorDecisionProvider: (Context) -> AiAcceleratorDecision = {
        AiAcceleratorPolicyStore.readDecision(it)
    }

    private val defaultResetForReprobe: (Context) -> AiAcceleratorDecision = {
        AiAcceleratorPolicyStore.resetForReprobe(it)
    }

    private val defaultEnsureProbed: (Context, (AiAcceleratorDecision) -> Unit) -> Unit = { ctx, onComplete ->
        AiAcceleratorProbeCoordinator.ensureProbedIfNeeded(ctx, onComplete)
    }

    @VisibleForTesting
    internal var resetForReprobeProvider: (Context) -> AiAcceleratorDecision = defaultResetForReprobe

    @VisibleForTesting
    internal var ensureProbedProvider: (Context, (AiAcceleratorDecision) -> Unit) -> Unit = defaultEnsureProbed

    @VisibleForTesting
    internal var reprobeWatchdogTimeoutMs: Long = DEFAULT_REPROBE_WATCHDOG_TIMEOUT_MS

    @VisibleForTesting
    internal var activeCoordinatorProvider: () -> AiInferenceCoordinator? = {
        AiInferenceCoordinator.activeInstance
    }

    init {
        if (coroutineScopeOverride == null) {
            loadAppVersion()
            observeOtaUpdates()
            observePolicy()
            observeAiEngineState()
            startCountdownTicker()
            refreshAll()
        }
    }

    private fun observeAiEngineState() {
        activeScope.launch {
            ScreenAiProjectionService.isRunningFlow.collect {
                refreshAiState()
            }
        }
        activeScope.launch {
            HisnAccessibilityService.isStandaloneAiActiveFlow.collect {
                refreshAiState()
            }
        }
        activeScope.launch {
            HisnAccessibilityService.standaloneAiInitErrorFlow.collect {
                refreshAiState()
            }
        }
    }

    private fun startCountdownTicker() {
        activeScope.launch {
            while (true) {
                if (_uiState.value.isDeactivationPending) {
                    val state = _uiState.value
                    if (state.deactivationUnlockAt != null) {
                        val app = getApplication<Application>()
                        val now = trustedTimeProvider(app)
                        val window = DeactivationSafetyPolicy.evaluateWindow(
                            status = DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                            unlockAt = state.deactivationUnlockAt,
                            nowMs = now
                        )
                        if (window.phase == DeactivationWindowPhase.EXPIRED) {
                            triggerAutoCancelExpiredDeactivation()
                            _uiState.update {
                                it.copy(
                                    isDeactivationPending = false,
                                    deactivationUnlockAt = null,
                                    deactivationWindowPhase = DeactivationWindowPhase.IDLE,
                                    remainingDeactivationMs = 0L,
                                    remainingExecutionWindowMs = 0L
                                )
                            }
                        } else if (
                            window.phase != state.deactivationWindowPhase ||
                            window.remainingCooldownMs != state.remainingDeactivationMs ||
                            window.remainingExecutionWindowMs != state.remainingExecutionWindowMs
                        ) {
                            _uiState.update {
                                it.copy(
                                    deactivationWindowPhase = window.phase,
                                    remainingDeactivationMs = window.remainingCooldownMs,
                                    remainingExecutionWindowMs = window.remainingExecutionWindowMs
                                )
                            }
                        }
                    }
                    kotlinx.coroutines.delay(1000L)
                } else {
                    _uiState.first { it.isDeactivationPending }
                }
            }
        }
    }

    private fun triggerAutoCancelExpiredDeactivation() {
        if (!autoExpireInFlight.compareAndSet(false, true)) return
        activeScope.launch(ioDispatcher) {
            try {
                val result = deactivationAutoCanceller()
                if (result.isFailure) {
                    Timber.tag(TAG).w(
                        result.exceptionOrNull(),
                        "Auto-cancel expired deactivation request returned failure"
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed auto-cancelling expired deactivation request")
            } finally {
                autoExpireInFlight.set(false)
            }
        }
    }

    private fun applyDeactivationState(
        policy: DevicePolicyBundle,
        now: Long,
        safetyConfig: DeactivationSafetyConfigSnapshot,
        isDo: Boolean? = null
    ) {
        val window = DeactivationSafetyPolicy.evaluateWindow(
            status = policy.deactivationStatus,
            unlockAt = policy.deactivationUnlockAt,
            nowMs = now
        )
        val isAiLocked = policy.isSupervised && !policy.isSelfControlAllowed
        if (window.phase == DeactivationWindowPhase.EXPIRED) {
            triggerAutoCancelExpiredDeactivation()
            _uiState.update { current ->
                current.copy(
                    isAiControlLocked = isAiLocked,
                    isAiEnabledInPolicy = policy.isScreenAiEnabledGlobally,
                    aiSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(policy.screenAiSensitivity),
                    isDeviceOwner = isDo ?: current.isDeviceOwner,
                    isSupervised = policy.isSupervised,
                    isSelfControlAllowed = policy.isSelfControlAllowed,
                    isDeactivationPending = false,
                    deactivationUnlockAt = null,
                    deactivationWindowPhase = DeactivationWindowPhase.IDLE,
                    remainingDeactivationMs = 0L,
                    remainingExecutionWindowMs = 0L,
                    deactivationDelayTier = safetyConfig.effectiveTier,
                    pendingDelayReductionTier = safetyConfig.pendingReductionTier,
                    pendingDelayReductionAt = safetyConfig.pendingReductionAt
                )
            }
            return
        }
        val isPending = window.phase == DeactivationWindowPhase.COOLING_DOWN ||
            window.phase == DeactivationWindowPhase.READY_TO_EXECUTE
        _uiState.update { current ->
            current.copy(
                isAiControlLocked = isAiLocked,
                isAiEnabledInPolicy = policy.isScreenAiEnabledGlobally,
                aiSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(policy.screenAiSensitivity),
                isDeviceOwner = isDo ?: current.isDeviceOwner,
                isSupervised = policy.isSupervised,
                isSelfControlAllowed = policy.isSelfControlAllowed,
                isDeactivationPending = isPending,
                deactivationUnlockAt = policy.deactivationUnlockAt,
                deactivationWindowPhase = window.phase,
                remainingDeactivationMs = window.remainingCooldownMs,
                remainingExecutionWindowMs = window.remainingExecutionWindowMs,
                deactivationDelayTier = safetyConfig.effectiveTier,
                pendingDelayReductionTier = safetyConfig.pendingReductionTier,
                pendingDelayReductionAt = safetyConfig.pendingReductionAt
            )
        }
    }

    @VisibleForTesting
    internal fun observePolicy() {
        activeScope.launch {
            policyFlowProvider().collect { policy ->
                val app = getApplication<Application>()
                val now = trustedTimeProvider(app)
                val (isDo, safetyConfig) = withContext(ioDispatcher) {
                    isDeviceOwnerProvider(app) to deactivationSafetySnapshotProvider(now)
                }
                applyDeactivationState(
                    policy = policy,
                    now = now,
                    safetyConfig = safetyConfig,
                    isDo = isDo
                )
                withContext(ioDispatcher) {
                    loadAiStateOnce(policyOverride = policy)
                }
            }
        }
    }

    private fun loadAppVersion() {
        val app = getApplication<Application>()
        activeScope.launch(ioDispatcher) {
            try {
                val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    app.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    app.packageManager.getPackageInfo(app.packageName, 0)
                }
                val code = PackageInfoCompat.getLongVersionCode(packageInfo)
                val name = packageInfo.versionName ?: "1.0"
                _uiState.update { it.copy(appVersionName = name, appVersionCode = code) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error resolving app version")
            }
        }
    }

    private fun observeOtaUpdates() {
        val repo = otaRepository ?: return
        activeScope.launch {
            repo.updateState.collect { otaState ->
                _uiState.update { it.copy(otaState = otaState) }
            }
        }
    }

    /**
     * Refreshes AI, Google Auth, Device Owner statuses, and Device Display Name in batch.
     */
    fun refreshAll() {
        refreshDisplayName()
        refreshAiState()
        refreshGoogleState()
        refreshDeviceOwnerState()
        refreshBetaChannelState()
    }

    fun refreshBetaChannelState() {
        val enabled = OtaChannelManager.isBetaEnabled(getApplication())
        _uiState.update { it.copy(isBetaChannelEnabled = enabled) }
    }

    fun setBetaChannelEnabled(enabled: Boolean) {
        val app = getApplication<Application>()
        OtaChannelManager.setBetaEnabled(app, enabled)
        if (enabled) {
            BetaTelemetryUploadWorker.schedule(app)
        } else {
            BetaTelemetryUploadWorker.cancel(app)
        }
        _uiState.update { it.copy(isBetaChannelEnabled = enabled) }
    }

    fun refreshDisplayName() {
        val name = accountabilityRepo?.getMyDisplayName().orEmpty()
        _uiState.update { it.copy(myDisplayName = name) }
    }

    fun setMyDisplayName(name: String, onResult: ((Result<Unit>) -> Unit)? = null) {
        val repo = accountabilityRepo ?: run {
            onResult?.invoke(Result.failure(IllegalStateException("AccountabilityRepository unavailable")))
            return
        }
        activeScope.launch(ioDispatcher) {
            val result = repo.setMyDisplayName(name)
            withContext(Dispatchers.Main) {
                if (result.isSuccess) {
                    _uiState.update { it.copy(myDisplayName = name) }
                }
                onResult?.invoke(result)
            }
        }
    }

    fun refreshAiState() {
        activeScope.launch(ioDispatcher) {
            loadAiStateOnce()
        }
    }

    /**
     * Starts a lightweight 1s live metrics ticker while a diagnostics sheet is STARTED.
     * Ref-counted so multiple observers never leak or duplicate loops, and zero overhead when closed.
     */
    fun startAiMetricsTicker() {
        synchronized(aiTickerLock) {
            aiTickerObserverCount++
            if (aiMetricsTickerJob?.isActive != true) {
                aiMetricsTickerJob?.cancel()
                aiMetricsTickerJob = activeScope.launch(ioDispatcher) {
                    while (isActive) {
                        loadAiStateOnce()
                        delay(AI_METRICS_TICK_MS)
                    }
                }
            }
        }
    }

    fun stopAiMetricsTicker() {
        synchronized(aiTickerLock) {
            if (aiTickerObserverCount > 0) {
                aiTickerObserverCount--
            }
            if (aiTickerObserverCount == 0) {
                aiMetricsTickerJob?.cancel()
                aiMetricsTickerJob = null
            }
        }
    }

    @VisibleForTesting
    internal fun isAiMetricsTickerActive(): Boolean =
        synchronized(aiTickerLock) { aiMetricsTickerJob?.isActive == true }

    @VisibleForTesting
    internal fun aiTickerObserverCountForTest(): Int =
        synchronized(aiTickerLock) { aiTickerObserverCount }

    enum class AiSensitivitySaveResult {
        SAVED,
        LOCKED,
        FAILED
    }

    fun setAiSensitivity(
        sensitivity: String,
        onResult: ((AiSensitivitySaveResult) -> Unit)? = null
    ) {
        val normalized = DevicePolicyBundle.normalizeScreenAiSensitivity(sensitivity)
        activeScope.launch(ioDispatcher) {
            val currentPolicy = currentPolicyProvider()
            if (currentPolicy.isSupervised && !currentPolicy.isSelfControlAllowed) {
                _uiState.update {
                    it.copy(
                        isAiControlLocked = true,
                        aiSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(currentPolicy.screenAiSensitivity)
                    )
                }
                if (onResult != null) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                        onResult(AiSensitivitySaveResult.LOCKED)
                    }
                }
                return@launch
            }
            val saved = selfPolicyPatcher { latest ->
                latest.copy(screenAiSensitivity = normalized)
            }
            val outcome = if (saved != null) {
                val appliedSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(saved.screenAiSensitivity)
                activeCoordinatorProvider()?.applySensitivityProfile(appliedSensitivity)
                _uiState.update {
                    it.copy(
                        aiSensitivity = appliedSensitivity,
                        isAiEnabledInPolicy = saved.isScreenAiEnabledGlobally
                    )
                }
                AiSensitivitySaveResult.SAVED
            } else {
                loadAiStateOnce()
                AiSensitivitySaveResult.FAILED
            }
            if (onResult != null) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    onResult(outcome)
                }
            }
        }
    }

    fun triggerGpuReprobe() {
        if (!gpuReprobeInFlight.compareAndSet(false, true)) return
        _uiState.update {
            it.copy(
                isGpuReprobeInProgress = true,
                aiProbeStatus = AiProbeStatus.PROBING.name,
                aiProbeReason = com.drmohammed.antiporn.ai.core.inference.AiProbeReason.NONE.name
            )
        }
        val completed = AtomicBoolean(false)
        var watchdogJob: Job? = null
        val finishReprobe: (AiAcceleratorDecision?) -> Unit = { decision ->
            if (completed.compareAndSet(false, true)) {
                watchdogJob?.cancel()
                if (decision != null) {
                    activeCoordinatorProvider()?.onProbeCompleted(decision)
                }
                gpuReprobeInFlight.set(false)
                _uiState.update { it.copy(isGpuReprobeInProgress = false) }
                refreshAiState()
            }
        }

        watchdogJob = activeScope.launch(ioDispatcher) {
            delay(reprobeWatchdogTimeoutMs)
            Timber.tag(TAG).w("GPU reprobe watchdog timed out after %d ms", reprobeWatchdogTimeoutMs)
            finishReprobe(null)
        }

        activeScope.launch(ioDispatcher) {
            val app = getApplication<Application>()
            try {
                if (resetForReprobeProvider === defaultResetForReprobe &&
                    ensureProbedProvider === defaultEnsureProbed
                ) {
                    AiAcceleratorProbeCoordinator.resetAndReprobe(app) { decision ->
                        finishReprobe(decision)
                    }
                } else {
                    resetForReprobeProvider(app)
                    ensureProbedProvider(app) { decision ->
                        finishReprobe(decision)
                    }
                }
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    watchdogJob.cancel()
                    gpuReprobeInFlight.set(false)
                    _uiState.update { it.copy(isGpuReprobeInProgress = false) }
                    throw e
                }
                Timber.tag(TAG).e(e, "Failed triggering GPU acceleration reprobe")
                finishReprobe(null)
            }
        }
    }

    private suspend fun loadAiStateOnce(policyOverride: DevicePolicyBundle? = null) {
        aiRefreshMutex.withLock {
            val app = getApplication<Application>()
            val policy = policyOverride ?: currentPolicyProvider()
            val isProjectionRunning = projectionRunningProvider()
            val isStandalone = standaloneActiveProvider()
            val engineActive = isProjectionRunning || isStandalone
            val standbyHealthy = if (policy.isScreenAiEnabledGlobally) {
                runCatching { standbyHealthyProvider(app) }.getOrDefault(false)
            } else {
                false
            }
            val isStandbyReady = policy.isScreenAiEnabledGlobally && !engineActive && standbyHealthy
            val isRunning = engineActive || isStandbyReady
            val isAiLocked = policy.isSupervised && !policy.isSelfControlAllowed
            val initError = projectionInitErrorProvider().ifBlank { standaloneInitErrorProvider() }
            val snapshot = metricsSnapshotProvider()
            val decision = runCatching { acceleratorDecisionProvider(app) }.getOrNull()

            val fps = if (isProjectionRunning) {
                projectionFpsProvider()
            } else {
                val standaloneFps = standaloneFpsProvider()
                if (standaloneFps > 0f) standaloneFps else snapshot.effectiveFps
            }
            val lastDetection = if (isProjectionRunning) {
                projectionLastDetectionProvider()
            } else {
                standaloneLastDetectionProvider()
            }
            val modelName = modelNameProvider()

            val resolvedCaptureMode = when {
                engineActive && snapshot.mode.isNotBlank() && snapshot.mode != "IDLE" -> snapshot.mode
                isProjectionRunning -> "MEDIA_PROJECTION"
                isStandalone -> "STANDALONE_A11Y"
                else -> "IDLE"
            }

            val resolvedDelegate = when {
                engineActive && snapshot.delegateName.isNotBlank() && snapshot.delegateName != "UNKNOWN" ->
                    snapshot.delegateName
                decision?.status == AiProbeStatus.GPU_FP16_VERIFIED -> "GPU_FP16"
                decision?.status == AiProbeStatus.GPU_FP32_VERIFIED -> "GPU_FP32"
                decision?.status == AiProbeStatus.XNNPACK_ONLY -> "XNNPACK"
                else -> snapshot.delegateName.ifBlank { "UNKNOWN" }
            }

            val resolvedProbeStatus = when {
                engineActive && snapshot.probeStatus.isNotBlank() && snapshot.probeStatus != "UNKNOWN" ->
                    snapshot.probeStatus
                decision != null -> decision.status.name
                else -> snapshot.probeStatus
            }
            val resolvedProbeReason = when {
                engineActive && snapshot.probeReason.isNotBlank() && snapshot.probeReason != "NONE" ->
                    snapshot.probeReason
                decision != null -> decision.reason.name
                else -> snapshot.probeReason
            }
            val resolvedGpuMs = if (snapshot.benchmarkGpuMs > 0L) snapshot.benchmarkGpuMs else (decision?.gpuMedianMs ?: 0L)
            val resolvedXnnpackMs = if (snapshot.benchmarkXnnpackMs > 0L) snapshot.benchmarkXnnpackMs else (decision?.xnnpackMedianMs ?: 0L)
            val normalizedSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(policy.screenAiSensitivity)

            _uiState.update { current ->
                current.copy(
                    isAiRunning = isRunning,
                    isAiEngineActiveNow = engineActive,
                    isAiStandbyReady = isStandbyReady,
                    isAiEnabledInPolicy = policy.isScreenAiEnabledGlobally,
                    isAiControlLocked = isAiLocked,
                    aiInitError = initError,
                    aiFps = fps,
                    aiLastDetectionLabel = lastDetection.label,
                    aiLastDetectionConfidence = lastDetection.confidence,
                    aiModelName = modelName,
                    aiCaptureMode = resolvedCaptureMode,
                    aiDelegateName = resolvedDelegate,
                    aiAvgInferenceMs = snapshot.avgInferenceMs,
                    aiAvgCaptureMs = snapshot.avgCaptureMs,
                    aiProbeStatus = resolvedProbeStatus,
                    aiProbeReason = resolvedProbeReason,
                    aiBenchmarkGpuMs = resolvedGpuMs,
                    aiBenchmarkXnnpackMs = resolvedXnnpackMs,
                    aiSkippedStaticFrames = snapshot.skippedStaticFrames,
                    aiSkippedTextFrames = snapshot.skippedTextOnlyFrames,
                    aiSensitivity = normalizedSensitivity
                )
            }
        }
    }

    fun refreshGoogleState() {
        val isLinked = googleAuthManager?.isLinkedWithGoogle() ?: false
        val email = googleAuthManager?.getLinkedEmail()
        _uiState.update { current ->
            current.copy(
                isGoogleLinked = isLinked,
                googleAccountEmail = email
            )
        }
    }

    fun refreshDeviceOwnerState() {
        val app = getApplication<Application>()
        val isDo = isDeviceOwnerProvider(app)
        val policy = currentPolicyProvider()
        val now = trustedTimeProvider(app)
        val fallback = _uiState.value.let {
            DeactivationSafetyConfigSnapshot(
                effectiveTier = it.deactivationDelayTier,
                pendingReductionTier = it.pendingDelayReductionTier,
                pendingReductionAt = it.pendingDelayReductionAt
            )
        }
        val safetyConfig = runCatching { deactivationSafetySnapshotProvider(now) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(fallback)
        applyDeactivationState(
            policy = policy,
            now = now,
            safetyConfig = safetyConfig,
            isDo = isDo
        )
    }

    fun changeDeactivationDelayTier(
        targetTier: DeactivationDelayTier,
        onResult: (Result<TierChangeDecision>) -> Unit
    ) {
        activeScope.launch(ioDispatcher) {
            val app = getApplication<Application>()
            if (!trustedTimeReadyProvider()) {
                try {
                    trustedTimeSyncer(app)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed syncing trusted time before tier change")
                }
            }
            if (!trustedTimeReadyProvider()) {
                val msg = runCatching {
                    app.getString(com.drmohammed.antiporn.R.string.error_trusted_time_required)
                }.getOrDefault("Trusted time required")
                val failure = Result.failure<TierChangeDecision>(IllegalStateException(msg))
                withContext(mainDispatcher) { onResult(failure) }
                return@launch
            }
            val now = trustedTimeProvider(app)
            val result = runCatching { deactivationTierChangeHandler(targetTier, now) }
                .onFailure { if (it is CancellationException) throw it }
            val refreshedConfig = runCatching { deactivationSafetySnapshotProvider(now) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
            withContext(mainDispatcher) {
                if (refreshedConfig != null) {
                    _uiState.update {
                        it.copy(
                            deactivationDelayTier = refreshedConfig.effectiveTier,
                            pendingDelayReductionTier = refreshedConfig.pendingReductionTier,
                            pendingDelayReductionAt = refreshedConfig.pendingReductionAt
                        )
                    }
                }
                onResult(result)
            }
        }
    }

    fun cancelPendingDelayReduction(onResult: (Result<Unit>) -> Unit) {
        activeScope.launch(ioDispatcher) {
            val app = getApplication<Application>()
            val now = trustedTimeProvider(app)
            val result = runCatching { deactivationReductionCanceller() }
                .onFailure { if (it is CancellationException) throw it }
            val refreshedConfig = runCatching { deactivationSafetySnapshotProvider(now) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
            withContext(mainDispatcher) {
                if (refreshedConfig != null) {
                    _uiState.update {
                        it.copy(
                            deactivationDelayTier = refreshedConfig.effectiveTier,
                            pendingDelayReductionTier = refreshedConfig.pendingReductionTier,
                            pendingDelayReductionAt = refreshedConfig.pendingReductionAt
                        )
                    }
                }
                onResult(result)
            }
        }
    }

    fun requestDeactivation(hasQr: Boolean, onResult: (Result<Long>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = policyRepository.requestDeviceOwnerDeactivation(hasQr)
            withContext(Dispatchers.Main) {
                refreshDeviceOwnerState()
                onResult(result)
            }
        }
    }

    fun cancelDeactivation(onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = policyRepository.cancelDeviceOwnerDeactivation()
            withContext(Dispatchers.Main) {
                refreshDeviceOwnerState()
                onResult(result)
            }
        }
    }

    fun executeDeactivation(onResult: (Result<Unit>) -> Unit) {
        if (_uiState.value.isDeactivating) return
        _uiState.update { it.copy(isDeactivating = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val result = try {
                policyRepository.executeDeviceOwnerTeardown()
            } finally {
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(isDeactivating = false) }
                }
            }
            withContext(Dispatchers.Main) {
                refreshDeviceOwnerState()
                onResult(result)
            }
        }
    }

    fun checkOtaUpdates() {
        val repo = otaRepository ?: return
        val app = getApplication<Application>()
        activeScope.launch {
            repo.checkForUpdates(app)
        }
    }

    fun downloadAndInstallOta(info: OtaVersionInfo) {
        val repo = otaRepository ?: return
        val app = getApplication<Application>()
        activeScope.launch {
            repo.downloadAndInstall(app, info, showNotification = true)
        }
    }

    fun setSharingTelemetry(isSharing: Boolean) {
        _uiState.update { it.copy(isSharingTelemetry = isSharing) }
    }

    /**
     * Silently prefetches Waqf configuration in the background if cache is absent or stale.
     */
    fun prefetchWaqfConfigIfStale() {
        waqfRepository?.prefetchIfStaleAsync()
    }

    override fun onCleared() {
        synchronized(aiTickerLock) {
            aiTickerObserverCount = 0
            aiMetricsTickerJob?.cancel()
            aiMetricsTickerJob = null
        }
        super.onCleared()
    }

    companion object {
        private const val TAG = "AntiPorn_SettingsVM"
        private const val AI_METRICS_TICK_MS = 1000L
        private const val DEFAULT_REPROBE_WATCHDOG_TIMEOUT_MS =
            AiAcceleratorProbeCoordinator.DEFAULT_BIND_TIMEOUT_MS +
                AiAcceleratorProbeCoordinator.DEFAULT_PROBE_TIMEOUT_MS +
                5_000L
    }
}
