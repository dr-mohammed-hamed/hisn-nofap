package com.drmohammed.antiporn.ui.control.gate.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.ui.control.gate.engine.ChargerStatusProvider
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.engine.TimeLockVaultEvaluator
import com.drmohammed.antiporn.ui.control.gate.model.EmergencyDelayBounds
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockScope
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

data class LockSettingsUiState(
    val activeLocks: Set<SelfControlLockType> = emptySet(),
    val combinationMode: LockCombinationMode = LockCombinationMode.ALL_REQUIRED,
    val willpowerConfig: WillpowerWindowConfig = WillpowerWindowConfig(),
    val timeLockActive: Boolean = false,
    val timeLockRemainingMs: Long = 0L,
    val hasSecretCode: Boolean = false,
    val isLegacyPin: Boolean = false,
    val hasNfcTag: Boolean = false,
    val nfcTagLabel: String? = null,
    val hasQrToken: Boolean = false,
    val qrSetupState: SelfControlQrManager.QrSetupState = SelfControlQrManager.QrSetupState.NOT_CONFIGURED,
    val isChargingNow: Boolean = false,
    val emergencyDelayHours: Int = EmergencyDelayBounds.DEFAULT_HOURS,
    val lockedTargetIds: List<String> = emptyList(),
    val lockedPagesCount: Int = 0,
    val lockedOptionsCount: Int = 0,
    val lockTypeUsageCounts: Map<SelfControlLockType, Int> = emptyMap()
)

