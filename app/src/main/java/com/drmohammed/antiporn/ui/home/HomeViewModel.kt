package com.drmohammed.antiporn.ui.home

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.curfew.CurfewForegroundWatcher
import com.drmohammed.antiporn.curfew.CurfewScheduler
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.fortress.engine.FortressActivationCoordinator
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.data.PlusInstallIdProvider
import com.drmohammed.antiporn.plus.domain.HomePlusPromptState
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.domain.PlusHomeAndWaqfaResolver
import com.drmohammed.antiporn.plus.domain.PlusHomePromptScheduler
import com.drmohammed.antiporn.ui.ProtectionUiState
import com.drmohammed.antiporn.ui.shields.ActiveShieldsEvaluator
import com.drmohammed.antiporn.waqfa.data.WaqfaDhikrStats
import com.drmohammed.antiporn.waqfa.data.WaqfaDhikrStatsStore
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * ViewModel for HomeFragment hero shield dashboard and Fortresses orchestration.
 * Emits immutable [HomeUiState] flows and observes system policy updates.
 */
class HomeViewModel(
    application: Application,
    private val policyRepository: PolicyRepository = PolicyRepository.getInstance(application),
    private val usageAnalyticsRepository: com.drmohammed.antiporn.analytics.data.UsageAnalyticsRepository? = null,
    private val waqfaDhikrStatsStore: WaqfaDhikrStatsStore? = null,
    private val plusEntitlementManager: PlusEntitlementManager? = null,
    private val plusAppearanceStore: PlusAppearanceStore? = null,
    private val plusInstallIdProvider: PlusInstallIdProvider? = null,
    private val plusHomePromptScheduler: PlusHomePromptScheduler? = null
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private val _homeScreenTimeState = MutableStateFlow(HomeScreenTimeUiState())
    val homeScreenTimeState: StateFlow<HomeScreenTimeUiState> = _homeScreenTimeState.asStateFlow()
    private var napTickerJob: Job? = null
    private var screenTimeJob: Job? = null
    private var dhikrSummaryJob: Job? = null
    private var dhikrSummaryGeneration: Long = 0L

    private val refreshLock = Any()
    private var refreshJob: Job? = null
    private var hasNonEnforcingRefresh = false
    private var lastNonEnforcingRefreshMs = 0L
    private var lastRefreshWasEnforcing = false
    private var isEnforcementOperationActive = false
    private val pendingToggleCallbacks = mutableListOf<(Boolean, String?) -> Unit>()
    private val refreshGeneration = AtomicLong(0L)
    private val lastAutoReconcileElapsedMs = AtomicLong(NO_AUTO_RECONCILE)

    init {
        observePolicy()
        observePlusPresentation()
        observeDhikrStatsUpdates()
        observeActiveFortressSession()
        observeCurfewStateSignal()
        tickNap()
        refreshProtectionState(isEnforcing = false)
    }

    private fun observePlusPresentation() {
        val manager = plusEntitlementManager ?: return
        val store = plusAppearanceStore
        if (store != null) {
            viewModelScope.launch {
                combine(manager.snapshot, store.prefsFlow) { account, prefs ->
                    PlusHomeAndWaqfaResolver.resolveHomePresentation(
                        isPlusActive = account.isPlusActive,
                        prefs = prefs
                    )
                }.collect { presentation ->
                    _uiState.update { it.copy(plusHomePresentation = presentation) }
                }
            }
        }
        viewModelScope.launch {
            manager.snapshot.collect {
                refreshHomePlusPrompt()
            }
        }
    }

    private val promptGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private var promptEvalJob: kotlinx.coroutines.Job? = null

    fun refreshHomePlusPrompt() {
        val scheduler = plusHomePromptScheduler ?: return
        val manager = plusEntitlementManager ?: return
        val generation = promptGeneration.incrementAndGet()
        promptEvalJob?.cancel()
        promptEvalJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val isDo = ProtectionEngine.isDeviceOwner(getApplication())
                if (isDo) {
                    plusInstallIdProvider?.recordDeviceOwnerActivatedIfNeeded()
                }
                val account = manager.snapshot.value
                val promptState = scheduler.evaluateCurrent(
                    isDeviceOwner = isDo,
                    isPlusActive = account.isPlusActive,
                    hasPendingRequest = manager.hasPendingPaymentRequest()
                )
                if (promptGeneration.get() == generation) {
                    _uiState.update {
                        it.copy(
                            homePlusPromptState = promptState,
                            isPlusTrialEligible = account.trialEligible
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed evaluating Home Plus prompt state")
            }
        }
    }

    fun dismissHomePlusPrompt() {
        val scheduler = plusHomePromptScheduler ?: return
        promptGeneration.incrementAndGet()
        promptEvalJob?.cancel()
        _uiState.update { it.copy(homePlusPromptState = HomePlusPromptState.HIDDEN) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val committed = scheduler.dismissCurrentPrompt()
                if (!committed) {
                    Timber.tag(TAG).w("Home Plus prompt dismissal did not persist to disk")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed dismissing Home Plus prompt")
            }
        }
    }

    private fun observeDhikrStatsUpdates() {
        val store = waqfaDhikrStatsStore ?: return
        viewModelScope.launch {
            store.statsUpdated.collect {
                refreshDhikrSummary()
            }
        }
    }

    private fun observePolicy() {
        viewModelScope.launch {
            var lastObservedPolicy: DevicePolicyBundle? = null
            policyRepository.currentPolicyFlow.collect { policy ->
                val isPolicyChanged = lastObservedPolicy != null && lastObservedPolicy != policy
                lastObservedPolicy = policy
                _uiState.update { it.copy(fortressesConfig = policy.fortressesConfig) }
                refreshDhikrSummary()
                tickNap()
                if (isPolicyChanged) {
                    refreshProtectionStateInternal(isEnforcing = false, force = true)
                } else {
                    refreshProtectionState(isEnforcing = false)
                }
            }
        }
    }

    private fun observeActiveFortressSession() {
        viewModelScope.launch {
            FortressSessionController.activeSessionFlow.collect {
                tickNap()
            }
        }
    }

    private fun observeCurfewStateSignal() {
        viewModelScope.launch {
            var first = true
            com.drmohammed.antiporn.curfew.CurfewEnforcer.curfewStateSignal.collect {
                if (first) {
                    first = false
                } else {
                    tickNap()
                    refreshProtectionStateInternal(isEnforcing = false, force = false)
                }
            }
        }
    }

    private fun startNapTicker() {
        napTickerJob?.cancel()
        napTickerJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                val shouldTick = refreshSnapshotAndState()
                if (!shouldTick) {
                    withContext(Dispatchers.Main) { stopNapTicker() }
                    break
                }
                val intervalMs = if (_uiState.value.isNapActive) 1_000L else 15_000L
                delay(intervalMs)
            }
        }
    }

    private fun stopNapTicker() {
        napTickerJob?.cancel()
        napTickerJob = null
    }

    /**
     * Ticks fortress & night curfew countdowns and updates usage status.
     * Automatically engages or terminates the countdown job based on active modes.
     */
    fun tickNap() {
        viewModelScope.launch(Dispatchers.IO) {
            val shouldTick = refreshSnapshotAndState()
            withContext(Dispatchers.Main) {
                if (shouldTick && napTickerJob == null) {
                    startNapTicker()
                } else if (!shouldTick && napTickerJob != null) {
                    stopNapTicker()
                }
            }
        }
    }

    private suspend fun refreshSnapshotAndState(): Boolean {
        val app = getApplication<Application>()
        val policy = policyRepository.getCurrentPolicy()
        val snapshot = EffectiveRestrictionResolver.getActiveModesSnapshot(
            context = app,
            policy = policy
        )
        val activeSession = snapshot.activeFortress
        val remaining = activeSession?.remainingMs ?: 0L
        val isActive = activeSession != null && remaining > 0L
        val isCurfew = isEnforcedCurfewActive(app)
        val nowWallMs = TrustedTimeProvider.currentTimeMillis(app)
        val curfewRemainingMs = if (isCurfew) {
            val wallRem = (snapshot.nightCurfewWindowEndWallMs - nowWallMs).coerceAtLeast(0L)
            val extRem = com.drmohammed.antiporn.curfew.CurfewExtensionStore.getRemainingMs(app, nowWallMs)
            maxOf(wallRem, extRem)
        } else {
            0L
        }
        val hasUsage = CurfewForegroundWatcher.hasUsageStatsPermission(app)

        _uiState.update { current ->
            current.copy(
                fortressesConfig = policy.fortressesConfig,
                activeFortress = activeSession,
                napRemainingMs = remaining,
                isNapActive = isActive,
                isCurfewActive = isCurfew,
                isCurfewWindowNow = snapshot.isNightCurfewWindowActiveNow,
                curfewRemainingMs = curfewRemainingMs,
                hasUsageAccess = hasUsage
            )
        }
        return isActive || isCurfew
    }

    /**
     * Evaluates active shields and updates [ProtectionUiState].
     * Coalesces redundant back-to-back non-enforcing refreshes within [REFRESH_COALESCE_WINDOW_MS]
     * while always honoring enforcing refreshes and state-changing updates.
     */
    fun refreshProtectionState(isEnforcing: Boolean = false, force: Boolean = false) {
        refreshProtectionStateInternal(isEnforcing = isEnforcing, force = force)
    }

    private fun refreshProtectionStateInternal(isEnforcing: Boolean, force: Boolean) {
        val app = getApplication<Application>()
        val nowMs = System.nanoTime() / 1_000_000L
        val requestGen: Long
        val effectiveEnforcing: Boolean
        synchronized(refreshLock) {
            val elapsedSinceLast = nowMs - lastNonEnforcingRefreshMs
            if (shouldSkipCoalescedRefresh(
                    isEnforcing = isEnforcing,
                    force = force,
                    isEnforcementOperationActive = isEnforcementOperationActive,
                    lastRefreshWasEnforcing = lastRefreshWasEnforcing,
                    hasPreviousNonEnforcing = hasNonEnforcingRefresh,
                    elapsedSinceLastMs = elapsedSinceLast
                )
            ) {
                return
            }

            effectiveEnforcing = resolveEffectiveEnforcing(isEnforcing, isEnforcementOperationActive)
            if (!effectiveEnforcing) {
                hasNonEnforcingRefresh = true
                lastNonEnforcingRefreshMs = nowMs
            }
            lastRefreshWasEnforcing = effectiveEnforcing

            refreshJob?.cancel()
            requestGen = refreshGeneration.incrementAndGet()
            refreshJob = viewModelScope.launch(Dispatchers.IO) {
                try {
                    val isDo = ProtectionEngine.isDeviceOwner(app)
                    if (isDo && !effectiveEnforcing && !ProtectionTransitionGuard.isWithinSettleWindow()) {
                        val wasEnforced = com.drmohammed.antiporn.curfew.CurfewConfig.isLastBlockEnforced(app)
                        val shouldBeActive = CurfewEnforcer.isEffectiveBlockActive(app)
                        if (wasEnforced != shouldBeActive) {
                            val nowReconcileMs = SystemClock.elapsedRealtime()
                            val prevMs = lastAutoReconcileElapsedMs.get()
                            if (shouldAttemptAutoReconcile(
                                    wasEnforced = wasEnforced,
                                    shouldBeActive = shouldBeActive,
                                    isEnforcementActive = effectiveEnforcing,
                                    isWithinSettleWindow = ProtectionTransitionGuard.isWithinSettleWindow(),
                                    nowElapsedMs = nowReconcileMs,
                                    lastAttemptElapsedMs = prevMs
                                ) && lastAutoReconcileElapsedMs.compareAndSet(prevMs, nowReconcileMs)
                            ) {
                                try {
                                    Timber.tag(TAG).i(
                                        "Overdue block transition detected (wasEnforced=%b, shouldBeActive=%b); reconciling",
                                        wasEnforced,
                                        shouldBeActive
                                    )
                                    CurfewEnforcer.syncBlockState(app)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Timber.tag(TAG).w(e, "Failed auto-reconciling overdue block state")
                                }
                            }
                        } else if (refreshGeneration.get() == requestGen) {
                            lastAutoReconcileElapsedMs.set(NO_AUTO_RECONCILE)
                        }
                    }
                    val shields = ProtectionEngine.evaluateSystemStatus(app)

                    val currentDnsHost = if (isDo) com.drmohammed.antiporn.telemetry.SafeDpmGateway.getGlobalPrivateDnsHost(app).getOrNull() else null

                    // Reuse precomputed shield statuses to avoid redundant ProtectionEngine evaluation
                    val activeShields = ActiveShieldsEvaluator.evaluateActiveShields(
                        context = app,
                        precomputedStatuses = shields
                    )
                    Timber.tag(TAG).d("Evaluated %d active shields (isDo=%b)", activeShields.size, isDo)

                    if (refreshGeneration.get() != requestGen) {
                        return@launch
                    }

                    val state = ProtectionUiState.Success(
                        isDeviceOwner = isDo,
                        shields = shields,
                        currentDnsHost = currentDnsHost,
                        isEnforcing = effectiveEnforcing
                    )

                    _uiState.update { current ->
                        if (refreshGeneration.get() != requestGen) {
                            current
                        } else {
                            current.copy(
                                protectionState = state,
                                isApplying = effectiveEnforcing
                            )
                        }
                    }
                    refreshHomePlusPrompt()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Failed refreshing protection state")
                    if (refreshGeneration.get() == requestGen) {
                        val enforcingActive = synchronized(refreshLock) { isEnforcementOperationActive }
                        _uiState.update { current ->
                            current.copy(
                                protectionState = ProtectionUiState.Error(
                                    e.localizedMessage ?: app.getString(R.string.error_evaluating_protection)
                                ),
                                isApplying = enforcingActive
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Toggles/enforces system-wide protection shields.
     */
    fun toggleProtection(onResult: ((Boolean, String?) -> Unit)? = null) {
        synchronized(refreshLock) {
            if (_uiState.value.isApplying || isEnforcementOperationActive) {
                Timber.tag(TAG).d("toggleProtection: protection enforcement already in progress, attaching callback to active run.")
                onResult?.let { pendingToggleCallbacks.add(it) }
                return
            }
            isEnforcementOperationActive = true
            onResult?.let { pendingToggleCallbacks.add(it) }
        }
        val app = getApplication<Application>()
        _uiState.update { it.copy(isApplying = true) }
        refreshProtectionState(isEnforcing = true)

        ProtectionEngine.applyAllAsync(app) { results ->
            val allSuccess = results.all { it.success }
            val errorMsg = results.firstOrNull { !it.success }?.message
            val callbacks = synchronized(refreshLock) {
                isEnforcementOperationActive = false
                pendingToggleCallbacks.toList().also { pendingToggleCallbacks.clear() }
            }
            _uiState.update { it.copy(isApplying = false) }
            refreshProtectionStateInternal(isEnforcing = false, force = true)
            callbacks.forEach { it.invoke(allSuccess, errorMsg) }
        }
    }

    /**
     * Removes a single user-selected secondary/unaffiliated profile via Device Owner
     * [android.app.admin.DevicePolicyManager.removeUser] and polls Android until that profile is removed
     * before re-evaluating whether all secondary profiles are gone.
     */
    fun removeSecondaryProfile(
        profile: SecondaryProfileDetector.UnaffiliatedProfileInfo,
        onComplete: (removedTarget: Boolean, allCleared: Boolean) -> Unit
    ) {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val result = SecondaryProfileDetector.removeSecondaryProfileAndAwait(app, profile)
            if (result.allSecondariesCleared) {
                CurfewVpnDnsBridge.updatePrivateDnsBlockedByUnaffiliatedUsers(app, false)
            }

            withContext(Dispatchers.Main) {
                onComplete(result.removedTarget, result.allSecondariesCleared)
                if (result.allSecondariesCleared) {
                    toggleProtection { _, _ -> }
                } else if (result.removedTarget) {
                    refreshProtectionState(isEnforcing = false, force = true)
                }
            }
        }
    }

    /**
     * Starts a Fortress session (allowed even during Night Curfew) if Device Owner is active
     * and no other Fortress is currently running.
     */
    fun startFortress(profile: FortressProfile, onComplete: ((Boolean) -> Unit)? = null) =
        runFortressMutation(
            mutation = { app -> FortressActivationCoordinator.startFortress(app, profile) },
            onComplete = onComplete
        )

    /**
     * Extends the currently active Fortress session by its own configured duration.
     */
    fun extendActiveFortress(onComplete: ((Boolean) -> Unit)? = null) =
        runFortressMutation(
            mutation = { app -> FortressActivationCoordinator.extendActiveFortress(app) },
            onComplete = onComplete
        )

    /**
     * Extends the currently active Night Curfew window by 30 minutes.
     */
    fun extendActiveCurfew(onComplete: ((Boolean) -> Unit)? = null) =
        runFortressMutation(
            mutation = { app -> FortressActivationCoordinator.extendActiveCurfew(app) },
            onComplete = onComplete
        )

    private fun runFortressMutation(
        mutation: suspend (Application) -> Boolean,
        onComplete: ((Boolean) -> Unit)?
    ) {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            var success = false
            val shouldTick = try {
                success = mutation(app)
                refreshSnapshotAndState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Fortress/Curfew mutation or refresh failed")
                false
            }
            withContext(Dispatchers.Main) {
                if (shouldTick && napTickerJob == null) {
                    startNapTicker()
                } else if (!shouldTick && napTickerJob != null) {
                    stopNapTicker()
                }
                onComplete?.invoke(success)
            }
        }
    }

    fun refreshDhikrSummary() {
        val gen = ++dhikrSummaryGeneration
        dhikrSummaryJob?.cancel()
        dhikrSummaryJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val config = policyRepository.getCurrentPolicy().waqfaConfig
                val stats = waqfaDhikrStatsStore?.getStats() ?: WaqfaDhikrStats()
                if (gen != dhikrSummaryGeneration || !isActive) return@launch
                val visible = config.pauseMode == WaqfaPauseMode.DHIKR_COUNTER || stats.totalCount > 0
                _uiState.update { current ->
                    if (gen != dhikrSummaryGeneration) {
                        current
                    } else {
                        current.copy(
                            dhikrSummary = HomeDhikrSummaryUiState(
                                todayCount = stats.todayCount,
                                totalCount = stats.totalCount,
                                isVisible = visible
                            )
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed refreshing Home dhikr summary")
            }
        }
    }

    fun refreshScreenTimeSummary() {
        val repo = usageAnalyticsRepository ?: return
        screenTimeJob?.cancel()
        screenTimeJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val data = repo.loadDashboard()
                _homeScreenTimeState.value = HomeScreenTimeUiState(
                    todayTotalMillis = data.todayTotalMillis,
                    deltaPercentVsYesterday = data.deltaPercentVsYesterday,
                    todayUnlockCount = data.todayUnlockCount,
                    isLoaded = true
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed refreshing Home screen time summary")
            }
        }
    }

    override fun onCleared() {
        synchronized(refreshLock) {
            pendingToggleCallbacks.clear()
        }
        stopNapTicker()
        super.onCleared()
    }

    companion object {
        private const val TAG = "AntiPorn_HomeVM"
        internal const val REFRESH_COALESCE_WINDOW_MS = 1_000L
        internal const val AUTO_RECONCILE_COOLDOWN_MS = 10_000L
        internal const val NO_AUTO_RECONCILE = Long.MIN_VALUE

        internal fun shouldAttemptAutoReconcile(
            wasEnforced: Boolean,
            shouldBeActive: Boolean,
            isEnforcementActive: Boolean,
            isWithinSettleWindow: Boolean,
            nowElapsedMs: Long,
            lastAttemptElapsedMs: Long,
            cooldownMs: Long = AUTO_RECONCILE_COOLDOWN_MS
        ): Boolean {
            if (wasEnforced == shouldBeActive) return false
            if (isEnforcementActive || isWithinSettleWindow) return false
            if (lastAttemptElapsedMs == NO_AUTO_RECONCILE) return true
            return (nowElapsedMs - lastAttemptElapsedMs) >= cooldownMs
        }

        internal fun shouldSkipCoalescedRefresh(
            isEnforcing: Boolean,
            force: Boolean,
            isEnforcementOperationActive: Boolean,
            lastRefreshWasEnforcing: Boolean,
            hasPreviousNonEnforcing: Boolean,
            elapsedSinceLastMs: Long,
            coalesceWindowMs: Long = REFRESH_COALESCE_WINDOW_MS
        ): Boolean {
            if (isEnforcing || force) return false
            if (isEnforcementOperationActive) return true
            if (lastRefreshWasEnforcing) return false
            if (!hasPreviousNonEnforcing) return false
            return elapsedSinceLastMs in 0L until coalesceWindowMs
        }

        internal fun resolveEffectiveEnforcing(
            requestedEnforcing: Boolean,
            isEnforcementOperationActive: Boolean
        ): Boolean = requestedEnforcing || isEnforcementOperationActive

        /**
         * Returns true only when Device Owner is active and Night Curfew is effectively enforced,
         * keeping Nap unlocked when curfew is disabled or before Device Owner provisioning.
         */
        internal fun isEnforcedCurfewActive(context: Context): Boolean =
            ProtectionEngine.isDeviceOwner(context) && CurfewEnforcer.isEffectiveCurfewActive(context)
    }
}
