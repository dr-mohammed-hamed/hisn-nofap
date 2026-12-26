package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.GuardianTeardownAlreadyCompletedException
import com.drmohammed.antiporn.data.repository.PolicyRepository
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
    private val partnerDao: PartnerDao = HisnRoomDatabase.getInstance(application).partnerDao()
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(GuardianControlUiState())
    val uiState: StateFlow<GuardianControlUiState> = _uiState.asStateFlow()
    private var loadWardJob: Job? = null
    private var derivedComputeJob: Job? = null
    private val derivedGeneration = AtomicLong(0L)
    private val listenerLock = Any()
    @Volatile
    private var policyListenerRegistration: ListenerRegistration? = null
    @Volatile
    private var pendingAppsListenerRegistration: ListenerRegistration? = null
    @Volatile
    private var pendingLocksListenerRegistration: ListenerRegistration? = null
    @Volatile
    private var listeningWardId: String? = null
    @Volatile
    private var pendingAppsCount: Int = 0
    @Volatile
    private var pendingLocksCount: Int = 0
    @Volatile
    private var pendingAppsError: Boolean = false
    @Volatile
    private var pendingLocksError: Boolean = false
    @Volatile
    private var isListenerDesired: Boolean = false
    @Volatile
    private var isTerminalEnded: Boolean = false
    @Volatile
    private var isNetworkOnline: Boolean = true
    private var pendingRemoteAiPatch: Pair<Boolean, String>? = null

    private val _events = Channel<GuardianControlEvent>(Channel.BUFFERED)
    val events: Flow<GuardianControlEvent> = _events.receiveAsFlow()

    private var isInitialized = false

    init {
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

    fun initialize(wardId: String, wardName: String) {
        if (isInitialized) return
        isInitialized = true
        _uiState.update {
            it.copy(
                wardId = wardId,
                wardName = wardName
            )
        }
        loadWardPolicy()
    }

    fun loadWardPolicy() {
        val state = _uiState.value
        if (state.wardId.isBlank()) return

        loadWardJob?.cancel()
        _uiState.update { it.copy(isLoading = true) }

        loadWardJob = viewModelScope.launch(Dispatchers.IO) {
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

                val telemetry = extractTelemetry(snapshot, policy)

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

                    applyTelemetryToState(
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
                val queuedAiPatch = pendingRemoteAiPatch
                if (queuedAiPatch != null) {
                    pendingRemoteAiPatch = null
                    if (updatedState.initialPolicySnapshot != null && !isAccessDenied) {
                        updateScreenAiSettingsFromSheet(queuedAiPatch.first, queuedAiPatch.second)
                    } else {
                        _events.send(
                            GuardianControlEvent.ShowFeedbackRes(
                                R.string.toast_guardian_policy_save_failed,
                                HisnFeedback.Severity.ERROR
                            )
                        )
                    }
                }
                synchronized(listenerLock) {
                    if (isListenerDesired) {
                        attachPolicyListenerLocked()
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error loading ward policy for %s", AiTelemetryReporter.maskIdentifier(state.wardId))
                _uiState.update { it.copy(isLoading = false, isOffline = true) }
                if (pendingRemoteAiPatch != null) {
                    pendingRemoteAiPatch = null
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

    fun updateScreenAiSettingsFromSheet(enabled: Boolean, sensitivity: String) {
        val normalizedSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(sensitivity)
        var acquired = false
        var shouldQueue = false
        var wasSaving = false
        var baseline: DevicePolicyBundle? = null
        var previousEnabled = false
        var targetWardId = ""

        _uiState.update { current ->
            if (current.wardId.isBlank()) {
                current
            } else if (current.isLoading || (current.initialPolicySnapshot == null && !current.isAccessDenied && !current.isOffline)) {
                shouldQueue = true
                current
            } else if (current.isSaving) {
                wasSaving = true
                current
            } else if (current.initialPolicySnapshot == null) {
                current
            } else {
                acquired = true
                baseline = current.initialPolicySnapshot
                previousEnabled = current.isScreenAiEnabledGlobally
                targetWardId = current.wardId
                current.copy(
                    isScreenAiEnabledGlobally = enabled,
                    isSaving = true
                )
            }
        }

        if (shouldQueue) {
            pendingRemoteAiPatch = enabled to normalizedSensitivity
            return
        }
        val safeBaseline = baseline
        if (!acquired || safeBaseline == null) {
            if (targetWardId.isNotBlank() || wasSaving || _uiState.value.wardId.isNotBlank()) {
                val msgRes = if (wasSaving) {
                    R.string.guardian_policy_save_in_progress
                } else {
                    R.string.toast_guardian_policy_save_failed
                }
                val severity = if (wasSaving) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR
                viewModelScope.launch {
                    _events.send(GuardianControlEvent.ShowFeedbackRes(msgRes, severity))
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
                        isScreenAiEnabledGlobally = enabled,
                        screenAiSensitivity = normalizedSensitivity,
                        screenAiSchemaVersion = DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION,
                        version = latest.version + 1,
                        updatedAt = now
                    )
                }
                withContext(Dispatchers.Main) {
                    if (pushedPolicy != null) {
                        lateinit var nextState: GuardianControlUiState
                        _uiState.update {
                            it.copy(
                                currentPolicy = pushedPolicy,
                                initialPolicySnapshot = pushedPolicy.copy(),
                                isScreenAiEnabledGlobally = pushedPolicy.isScreenAiEnabledGlobally,
                                version = pushedPolicy.version,
                                isSaving = false
                            ).also { s -> nextState = s }
                        }
                        scheduleDerivedComputation(nextState)
                        _events.send(
                            GuardianControlEvent.ShowFeedbackRes(
                                R.string.guardian_ai_sheet_saved_feedback,
                                HisnFeedback.Severity.SUCCESS
                            )
                        )
                    } else {
                        _uiState.update {
                            it.copy(isScreenAiEnabledGlobally = previousEnabled, isSaving = false)
                        }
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
                Timber.tag(TAG).e(e, "Error updating AI Shield settings from sheet")
                _uiState.update { it.copy(isScreenAiEnabledGlobally = previousEnabled, isSaving = false) }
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
                val result = accountabilityRepository.revokeSupervision(targetWardId)
                result.fold(
                    onSuccess = {
                        isTerminalEnded = true
                        loadWardJob?.cancel()
                        stopPolicyListener()
                        _events.send(GuardianControlEvent.SupervisionEnded)
                    },
                    onFailure = { err ->
                        val app = getApplication<Application>()
                        val msg = err.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: app.getString(R.string.error_unknown)
                        _events.send(
                            GuardianControlEvent.ShowFeedbackString(
                                app.getString(R.string.toast_partner_delete_failed, msg),
                                HisnFeedback.Severity.ERROR
                            )
                        )
                    }
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error revoking supervision for ward")
                val app = getApplication<Application>()
                val msg = e.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: app.getString(R.string.error_unknown)
                _events.send(
                    GuardianControlEvent.ShowFeedbackString(
                        app.getString(R.string.toast_partner_delete_failed, msg),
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
                        val msg = err.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: app.getString(R.string.error_unknown)
                        _events.send(
                            GuardianControlEvent.ShowFeedbackString(
                                app.getString(R.string.toast_guardian_remote_teardown_failed, msg),
                                HisnFeedback.Severity.ERROR
                            )
                        )
                    }
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error approving immediate teardown")
                val app = getApplication<Application>()
                val msg = e.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: app.getString(R.string.error_unknown)
                _events.send(
                    GuardianControlEvent.ShowFeedbackString(
                        app.getString(R.string.toast_guardian_remote_teardown_failed, msg),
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
                            val msg = err.localizedMessage?.takeIf { it.isNotBlank() }
                                ?: app.getString(R.string.error_unknown)
                            _events.send(
                                GuardianControlEvent.ShowFeedbackString(
                                    app.getString(R.string.toast_guardian_remote_teardown_failed, msg),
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
                val msg = e.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: app.getString(R.string.error_unknown)
                _events.send(
                    GuardianControlEvent.ShowFeedbackString(
                        app.getString(R.string.toast_guardian_remote_teardown_failed, msg),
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

    fun startPolicyListener() {
        synchronized(listenerLock) {
            if (isTerminalEnded) return
            isListenerDesired = true
            attachPolicyListenerLocked()
        }
    }

    private fun attachPolicyListenerLocked() {
        val state = _uiState.value
        val targetWardId = state.wardId.trim()
        if (targetWardId.isBlank() || isTerminalEnded) return
        val maskedWardId = AiTelemetryReporter.maskIdentifier(targetWardId)
        synchronized(listenerLock) {
            if (!isListenerDesired || isTerminalEnded) return
            removeListenersLocked()
            if (listeningWardId != targetWardId) {
                pendingAppsCount = 0
                pendingLocksCount = 0
                pendingAppsError = false
                pendingLocksError = false
                _uiState.update { it.copy(pendingApprovalsCount = 0, hasApprovalsCountError = false) }
            }
            listeningWardId = targetWardId
            try {
                val firestore = FirebaseFirestore.getInstance()
                val wardPolicyRef = firestore.collection(UnlockRequestRepository.COLLECTION_POLICIES)
                    .document(targetWardId)
                policyListenerRegistration = wardPolicyRef
                    .addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                        synchronized(listenerLock) {
                            if (!isListenerDesired || listeningWardId != targetWardId) return@addSnapshotListener
                        }
                        if (error != null) {
                            if (error.code == FirebaseFirestoreException.Code.PERMISSION_DENIED &&
                                FirebaseAuth.getInstance().currentUser != null
                            ) {
                                viewModelScope.launch(Dispatchers.IO) {
                                    val isPendingOrRemoved = accountabilityRepository.isPendingGuardianTeardown(targetWardId) ||
                                        partnerDao.getPartnerByIdAndRole(targetWardId, PartnerEntity.ROLE_WARD) == null
                                    if (isPendingOrRemoved) {
                                        stopPolicyListener()
                                        val cleaned = accountabilityRepository.completeGuardianSideTeardownCleanup(
                                            targetWardId,
                                            _uiState.value.wardName
                                        )
                                        _events.send(
                                            if (cleaned) GuardianControlEvent.WardTeardownCompleted
                                            else GuardianControlEvent.SupervisionEnded
                                        )
                                    } else {
                                        Timber.tag(TAG).w(error, "Error in real-time policy listener for ward %s", maskedWardId)
                                        _uiState.update { it.copy(isAccessDenied = true, isOffline = false) }
                                    }
                                }
                                return@addSnapshotListener
                            }
                            Timber.tag(TAG).w(error, "Error in real-time policy listener for ward %s", maskedWardId)
                            return@addSnapshotListener
                        }
                        if (snapshot == null || !snapshot.exists()) return@addSnapshotListener
                        val snapshotData = snapshot.data ?: return@addSnapshotListener
                        val fromCache = snapshot.metadata.isFromCache
                        val pendingWrites = snapshot.metadata.hasPendingWrites()
                        val app = getApplication<Application>()
                        val effectiveOffline = !isNetworkOnline || fromCache
                        val policy = DevicePolicyBundle.fromMap(snapshotData)
                        if (policy.deactivationStatus == DevicePolicyBundle.DEACTIVATION_STATUS_COMPLETED &&
                            (accountabilityRepository.isPendingGuardianTeardown(targetWardId) || !policy.isSupervised)
                        ) {
                            stopPolicyListener()
                            viewModelScope.launch(Dispatchers.IO) {
                                val cleaned = accountabilityRepository.completeGuardianSideTeardownCleanup(
                                    targetWardId,
                                    _uiState.value.wardName
                                )
                                _events.send(
                                    if (cleaned) GuardianControlEvent.WardTeardownCompleted
                                    else GuardianControlEvent.SupervisionEnded
                                )
                            }
                            return@addSnapshotListener
                        }
                        val telemetry = extractTelemetry(snapshot, policy)

                        lateinit var nextState: GuardianControlUiState
                        var shouldRecomputeDerived = false
                        _uiState.update { current ->
                            val nextServerSyncWallMs = if (!fromCache) {
                                TrustedTimeProvider.currentTimeMillis(app)
                            } else {
                                current.lastServerSyncWallMs
                            }
                            val keepLocalEdits = current.hasUnsavedChanges || current.isSaving
                            if (!keepLocalEdits) {
                                val normalizedTz = policy.timeZoneId.ifBlank { CurfewConfig.DEFAULT_TIMEZONE_ID }
                                val normalizedDns = policy.dnsHost.trim()
                                val initial = policy.copy(
                                    dnsHost = normalizedDns,
                                    timeZoneId = normalizedTz
                                )
                                val policyChanged = policy != current.currentPolicy
                                val telemetryChanged =
                                    telemetry.wardActiveFortressId != current.wardActiveFortressId ||
                                        telemetry.wardActiveFortressEndsAtWall != current.wardActiveFortressEndsAtWall ||
                                        telemetry.wardIsCurfewActiveNow != current.wardIsCurfewActiveNow
                                shouldRecomputeDerived = policyChanged || telemetryChanged
                                applyTelemetryToState(
                                    current.copy(
                                        currentPolicy = policy,
                                        initialPolicySnapshot = initial,
                                        selectedStartHour = policy.curfewStartHour,
                                        selectedStartMinute = policy.curfewStartMinute,
                                        selectedEndHour = policy.curfewEndHour,
                                        selectedEndMinute = policy.curfewEndMinute,
                                        selectedWeekendStartHour = policy.weekendCurfewStartHour,
                                        selectedWeekendStartMinute = policy.weekendCurfewStartMinute,
                                        selectedWeekendEndHour = policy.weekendCurfewEndHour,
                                        selectedWeekendEndMinute = policy.weekendCurfewEndMinute,
                                        selectedTimeZoneId = normalizedTz,
                                        isCurfewEnabled = policy.isCurfewEnabled,
                                        isWeekendCurfewEnabled = policy.isWeekendCurfewEnabled,
                                        isSelfControlAllowed = policy.isSelfControlAllowed,
                                        isVpnBlackholeEnabled = policy.isVpnBlackholeEnabled,
                                        isIncognitoBlocked = policy.isIncognitoBlocked,
                                        lockNewInstallsUntilApproved = policy.lockNewInstallsUntilApproved,
                                        newInstallFreezeConfig = policy.effectiveNewInstallFreezeConfig(),
                                        isDateTimeLocked = policy.isDateTimeLocked,
                                        isYouTubeRestrictedModeEnabled = policy.isYouTubeRestrictedModeEnabled,
                                        isForceGoogleSearchEnabled = policy.isForceGoogleSearchEnabled,
                                        isTelegramWebBlocked = policy.isTelegramWebBlocked,
                                        isScreenAiEnabledGlobally = policy.isScreenAiEnabledGlobally,
                                        dnsHost = normalizedDns,
                                        isOffline = effectiveOffline,
                                        isPolicyFromCache = fromCache,
                                        hasPendingRemoteWrites = pendingWrites,
                                        lastServerSyncWallMs = nextServerSyncWallMs,
                                        isAccessDenied = false
                                    ),
                                    telemetry
                                ).also { nextState = it }
                            } else {
                                if (telemetry.wardActiveFortressId != current.wardActiveFortressId ||
                                    telemetry.wardActiveFortressEndsAtWall != current.wardActiveFortressEndsAtWall ||
                                    telemetry.wardIsCurfewActiveNow != current.wardIsCurfewActiveNow
                                ) {
                                    val policyChanged = policy != current.currentPolicy
                                val telemetryChanged =
                                    telemetry.wardActiveFortressId != current.wardActiveFortressId ||
                                        telemetry.wardActiveFortressEndsAtWall != current.wardActiveFortressEndsAtWall ||
                                        telemetry.wardIsCurfewActiveNow != current.wardIsCurfewActiveNow
                                shouldRecomputeDerived = policyChanged || telemetryChanged
                                }
                                applyTelemetryToState(
                                    current.copy(
                                        isOffline = effectiveOffline,
                                        isPolicyFromCache = fromCache,
                                        hasPendingRemoteWrites = pendingWrites,
                                        lastServerSyncWallMs = nextServerSyncWallMs,
                                        isAccessDenied = false
                                    ),
                                    telemetry
                                ).also { nextState = it }
                            }
                        }
                        if (shouldRecomputeDerived) {
                            scheduleDerivedComputation(nextState)
                        }
                    }

                // Real-time pending app approvals count
                pendingAppsListenerRegistration = wardPolicyRef
                    .collection("approvals")
                    .whereEqualTo("status", "PENDING")
                    .limit(100)
                    .addSnapshotListener { snapshot, error ->
                        if (error != null) {
                            Timber.tag(TAG).w(error, "Error in pending app approvals count listener for ward %s", maskedWardId)
                            synchronized(listenerLock) {
                                if (!isListenerDesired || listeningWardId != targetWardId) return@addSnapshotListener
                                pendingAppsError = true
                                if (error.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                                    pendingAppsCount = 0
                                }
                                val total = pendingAppsCount + pendingLocksCount
                                val hasErr = pendingAppsError || pendingLocksError
                                _uiState.update { it.copy(pendingApprovalsCount = total, hasApprovalsCountError = hasErr) }
                            }
                            return@addSnapshotListener
                        }
                        if (snapshot == null) return@addSnapshotListener
                        synchronized(listenerLock) {
                            if (!isListenerDesired || listeningWardId != targetWardId) return@addSnapshotListener
                            pendingAppsError = false
                            pendingAppsCount = snapshot.size()
                            val total = pendingAppsCount + pendingLocksCount
                            val hasErr = pendingAppsError || pendingLocksError
                            _uiState.update { it.copy(pendingApprovalsCount = total, hasApprovalsCountError = hasErr) }
                        }
                    }

                // Real-time pending lock/unlock requests count
                pendingLocksListenerRegistration = wardPolicyRef
                    .collection(UnlockRequestRepository.COLLECTION_UNLOCK_REQUESTS)
                    .whereEqualTo(GuardianUnlockRequest.FIELD_STATUS, UnlockRequestStatus.PENDING.wireValue)
                    .limit(UnlockRequestRepository.MAX_LIST_LIMIT)
                    .addSnapshotListener { snapshot, error ->
                        if (error != null) {
                            Timber.tag(TAG).w(error, "Error in pending unlock requests count listener for ward %s", maskedWardId)
                            synchronized(listenerLock) {
                                if (!isListenerDesired || listeningWardId != targetWardId) return@addSnapshotListener
                                pendingLocksError = true
                                if (error.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                                    pendingLocksCount = 0
                                }
                                val total = pendingAppsCount + pendingLocksCount
                                val hasErr = pendingAppsError || pendingLocksError
                                _uiState.update { it.copy(pendingApprovalsCount = total, hasApprovalsCountError = hasErr) }
                            }
                            return@addSnapshotListener
                        }
                        if (snapshot == null) return@addSnapshotListener
                        synchronized(listenerLock) {
                            if (!isListenerDesired || listeningWardId != targetWardId) return@addSnapshotListener
                            pendingLocksError = false
                            pendingLocksCount = snapshot.size()
                            val total = pendingAppsCount + pendingLocksCount
                            val hasErr = pendingAppsError || pendingLocksError
                            _uiState.update { it.copy(pendingApprovalsCount = total, hasApprovalsCountError = hasErr) }
                        }
                    }

                Timber.tag(TAG).i("Attached real-time policy & approvals count listeners for ward %s", maskedWardId)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to attach real-time listeners for ward %s", maskedWardId)
            }
        }
    }

    private fun removeListenersLocked() {
        policyListenerRegistration?.remove()
        policyListenerRegistration = null
        pendingAppsListenerRegistration?.remove()
        pendingAppsListenerRegistration = null
        pendingLocksListenerRegistration?.remove()
        pendingLocksListenerRegistration = null
    }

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

        derivedComputeJob = viewModelScope.launch(Dispatchers.Default) {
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

    fun stopPolicyListener() {
        synchronized(listenerLock) {
            isListenerDesired = false
            removeListenersLocked()
        }
    }

    override fun onCleared() {
        derivedComputeJob?.cancel()
        derivedComputeJob = null
        stopPolicyListener()
        super.onCleared()
    }

    private data class WardTelemetrySnapshot(
        val version: Long,
        val acknowledgedVersion: Long,
        val lastAcknowledgedAt: Long,
        val lastHeartbeat: Long,
        val wardHasAccessibilityService: Boolean?,
        val wardHasUsageStats: Boolean?,
        val wardCanWriteSecureSettings: Boolean?,
        val wardLocalVpnFallbackActive: Boolean?,
        val wardCapabilitiesUpdatedAt: Long,
        val wardA11yTamperAt: Long,
        val wardSdkInt: Int?,
        val wardActiveFortressId: String?,
        val wardActiveFortressName: String?,
        val wardActiveFortressIsEmergency: Boolean,
        val wardActiveFortressEndsAtWall: Long,
        val wardIsCurfewActiveNow: Boolean,
        val wardActiveModesUpdatedAt: Long,
        val wardPlusBadgeVisible: Boolean
    )

    private fun extractTelemetry(
        snapshot: com.google.firebase.firestore.DocumentSnapshot?,
        policy: DevicePolicyBundle
    ): WardTelemetrySnapshot = WardTelemetrySnapshot(
        version = snapshot?.getLong("version") ?: policy.version,
        acknowledgedVersion = snapshot?.getLong("acknowledgedVersion") ?: 0L,
        lastAcknowledgedAt = snapshot?.getLong("lastAcknowledgedAt") ?: 0L,
        lastHeartbeat = snapshot?.getLong("lastHeartbeat") ?: 0L,
        wardHasAccessibilityService = snapshot?.getBoolean("wardHasAccessibilityService")
            ?: policy.wardHasAccessibilityService,
        wardHasUsageStats = snapshot?.getBoolean("wardHasUsageStats")
            ?: policy.wardHasUsageStats,
        wardCanWriteSecureSettings = snapshot?.getBoolean("wardCanWriteSecureSettings")
            ?: policy.wardCanWriteSecureSettings,
        wardLocalVpnFallbackActive = snapshot?.getBoolean("wardLocalVpnFallbackActive")
            ?: policy.wardLocalVpnFallbackActive,
        wardCapabilitiesUpdatedAt = snapshot?.getLong("wardCapabilitiesUpdatedAt")
            ?: policy.wardCapabilitiesUpdatedAt,
        wardA11yTamperAt = snapshot?.getLong("wardA11yTamperAt")
            ?: policy.wardA11yTamperAt,
        wardSdkInt = snapshot?.getLong("wardSdkInt")?.toInt()
            ?: policy.wardSdkInt,
        wardActiveFortressId = snapshot?.getString("wardActiveFortressId")?.takeIf { it.isNotBlank() }
            ?: policy.wardActiveFortressId,
        wardActiveFortressName = snapshot?.getString("wardActiveFortressName")?.takeIf { it.isNotBlank() }
            ?: policy.wardActiveFortressName,
        wardActiveFortressIsEmergency = snapshot?.getBoolean("wardActiveFortressIsEmergency")
            ?: policy.wardActiveFortressIsEmergency,
        wardActiveFortressEndsAtWall = snapshot?.getLong("wardActiveFortressEndsAtWall")
            ?: policy.wardActiveFortressEndsAtWall,
        wardIsCurfewActiveNow = snapshot?.getBoolean("wardIsCurfewActiveNow")
            ?: policy.wardIsCurfewActiveNow,
        wardActiveModesUpdatedAt = snapshot?.getLong("wardActiveModesUpdatedAt")
            ?: policy.wardActiveModesUpdatedAt,
        wardPlusBadgeVisible = snapshot?.getBoolean(PlusAccountabilityBadgeSyncer.FIELD_WARD_PLUS_BADGE_VISIBLE) == true
    )

    private fun applyTelemetryToState(
        state: GuardianControlUiState,
        telemetry: WardTelemetrySnapshot
    ): GuardianControlUiState = state.copy(
        version = telemetry.version,
        acknowledgedVersion = telemetry.acknowledgedVersion,
        lastAcknowledgedAt = telemetry.lastAcknowledgedAt,
        lastHeartbeat = telemetry.lastHeartbeat,
        wardHasAccessibilityService = telemetry.wardHasAccessibilityService,
        wardHasUsageStats = telemetry.wardHasUsageStats,
        wardCanWriteSecureSettings = telemetry.wardCanWriteSecureSettings,
        currentPolicy = state.currentPolicy.copy(
            wardLocalVpnFallbackActive = telemetry.wardLocalVpnFallbackActive
        ),
        wardCapabilitiesUpdatedAt = telemetry.wardCapabilitiesUpdatedAt,
        wardA11yTamperAt = telemetry.wardA11yTamperAt,
        wardSdkInt = telemetry.wardSdkInt,
        wardActiveFortressId = telemetry.wardActiveFortressId,
        wardActiveFortressName = telemetry.wardActiveFortressName,
        wardActiveFortressIsEmergency = telemetry.wardActiveFortressIsEmergency,
        wardActiveFortressEndsAtWall = telemetry.wardActiveFortressEndsAtWall,
        wardIsCurfewActiveNow = telemetry.wardIsCurfewActiveNow,
        wardActiveModesUpdatedAt = telemetry.wardActiveModesUpdatedAt,
        isWardPlusBadgeVisible = telemetry.wardPlusBadgeVisible
    )

    companion object {
        private const val TAG = "AntiPorn_GuardianVM"
        private const val SERVER_FETCH_TIMEOUT_MS = 8_000L
    }
}