class SelfControlLockSettingsViewModel(
    private val lockStore: SelfControlLockStore,
    private val chargerProvider: ChargerStatusProvider
) : ViewModel() {

    private var timeLockEvaluator: TimeLockVaultEvaluator = TimeLockVaultEvaluator()
    private var trustedTimeProvider: () -> Long = { TrustedTimeProvider.currentTimeMillis() }
    private var isTrustedTimeProvider: () -> Boolean = { TrustedTimeProvider.isTrusted() }
    private var elapsedRealtimeProvider: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    var pendingSecretCode: String? = null
        private set
    var pendingSecretConfirmStep: Boolean = false
        private set

    fun getOrCreatePendingSecretCode(generator: () -> String): String {
        val existing = pendingSecretCode
        if (!existing.isNullOrEmpty()) return existing
        return generator().also { pendingSecretCode = it }
    }

    fun setPendingSecretConfirmStep(confirmStep: Boolean) {
        pendingSecretConfirmStep = confirmStep
    }

    fun clearPendingSecretSetup() {
        pendingSecretCode = null
        pendingSecretConfirmStep = false
    }

    @androidx.annotation.VisibleForTesting
    internal constructor(
        lockStore: SelfControlLockStore,
        chargerProvider: ChargerStatusProvider,
        timeLockEvaluator: TimeLockVaultEvaluator = TimeLockVaultEvaluator(),
        trustedTimeProvider: () -> Long,
        isTrustedTimeProvider: () -> Boolean,
        elapsedRealtimeProvider: () -> Long,
        observerScope: CoroutineScope? = null
    ) : this(lockStore, chargerProvider) {
        stateVersionJob?.cancel()
        stateVersionJob = null
        this.timeLockEvaluator = timeLockEvaluator
        this.trustedTimeProvider = trustedTimeProvider
        this.isTrustedTimeProvider = isTrustedTimeProvider
        this.elapsedRealtimeProvider = elapsedRealtimeProvider
        refresh()
        if (observerScope != null) {
            startObservingStateVersion(observerScope)
        }
    }

    private val _uiState = MutableStateFlow(LockSettingsUiState())
    val uiState: StateFlow<LockSettingsUiState> = _uiState.asStateFlow()
    private var stateVersionJob: Job? = null

    init {
        refresh()
        startObservingStateVersion(viewModelScope)
    }

    private fun startObservingStateVersion(scope: CoroutineScope) {
        stateVersionJob?.cancel()
        stateVersionJob = runCatching {
            scope.launch {
                lockStore.stateVersion.drop(1).collect {
                    refresh()
                }
            }
        }.getOrNull()
    }

    fun refresh() {
        lockStore.clearExpiredTimeLockIfElapsed()
        val active = lockStore.getActiveLocks()
        val vaultStatus = if (SelfControlLockType.TIME_LOCK_VAULT in active) {
            timeLockEvaluator.evaluate(
                config = lockStore.getTimeLockVaultConfig(),
                nowTrustedMs = trustedTimeProvider(),
                isTrusted = isTrustedTimeProvider(),
                nowElapsedMs = elapsedRealtimeProvider()
            )
        } else {
            TimeLockVaultEvaluator.VaultStatus(isLocked = false, remainingMs = 0L)
        }

        val allLockedIds = lockStore.getAllLockedTargetIds()
            .sortedWith(compareBy({ LockTargetIds.scopeOf(it) != LockScope.PAGE }, { it }))
        val pagesCount = allLockedIds.count { LockTargetIds.scopeOf(it) == LockScope.PAGE }
        val optionsCount = allLockedIds.count { LockTargetIds.scopeOf(it) == LockScope.CONTROL }

        val usageCounts = mutableMapOf<SelfControlLockType, Int>()
        allLockedIds.forEach { targetId ->
            lockStore.getRuleFor(targetId).activeLocks.forEach { type ->
                usageCounts[type] = (usageCounts[type] ?: 0) + 1
            }
        }

        val qrSetupState = lockStore.getQrSetupState()
        _uiState.value = LockSettingsUiState(
            activeLocks = active,
            combinationMode = lockStore.getCombinationMode(),
            willpowerConfig = lockStore.getWillpowerWindowConfig(),
            timeLockActive = vaultStatus.isLocked,
            timeLockRemainingMs = vaultStatus.remainingMs,
            hasSecretCode = lockStore.hasSecretCodeConfigured(),
            isLegacyPin = lockStore.isLegacyPinMode(),
            hasNfcTag = lockStore.hasNfcTagConfigured(),
            nfcTagLabel = lockStore.getNfcTagLabel(),
            hasQrToken = qrSetupState == SelfControlQrManager.QrSetupState.READY,
            qrSetupState = qrSetupState,
            isChargingNow = chargerProvider.isCharging(),
            emergencyDelayHours = lockStore.getEmergencyDelayHours(),
            lockedTargetIds = allLockedIds,
            lockedPagesCount = pagesCount,
            lockedOptionsCount = optionsCount,
            lockTypeUsageCounts = usageCounts
        )
    }

    fun setCombinationMode(mode: LockCombinationMode) {
        lockStore.setCombinationMode(mode)
        refresh()
    }

    fun setSimpleLockEnabled(type: SelfControlLockType, enabled: Boolean) {
        if (type == SelfControlLockType.TIME_LOCK_VAULT && !enabled && _uiState.value.timeLockActive) {
            return
        }
        lockStore.setLockEnabled(type, enabled)
        refresh()
    }

    fun saveWillpowerWindow(config: WillpowerWindowConfig, enableGlobalLegacy: Boolean = true): Boolean {
        val saved = lockStore.saveWillpowerWindowConfig(config)
        val ok = if (saved && enableGlobalLegacy && !lockStore.isV3Authoritative()) {
            lockStore.trySetLockEnabled(SelfControlLockType.WILLPOWER_WINDOW, true)
        } else {
            saved
        }
        refresh()
        return ok
    }

    fun activateOrExtendTimeLock(durationMs: Long): Boolean {
        val now = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && now > 0L
        val targetUnlock = if (isTrusted) now + durationMs else 0L
        val ok = lockStore.activateOrExtendTimeLock(targetUnlock, durationMs)
        refresh()
        return ok
    }

    fun setEmergencyDelayHours(hours: Int): Boolean {
        val ok = lockStore.trySetEmergencyDelayHours(hours)
        refresh()
        return ok
    }

    fun isKeyUsedAnywhere(type: SelfControlLockType): Boolean =
        lockStore.isLockTypeUsedAnywhere(type)
}
