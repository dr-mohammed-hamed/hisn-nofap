package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome
import com.drmohammed.antiporn.ai.core.policy.AiPolicyPatchMerger
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.core.policy.AiSensitivity
import com.drmohammed.antiporn.ai.core.policy.RemoteAiPolicyPatchRequest
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityErrorResolver
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.GuardianTeardownAlreadyCompletedException
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.SupervisionRevocationOutcome
import com.drmohammed.antiporn.data.repository.UnlockRequestRepository
import com.drmohammed.antiporn.data.repository.cancelGuardianImmediateTeardown
import com.drmohammed.antiporn.data.repository.completeGuardianSideTeardownCleanup
import com.drmohammed.antiporn.data.repository.isPendingGuardianTeardown
import com.drmohammed.antiporn.data.repository.requestGuardianImmediateTeardown
import com.drmohammed.antiporn.plus.domain.PlusAccountabilityBadgeSyncer
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * Clean MVVM ViewModel for GuardianControlActivity.
 * Coordinates remote policy fetching, offline caching, DNS validation pre-flight probes,
 * partner renaming, and Firestore policy pushes.
 */
class GuardianControlViewModel(
    application: Application,
    private val policyRepository: PolicyRepository = PolicyRepository.getInstance(application),
    private val accountabilityRepository: AccountabilityRepository = AccountabilityRepository.getInstance(application),
    private val partnerDao: PartnerDao = HisnRoomDatabase.getInstance(application).partnerDao(),
    private val coroutineScopeOverride: kotlinx.coroutines.CoroutineScope? = null
) : AndroidViewModel(application) {

    private val activeScope: kotlinx.coroutines.CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    private val _uiState = MutableStateFlow(GuardianControlUiState())
    val uiState: StateFlow<GuardianControlUiState> = _uiState.asStateFlow()
    private var loadWardJob: Job? = null
    private var derivedComputeJob: Job? = null
    private val derivedGeneration = AtomicLong(0L)
    @Volatile
    private var isTerminalEnded: Boolean = false
    @Volatile
    private var isNetworkOnline: Boolean = true

    @androidx.annotation.VisibleForTesting
    internal var remoteAiPatchPusher: suspend (
        RemoteAiPolicyPatchRequest,
        DevicePolicyBundle,
        String?,
        String?
    ) -> AiPolicyMergeOutcome = { request, fallbackPolicy, guardianUid, guardianName ->
        policyRepository.mergeAndPushRemoteAiPolicyPatch(
            request = request,
            fallbackPolicy = fallbackPolicy,
            guardianUidFallback = guardianUid,
            guardianNameFallback = guardianName
        )
    }

    @androidx.annotation.VisibleForTesting
    internal var isOnlineNowProvider: (android.content.Context) -> Boolean = {
        NetworkConnectivityMonitor.isOnlineNow(it)
    }

    @androidx.annotation.VisibleForTesting
    internal var guardianUidProvider: () -> String? = { accountabilityRepository.getCachedUid() }

    @androidx.annotation.VisibleForTesting
    internal var guardianNameProvider: () -> String = { accountabilityRepository.getMyDisplayName() }

    @androidx.annotation.VisibleForTesting
    internal var ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO

    @androidx.annotation.VisibleForTesting
    internal var mainDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Main

    private val _events = Channel<GuardianControlEvent>(Channel.BUFFERED)
    val events: Flow<GuardianControlEvent> = _events.receiveAsFlow()

    private val _pendingUnverifiedRevoke = MutableStateFlow<PendingUnverifiedRevoke?>(null)
    internal val pendingUnverifiedRevoke: StateFlow<PendingUnverifiedRevoke?> = _pendingUnverifiedRevoke.asStateFlow()

    fun consumePendingUnverifiedRevoke() {
        _pendingUnverifiedRevoke.value = null
    }

    private val remoteAiPatchHandler = GuardianRemoteAiPatchHandler(
        application = getApplication(),
        uiState = _uiState,
        events = _events,
        scopeProvider = { activeScope },
        ioDispatcherProvider = { ioDispatcher },
        mainDispatcherProvider = { mainDispatcher },
        isOnlineNowProvider = { isOnlineNowProvider },
        guardianUidProvider = { guardianUidProvider },
        guardianNameProvider = { guardianNameProvider },
        remoteAiPatchPusherProvider = { remoteAiPatchPusher },
        scheduleDerivedComputation = { scheduleDerivedComputation(it) }
    )

    private val policyListenerDelegate = GuardianPolicyListenerDelegate(
        application = getApplication(),
        accountabilityRepository = accountabilityRepository,
        partnerDao = partnerDao,
        viewModelScope = viewModelScope,
        uiState = _uiState,
        events = _events,
        isNetworkOnlineProvider = { isNetworkOnline },
        isTerminalEndedProvider = { isTerminalEnded },
        scheduleDerivedComputation = { scheduleDerivedComputation(it) }
    )

    @androidx.annotation.VisibleForTesting
    internal fun pendingRemoteAiPatchForTest(): RemoteAiPolicyPatchRequest? =
        remoteAiPatchHandler.pendingRemoteAiPatchForTest()

    @androidx.annotation.VisibleForTesting
    internal fun hasQueuedSheetAiResultForTest(): Boolean =
        remoteAiPatchHandler.hasQueuedSheetAiResultForTest()

    @androidx.annotation.VisibleForTesting
    internal fun setStateForTest(state: GuardianControlUiState) {
        _uiState.value = state
    }

    private var isInitialized = false

    init {
        if (coroutineScopeOverride == null) {
            viewModelScope.launch {
                NetworkConnectivityMonitor.observeOnlineState(getApplication()).collect { isOnline ->
                    isNetworkOnline = isOnline
                    _uiState.update { current ->
                        val effectiveOffline = !isOnline || current.isPolicyFromCache
                        if (current.isOffline == effectiveOffline) current
                        else current.copy(isOffline = effectiveOffline)
                    }
                }
            }
        }
    }

    fun initialize(wardId: String, wardName: String) {
        if (isInitialized && _uiState.value.wardId == wardId) return
        val switchingWard = _uiState.value.wardId != wardId
        if (switchingWard) {
            // Strictly isolate drafts across wards — never leak a draft from one ward to another.
            remoteAiPatchHandler.clearDrafts()
        }
        isInitialized = true
        _uiState.update {
            it.copy(
                wardId = wardId,
                wardName = wardName,
                isSaving = if (switchingWard) false else it.isSaving
            )
        }
        loadWardPolicy()
    }

    fun loadWardPolicy() {
        val state = _uiState.value
        if (state.wardId.isBlank()) return

        loadWardJob?.cancel()
        _uiState.update { it.copy(isLoading = true) }

        loadWardJob = activeScope.launch(ioDispatcher) {
            try {
                val partner = partnerDao.getPartnerByIdAndRole(state.wardId, PartnerEntity.ROLE_WARD)
                val resolvedWardId = accountabilityRepository.resolveActivePartnerUid(state.wardId, partner?.pairingCode)
                val activeWardId = if (resolvedWardId.isNotBlank()) resolvedWardId else state.wardId
                val activePartner = if (activeWardId != state.wardId) {
                    partnerDao.getPartnerByIdAndRole(activeWardId, PartnerEntity.ROLE_WARD) ?: partner
                } else {
                    partner
                }

                val app = getApplication<Application>()
                val fallbackPlaceholder = app.getString(R.string.status_ward_badge)
                val resolvedWardName = if ((state.wardName.isBlank() || state.wardName == fallbackPlaceholder) && activePartner != null && activePartner.displayName.isNotBlank()) {
                    activePartner.displayName
                } else {
                    state.wardName
                }

                val maskedOldId = AiTelemetryReporter.maskIdentifier(state.wardId)
                val maskedActiveId = AiTelemetryReporter.maskIdentifier(activeWardId)
                val maskedName = AiTelemetryReporter.maskIdentifier(resolvedWardName)

                if (activeWardId != state.wardId || resolvedWardName != state.wardName || activePartner?.pairingCode != state.wardPairingCode) {
                    Timber.tag(TAG).i("[UidMigration] GuardianControlViewModel switched wardId from %s to %s (name: %s)", maskedOldId, maskedActiveId, maskedName)
                    _uiState.update {
                        it.copy(
                            wardId = activeWardId,
                            wardName = resolvedWardName,
                            wardPairingCode = activePartner?.pairingCode
                        )
                    }
                }

                var isOffline = false
                var isPolicyFromCache = false
                var hasPendingRemoteWrites = false
                var isAccessDenied = false
                var lastServerSyncWallMs = _uiState.value.lastServerSyncWallMs
                var snapshot: com.google.firebase.firestore.DocumentSnapshot? = null
                val firestore = FirebaseFirestore.getInstance()

                try {
                    snapshot = withTimeout(SERVER_FETCH_TIMEOUT_MS) {
                        firestore.collection("policies").document(activeWardId).get(Source.SERVER).await()
                    }
                    isPolicyFromCache = snapshot?.metadata?.isFromCache == true
                    hasPendingRemoteWrites = snapshot?.metadata?.hasPendingWrites() == true
                    isOffline = !NetworkConnectivityMonitor.isOnlineNow(app) || isPolicyFromCache
                    if (!isPolicyFromCache && snapshot != null && snapshot.exists()) {
                        lastServerSyncWallMs = TrustedTimeProvider.currentTimeMillis(app)
                    }
                } catch (netEx: Exception) {
                    if (netEx is CancellationException && netEx !is TimeoutCancellationException) throw netEx
                    if (netEx is FirebaseFirestoreException &&
                        netEx.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
                    ) {
                        if (FirebaseAuth.getInstance().currentUser != null &&
                            (accountabilityRepository.isPendingGuardianTeardown(activeWardId) ||
                                partnerDao.getPartnerByIdAndRole(activeWardId, PartnerEntity.ROLE_WARD) == null)
                        ) {
                            val cleaned = accountabilityRepository.completeGuardianSideTeardownCleanup(activeWardId, resolvedWardName)
                            _uiState.update { it.copy(isLoading = false) }
                            _events.send(
                                if (cleaned) GuardianControlEvent.WardTeardownCompleted
                                else GuardianControlEvent.SupervisionEnded
                            )
                            return@launch
                        }
                        Timber.tag(TAG).w(netEx, "Access denied loading ward policy %s; supervision likely ended", maskedActiveId)
                        isAccessDenied = true
                    } else {
                        Timber.tag(TAG).w(netEx, "Server fetch failed for ward policy %s, attempting offline cache", maskedActiveId)
                        isOffline = true
                        try {
                            snapshot = firestore.collection("policies").document(activeWardId).get(Source.CACHE).await()
                            isPolicyFromCache = true
                            hasPendingRemoteWrites = snapshot?.metadata?.hasPendingWrites() == true
                        } catch (cacheEx: Exception) {
                            if (cacheEx is CancellationException) throw cacheEx
                            Timber.tag(TAG).w(cacheEx, "Cache fetch failed or empty for ward %s", maskedActiveId)
                        }
                    }
                }

                val snapshotData = snapshot?.data
                val isLivePolicy = (snapshot != null && snapshot.exists() && snapshotData != null)
                val policy = if (isLivePolicy) {
                    DevicePolicyBundle.fromMap(snapshotData)
                } else {
                    DevicePolicyBundle.defaultPolicy()
                }

                if (isLivePolicy &&
                    policy.deactivationStatus == DevicePolicyBundle.DEACTIVATION_STATUS_COMPLETED &&
                    (accountabilityRepository.isPendingGuardianTeardown(activeWardId) || !policy.isSupervised)
                ) {
                    val cleaned = accountabilityRepository.completeGuardianSideTeardownCleanup(activeWardId, resolvedWardName)
                    _uiState.update { it.copy(isLoading = false) }
                    _events.send(
                        if (cleaned) GuardianControlEvent.WardTeardownCompleted
                        else GuardianControlEvent.SupervisionEnded
                    )
                    return@launch
                }

                com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordCloudSync(
                    app,
                    "WARD_POLICY_FETCH",
                    isSuccess = isLivePolicy && !isOffline && !isAccessDenied,
                    details = "wardId=$maskedActiveId, isLive=$isLivePolicy, offline=$isOffline, accessDenied=$isAccessDenied, curfew=${policy.curfewStartHour}:${policy.curfewStartMinute}-${policy.curfewEndHour}:${policy.curfewEndMinute}, selfControl=${policy.isSelfControlAllowed}"
                )

                val telemetry = GuardianTelemetryHelper.extractTelemetry(snapshot, policy)

                lateinit var updatedState: GuardianControlUiState
                var shouldRecomputeDerived = true
                _uiState.update { current ->
                    val keepExistingPolicy = !isLivePolicy && current.initialPolicySnapshot != null
                    val effectivePolicy = if (keepExistingPolicy) current.currentPolicy else policy
                    val hasPendingLocalTeardown = accountabilityRepository.isPendingGuardianTeardown(activeWardId)
                    shouldRecomputeDerived = !keepExistingPolicy ||
                        telemetry.wardActiveFortressId != current.wardActiveFortressId ||
                        telemetry.wardActiveFortressEndsAtWall != current.wardActiveFortressEndsAtWall ||
                        telemetry.wardIsCurfewActiveNow != current.wardIsCurfewActiveNow
                    val initial = effectivePolicy.copy(
                        dnsHost = effectivePolicy.dnsHost.trim(),
                        timeZoneId = effectivePolicy.timeZoneId.ifBlank { CurfewConfig.DEFAULT_TIMEZONE_ID }
                    )

                    GuardianTelemetryHelper.applyTelemetryToState(
                        current.copy(
                            wardId = activeWardId,
                            hasPendingLocalTeardown = hasPendingLocalTeardown,
                            isLoading = false,
                            isOffline = isOffline,
                            isPolicyFromCache = isPolicyFromCache,
                            hasPendingRemoteWrites = hasPendingRemoteWrites,
                            lastServerSyncWallMs = lastServerSyncWallMs,
                            isAccessDenied = isAccessDenied,
                            currentPolicy = effectivePolicy,
                            initialPolicySnapshot = if (isLivePolicy) initial else current.initialPolicySnapshot,
                            selectedStartHour = effectivePolicy.curfewStartHour,
                            selectedStartMinute = effectivePolicy.curfewStartMinute,
                            selectedEndHour = effectivePolicy.curfewEndHour,
                            selectedEndMinute = effectivePolicy.curfewEndMinute,
                            selectedWeekendStartHour = effectivePolicy.weekendCurfewStartHour,
                            selectedWeekendStartMinute = effectivePolicy.weekendCurfewStartMinute,
                            selectedWeekendEndHour = effectivePolicy.weekendCurfewEndHour,
                            selectedWeekendEndMinute = effectivePolicy.weekendCurfewEndMinute,
                            selectedTimeZoneId = effectivePolicy.timeZoneId.ifBlank { CurfewConfig.DEFAULT_TIMEZONE_ID },
                            isCurfewEnabled = effectivePolicy.isCurfewEnabled,
                            isWeekendCurfewEnabled = effectivePolicy.isWeekendCurfewEnabled,
                            isSelfControlAllowed = effectivePolicy.isSelfControlAllowed,
                            isVpnBlackholeEnabled = effectivePolicy.isVpnBlackholeEnabled,
                            isIncognitoBlocked = effectivePolicy.isIncognitoBlocked,
                            lockNewInstallsUntilApproved = effectivePolicy.lockNewInstallsUntilApproved,
                            newInstallFreezeConfig = effectivePolicy.effectiveNewInstallFreezeConfig(),
                            isDateTimeLocked = effectivePolicy.isDateTimeLocked,
                            isYouTubeRestrictedModeEnabled = effectivePolicy.isYouTubeRestrictedModeEnabled,
                            isForceGoogleSearchEnabled = effectivePolicy.isForceGoogleSearchEnabled,
                            isTelegramWebBlocked = effectivePolicy.isTelegramWebBlocked,
                            isScreenAiEnabledGlobally = effectivePolicy.isScreenAiEnabledGlobally,
                            dnsHost = effectivePolicy.dnsHost.trim()
                        ),
                        telemetry
                    ).also { updatedState = it }
                }
                if (shouldRecomputeDerived) {
                    scheduleDerivedComputation(updatedState)
                }
                drainPendingAiChangesAfterLoad(
                    activeWardId = updatedState.wardId,
                    baseline = updatedState.initialPolicySnapshot,
                    isAccessDenied = isAccessDenied
                )
                policyListenerDelegate.attachIfDesired()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error loading ward policy for %s", AiTelemetryReporter.maskIdentifier(state.wardId))
                _uiState.update { it.copy(isLoading = false, isOffline = true) }
                val hadPendingAi = remoteAiPatchHandler.consumeHasPendingDrafts()
                if (hadPendingAi) {
                    _events.send(
                        GuardianControlEvent.ShowFeedbackRes(
                            R.string.toast_guardian_policy_save_failed,
                            HisnFeedback.Severity.ERROR
                        )
                    )
                }
            }
        }
    }

    internal suspend fun drainPendingAiChangesAfterLoad(
        activeWardId: String,
        baseline: DevicePolicyBundle?,
        isAccessDenied: Boolean
    ) = remoteAiPatchHandler.drainPendingAiChangesAfterLoad(
        activeWardId = activeWardId,
        baseline = baseline,
        isAccessDenied = isAccessDenied
    )

    fun updateScreenAiSettingsFromSheet(
        enabled: Boolean?,
        sensitivity: String?,
        protectionLevel: String? = null,
        targetWardIdOverride: String? = null,
        baseEnabledOverride: Boolean? = null,
        baseSensitivityOverride: String? = null,
        baseProtectionLevelOverride: String? = null
    ) = remoteAiPatchHandler.updateScreenAiSettingsFromSheet(
        enabled = enabled,
        sensitivity = sensitivity,
        protectionLevel = protectionLevel,
        targetWardIdOverride = targetWardIdOverride,
        baseEnabledOverride = baseEnabledOverride,
        baseSensitivityOverride = baseSensitivityOverride,
        baseProtectionLevelOverride = baseProtectionLevelOverride
    )

    fun onPolicyReverted(reverted: DevicePolicyBundle) {
        lateinit var nextState: GuardianControlUiState
        _uiState.update {
            it.copy(
                currentPolicy = reverted,
                initialPolicySnapshot = reverted.copy(),
                selectedStartHour = reverted.curfewStartHour,
                selectedStartMinute = reverted.curfewStartMinute,
                selectedEndHour = reverted.curfewEndHour,
                selectedEndMinute = reverted.curfewEndMinute,
                selectedWeekendStartHour = reverted.weekendCurfewStartHour,
                selectedWeekendStartMinute = reverted.weekendCurfewStartMinute,
                selectedWeekendEndHour = reverted.weekendCurfewEndHour,
                selectedWeekendEndMinute = reverted.weekendCurfewEndMinute,
                selectedTimeZoneId = reverted.timeZoneId,
                isCurfewEnabled = reverted.isCurfewEnabled,
                isWeekendCurfewEnabled = reverted.isWeekendCurfewEnabled,
                isSelfControlAllowed = reverted.isSelfControlAllowed,
                isVpnBlackholeEnabled = reverted.isVpnBlackholeEnabled,
                isIncognitoBlocked = reverted.isIncognitoBlocked,
                lockNewInstallsUntilApproved = reverted.lockNewInstallsUntilApproved,
                newInstallFreezeConfig = reverted.effectiveNewInstallFreezeConfig(),
                isDateTimeLocked = reverted.isDateTimeLocked,
                isYouTubeRestrictedModeEnabled = reverted.isYouTubeRestrictedModeEnabled,
                isForceGoogleSearchEnabled = reverted.isForceGoogleSearchEnabled,
                isTelegramWebBlocked = reverted.isTelegramWebBlocked,
                isScreenAiEnabledGlobally = reverted.isScreenAiEnabledGlobally,
                dnsHost = reverted.dnsHost.trim()
            ).also { s -> nextState = s }
        }
        scheduleDerivedComputation(nextState)
    }

    fun onPolicyAcknowledged(acknowledged: DevicePolicyBundle) {
        lateinit var nextState: GuardianControlUiState
        _uiState.update {
            it.copy(
                currentPolicy = acknowledged,
                initialPolicySnapshot = acknowledged.copy(),
                isSelfControlAllowed = acknowledged.isSelfControlAllowed,
                isScreenAiEnabledGlobally = acknowledged.isScreenAiEnabledGlobally,
                version = acknowledged.version
            ).also { s -> nextState = s }
        }
        scheduleDerivedComputation(nextState)
    }

    fun applyUpdatedPolicyFromSubScreen(updated: DevicePolicyBundle) {
        onPolicyReverted(updated)
        _uiState.update { it.copy(version = updated.version) }
    }

    fun unlockWardActiveMode(target: String) {
        var acquired = false
        var missingBaseline = false
        var baseline: DevicePolicyBundle? = null
        var targetWardId = ""

        _uiState.update { current ->
            if (current.wardId.isBlank() || current.isSaving || current.isLoading) {
                current
            } else if (current.initialPolicySnapshot == null) {
                missingBaseline = true
                current
            } else {
                acquired = true
                baseline = current.initialPolicySnapshot
                targetWardId = current.wardId
                current.copy(isSaving = true)
            }
        }
        val safeBaseline = baseline
        if (!acquired || safeBaseline == null) {
            if (missingBaseline) {
                viewModelScope.launch {
                    _events.send(
                        GuardianControlEvent.ShowFeedbackRes(
                            R.string.toast_guardian_policy_save_failed,
                            HisnFeedback.Severity.ERROR
                        )
                    )
                }
            }
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val context = getApplication<Application>()
                val myUid = accountabilityRepository.getCachedUid()
                val myName = accountabilityRepository.getMyDisplayName()
                val pushedPolicy = policyRepository.mergeAndPushRemotePolicyPatch(
                    wardUid = targetWardId,
                    fallbackPolicy = safeBaseline,
                    guardianUidFallback = myUid,
                    guardianNameFallback = myName
                ) { latest ->
                    val now = TrustedTimeProvider.currentTimeMillis(context)
                    latest.copy(
                        remoteModeUnlockTarget = target,
                        remoteModeUnlockRequestedAt = now,
                        version = latest.version + 1,
                        updatedAt = now
                    )
                }
                withContext(Dispatchers.Main) {
                    if (pushedPolicy != null) {
                        _uiState.update {
                            it.copy(
                                currentPolicy = pushedPolicy,
                                initialPolicySnapshot = pushedPolicy.copy(),
                                version = pushedPolicy.version,
                                isSaving = false
                            )
                        }
                        _events.send(
                            GuardianControlEvent.ShowFeedbackRes(
                                R.string.toast_guardian_remote_unlock_sent,
                                HisnFeedback.Severity.SUCCESS
                            )
                        )
                    } else {
                        _uiState.update { it.copy(isSaving = false) }
                        val isOfflineFail = !NetworkConnectivityMonitor.isOnlineNow(context) ||
                            policyRepository.lastRemotePushFailureWasOffline
                        _events.send(
                            GuardianControlEvent.ShowFeedbackRes(
                                if (isOfflineFail) R.string.toast_remote_save_offline_draft_kept
                                else R.string.toast_guardian_policy_save_failed,
                                if (isOfflineFail) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error sending remote mode unlock target=%s", target)
                _uiState.update { it.copy(isSaving = false) }
                _events.send(
                    GuardianControlEvent.ShowFeedbackRes(
                        R.string.toast_guardian_policy_save_failed,
                        HisnFeedback.Severity.ERROR
                    )
                )
            } finally {
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun revokeSupervision() {
        var targetWardId = ""
        var targetWardName = ""
        var acquired = false
        _uiState.update { current ->
            val candidate = current.wardId.trim()
            if (candidate.isBlank() || current.isSaving || isTerminalEnded) {
                current
            } else {
                targetWardId = candidate
                targetWardName = current.wardName.trim()
                acquired = true
                current.copy(isSaving = true)
            }
        }
        if (!acquired) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                when (val outcome = accountabilityRepository.revokeSupervisionWithOutcome(targetWardId)) {
                    is SupervisionRevocationOutcome.RevokedOnServer -> {
                        isTerminalEnded = true
                        loadWardJob?.cancel()
                        stopPolicyListener()
                        _events.send(GuardianControlEvent.SupervisionEnded)
                    }
                    is SupervisionRevocationOutcome.UnverifiedPermissionDenied -> {
                        _pendingUnverifiedRevoke.value = PendingUnverifiedRevoke(
                            wardId = outcome.wardUid,
                            wardName = targetWardName
                        )
                    }
                    is SupervisionRevocationOutcome.Failed -> {
                        val app = getApplication<Application>()
                        val msg = AccountabilityErrorResolver.resolveMessage(app, outcome.cause)
                        _events.send(
                            GuardianControlEvent.ShowFeedbackString(
                                localizedString(R.string.toast_partner_delete_failed, msg),
                                HisnFeedback.Severity.ERROR
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error revoking supervision for ward")
                val app = getApplication<Application>()
                val msg = AccountabilityErrorResolver.resolveMessage(app, e)
                _events.send(
                    GuardianControlEvent.ShowFeedbackString(
                        localizedString(R.string.toast_partner_delete_failed, msg),
                        HisnFeedback.Severity.ERROR
                    )
                )
            } finally {
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    private fun localizedString(@StringRes resId: Int, vararg args: Any): String {
        val app = getApplication<Application>()
        val localizedCtx = runCatching { app.withAppLocale() }.getOrDefault(app)
        return localizedCtx.getString(resId, *args)
    }

    fun removeWardFromListOnly() {
        var targetWardId = ""
        var acquired = false
        _uiState.update { current ->
            val candidate = current.wardId.trim()
            if (candidate.isBlank() || current.isSaving || isTerminalEnded) {
                current
            } else {
                targetWardId = candidate
                acquired = true
                current.copy(isSaving = true)
            }
        }
        if (!acquired) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = accountabilityRepository.removeWardFromGuardianListOnly(targetWardId)
                result.fold(
                    onSuccess = {
                        isTerminalEnded = true
                        loadWardJob?.cancel()
                        stopPolicyListener()
                        _events.send(GuardianControlEvent.RemovedFromListOnly)
                    },
                    onFailure = { err ->
                        val app = getApplication<Application>()
                        val msg = AccountabilityErrorResolver.resolveMessage(app, err)
                        _events.send(
                            GuardianControlEvent.ShowFeedbackString(
                                localizedString(R.string.toast_partner_delete_failed, msg),
                                HisnFeedback.Severity.ERROR
                            )
                        )
                    }
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error removing ward from guardian list only")
                val app = getApplication<Application>()
                val msg = AccountabilityErrorResolver.resolveMessage(app, e)
                _events.send(
                    GuardianControlEvent.ShowFeedbackString(
                        localizedString(R.string.toast_partner_delete_failed, msg),
                        HisnFeedback.Severity.ERROR
                    )
                )
            } finally {
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun executeApprovedImmediateTeardown() {
        var targetWardId = ""
        var acquired = false
        _uiState.update { current ->
            val candidate = current.wardId.trim()
            if (candidate.isBlank() || current.isSaving || isTerminalEnded) {
                current
            } else {
                targetWardId = candidate
                acquired = true
                current.copy(isSaving = true)
            }
        }
        if (!acquired) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = accountabilityRepository.requestGuardianImmediateTeardown(targetWardId)
                result.fold(
                    onSuccess = { requestedAt ->
                        _uiState.update { current ->
                            current.copy(
                                hasPendingLocalTeardown = true,
                                currentPolicy = current.currentPolicy.copy(
                                    deactivationStatus = DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                                    deactivationRequestedAt = requestedAt,
                                    deactivationUnlockAt = maxOf(1L, requestedAt - 60_000L),
                                    deactivationHasQr = false,
                                    remoteTeardownRequestedAt = requestedAt
                                )
                            )
                        }
                        _events.send(
                            GuardianControlEvent.ShowFeedbackRes(
                                R.string.toast_guardian_remote_teardown_sent,
                                HisnFeedback.Severity.INFO
                            )
                        )
                    },
                    onFailure = { err ->
                        val app = getApplication<Application>()
                        val msg = AccountabilityErrorResolver.resolveMessage(app, err)
                        _events.send(
                            GuardianControlEvent.ShowFeedbackString(
                                localizedString(R.string.toast_guardian_remote_teardown_failed, msg),
                                HisnFeedback.Severity.ERROR
                            )
                        )
                    }
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error approving immediate teardown")
                val app = getApplication<Application>()
                val msg = AccountabilityErrorResolver.resolveMessage(app, e)
                _events.send(
                    GuardianControlEvent.ShowFeedbackString(
                        localizedString(R.string.toast_guardian_remote_teardown_failed, msg),
                        HisnFeedback.Severity.ERROR
                    )
                )
            } finally {
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun executeCancelPendingTeardown() {
        var targetWardId = ""
        var acquired = false
        _uiState.update { current ->
            val candidate = current.wardId.trim()
            if (candidate.isBlank() || current.isSaving || isTerminalEnded) {
                current
            } else {
                targetWardId = candidate
                acquired = true
                current.copy(isSaving = true)
            }
        }
        if (!acquired) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = accountabilityRepository.cancelGuardianImmediateTeardown(targetWardId)
                result.fold(
                    onSuccess = {
                        _uiState.update { current ->
                            current.copy(
                                hasPendingLocalTeardown = false,
                                currentPolicy = current.currentPolicy.copy(
                                    deactivationStatus = DevicePolicyBundle.DEACTIVATION_STATUS_CANCELLED,
                                    deactivationRequestedAt = null,
                                    deactivationUnlockAt = null,
                                    deactivationHasQr = false,
                                    remoteTeardownRequestedAt = null
                                )
                            )
                        }
                        _events.send(
                            GuardianControlEvent.ShowFeedbackRes(
                                R.string.toast_guardian_remote_teardown_cancelled,
                                HisnFeedback.Severity.SUCCESS
                            )
                        )
                    },
                    onFailure = { err ->
                        if (err is GuardianTeardownAlreadyCompletedException) {
                            isTerminalEnded = true
                            loadWardJob?.cancel()
                            stopPolicyListener()
                            _events.send(GuardianControlEvent.SupervisionEnded)
                        } else {
                            val app = getApplication<Application>()
                            val msg = AccountabilityErrorResolver.resolveMessage(app, err)
                            _events.send(
                                GuardianControlEvent.ShowFeedbackString(
                                    localizedString(R.string.toast_guardian_remote_teardown_failed, msg),
                                    HisnFeedback.Severity.ERROR
                                )
                            )
                        }
                    }
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error cancelling pending remote teardown")
                val app = getApplication<Application>()
                val msg = AccountabilityErrorResolver.resolveMessage(app, e)
                _events.send(
                    GuardianControlEvent.ShowFeedbackString(
                        localizedString(R.string.toast_guardian_remote_teardown_failed, msg),
                        HisnFeedback.Severity.ERROR
                    )
                )
            } finally {
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun renameWard(newName: String) {
        val state = _uiState.value
        if (newName.isBlank() || newName == state.wardName) return

        viewModelScope.launch(Dispatchers.IO) {
            val result = accountabilityRepository.renamePartner(state.wardId, newName, PartnerEntity.ROLE_WARD)
            result.onSuccess {
                _uiState.update { it.copy(wardName = newName) }
                _events.send(
                    GuardianControlEvent.ShowFeedbackRes(
                        R.string.toast_name_saved,
                        HisnFeedback.Severity.SUCCESS
                    )
                )
            }.onFailure { e ->
                Timber.tag(TAG).e(e, "Failed to rename ward")
                val msg = e.localizedMessage
                if (!msg.isNullOrBlank()) {
                    _events.send(GuardianControlEvent.ShowFeedbackString(msg, HisnFeedback.Severity.ERROR))
                } else {
                    _events.send(
                        GuardianControlEvent.ShowFeedbackRes(
                            R.string.toast_rename_failed,
                            HisnFeedback.Severity.ERROR
                        )
                    )
                }
            }
        }
    }

    fun startPolicyListener() = policyListenerDelegate.startPolicyListener()

    private fun scheduleDerivedComputation(state: GuardianControlUiState) {
        val gen = derivedGeneration.incrementAndGet()
        derivedComputeJob?.cancel()
        val app = getApplication<Application>()
        val targetPolicy = state.currentPolicy
        val hasAlert = !targetPolicy.guardianPolicySnapshot.isNullOrBlank() || targetPolicy.lastSelfModifiedAt != null
        val snapshotJson = targetPolicy.guardianPolicySnapshot
        val fortressId = state.wardActiveFortressId
        val fortressName = state.wardActiveFortressName
        val fortressEmergency = state.wardActiveFortressIsEmergency
        val fortressEndsAt = state.wardActiveFortressEndsAtWall
        val curfewActiveNow = state.wardIsCurfewActiveNow

        derivedComputeJob = activeScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val nowMs = TrustedTimeProvider.currentTimeMillis(app)
            val activeModesSnapshot = GuardianPolicyDiffSummarizer.activeModesSnapshotFromTelemetry(
                wardActiveFortressId = fortressId,
                wardActiveFortressName = fortressName,
                wardActiveFortressIsEmergency = fortressEmergency,
                wardActiveFortressEndsAtWall = fortressEndsAt,
                wardIsCurfewActiveNow = curfewActiveNow,
                nowWallMs = nowMs
            )
            val summaryStrings = GuardianPolicyDiffSummarizer.GuardianHubSummaryStrings.fromContext(app)
            val summaries = GuardianPolicyDiffSummarizer.buildGuardianHubSummaries(
                policy = targetPolicy,
                activeModesSnapshot = activeModesSnapshot,
                strings = summaryStrings
            )
            val diffLines = if (hasAlert) {
                val baseline = snapshotJson?.takeIf { it.isNotBlank() }?.let {
                    DevicePolicyBundle.fromJsonOrNull(it)
                }
                val diffStrings = GuardianPolicyDiffSummarizer.DiffStrings.fromContext(app)
                GuardianPolicyDiffSummarizer.summarizeDiffLines(
                    baseline = baseline,
                    current = targetPolicy,
                    strings = diffStrings
                )
            } else {
                emptyList()
            }
            currentCoroutineContext().ensureActive()
            if (derivedGeneration.get() != gen) return@launch
            _uiState.update { current ->
                if (derivedGeneration.get() != gen) current
                else current.copy(
                    hubSummaries = summaries,
                    selfControlDiffLines = diffLines
                )
            }
        }
    }

    fun stopPolicyListener() = policyListenerDelegate.stopPolicyListener()

    override fun onCleared() {
        derivedComputeJob?.cancel()
        derivedComputeJob = null
        stopPolicyListener()
        super.onCleared()
    }

    companion object {
        private const val TAG = "AntiPorn_GuardianVM"
        private const val SERVER_FETCH_TIMEOUT_MS = 8_000L
    }
}
