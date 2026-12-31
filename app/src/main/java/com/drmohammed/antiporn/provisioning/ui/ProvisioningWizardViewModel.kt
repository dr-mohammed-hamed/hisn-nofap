package com.drmohammed.antiporn.provisioning.ui

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.engine.ActivationFailureRouter
import com.drmohammed.antiporn.provisioning.engine.ActivationNextStep
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationCoordinator
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationState
import com.drmohammed.antiporn.provisioning.engine.BlockingSecondaryUser
import com.drmohammed.antiporn.provisioning.engine.CancelRequestResult
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.OemPermissionMonitorHelper
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightInspection
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightStatus
import com.drmohammed.antiporn.provisioning.engine.PromotionFailureReason
import com.drmohammed.antiporn.provisioning.engine.PromotionResult
import com.drmohammed.antiporn.provisioning.engine.ProvisioningFreezeRecoveryStore
import com.drmohammed.antiporn.provisioning.engine.UserRemovalTargetSnapshot
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.provisioning.profiles.ActivationProfileRegistry
import com.drmohammed.antiporn.provisioning.profiles.DeviceActivationProfile
import com.drmohammed.antiporn.provisioning.profiles.specs.DefaultAospProfile
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationFactory
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import com.drmohammed.antiporn.provisioning.service.ConnectRecoveryStore
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

data class ProvisioningWizardUiState(
    val discoveredPairingPort: Int = 0,
    val discoveredConnectPort: Int = 0,
    val manualPairingPort: Int? = null,
    val manualConnectPort: Int? = null,
    val isManualPairingPortInputInvalid: Boolean = false,
    val isManualConnectPortInputInvalid: Boolean = false,
    val isAutoDiscoveryExhausted: Boolean = false,
    val isManualPortExpanded: Boolean = false,
    val isConnectRecovery: Boolean = false,
    val connectDiscoveryAttempt: Int = 0,
    val resumeConnectDiscoveryAttempt: Int? = null,
    val isPromoting: Boolean = false,
    val isCleaningSecondaryUsers: Boolean = false,
    val pendingBlockingUsersJson: String? = null,
    val unsubmittedPortCaptureCount: Int = 0,
    val isSplitScreenEscalationDismissed: Boolean = false,
    val hasSavedPairingKey: Boolean = false,
    val isWirelessDebuggingEnabled: Boolean = false,
    val isDevOptionsEnabled: Boolean = false,
    val activationProfile: DeviceActivationProfile = DefaultAospProfile.profile,
    val oemPreFlight: OemPreFlightInspection = OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null),
    val isPreFlightLoaded: Boolean = false,
    val isOemUnknownAcknowledged: Boolean = false,
    val isAlternativeMethodsExpanded: Boolean = false
) {
    fun shouldSuggestSplitScreenFallback(): Boolean =
        unsubmittedPortCaptureCount >= 2 && !isPromoting && !isSplitScreenEscalationDismissed

    fun shouldShowFastPathCard(): Boolean =
        !isPromoting && !isConnectRecovery && resumeConnectDiscoveryAttempt == null && hasSavedPairingKey

    fun isFastPathReadyToActivate(): Boolean =
        isWirelessDebuggingEnabled || effectiveConnectPort() in 1..65535

    fun canRunFastPathNow(isWifiValid: Boolean): Boolean =
        shouldShowFastPathCard() && isWifiValid && isFastPathReadyToActivate()

    // N07: Prefer valid manual pairing port when expanded; ignore collapsed manual ports.
    // Never silently fall back to mDNS when the user entered invalid text into the expanded field.
    fun effectivePairingPort(): Int = when {
        isConnectRecovery -> 0
        isManualPortExpanded && isManualPairingPortInputInvalid -> 0
        isManualPortExpanded && manualPairingPort != null && manualPairingPort in 1..65535 -> manualPairingPort
        else -> discoveredPairingPort.takeIf { it in 1..65535 } ?: 0
    }

    fun effectiveConnectPort(): Int = when {
        (isManualPortExpanded || isConnectRecovery) && isManualConnectPortInputInvalid -> 0
        (isManualPortExpanded || isConnectRecovery) && manualConnectPort != null && manualConnectPort in 1..65535 -> manualConnectPort
        else -> discoveredConnectPort.takeIf { it in 1..65535 } ?: 0
    }

    // N08: Only pass explicitPort when the user actively entered a valid expanded manual connect port.
    fun explicitManualConnectPort(): Int =
        if ((isManualPortExpanded || isConnectRecovery) && !isManualConnectPortInputInvalid) {
            manualConnectPort?.takeIf { it in 1..65535 } ?: 0
        } else {
            0
        }

    fun hasInvalidExpandedManualPort(): Boolean =
        if (isConnectRecovery) {
            isManualConnectPortInputInvalid
        } else {
            isManualPortExpanded && (isManualPairingPortInputInvalid || isManualConnectPortInputInvalid)
        }

    fun hasMatchingManualPorts(): Boolean {
        if (isConnectRecovery) return false
        val effPairing = effectivePairingPort()
        val effConnect = effectiveConnectPort()
        return effPairing in 1..65535 && effConnect in 1..65535 && effPairing == effConnect
    }
}

