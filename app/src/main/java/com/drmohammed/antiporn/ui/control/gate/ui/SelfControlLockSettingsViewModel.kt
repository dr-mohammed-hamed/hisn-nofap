package com.drmohammed.antiporn.ui.control.gate.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.ui.control.gate.engine.ChargerStatusProvider
import com.drmohammed.antiporn.ui.control.gate.engine.CoreProtectionWallSpec
import com.drmohammed.antiporn.ui.control.gate.engine.CoreProtectionWallSpec.CoreWallConflictPolicy
import com.drmohammed.antiporn.ui.control.gate.engine.DelayedUnlockEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.engine.TimeLockVaultEvaluator
import com.drmohammed.antiporn.ui.control.gate.model.EmergencyDelayBounds
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockScope
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

sealed interface VaultLiveTimerItem {
    data class EmergencyRecovery(
        val lockType: SelfControlLockType,
        val isElapsed: Boolean,
        val remainingMs: Long
    ) : VaultLiveTimerItem

    data class DelayedUnlock(
        val targetId: String,
        val isReady: Boolean,
        val remainingMs: Long
    ) : VaultLiveTimerItem

    data class GuardianApproval(
        val targetId: String,
        val isReady: Boolean
    ) : VaultLiveTimerItem
}

data class LockSettingsUiState(
    val activeLocks: Set<SelfControlLockType> = emptySet(),
    val combinationMode: LockCombinationMode = LockCombinationMode.ALL_REQUIRED,
    val willpowerConfig: WillpowerWindowConfig = WillpowerWindowConfig(),
    val timeLockActive: Boolean = false,
    val timeLockRemainingMs: Long = 0L,
    val hasSecretCode: Boolean = false,
    val isLegacyPin: Boolean = false,
    val isSecretCodeCaseInsensitive: Boolean = false,
    val hasNfcTag: Boolean = false,
    val nfcTagLabel: String? = null,
    val hasQrToken: Boolean = false,
    val qrSetupState: SelfControlQrManager.QrSetupState = SelfControlQrManager.QrSetupState.NOT_CONFIGURED,
    val emergencyDelayHours: Int = EmergencyDelayBounds.DEFAULT_HOURS,
    val lockedTargetIds: List<String> = emptyList(),
    val lockedPagesCount: Int = 0,
    val lockedOptionsCount: Int = 0,
    val lockTypeUsageCounts: Map<SelfControlLockType, Int> = emptyMap(),
    val liveTimers: List<VaultLiveTimerItem> = emptyList(),
    val isCoreWallProtected: Boolean = false
) {
    val hasAnyEmergencyKey: Boolean
        get() = qrSetupState == SelfControlQrManager.QrSetupState.READY || hasNfcTag || hasSecretCode

    val availableCoreWallKeys: List<SelfControlLockType>
        get() = buildList {
            if (qrSetupState == SelfControlQrManager.QrSetupState.READY) add(SelfControlLockType.QR_CODE)
            if (hasNfcTag) add(SelfControlLockType.NFC_TAG)
            if (hasSecretCode) add(SelfControlLockType.RANDOM_SECRET_CODE)
        }

    val preferredCoreWallKey: SelfControlLockType?
        get() = availableCoreWallKeys.firstOrNull()

    val defaultTabIndex: Int
        get() = if (lockedTargetIds.isNotEmpty()) 0 else 1
}

