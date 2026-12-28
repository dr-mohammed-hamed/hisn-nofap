package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.UnlockRequestRepository
import com.drmohammed.antiporn.data.repository.completeGuardianSideTeardownCleanup
import com.drmohammed.antiporn.data.repository.isPendingGuardianTeardown
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Manages Firestore real-time policy and pending approvals count listeners
 * for [GuardianControlViewModel].
 */
internal class GuardianPolicyListenerDelegate(
    private val application: Application,
    private val accountabilityRepository: AccountabilityRepository,
    private val partnerDao: PartnerDao,
    private val viewModelScope: CoroutineScope,
    private val uiState: MutableStateFlow<GuardianControlUiState>,
    private val events: Channel<GuardianControlEvent>,
    private val isNetworkOnlineProvider: () -> Boolean,
    private val isTerminalEndedProvider: () -> Boolean,
    private val scheduleDerivedComputation: (GuardianControlUiState) -> Unit
) {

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

    fun startPolicyListener() {
        synchronized(listenerLock) {
            if (isTerminalEndedProvider()) return
            isListenerDesired = true
            attachPolicyListenerLocked()
        }
    }

    fun attachIfDesired() {
        synchronized(listenerLock) {
            if (isListenerDesired) {
                attachPolicyListenerLocked()
            }
        }
    }

    fun stopPolicyListener() {
        synchronized(listenerLock) {
            isListenerDesired = false
            removeListenersLocked()
        }
    }

    private fun attachPolicyListenerLocked() {
        val targetWardId = uiState.value.wardId.trim()
        if (targetWardId.isBlank() || isTerminalEndedProvider()) return
        val maskedWardId = AiTelemetryReporter.maskIdentifier(targetWardId)
        synchronized(listenerLock) {
            if (!isListenerDesired || isTerminalEndedProvider()) return
            removeListenersLocked()
            if (listeningWardId != targetWardId) {
                pendingAppsCount = 0
                pendingLocksCount = 0
                pendingAppsError = false
                pendingLocksError = false
                uiState.update { it.copy(pendingApprovalsCount = 0, hasApprovalsCountError = false) }
            }
            listeningWardId = targetWardId
            try {
                val wardPolicyRef = FirebaseFirestore.getInstance()
                    .collection(UnlockRequestRepository.COLLECTION_POLICIES)
                    .document(targetWardId)

                policyListenerRegistration = wardPolicyRef
                    .addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                        synchronized(listenerLock) {
                            if (!isListenerDesired || listeningWardId != targetWardId) return@addSnapshotListener
                        }
                        if (error != null) {
                            handlePolicyListenerError(targetWardId, maskedWardId, error)
                            return@addSnapshotListener
                        }
                        if (snapshot == null || !snapshot.exists()) return@addSnapshotListener
                        val snapshotData = snapshot.data ?: return@addSnapshotListener
                        val fromCache = snapshot.metadata.isFromCache
                        val pendingWrites = snapshot.metadata.hasPendingWrites()
                        val effectiveOffline = !isNetworkOnlineProvider() || fromCache
                        val policy = DevicePolicyBundle.fromMap(snapshotData)
                        if (policy.deactivationStatus == DevicePolicyBundle.DEACTIVATION_STATUS_COMPLETED &&
                            (accountabilityRepository.isPendingGuardianTeardown(targetWardId) || !policy.isSupervised)
                        ) {
                            stopPolicyListener()
                            viewModelScope.launch(Dispatchers.IO) {
                                val cleaned = accountabilityRepository.completeGuardianSideTeardownCleanup(
                                    targetWardId,
                                    uiState.value.wardName
                                )
                                events.send(
                                    if (cleaned) GuardianControlEvent.WardTeardownCompleted
                                    else GuardianControlEvent.SupervisionEnded
                                )
                            }
                            return@addSnapshotListener
                        }
                        val telemetry = GuardianTelemetryHelper.extractTelemetry(snapshot, policy)
                        applySnapshotUpdate(policy, telemetry, effectiveOffline, fromCache, pendingWrites)
                    }

                pendingAppsListenerRegistration = wardPolicyRef
                    .collection("approvals")
                    .whereEqualTo("status", "PENDING")
                    .limit(100)
                    .addSnapshotListener { snapshot, error ->
                        if (error != null) {
                            Timber.tag(TAG).w(error, "Error in pending app approvals count listener for ward %s", maskedWardId)
                            updatePendingCount(targetWardId, isApps = true, count = null, error = error)
                            return@addSnapshotListener
                        }
                        if (snapshot == null) return@addSnapshotListener
                        updatePendingCount(targetWardId, isApps = true, count = snapshot.size(), error = null)
                    }

                pendingLocksListenerRegistration = wardPolicyRef
                    .collection(UnlockRequestRepository.COLLECTION_UNLOCK_REQUESTS)
                    .whereEqualTo(GuardianUnlockRequest.FIELD_STATUS, UnlockRequestStatus.PENDING.wireValue)
                    .limit(UnlockRequestRepository.MAX_LIST_LIMIT)
                    .addSnapshotListener { snapshot, error ->
                        if (error != null) {
                            Timber.tag(TAG).w(error, "Error in pending unlock requests count listener for ward %s", maskedWardId)
                            updatePendingCount(targetWardId, isApps = false, count = null, error = error)
                            return@addSnapshotListener
                        }
                        if (snapshot == null) return@addSnapshotListener
                        updatePendingCount(targetWardId, isApps = false, count = snapshot.size(), error = null)
                    }

                Timber.tag(TAG).i("Attached real-time policy & approvals count listeners for ward %s", maskedWardId)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to attach real-time listeners for ward %s", maskedWardId)
            }
        }
    }

    private fun handlePolicyListenerError(
        targetWardId: String,
        maskedWardId: String,
        error: FirebaseFirestoreException
    ) {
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
                        uiState.value.wardName
                    )
                    events.send(
                        if (cleaned) GuardianControlEvent.WardTeardownCompleted
                        else GuardianControlEvent.SupervisionEnded
                    )
                } else {
                    Timber.tag(TAG).w(error, "Error in real-time policy listener for ward %s", maskedWardId)
                    uiState.update { it.copy(isAccessDenied = true, isOffline = false) }
                }
            }
            return
        }
        Timber.tag(TAG).w(error, "Error in real-time policy listener for ward %s", maskedWardId)
    }

    private fun applySnapshotUpdate(
        policy: DevicePolicyBundle,
        telemetry: GuardianTelemetryHelper.WardTelemetrySnapshot,
        effectiveOffline: Boolean,
        fromCache: Boolean,
        pendingWrites: Boolean
    ) {
        lateinit var nextState: GuardianControlUiState
        var shouldRecomputeDerived = false
        uiState.update { current ->
            val nextServerSyncWallMs = if (!fromCache) {
                TrustedTimeProvider.currentTimeMillis(application)
            } else {
                current.lastServerSyncWallMs
            }
            val keepLocalEdits = current.hasUnsavedChanges || current.isSaving
            if (!keepLocalEdits) {
                val normalizedTz = policy.timeZoneId.ifBlank { CurfewConfig.DEFAULT_TIMEZONE_ID }
                val normalizedDns = policy.dnsHost.trim()
                val initial = policy.copy(dnsHost = normalizedDns, timeZoneId = normalizedTz)
                val policyChanged = policy != current.currentPolicy
                val telemetryChanged =
                    telemetry.wardActiveFortressId != current.wardActiveFortressId ||
                        telemetry.wardActiveFortressEndsAtWall != current.wardActiveFortressEndsAtWall ||
                        telemetry.wardIsCurfewActiveNow != current.wardIsCurfewActiveNow
                shouldRecomputeDerived = policyChanged || telemetryChanged
                GuardianTelemetryHelper.applyTelemetryToState(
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
                GuardianTelemetryHelper.applyTelemetryToState(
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

    private fun updatePendingCount(
        targetWardId: String,
        isApps: Boolean,
        count: Int?,
        error: FirebaseFirestoreException?
    ) {
        synchronized(listenerLock) {
            if (!isListenerDesired || listeningWardId != targetWardId) return
            if (error != null) {
                if (isApps) {
                    pendingAppsError = true
                    if (error.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) pendingAppsCount = 0
                } else {
                    pendingLocksError = true
                    if (error.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) pendingLocksCount = 0
                }
            } else if (count != null) {
                if (isApps) {
                    pendingAppsError = false
                    pendingAppsCount = count
                } else {
                    pendingLocksError = false
                    pendingLocksCount = count
                }
            }
            val total = pendingAppsCount + pendingLocksCount
            val hasErr = pendingAppsError || pendingLocksError
            uiState.update { it.copy(pendingApprovalsCount = total, hasApprovalsCountError = hasErr) }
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

    companion object {
        private const val TAG = "AntiPorn_GuardianVM"
    }
}