sealed class ProvisioningWizardEvent {
    data object PromotionSucceeded : ProvisioningWizardEvent()
    data class PromotionPartialSuccess(
        val message: String,
        val missingWriteSecureSettings: Boolean,
        val missingUsageStats: Boolean,
        val adbWifiStillEnabled: Boolean
    ) : ProvisioningWizardEvent()
    data class SecondaryUsersBlocking(val users: List<BlockingSecondaryUser>) : ProvisioningWizardEvent()
    data class OemPermissionRequired(val oemType: OemPermissionType) : ProvisioningWizardEvent()
    data class AccountsBlocking(val payload: BlockingAccountsPayload) : ProvisioningWizardEvent()
    data class PromotionFailed(val message: String) : ProvisioningWizardEvent()
    data class UnexpectedError(val className: String, val message: String?) : ProvisioningWizardEvent()
}

/**
 * Holds wireless ADB discovery ports, pending blocking-user state, and promotion execution
 * in [viewModelScope] so configuration changes never cancel an active Device Owner promotion.
 */
class ProvisioningWizardViewModel(
    application: Application,
    private val operationCoordinator: ActivationOperationCoordinator = ActivationOperationCoordinator.defaultInstance()
) : AndroidViewModel(application) {

    val operationState: StateFlow<ActivationOperationState> = operationCoordinator.state

    fun requestCancelActiveOperation(expectedOperationId: Long? = operationState.value.operationId.takeIf { it > 0L }): CancelRequestResult =
        operationCoordinator.requestCancellation(
            expectedOperationId = expectedOperationId,
            requesterOwner = ActivationOperationOwner.WIZARD_UI
        )

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var coroutineScopeOverride: CoroutineScope? = null

    private val workScope: CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    @VisibleForTesting
    internal var pairAndPromoteAction: suspend (Int, Int, String) -> PromotionResult =
        { pairingPort, connectPort, code ->
            DeviceOwnerPromoter.pairAndPromote(
                getApplication(),
                pairingPort,
                connectPort,
                code,
                owner = ActivationOperationOwner.WIZARD_UI
            )
        }

    @VisibleForTesting
    internal var removeSecondaryUsersAndPromoteAction: suspend (Int, Set<Int>) -> PromotionResult =
        { connectPort, approvedUserIds ->
            DeviceOwnerPromoter.removeSecondaryUsersAndPromote(
                context = getApplication(),
                connectPort = connectPort,
                approvedUserIds = approvedUserIds,
                explicitUserConsentConfirmed = true,
                expectedSnapshots = pendingExpectedSnapshots,
                owner = ActivationOperationOwner.WIZARD_UI
            )
        }

    private var pendingExpectedSnapshots: Map<Int, UserRemovalTargetSnapshot> = emptyMap()

    @VisibleForTesting
    internal var promoteIfAlreadyPairedAction: suspend (Int) -> PromotionResult = { connectPort ->
        DeviceOwnerPromoter.promoteIfAlreadyPaired(
            getApplication(),
            connectPort,
            owner = ActivationOperationOwner.WIZARD_UI
        )
    }

    @VisibleForTesting
    internal var resumeConnectDiscoveryAction: suspend (Int) -> PromotionResult = { attempt ->
        DeviceOwnerPromoter.promoteIfAlreadyPaired(
            getApplication(),
            0,
            resumeAttempt = attempt,
            owner = ActivationOperationOwner.WIZARD_UI
        )
    }

    @VisibleForTesting
    internal var isPromotionActiveCheck: () -> Boolean = { operationCoordinator.state.value.isActive }

    @VisibleForTesting
    internal var isDeviceOwnerCheck: () -> Boolean = { SafeDpmGateway.isDeviceOwner(getApplication()) }

    @VisibleForTesting
    internal var hasSavedPairingKeyCheck: (Context) -> Boolean = { ctx ->
        com.drmohammed.antiporn.provisioning.engine.AdbPairingKeyStore.isResumableSavedKey(ctx)
    }

    @VisibleForTesting
    internal var isWirelessDebuggingEnabledCheck: (Context) -> Boolean = { ctx ->
        val resolver = runCatching { ctx.contentResolver }.getOrNull()
        if (resolver != null) {
            try {
                Settings.Global.getInt(resolver, SETTING_ADB_WIFI_ENABLED, 0) == 1
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed reading adb_wifi_enabled")
                false
            }
        } else {
            false
        }
    }

    @VisibleForTesting
    internal var isDevOptionsEnabledCheck: (Context) -> Boolean = { ctx ->
        ProvisioningDangerDialogHelper.isDevOptionsEnabled(ctx)
    }

    @VisibleForTesting
    internal var profileWarmProvider: suspend (Context) -> Pair<DeviceActivationProfile, OemPreFlightInspection> = { ctx ->
        ActivationProfileRegistry.warmProfileAsync(ctx) to OemPermissionMonitorHelper.inspect(ctx)
    }

    private val keyStateSeq = AtomicLong(0L)
    private val recoveryReadSeq = AtomicLong(0L)
    private var readinessRefreshJob: Job? = null
    private var profileWarmJob: Job? = null
    private var externalOutcomeKeyJob: Job? = null
    private var recoveryLoadJob: Job? = null
    private var userCollapsedManualPorts: Boolean = false

    @VisibleForTesting
    internal var connectRecoveryStageReader: (Context) -> ConnectRecoveryStore.Stage? = { ctx ->
        ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
    }

    @VisibleForTesting
    internal var stopOwnedServiceAction: (Context) -> Unit = { ctx ->
        AdbPairingNotificationService.stopIfOwnedBy(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
    }

    @VisibleForTesting
    internal var onCancellationCleanup: suspend (Int) -> Unit = { connectPortSnapshot ->
        performCancellationCleanup(connectPortSnapshot)
    }

    // N18: Keep pending pairing code in memory only during danger ack dialog (never in Fragment Bundles).
    var pendingPairingCodeForAck: String? = null

    private val _uiState = MutableStateFlow(ProvisioningWizardUiState())
    val uiState: StateFlow<ProvisioningWizardUiState> = _uiState.asStateFlow()

    private val _events = Channel<ProvisioningWizardEvent>(Channel.BUFFERED)
    val events: Flow<ProvisioningWizardEvent> = _events.receiveAsFlow()

    fun updateDiscoveredPorts(
        pairingPort: Int,
        connectPort: Int,
        unsubmittedCaptureCount: Int? = null,
        connectServiceLost: Boolean = false
    ) {
        _uiState.update { current ->
            current.copy(
                discoveredPairingPort = pairingPort,
                discoveredConnectPort = if (connectPort > 0) connectPort else if (connectServiceLost) 0 else current.discoveredConnectPort,
                isAutoDiscoveryExhausted = if (pairingPort > 0) false else current.isAutoDiscoveryExhausted,
                unsubmittedPortCaptureCount = unsubmittedCaptureCount ?: current.unsubmittedPortCaptureCount
            )
        }
    }

    fun updateUnsubmittedPortCaptureCount(count: Int) {
        _uiState.update { it.copy(unsubmittedPortCaptureCount = count.coerceAtLeast(0)) }
    }

    fun dismissSplitScreenEscalation() {
        _uiState.update { it.copy(isSplitScreenEscalationDismissed = true) }
    }

    fun refreshPairingReadiness(context: Context) {
        val appCtx = safeAppContext(context)
        val seq = keyStateSeq.incrementAndGet()
        readinessRefreshJob?.cancel()
        readinessRefreshJob = workScope.launch(ioDispatcher) {
            val current = _uiState.value
            val hasKey = try {
                hasSavedPairingKeyCheck(appCtx)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed checking saved pairing key")
                current.hasSavedPairingKey
            }
            val wirelessEnabled = try {
                isWirelessDebuggingEnabledCheck(appCtx)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed checking wireless debugging state")
                current.isWirelessDebuggingEnabled
            }
            val devEnabled = try {
                isDevOptionsEnabledCheck(appCtx)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed checking developer options state")
                current.isDevOptionsEnabled
            }
            currentCoroutineContext().ensureActive()
            _uiState.update { state ->
                val clearedPort = if (!wirelessEnabled) 0 else state.discoveredConnectPort
                if (seq >= keyStateSeq.get()) {
                    state.copy(
                        hasSavedPairingKey = hasKey,
                        isWirelessDebuggingEnabled = wirelessEnabled,
                        isDevOptionsEnabled = devEnabled,
                        discoveredConnectPort = clearedPort
                    )
                } else {
                    state.copy(
                        isWirelessDebuggingEnabled = wirelessEnabled,
                        isDevOptionsEnabled = devEnabled,
                        discoveredConnectPort = clearedPort
                    )
                }
            }
        }
    }

    fun acknowledgeUnknownOemStep() {
        _uiState.update { it.copy(isOemUnknownAcknowledged = true) }
    }

    fun toggleAlternativeMethods() {
        _uiState.update { it.copy(isAlternativeMethodsExpanded = !it.isAlternativeMethodsExpanded) }
    }

    fun restoreChecklistFlags(oemUnknownAcknowledged: Boolean, alternativeMethodsExpanded: Boolean) {
        _uiState.update {
            it.copy(
                isOemUnknownAcknowledged = oemUnknownAcknowledged,
                isAlternativeMethodsExpanded = alternativeMethodsExpanded
            )
        }
    }

    fun warmProfileAndPreFlight(context: Context) {
        val appCtx = safeAppContext(context)
        profileWarmJob?.cancel()
        profileWarmJob = workScope.launch {
            val (profile, inspection) = try {
                withContext(ioDispatcher) {
                    profileWarmProvider(appCtx)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed warming activation profile and OEM pre-flight state")
                return@launch
            }
            _uiState.update { state ->
                val resetAck = inspection.status == OemPreFlightStatus.NEEDS_ACTION ||
                    (state.isPreFlightLoaded && state.activationProfile.id != profile.id)
                state.copy(
                    activationProfile = profile,
                    oemPreFlight = inspection,
                    isPreFlightLoaded = true,
                    isOemUnknownAcknowledged = if (resetAck) false else state.isOemUnknownAcknowledged
                )
            }
        }
    }

    fun setAutoDiscoveryExhausted(exhausted: Boolean) {
        _uiState.update { state ->
            val autoExpand = exhausted && !userCollapsedManualPorts
            state.copy(
                isAutoDiscoveryExhausted = exhausted,
                isManualPortExpanded = if (autoExpand) true else state.isManualPortExpanded
            )
        }
    }

    /**
     * One-time state transition invoked when discovery is terminally denied or unavailable.
     * Expands manual port fields in ViewModel state so display and execution stay identical,
     * while respecting an explicit user collapse afterward.
     */
    fun onDiscoveryTerminallyStopped() {
        _uiState.update { state ->
            if (state.isAutoDiscoveryExhausted && (state.isManualPortExpanded || userCollapsedManualPorts)) {
                state
            } else {
                state.copy(
                    isAutoDiscoveryExhausted = true,
                    isManualPortExpanded = if (userCollapsedManualPorts) state.isManualPortExpanded else true
                )
            }
        }
    }

    fun setManualPortExpanded(expanded: Boolean) {
        userCollapsedManualPorts = !expanded
        _uiState.update { it.copy(isManualPortExpanded = expanded) }
    }

    private fun invalidatePendingRecoveryLoad() {
        recoveryReadSeq.incrementAndGet()
        recoveryLoadJob?.cancel()
    }

    private fun applyExitConnectRecoveryState() {
        _uiState.update {
            if (!it.isConnectRecovery && it.resumeConnectDiscoveryAttempt == null) it
            else it.copy(
                isConnectRecovery = false,
                resumeConnectDiscoveryAttempt = null,
                isManualPortExpanded = false,
                manualConnectPort = null,
                connectDiscoveryAttempt = 0
            )
        }
    }

    private fun applyEnterConnectRecoveryState() {
        _uiState.update {
            if (it.isConnectRecovery) it
            else it.copy(
                isConnectRecovery = true,
                resumeConnectDiscoveryAttempt = null,
                connectDiscoveryAttempt = 0,
                isManualPortExpanded = true,
                manualConnectPort = null,
                discoveredConnectPort = 0
            )
        }
    }

    private fun applyOfferConnectDiscoveryResumeState(attempt: Int) {
        if (attempt !in 1..2 || _uiState.value.isPromoting || isPromotionActiveCheck()) return
        _uiState.update {
            it.copy(
                resumeConnectDiscoveryAttempt = attempt,
                isConnectRecovery = false,
                discoveredConnectPort = 0,
                manualConnectPort = null
            )
        }
    }

    fun exitConnectRecovery() {
        invalidatePendingRecoveryLoad()
        applyExitConnectRecoveryState()
    }

    fun enterConnectRecovery() {
        invalidatePendingRecoveryLoad()
        applyEnterConnectRecoveryState()
    }

    /**
     * Reads [ConnectRecoveryStore] off the Main thread with a sequence guard so stale reads
     * never overwrite newer user edits or active promotion state, and re-entering `MANUAL_REQUIRED`
     * never wipes a manually typed connect port.
     */
    fun loadConnectRecoveryStateAsync(context: Context) {
        if (_uiState.value.isPromoting || isPromotionActiveCheck()) return
        val appCtx = safeAppContext(context)
        val seq = recoveryReadSeq.incrementAndGet()
        recoveryLoadJob?.cancel()
        recoveryLoadJob = workScope.launch(ioDispatcher) {
            val isDo = runCatching { isDeviceOwnerCheck() }.getOrDefault(false)
            if (isDo) return@launch
            val stage = try {
                connectRecoveryStageReader(appCtx)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed reading ConnectRecoveryStore off Main thread")
                return@launch
            }
            currentCoroutineContext().ensureActive()
            if (seq < recoveryReadSeq.get() || _uiState.value.isPromoting || isPromotionActiveCheck()) return@launch
            setConnectDiscoveryAttempt(0)
            when (stage) {
                ConnectRecoveryStore.Stage.MANUAL_REQUIRED -> applyEnterConnectRecoveryState()
                ConnectRecoveryStore.Stage.FIRST_PENDING -> applyOfferConnectDiscoveryResumeState(1)
                ConnectRecoveryStore.Stage.SECOND_PENDING -> applyOfferConnectDiscoveryResumeState(2)
                null -> applyExitConnectRecoveryState()
            }
        }
    }

    fun offerConnectDiscoveryResume(attempt: Int) {
        if (attempt !in 1..2 || _uiState.value.isPromoting || isPromotionActiveCheck()) return
        invalidatePendingRecoveryLoad()
        applyOfferConnectDiscoveryResumeState(attempt)
    }

    fun setConnectDiscoveryAttempt(attempt: Int) {
        if (attempt in 0..2) _uiState.update { it.copy(connectDiscoveryAttempt = attempt) }
    }

    fun updateManualPorts(pairingPort: Int?, connectPort: Int?) {
        val validConnectPort = connectPort?.takeIf { p -> p in 1..65535 }
        if (validConnectPort != null) {
            invalidatePendingRecoveryLoad()
        }
        _uiState.update {
            it.copy(
                manualPairingPort = pairingPort?.takeIf { p -> p in 1..65535 },
                manualConnectPort = validConnectPort
            )
        }
    }

    fun updateManualPortValidation(pairingInvalid: Boolean, connectInvalid: Boolean) {
        _uiState.update {
            it.copy(
                isManualPairingPortInputInvalid = pairingInvalid,
                isManualConnectPortInputInvalid = connectInvalid
            )
        }
    }

    fun updateConnectPort(connectPort: Int) {
        if (connectPort <= 0) return
        _uiState.update { it.copy(discoveredConnectPort = connectPort) }
    }

    fun setPendingBlockingUsersJson(json: String?) {
        _uiState.update { it.copy(pendingBlockingUsersJson = json) }
    }

    fun onExternalBroadcastFailure(blockingUsers: List<BlockingSecondaryUser>, errorMessage: String?) {
        val state = _uiState.value
        if (state.isPromoting && isPromotionActiveCheck()) {
            Timber.tag(TAG).i("Ignoring concurrent failure broadcast while local promotion is active")
            return
        }
        _uiState.update { it.copy(isPromoting = false, isCleaningSecondaryUsers = false, connectDiscoveryAttempt = 0) }
        workScope.launch {
            if (blockingUsers.isNotEmpty()) {
                _uiState.update { it.copy(pendingBlockingUsersJson = BlockingSecondaryUser.listToIpcSummaryJson(blockingUsers)) }
                _events.send(ProvisioningWizardEvent.SecondaryUsersBlocking(blockingUsers))
            } else {
                _events.send(ProvisioningWizardEvent.PromotionFailed(errorMessage.orEmpty()))
            }
        }
    }

    /**
     * main: handles external failure broadcasts that carry an OEM-permission or account-blocking
     * outcome. The decision stays in the ViewModel (rotation-safe); the Activity only renders the
     * corresponding dialog.
     */
    fun onExternalBroadcastFailureWithOutcome(
        blockingUsers: List<BlockingSecondaryUser>,
        oemType: OemPermissionType?,
        accountsPayload: BlockingAccountsPayload?,
        errorMessage: String?
    ) {
        val state = _uiState.value
        val hasOutcome = blockingUsers.isNotEmpty() || oemType != null || accountsPayload != null
        if (state.isPromoting && isPromotionActiveCheck()) {
            Timber.tag(TAG).i("Ignoring concurrent external failure broadcast (hasOutcome=$hasOutcome) while local promotion is active")
            return
        }
        _uiState.update { it.copy(isPromoting = false, isCleaningSecondaryUsers = false, connectDiscoveryAttempt = 0) }
        val seq = keyStateSeq.incrementAndGet()
        externalOutcomeKeyJob?.cancel()
        externalOutcomeKeyJob = workScope.launch {
            val hasKey = safeCheckHasSavedPairingKey()
            publishHasSavedPairingKey(seq, hasKey)
            when {
                blockingUsers.isNotEmpty() -> {
                    _uiState.update {
                        it.copy(pendingBlockingUsersJson = BlockingSecondaryUser.listToIpcSummaryJson(blockingUsers))
                    }
                    _events.send(ProvisioningWizardEvent.SecondaryUsersBlocking(blockingUsers))
                }
                oemType != null -> _events.send(ProvisioningWizardEvent.OemPermissionRequired(oemType))
                accountsPayload != null -> _events.send(ProvisioningWizardEvent.AccountsBlocking(accountsPayload))
                else -> _events.send(ProvisioningWizardEvent.PromotionFailed(errorMessage.orEmpty()))
            }
        }
    }

    /**
     * main: retry a promotion on a device that is already paired, routed through the ViewModel so
     * an active promotion survives rotation.
     */
    fun retryAlreadyPaired() {
        val state = _uiState.value
        if (state.isPromoting || isPromotionActiveCheck()) return
        val resumeAttempt = state.resumeConnectDiscoveryAttempt
        if (state.isConnectRecovery) {
            if (state.isManualConnectPortInputInvalid) return
            if (state.effectiveConnectPort() !in 1..65535) return
        } else if (resumeAttempt == null) {
            val invalidActiveConnect = state.isManualPortExpanded && state.isManualConnectPortInputInvalid
            if (invalidActiveConnect || state.hasMatchingManualPorts()) return
        }
        // N08: Pass explicit manual connect port when user entered one; pass 0 when using live mDNS/discovery
        // so the engine preserves port source and runs automatic connect resolution.
        val connectPort = if (resumeAttempt != null) 0 else state.explicitManualConnectPort()
        val lastKnownConnectPort = connectPort.takeIf { it > 0 } ?: AdbPairingNotificationService.capturedConnectPort
        _uiState.update {
            it.copy(
                isPromoting = true,
                resumeConnectDiscoveryAttempt = null,
                isCleaningSecondaryUsers = false,
                unsubmittedPortCaptureCount = 0
            )
        }
        workScope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    if (resumeAttempt != null) resumeConnectDiscoveryAction(resumeAttempt)
                    else promoteIfAlreadyPairedAction(connectPort)
                }
                _uiState.update {
                    it.copy(
                        isPromoting = false,
                        isCleaningSecondaryUsers = false,
                        connectDiscoveryAttempt = 0
                    )
                }
                handlePromotionResult(result)
                if (result is PromotionResult.Failure &&
                    !ActivationFailureRouter.shouldPreserveConnectRecovery(result.reason)
                ) {
                    exitConnectRecovery()
                }
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    runCancellationCleanup(lastKnownConnectPort)
                    throw t
                }
                Timber.tag(TAG).e(t, "Unexpected error during already-paired retry")
                exitConnectRecovery()
                _events.send(ProvisioningWizardEvent.UnexpectedError(t.javaClass.simpleName, t.message))
            } finally {
                val seq = keyStateSeq.incrementAndGet()
                val hasKey = safeCheckHasSavedPairingKey()
                _uiState.update {
                    it.copy(
                        isPromoting = false,
                        isCleaningSecondaryUsers = false,
                        connectDiscoveryAttempt = 0,
                        hasSavedPairingKey = if (seq >= keyStateSeq.get()) hasKey else it.hasSavedPairingKey
                    )
                }
            }
        }
    }

    fun startPairingAndPromotion(code: String) {
        val state = _uiState.value
        if (state.isPromoting || isPromotionActiveCheck()) return
        val normalizedCode = ActivationInputValidator.validatePairingCode(code).validCodeOrNull ?: return
        if (state.hasInvalidExpandedManualPort() || state.hasMatchingManualPorts()) return
        val pairingPort = state.effectivePairingPort()
        if (pairingPort !in 1..65535) return

        _uiState.update {
            it.copy(
                isPromoting = true,
                isCleaningSecondaryUsers = false,
                unsubmittedPortCaptureCount = 0
            )
        }
        // N07 + N08: Zero lets the engine use live discovery and retry alternate candidates;
        // collapsed manual ports are never submitted.
        val connectPort = state.explicitManualConnectPort()
        val lastKnownConnectPort = connectPort.takeIf { it > 0 } ?: AdbPairingNotificationService.capturedConnectPort

        workScope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    pairAndPromoteAction(pairingPort, connectPort, normalizedCode)
                }
                _uiState.update {
                    it.copy(
                        isPromoting = false,
                        isCleaningSecondaryUsers = false,
                        connectDiscoveryAttempt = 0
                    )
                }
                handlePromotionResult(result)
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    runCancellationCleanup(lastKnownConnectPort)
                    throw t
                }
                Timber.tag(TAG).e(t, "Unexpected error in wizard activation")
                _events.send(ProvisioningWizardEvent.UnexpectedError(t.javaClass.simpleName, t.message))
            } finally {
                val seq = keyStateSeq.incrementAndGet()
                val hasKey = safeCheckHasSavedPairingKey()
                _uiState.update {
                    it.copy(
                        isPromoting = false,
                        isCleaningSecondaryUsers = false,
                        connectDiscoveryAttempt = 0,
                        hasSavedPairingKey = if (seq >= keyStateSeq.get()) hasKey else it.hasSavedPairingKey
                    )
                }
            }
        }
    }

    fun startRemoveSecondaryUsersAndPromote(
        approvedUserIds: Set<Int>,
        expectedSnapshots: Map<Int, UserRemovalTargetSnapshot> = emptyMap()
    ) {
        val state = _uiState.value
        if (state.isPromoting || isPromotionActiveCheck()) return

        pendingExpectedSnapshots = expectedSnapshots
        _uiState.update {
            it.copy(
                isPromoting = true,
                isCleaningSecondaryUsers = true,
                pendingBlockingUsersJson = null,
                unsubmittedPortCaptureCount = 0
            )
        }
        // N08: Keep mDNS refresh and loopback fallback enabled unless user entered a manual connect port.
        val effectiveConnectPort = state.explicitManualConnectPort()
        val lastKnownConnectPort = effectiveConnectPort.takeIf { it > 0 } ?: AdbPairingNotificationService.capturedConnectPort

        workScope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    removeSecondaryUsersAndPromoteAction(effectiveConnectPort, approvedUserIds)
                }
                handlePromotionResult(result)
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    runCancellationCleanup(lastKnownConnectPort)
                    throw t
                }
                Timber.tag(TAG).e(t, "Unexpected error during secondary user removal and activation")
                _events.send(ProvisioningWizardEvent.UnexpectedError(t.javaClass.simpleName, t.message))
            } finally {
                pendingExpectedSnapshots = emptyMap()
                val seq = keyStateSeq.incrementAndGet()
                val hasKey = safeCheckHasSavedPairingKey()
                _uiState.update {
                    it.copy(
                        isPromoting = false,
                        isCleaningSecondaryUsers = false,
                        connectDiscoveryAttempt = 0,
                        hasSavedPairingKey = if (seq >= keyStateSeq.get()) hasKey else it.hasSavedPairingKey
                    )
                }
            }
        }
    }

    private suspend fun runCancellationCleanup(connectPortSnapshot: Int) {
        withContext(NonCancellable + ioDispatcher) {
            try {
                onCancellationCleanup(connectPortSnapshot)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Non-fatal cancellation cleanup error in ViewModel")
            }
        }
    }

    @VisibleForTesting
    internal fun performCancellationCleanup(connectPortSnapshot: Int) {
        val appCtx = getApplication<Application>()
        // Keep the live mDNS service running on in-screen user Cancel so immediate Retry works
        // without leaving the Wizard; stop owned service on scope teardown / non-user cancellation.
        val isExplicitInScreenCancel = workScope.isActive && operationCoordinator.state.value.cancellationRequested
        if (!isExplicitInScreenCancel && !isPromotionActiveCheck() && !isDeviceOwnerCheck()) {
            stopOwnedServiceAction(appCtx)
        }
        try {
            val stranded = ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(appCtx)
            if (stranded.isEmpty()) return
            val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    appCtx,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            if (!canNotify) return
            val recoveryIntent = Intent(appCtx, ProvisioningWizardActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(ProvisioningWizardActivity.EXTRA_SHOW_RECOVERY_DIALOG, true)
                if (connectPortSnapshot > 0) putExtra(ProvisioningWizardActivity.EXTRA_CONNECT_PORT, connectPortSnapshot)
            }
            val notif = AdbPairingNotificationFactory.buildFreezeRecoveryNotification(
                context = appCtx,
                affectedCount = stranded.size,
                wizardIntent = recoveryIntent
            )
            (appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?.notify(NotificationRegistry.EVENT_FREEZE_RECOVERY_ID, notif)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed posting freeze recovery notification on ViewModel cancellation")
        }
    }

    private suspend fun handlePromotionResult(result: PromotionResult) {
        when (result) {
            is PromotionResult.Success -> {
                _uiState.update {
                    it.copy(
                        pendingBlockingUsersJson = null,
                        unsubmittedPortCaptureCount = 0
                    )
                }
                _events.send(ProvisioningWizardEvent.PromotionSucceeded)
            }
            is PromotionResult.PartialSuccess -> {
                _uiState.update {
                    it.copy(
                        pendingBlockingUsersJson = null,
                        unsubmittedPortCaptureCount = 0
                    )
                }
                _events.send(
                    ProvisioningWizardEvent.PromotionPartialSuccess(
                        message = result.message,
                        missingWriteSecureSettings = result.missingWriteSecureSettings,
                        missingUsageStats = result.missingUsageStats,
                        adbWifiStillEnabled = result.adbWifiStillEnabled
                    )
                )
            }
            is PromotionResult.SecondaryUsersBlocking -> {
                _uiState.update {
                    it.copy(pendingBlockingUsersJson = BlockingSecondaryUser.listToIpcSummaryJson(result.users))
                }
                _events.send(ProvisioningWizardEvent.SecondaryUsersBlocking(result.users))
            }
            is PromotionResult.OemPermissionRequired -> {
                _events.send(ProvisioningWizardEvent.OemPermissionRequired(result.oemType))
            }
            is PromotionResult.AccountsBlocking -> {
                _events.send(
                    ProvisioningWizardEvent.AccountsBlocking(
                        BlockingAccountsPayload(result.accountLabels, result.accountTypes, result.message)
                    )
                )
            }
            is PromotionResult.Failure -> {
                if (ActivationFailureRouter.isBusyFailure(result)) {
                    Timber.tag(TAG).i("Ignoring concurrent BUSY lock rejection in Wizard VM")
                    return
                }
                when (ActivationFailureRouter.resolveNextStep(result.reason)) {
                    ActivationNextStep.ENTER_CONNECT_PORT -> enterConnectRecovery()
                    else -> _events.send(ProvisioningWizardEvent.PromotionFailed(result.message))
                }
            }
        }
    }

    private fun publishHasSavedPairingKey(seq: Long, hasKey: Boolean) {
        _uiState.update { state ->
            if (seq >= keyStateSeq.get()) state.copy(hasSavedPairingKey = hasKey) else state
        }
    }

    private suspend fun safeCheckHasSavedPairingKey(): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            val appCtx = safeAppContext(getApplication())
            runCatching { hasSavedPairingKeyCheck(appCtx) }
                .onFailure { e -> Timber.tag(TAG).w(e, "Failed re-checking saved pairing key") }
                .getOrDefault(_uiState.value.hasSavedPairingKey)
        }

    private fun safeAppContext(context: Context): Context =
        runCatching { context.applicationContext }.getOrNull() ?: context

    companion object {
        private const val TAG = "AntiPorn_WizardVM"
        private const val SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled"
    }
}
