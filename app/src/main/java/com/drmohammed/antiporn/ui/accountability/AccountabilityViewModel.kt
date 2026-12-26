package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.cloud.auth.GoogleAuthManager
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.plus.domain.PlusAccountabilityBadgeSyncer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * ViewModel for AccountabilityFragment.
 * Manages partner synchronization, pairing credentials, emergency breakout flow, and approval counting.
 */
open class AccountabilityViewModel(
    application: Application,
    private val accountabilityRepo: AccountabilityRepository = AccountabilityRepository.getInstance(application),
    private val approvalRepo: ApprovalRepository? = ApprovalRepository.getInstance(application),
    private val googleAuthManager: GoogleAuthManager? = GoogleAuthManager.getInstance(application),
    private val policyRepository: PolicyRepository? = PolicyRepository.getInstance(application),
    private val guardianSupervisionCoordinator: com.drmohammed.antiporn.accountability.coordinator.GuardianSupervisionCoordinator? = null,
    private val plusAccountabilityBadgeSyncer: PlusAccountabilityBadgeSyncer? = null
) : AndroidViewModel(application) {

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = createIoDispatcher()

    @VisibleForTesting
    internal var mainDispatcher: CoroutineDispatcher = createMainDispatcher()

    @VisibleForTesting
    internal var policyProvider: suspend () -> DevicePolicyBundle = {
        policyRepository?.getCurrentPolicy() ?: DevicePolicyBundle.defaultPolicy()
    }

    @VisibleForTesting
    internal var startFirestoreSyncAction: () -> Unit = {
        policyRepository?.startFirestoreSync()
    }

    @VisibleForTesting
    internal var rollbackCloudSyncAction: suspend (Application) -> Unit = {
        com.drmohammed.antiporn.cloud.CloudSyncManager.checkAndAutoRollbackIfUnsupervisedSuspend(it)
    }

    private val _uiState = MutableStateFlow(AccountabilityUiState())
    val uiState: StateFlow<AccountabilityUiState> = _uiState.asStateFlow()

    private val _pairingCodeAutoRefreshedPending = MutableStateFlow(false)
    val pairingCodeAutoRefreshedPending: StateFlow<Boolean> = _pairingCodeAutoRefreshedPending.asStateFlow()

    fun consumePairingCodeAutoRefreshed() {
        _pairingCodeAutoRefreshedPending.value = false
    }

    private val pairingSessionMutex = Mutex()
    private val activePairingGenerations = java.util.concurrent.atomic.AtomicInteger(0)
    private val wardsFlowRevision = AtomicLong(0L)
    private val guardiansFlowRevision = AtomicLong(0L)
    private var loadPartnersJob: Job? = null
    @Volatile
    private var loadPairingCodeJob: Job? = null
    private var loadPendingApprovalsJob: Job? = null
    private var loadPlusBadgesJob: Job? = null
    private var breakoutCountdownJob: Job? = null
    private var pairingCountdownJob: Job? = null

    init {
        @Suppress("LeakingThis")
        if (shouldAutoObserveOnInit()) {
            observePolicyFlow()
            observeCloudSyncFlow()
            observeUidChanges()
            observePartnersFlows()
            observePendingApprovalsCount()
            refreshAll()
        }
    }

    @VisibleForTesting
    protected open fun shouldAutoObserveOnInit(): Boolean = true

    @VisibleForTesting
    protected open fun createIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    protected open fun createMainDispatcher(): CoroutineDispatcher = Dispatchers.Main

    private fun observePartnersFlows() {
        viewModelScope.launch(ioDispatcher) {
            try {
                accountabilityRepo.wardsFlow.collect { wards ->
                    wardsFlowRevision.incrementAndGet()
                    withContext(mainDispatcher) {
                        _uiState.update { it.copy(wards = wards) }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                safeLogError("Failed observing wardsFlow", e)
            }
        }
        viewModelScope.launch(ioDispatcher) {
            try {
                accountabilityRepo.guardiansFlow.collect { guardians ->
                    val resolvedGuardians = if (guardians.isNotEmpty()) {
                        guardians
                    } else {
                        try {
                            accountabilityRepo.getGuardians()
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            safeLogError("Failed self-healing guardians on empty flow emission", e)
                            emptyList()
                        }
                    }
                    guardiansFlowRevision.incrementAndGet()
                    withContext(mainDispatcher) {
                        _uiState.update { it.copy(guardians = resolvedGuardians) }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                safeLogError("Failed observing guardiansFlow", e)
            }
        }
    }

    private fun observeCloudSyncFlow() {
        viewModelScope.launch(mainDispatcher) {
            var lastObservedEnabled: Boolean? = null
            com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabledFlow.collect { enabled ->
                _uiState.update { it.copy(isCloudSyncEnabled = enabled) }
                if (enabled && lastObservedEnabled == false) {
                    loadPartners()
                    loadPendingApprovals()
                }
                lastObservedEnabled = enabled
            }
        }
    }

    @VisibleForTesting
    internal fun observeUidChanges() {
        viewModelScope.launch(ioDispatcher) {
            try {
                accountabilityRepo.uidChangedFlow.collect { (_, newUid) ->
                    val app = getApplication<Application>()
                    val currentState = _uiState.value
                    val activeSession = com.drmohammed.antiporn.cloud.CloudSyncManager.getActivePairingSession(app)
                    val isCodeLocked = currentState.isPairingCodeLocked ||
                        currentState.myPairingCode == com.drmohammed.antiporn.data.repository.AccountabilityRepository.CODE_LOCKED
                    val hasDisplayedCode = currentState.isTemporaryPairingActive ||
                        (currentState.wards.isEmpty() &&
                            currentState.myPairingCode.isNotBlank() &&
                            currentState.myPairingCode != "------" &&
                            !isCodeLocked)
                    val hasStaleSession = activeSession != null &&
                        activeSession.ownerUid != null &&
                        activeSession.ownerUid != newUid
                    if (!currentState.isSupervised && !isCodeLocked && (hasDisplayedCode || hasStaleSession)) {
                        if (com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(app)) {
                            startTemporaryPairingSession { result ->
                                if (result.isSuccess &&
                                    result.getOrNull() != com.drmohammed.antiporn.data.repository.AccountabilityRepository.CODE_LOCKED
                                ) {
                                    _pairingCodeAutoRefreshedPending.value = true
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                safeLogError("Failed observing uidChangedFlow", e)
            }
        }
    }

    private fun observePolicyFlow() {
        val repo = policyRepository ?: return
        viewModelScope.launch(mainDispatcher) {
            repo.currentPolicyFlow.collect { policy ->
                _uiState.update { current ->
                    current.copy(
                        isSupervised = policy.isSupervised,
                        breakoutStatus = policy.breakoutStatus,
                        breakoutUnlockAt = policy.breakoutUnlockAt
                    )
                }

                if (policy.isSupervised) {
                    startBreakoutTicker(policy)
                } else {
                    stopBreakoutTicker()
                    loadPairingCode()
                }

                loadPartners()
                updateGoogleSecurityState()
            }
        }
    }

    fun refreshAll() {
        loadDisplayName()
        updateGoogleSecurityState()
        loadPairingCode()
        loadPartners()
        loadPendingApprovals()
        syncPlusAccountabilityBadge()
    }

    fun loadDisplayName() {
        val name = accountabilityRepo.getMyDisplayName()
        _uiState.update { it.copy(myDisplayName = name) }
    }

    fun updateGoogleSecurityState() {
        val isLinked = googleAuthManager?.isLinkedWithGoogle() ?: false
        val email = googleAuthManager?.getLinkedEmail()
        _uiState.update { current ->
            current.copy(
                isGoogleLinked = isLinked,
                googleAccountEmail = email
            )
        }
    }

    fun loadPairingCode() {
        loadPairingCodeJob?.cancel()
        loadPairingCodeJob = viewModelScope.launch(ioDispatcher) {
            pairingSessionMutex.withLock {
                val app = getApplication<Application>()
                val isCloudEnabled = com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(app)
                val activeSession = com.drmohammed.antiporn.cloud.CloudSyncManager.getActivePairingSession(app)

                if (activeSession != null) {
                    withContext(mainDispatcher) {
                        _uiState.update {
                            it.copy(
                                isCloudSyncEnabled = isCloudEnabled,
                                isTemporaryPairingActive = true,
                                myPairingCode = activeSession.code,
                                pairingExpiresAt = activeSession.expiresAt
                            )
                        }
                        startPairingTicker(activeSession.expiresAt)
                    }
                    return@withLock
                }

                // Zero-Cloud by Default: If cloud sync is not enabled, do not generate code in Firestore!
                if (!isCloudEnabled) {
                    withContext(mainDispatcher) {
                        _uiState.update {
                            it.copy(
                                isCloudSyncEnabled = false,
                                isTemporaryPairingActive = false,
                                myPairingCode = "",
                                pairingExpiresAt = 0L,
                                pairingRemainingMs = 0L
                            )
                        }
                    }
                    return@withLock
                }

                try {
                    val currentPolicy = policyProvider()
                    if (currentPolicy.isSupervised) {
                        withContext(mainDispatcher) {
                            _uiState.update {
                                it.copy(
                                    isCloudSyncEnabled = isCloudEnabled,
                                    isPairingCodeLocked = true,
                                    myPairingCode = "------"
                                )
                            }
                        }
                        return@withLock
                    }

                    // If user is a guardian with active wards, do not auto-generate a ward pairing code
                    val wards = accountabilityRepo.getWards()
                    if (wards.isNotEmpty()) {
                        withContext(mainDispatcher) {
                            _uiState.update {
                                it.copy(
                                    isCloudSyncEnabled = isCloudEnabled,
                                    isTemporaryPairingActive = false,
                                    myPairingCode = "",
                                    pairingExpiresAt = 0L,
                                    pairingRemainingMs = 0L
                                )
                            }
                        }
                        return@withLock
                    }

                    val code = accountabilityRepo.getOrCreateMyPairingCode()
                    val session = com.drmohammed.antiporn.cloud.CloudSyncManager.getActivePairingSession(app)
                    withContext(mainDispatcher) {
                        val isLocked = (code == AccountabilityRepository.CODE_LOCKED)
                        _uiState.update {
                            it.copy(
                                isCloudSyncEnabled = isCloudEnabled,
                                myPairingCode = code,
                                isPairingCodeLocked = isLocked,
                                isTemporaryPairingActive = session != null,
                                pairingExpiresAt = session?.expiresAt ?: 0L
                            )
                        }
                        if (session != null) {
                            startPairingTicker(session.expiresAt)
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    safeLogError("Failed loading pairing code", e)
                    withContext(mainDispatcher) {
                        _uiState.update {
                            it.copy(
                                isCloudSyncEnabled = isCloudEnabled,
                                myPairingCode = "------"
                            )
                        }
                    }
                }
            }
        }
    }

    fun startTemporaryPairingSession(onComplete: (Result<String>) -> Unit) {
        loadPairingCodeJob?.cancel()
        activePairingGenerations.incrementAndGet()
        _uiState.update { it.copy(isGeneratingPairingCode = true) }
        viewModelScope.launch(ioDispatcher) {
            var callbackResult: Result<String>? = null
            try {
                pairingSessionMutex.withLock {
                    val app = getApplication<Application>()
                    try {
                        val wasCloudEnabled = com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(app)
                        if (!wasCloudEnabled) {
                            com.drmohammed.antiporn.cloud.CloudSyncManager.setCloudSyncEnabled(app, true)
                            startFirestoreSyncAction()
                        }
                        val code = accountabilityRepo.getOrCreateMyPairingCode()
                        if (code == com.drmohammed.antiporn.data.repository.AccountabilityRepository.CODE_LOCKED) {
                            withContext(mainDispatcher) {
                                _uiState.update {
                                    it.copy(
                                        isPairingCodeLocked = true,
                                        isTemporaryPairingActive = false,
                                        myPairingCode = code,
                                        pairingExpiresAt = 0L,
                                        pairingRemainingMs = 0L
                                    )
                                }
                            }
                            callbackResult = Result.success(code)
                            return@withLock
                        }
                        val session = com.drmohammed.antiporn.cloud.CloudSyncManager.getActivePairingSession(app)
                        val expiresAt = session?.expiresAt ?: (TrustedTimeProvider.currentTimeMillis(app) + 15 * 60 * 1000L)
                        withContext(mainDispatcher) {
                            _uiState.update {
                                it.copy(
                                    isCloudSyncEnabled = true,
                                    isTemporaryPairingActive = true,
                                    myPairingCode = code,
                                    pairingExpiresAt = expiresAt
                                )
                            }
                            startPairingTicker(expiresAt)
                        }
                        callbackResult = Result.success(code)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        safeLogError("Failed starting temporary pairing session", e)
                        rollbackCloudSyncAction(app)
                        val cloudStillEnabled = com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(app)
                        withContext(mainDispatcher) {
                            _uiState.update {
                                it.copy(
                                    isTemporaryPairingActive = false,
                                    myPairingCode = "",
                                    pairingExpiresAt = 0L,
                                    pairingRemainingMs = 0L,
                                    isCloudSyncEnabled = cloudStillEnabled
                                )
                            }
                        }
                        callbackResult = Result.failure(e)
                    }
                }
            } finally {
                if (activePairingGenerations.decrementAndGet() == 0) {
                    withContext(NonCancellable + mainDispatcher) {
                        _uiState.update { it.copy(isGeneratingPairingCode = false) }
                    }
                }
            }
            callbackResult?.let { result ->
                withContext(mainDispatcher) {
                    onComplete(result)
                }
            }
        }
    }

    fun cancelTemporaryPairingSession(onComplete: (() -> Unit)? = null) {
        loadPairingCodeJob?.cancel()
        pairingCountdownJob?.cancel()
        pairingCountdownJob = null
        viewModelScope.launch(ioDispatcher) {
            pairingSessionMutex.withLock {
                accountabilityRepo.cancelMyPairingCode()
                val cloudStillEnabled = com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(getApplication())
                withContext(mainDispatcher) {
                    _uiState.update {
                        it.copy(
                            isTemporaryPairingActive = false,
                            myPairingCode = "",
                            pairingExpiresAt = 0L,
                            pairingRemainingMs = 0L,
                            isCloudSyncEnabled = cloudStillEnabled
                        )
                    }
                    onComplete?.invoke()
                }
            }
        }
    }

    private fun startPairingTicker(expiresAt: Long) {
        pairingCountdownJob?.cancel()
        val app = getApplication<Application>()
        pairingCountdownJob = viewModelScope.launch(mainDispatcher) {
            while (isActive) {
                val remainingMs = (expiresAt - TrustedTimeProvider.currentTimeMillis(app)).coerceAtLeast(0L)
                _uiState.update { it.copy(pairingRemainingMs = remainingMs) }
                if (remainingMs <= 0L) {
                    cancelTemporaryPairingSession()
                    break
                }
                delay(1000L)
            }
        }
    }

    fun enableCloudAsGuardian() {
        val app = getApplication<Application>()
        com.drmohammed.antiporn.cloud.CloudSyncManager.setCloudSyncEnabled(app, true)
        loadPartners()
    }

    fun loadPartners() {
        loadPartnersJob?.cancel()
        loadPartnersJob = viewModelScope.launch(ioDispatcher) {
            try {
                val wardsRev = wardsFlowRevision.get()
                val guardiansRev = guardiansFlowRevision.get()
                val wards = accountabilityRepo.getWards()
                val guardians = accountabilityRepo.getGuardians()
                withContext(mainDispatcher) {
                    _uiState.update { current ->
                        current.copy(
                            wards = if (wardsFlowRevision.get() == wardsRev) wards else current.wards,
                            guardians = if (guardiansFlowRevision.get() == guardiansRev) guardians else current.guardians
                        )
                    }
                }
                refreshPartnerPlusBadges(wards, guardians)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                safeLogError("Failed loading partner records", e)
            }
        }
    }

    private fun syncPlusAccountabilityBadge() {
        val syncer = plusAccountabilityBadgeSyncer ?: return
        viewModelScope.launch(ioDispatcher) {
            try {
                syncer.syncMyBadgeIfCloudEnabled()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                safeLogWarn("Failed syncing own Plus accountability badge", e)
            }
        }
    }

    private fun refreshPartnerPlusBadges(wards: List<PartnerEntity>, guardians: List<PartnerEntity>) {
        val syncer = plusAccountabilityBadgeSyncer ?: return
        val app = getApplication<Application>()
        if (!com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(app)) {
            _uiState.update {
                it.copy(
                    isGuardianPlusBadgeVisible = false,
                    wardPlusBadgeVisibility = emptyMap()
                )
            }
            return
        }
        loadPlusBadgesJob?.cancel()
        loadPlusBadgesJob = viewModelScope.launch(ioDispatcher) {
            try {
                val activeWards = wards.filter { it.status == PartnerEntity.STATUS_ACTIVE && it.id.isNotBlank() }
                val activeGuardians = guardians.filter { it.status == PartnerEntity.STATUS_ACTIVE }
                val myUid = accountabilityRepo.getCachedUid()
                    .ifBlank { com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid.orEmpty() }
                val guardianBadge = if (activeGuardians.isNotEmpty() && myUid.isNotBlank()) {
                    syncer.fetchPartnerStarVisibility(
                        myUid,
                        PlusAccountabilityBadgeSyncer.FIELD_GUARDIAN_PLUS_BADGE_VISIBLE
                    )
                } else {
                    false
                }
                val wardBadges = coroutineScope {
                    activeWards.map { ward ->
                        async {
                            ward.id to syncer.fetchPartnerStarVisibility(
                                ward.id,
                                PlusAccountabilityBadgeSyncer.FIELD_WARD_PLUS_BADGE_VISIBLE
                            )
                        }
                    }.awaitAll().toMap()
                }
                withContext(mainDispatcher) {
                    _uiState.update { current ->
                        current.copy(
                            isGuardianPlusBadgeVisible = guardianBadge,
                            wardPlusBadgeVisibility = wardBadges
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                safeLogWarn("Failed loading partner Plus badge flags", e)
            }
        }
    }

    @VisibleForTesting
    internal fun observePendingApprovalsCount() {
        val coordinator = guardianSupervisionCoordinator ?: return
        viewModelScope.launch(mainDispatcher) {
            coordinator.pendingApprovalsCountFlow.collect { count ->
                _uiState.update { current ->
                    if (current.pendingApprovalsCount == count) current
                    else current.copy(pendingApprovalsCount = count)
                }
            }
        }
    }

    fun loadPendingApprovals() {
        val coordinator = guardianSupervisionCoordinator
        if (coordinator != null) {
            val liveCount = coordinator.pendingApprovalsCountFlow.value
            _uiState.update { current ->
                if (current.pendingApprovalsCount == liveCount) current
                else current.copy(pendingApprovalsCount = liveCount)
            }
            return
        }
        loadPendingApprovalsJob?.cancel()
        loadPendingApprovalsJob = viewModelScope.launch(ioDispatcher) {
            try {
                val activeWards = accountabilityRepo.getWards()
                    .filter { it.status == PartnerEntity.STATUS_ACTIVE }

                if (activeWards.isEmpty()) {
                    withContext(mainDispatcher) {
                        _uiState.update { it.copy(pendingApprovalsCount = 0) }
                    }
                    return@launch
                }

                val firestore = com.google.firebase.firestore.FirebaseFirestore.getInstance()
                val resolvedWardIds = activeWards.mapNotNull { ward ->
                    val resolved = accountabilityRepo.resolveActivePartnerUid(ward.id, ward.pairingCode)
                    resolved.takeIf { it.isNotBlank() }
                }.distinct()

                if (resolvedWardIds.isEmpty()) {
                    withContext(mainDispatcher) {
                        _uiState.update { it.copy(pendingApprovalsCount = 0) }
                    }
                    return@launch
                }

                val countDeferreds = resolvedWardIds.map { wardId ->
                    async {
                        try {
                            val snap = firestore.collection("policies").document(wardId)
                                .collection("approvals")
                                .whereEqualTo("status", "PENDING")
                                .limit(50)
                                .get()
                                .await()
                            snap.size()
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            safeLogWarn("Failed loading pending approvals count for ward ${com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(wardId)}", e)
                            0
                        }
                    }
                }

                val totalPending = countDeferreds.awaitAll().sum()

                withContext(mainDispatcher) {
                    _uiState.update { it.copy(pendingApprovalsCount = totalPending) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                safeLogError("Failed loading approvals", e)
                withContext(mainDispatcher) {
                    _uiState.update { it.copy(pendingApprovalsCount = 0) }
                }
            }
        }
    }

    private fun startBreakoutTicker(policy: DevicePolicyBundle) {
        breakoutCountdownJob?.cancel()
        val app = getApplication<Application>()

        if (policy.breakoutStatus == DevicePolicyBundle.BREAKOUT_STATUS_PENDING && policy.breakoutUnlockAt != null) {
            breakoutCountdownJob = viewModelScope.launch(mainDispatcher) {
                while (isActive) {
                    val remainingMs = (policy.breakoutUnlockAt - TrustedTimeProvider.currentTimeMillis(app)).coerceAtLeast(0L)
                    _uiState.update { it.copy(breakoutRemainingMs = remainingMs) }
                    if (remainingMs <= 0L) break
                    delay(1000L)
                }
            }
        } else {
            _uiState.update { it.copy(breakoutRemainingMs = 0L) }
        }
    }

    private fun stopBreakoutTicker() {
        breakoutCountdownJob?.cancel()
        breakoutCountdownJob = null
        _uiState.update { it.copy(breakoutRemainingMs = 0L) }
    }

    fun requestEmergencyBreakout(onResult: (Result<Long>) -> Unit) {
        viewModelScope.launch(ioDispatcher) {
            val result = accountabilityRepo.requestEmergencyBreakout()
            withContext(mainDispatcher) {
                onResult(result)
            }
        }
    }

    fun cancelEmergencyBreakout(onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch(ioDispatcher) {
            val result = accountabilityRepo.cancelEmergencyBreakout()
            withContext(mainDispatcher) {
                onResult(result)
            }
        }
    }

    fun executeEmergencyBreakout(onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch(ioDispatcher) {
            val result = accountabilityRepo.executeEmergencyBreakout()
            withContext(mainDispatcher) {
                loadPairingCode()
                loadPartners()
                onResult(result)
            }
        }
    }

    fun setMyDisplayName(name: String, onResult: ((Result<Unit>) -> Unit)? = null) {
        viewModelScope.launch(ioDispatcher) {
            val result = accountabilityRepo.setMyDisplayName(name)
            withContext(mainDispatcher) {
                if (result.isSuccess) {
                    _uiState.update { it.copy(myDisplayName = name) }
                }
                onResult?.invoke(result)
            }
        }
    }

    suspend fun fetchWardPolicy(wardUid: String): DevicePolicyBundle? {
        return accountabilityRepo.fetchWardPolicy(wardUid)
    }

    fun revokeSupervision(wardUid: String, onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch(ioDispatcher) {
            val result = accountabilityRepo.revokeSupervision(wardUid)
            withContext(mainDispatcher) {
                if (result.isSuccess) {
                    loadPartners()
                }
                onResult(result)
            }
        }
    }

    fun pairWithCode(code: String, role: String, onResult: (Result<PartnerEntity>) -> Unit) {
        if (_uiState.value.isPairingInProgress) return
        _uiState.update { it.copy(isPairingInProgress = true) }
        viewModelScope.launch(ioDispatcher) {
            val result = try {
                accountabilityRepo.pairWithCode(code, role)
            } finally {
                _uiState.update { it.copy(isPairingInProgress = false) }
            }
            withContext(mainDispatcher) {
                if (result.isSuccess) {
                    pairingCountdownJob?.cancel()
                    pairingCountdownJob = null
                    _uiState.update { it.copy(isTemporaryPairingActive = false, pairingRemainingMs = 0L) }
                    loadPartners()
                    loadPairingCode()
                }
                onResult(result)
            }
        }
    }

    fun renamePartner(
        partnerId: String,
        newName: String,
        role: String = PartnerEntity.ROLE_WARD,
        onResult: (Result<Unit>) -> Unit
    ) {
        viewModelScope.launch(ioDispatcher) {
            val result = accountabilityRepo.renamePartner(partnerId, newName, role)
            withContext(mainDispatcher) {
                if (result.isSuccess) {
                    loadPartners()
                }
                onResult(result)
            }
        }
    }

    override fun onCleared() {
        stopBreakoutTicker()
        loadPartnersJob?.cancel()
        loadPartnersJob = null
        loadPairingCodeJob?.cancel()
        loadPairingCodeJob = null
        loadPendingApprovalsJob?.cancel()
        loadPendingApprovalsJob = null
        loadPlusBadgesJob?.cancel()
        loadPlusBadgesJob = null
        pairingCountdownJob?.cancel()
        pairingCountdownJob = null
        super.onCleared()
    }

    private fun safeLogWarn(message: String, throwable: Throwable? = null) {
        try {
            Log.w(TAG, message, throwable)
        } catch (_: Throwable) {
            // JVM unit test fallback when android.util.Log is not mocked
        }
    }

    private fun safeLogError(message: String, throwable: Throwable? = null) {
        try {
            Log.e(TAG, message, throwable)
        } catch (_: Throwable) {
            // JVM unit test fallback when android.util.Log is not mocked
        }
    }

    companion object {
        private const val TAG = "AntiPorn_AccVM"
    }
}