class SelfControlLockSettingsViewModel(
    private val lockStore: SelfControlLockStore,
    private val chargerProvider: ChargerStatusProvider
) : ViewModel() {

    private var timeLockEvaluator: TimeLockVaultEvaluator = TimeLockVaultEvaluator()
    private var trustedTimeProvider: () -> Long = { TrustedTimeProvider.currentTimeMillis() }
    private var isTrustedTimeProvider: () -> Boolean = { TrustedTimeProvider.isTrusted() }
    private var elapsedRealtimeProvider: () -> Long = { android.os.SystemClock.elapsedRealtime() }
    private var computeDispatcher: CoroutineDispatcher = Dispatchers.IO
    @Volatile
    private var isSupervisedProvider: () -> Boolean = { false }
    private var refreshScope: CoroutineScope? = null
    private val refreshSeq = AtomicLong(0L)
    private var refreshJob: Job? = null

    fun setIsSupervisedProvider(provider: () -> Boolean) {
        isSupervisedProvider = provider
        refresh()
    }

    var pendingSecretCode: String? = null
        private set
    var pendingSecretConfirmStep: Boolean = false
        private set

    fun getOrCreatePendingSecretCode(generator: () -> String): String {
        val existing = pendingSecretCode
        if (!existing.isNullOrEmpty()) return existing
        return generator().also { pendingSecretCode = it }
    }

    fun regeneratePendingSecretCode(generator: () -> String): String {
        pendingSecretConfirmStep = false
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
        refreshJob?.cancel()
        refreshJob = null
        this.timeLockEvaluator = timeLockEvaluator
        this.trustedTimeProvider = trustedTimeProvider
        this.isTrustedTimeProvider = isTrustedTimeProvider
        this.elapsedRealtimeProvider = elapsedRealtimeProvider
        this.computeDispatcher = Dispatchers.Unconfined
        this.refreshScope = observerScope
        refresh()
        if (observerScope != null) {
            startObservingStateVersion(observerScope)
        }
    }

    private val _uiState = MutableStateFlow(LockSettingsUiState())
    val uiState: StateFlow<LockSettingsUiState> = _uiState.asStateFlow()
    private val _isApplyingCoreWall = MutableStateFlow(false)
    val isApplyingCoreWall: StateFlow<Boolean> = _isApplyingCoreWall.asStateFlow()
    private var stateVersionJob: Job? = null

    init {
        refreshScope = runCatching { viewModelScope }.getOrNull()
        refresh()
        startObservingStateVersion(viewModelScope)
    }

    private fun startObservingStateVersion(scope: CoroutineScope) {
        stateVersionJob?.cancel()
        stateVersionJob = runCatching {
            scope.launch {
                val grantVersionFlow = lockStore.guardianApprovalGrantStore?.stateVersion
                val merged = if (grantVersionFlow != null) {
                    merge(lockStore.stateVersion.drop(1), grantVersionFlow.drop(1))
                } else {
                    lockStore.stateVersion.drop(1)
                }
                merged.collect {
                    refresh()
                }
            }
        }.getOrNull()
    }

    fun refresh() {
        val seq = refreshSeq.incrementAndGet()
        val scope = refreshScope
        if (scope == null || computeDispatcher == Dispatchers.Unconfined) {
            val nextState = computeState()
            if (seq >= refreshSeq.get()) {
                _uiState.value = nextState
            }
            return
        }
        refreshJob?.cancel()
        refreshJob = runCatching {
            scope.launch(computeDispatcher) {
                val nextState = computeState()
                if (seq == refreshSeq.get()) {
                    _uiState.value = nextState
                }
            }
        }.onFailure { error ->
            Timber.w(error, "Failed launching lock settings refresh")
        }.getOrNull()
    }

    private fun computeState(): LockSettingsUiState {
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
        val liveTimers = mutableListOf<VaultLiveTimerItem>()

        // 1. Active Emergency Recovery
        lockStore.getActiveEmergencyRecoveryTypes().forEach { lockType ->
            val elapsed = lockStore.isEmergencyRecoveryElapsed(lockType)
            val remaining = if (elapsed) 0L else lockStore.getEmergencyRecoveryRemainingMs(lockType)
            liveTimers += VaultLiveTimerItem.EmergencyRecovery(
                lockType = lockType,
                isElapsed = elapsed,
                remainingMs = remaining
            )
        }

        // 2. Active Delayed Unlock (Ready & Pending) + usage counts
        allLockedIds.forEach { targetId ->
            val rule = lockStore.getRuleFor(targetId)
            rule.activeLocks.forEach { type ->
                usageCounts[type] = (usageCounts[type] ?: 0) + 1
            }
            if (SelfControlLockType.DELAYED_UNLOCK in rule.activeLocks) {
                when (val s = lockStore.getDelayedUnlockStatus(targetId)) {
                    is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready -> {
                        liveTimers += VaultLiveTimerItem.DelayedUnlock(
                            targetId = targetId,
                            isReady = true,
                            remainingMs = 0L
                        )
                    }
                    is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> {
                        liveTimers += VaultLiveTimerItem.DelayedUnlock(
                            targetId = targetId,
                            isReady = false,
                            remainingMs = s.remainingMs
                        )
                    }
                    else -> Unit
                }
            }
        }

        // 3. Active Guardian Approval (APPROVED & PENDING)
        if (isSupervisedProvider()) {
            lockStore.guardianApprovalGrantStore?.getAllActiveStates()?.forEach { (targetId, grantState) ->
                when (grantState.requestStatus) {
                    UnlockRequestStatus.APPROVED -> {
                        if (!grantState.grantNonce.isNullOrBlank()) {
                            liveTimers += VaultLiveTimerItem.GuardianApproval(targetId = targetId, isReady = true)
                        }
                    }
                    UnlockRequestStatus.PENDING -> {
                        liveTimers += VaultLiveTimerItem.GuardianApproval(targetId = targetId, isReady = false)
                    }
                    else -> Unit
                }
            }
        }

        val qrSetupState = lockStore.getQrSetupState()
        return LockSettingsUiState(
            activeLocks = active,
            combinationMode = lockStore.getCombinationMode(),
            willpowerConfig = lockStore.getWillpowerWindowConfig(),
            timeLockActive = vaultStatus.isLocked,
            timeLockRemainingMs = vaultStatus.remainingMs,
            hasSecretCode = lockStore.hasSecretCodeConfigured(),
            isLegacyPin = lockStore.isLegacyPinMode(),
            isSecretCodeCaseInsensitive = lockStore.isSecretCodeCaseInsensitive(),
            hasNfcTag = lockStore.hasNfcTagConfigured(),
            nfcTagLabel = lockStore.getNfcTagLabel(),
            hasQrToken = qrSetupState == SelfControlQrManager.QrSetupState.READY,
            qrSetupState = qrSetupState,
            emergencyDelayHours = lockStore.getEmergencyDelayHours(),
            lockedTargetIds = allLockedIds,
            lockedPagesCount = pagesCount,
            lockedOptionsCount = optionsCount,
            lockTypeUsageCounts = usageCounts,
            liveTimers = liveTimers,
            isCoreWallProtected = CoreProtectionWallSpec.isCoreWallProtected(lockStore)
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

    fun applyKeyToCoreWall(
        lockType: SelfControlLockType,
        conflictPolicy: CoreWallConflictPolicy = CoreWallConflictPolicy.COMBINE_ALL_REQUIRED
    ): CoreProtectionWallSpec.ApplyResult {
        val result = CoreProtectionWallSpec.applyKeyToCoreWall(lockStore, lockType, conflictPolicy)
        refresh()
        return result
    }

    suspend fun applyKeyToCoreWallAsync(
        lockType: SelfControlLockType,
        conflictPolicy: CoreWallConflictPolicy = CoreWallConflictPolicy.COMBINE_ALL_REQUIRED
    ): CoreProtectionWallSpec.ApplyResult? {
        if (!_isApplyingCoreWall.compareAndSet(false, true)) return null
        return try {
            withContext(computeDispatcher) {
                val result = CoreProtectionWallSpec.applyKeyToCoreWall(lockStore, lockType, conflictPolicy)
                refresh()
                result
            }
        } finally {
            _isApplyingCoreWall.value = false
        }
    }
}
