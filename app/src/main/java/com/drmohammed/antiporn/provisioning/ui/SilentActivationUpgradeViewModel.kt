package com.drmohammed.antiporn.provisioning.ui

import android.app.Application
import android.content.Context
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationOutcome
import com.drmohammed.antiporn.provisioning.engine.ActivationFailureRouter
import com.drmohammed.antiporn.provisioning.engine.ActivationNextStep
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationCoordinator
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationState
import com.drmohammed.antiporn.provisioning.engine.CancelRequestResult
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.service.ConnectRecoveryStore
import com.drmohammed.antiporn.provisioning.engine.OemPermissionMonitorHelper
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightInspection
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightStatus
import com.drmohammed.antiporn.provisioning.engine.PromotionFailureReason
import com.drmohammed.antiporn.provisioning.engine.PromotionResult
import com.drmohammed.antiporn.provisioning.engine.SilentUpgradePostProcessor
import com.drmohammed.antiporn.provisioning.engine.SilentUpgradePostResult
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

data class SilentUpgradeUiState(
    val isWifiConnected: Boolean = false,
    val isDeveloperOptionsEnabled: Boolean = false,
    val isWirelessDebuggingEnabled: Boolean = false,
    val hasSavedPairingKey: Boolean = false,
    val pairingPort: Int = 0,
    val connectPort: Int = 0,
    val manualPairingPort: Int = 0,
    val manualConnectPort: Int = 0,
    val isManualPairingPortInputInvalid: Boolean = false,
    val isManualConnectPortInputInvalid: Boolean = false,
    val isManualPortsExpanded: Boolean = false,
    val isPromoting: Boolean = false,
    val isInSplitScreen: Boolean = false,
    val isConnectRecovery: Boolean = false,
    val resumeConnectDiscoveryAttempt: Int? = null,
    val connectDiscoveryAttempt: Int = 0,
    val oemPreFlight: OemPreFlightInspection = OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null),
    val oemGuidance: OemPermissionType? = null,
    val errorMessage: String? = null,
    val isCompleted: Boolean = false,
    val postUpgradeResult: SilentUpgradePostResult? = null
) {
    fun effectivePairingPort(): Int = when {
        isConnectRecovery -> 0
        isManualPortsExpanded && isManualPairingPortInputInvalid -> 0
        isManualPortsExpanded && manualPairingPort in 1..65535 -> manualPairingPort
        else -> pairingPort.takeIf { it in 1..65535 } ?: 0
    }

    fun effectiveConnectPort(): Int = when {
        (isManualPortsExpanded || isConnectRecovery) && isManualConnectPortInputInvalid -> 0
        (isManualPortsExpanded || isConnectRecovery) && manualConnectPort in 1..65535 -> manualConnectPort
        else -> connectPort.takeIf { it in 1..65535 } ?: 0
    }

    fun isEffectivePairingPortManual(): Boolean =
        !isConnectRecovery && isManualPortsExpanded && !isManualPairingPortInputInvalid && manualPairingPort in 1..65535

    fun isEffectiveConnectPortManual(): Boolean =
        (isManualPortsExpanded || isConnectRecovery) && !isManualConnectPortInputInvalid && manualConnectPort in 1..65535

    fun explicitManualConnectPort(): Int =
        if (isEffectiveConnectPortManual()) manualConnectPort else 0

    fun hasInvalidExpandedManualPort(): Boolean =
        if (isConnectRecovery) {
            isManualConnectPortInputInvalid
        } else {
            isManualPortsExpanded && (isManualPairingPortInputInvalid || isManualConnectPortInputInvalid)
        }

    fun hasMatchingManualPorts(): Boolean {
        if (isConnectRecovery) return false
        val effPairing = effectivePairingPort()
        val effConnect = effectiveConnectPort()
        return effPairing in 1..65535 && effConnect in 1..65535 && effPairing == effConnect
    }

    fun canSubmitPairingCode(code: String): Boolean {
        val codeValid = ActivationInputValidator.validatePairingCode(code) is ActivationInputValidator.PairingCodeResult.Valid
        return !isPromoting &&
            isWifiConnected &&
            codeValid &&
            !hasInvalidExpandedManualPort() &&
            !hasMatchingManualPorts() &&
            effectivePairingPort() in 1..65535
    }

    fun canFastPathRetry(): Boolean {
        val connectFieldActive = (isManualPortsExpanded || isConnectRecovery) && resumeConnectDiscoveryAttempt == null
        return !isPromoting &&
            isWifiConnected &&
            !(connectFieldActive && isManualConnectPortInputInvalid) &&
            !hasMatchingManualPorts() &&
            (
                resumeConnectDiscoveryAttempt != null ||
                    (isConnectRecovery && effectiveConnectPort() in 1..65535) ||
                    (hasSavedPairingKey && (isWirelessDebuggingEnabled || effectiveConnectPort() in 1..65535))
                )
    }
}

sealed class SilentUpgradeEvent {
    data class Completed(
        val postResult: SilentUpgradePostResult?,
        val ranPostProcessorLocally: Boolean
    ) : SilentUpgradeEvent()
    data class ShowError(val message: String) : SilentUpgradeEvent()
}

/**
 * State and execution holder for [SilentActivationUpgradeActivity].
 * Runs pairing, silent permission grant, and post-upgrade activation in [viewModelScope]
 * so configuration changes do not interrupt an active upgrade.
 */
class SilentActivationUpgradeViewModel(
    application: Application,
    private val operationCoordinator: ActivationOperationCoordinator = ActivationOperationCoordinator.defaultInstance()
) : AndroidViewModel(application) {

    val operationState: StateFlow<ActivationOperationState> = operationCoordinator.state

    fun requestCancelActiveOperation(expectedOperationId: Long? = operationState.value.operationId.takeIf { it > 0L }): CancelRequestResult =
        operationCoordinator.requestCancellation(
            expectedOperationId = expectedOperationId,
            requesterOwner = ActivationOperationOwner.SILENT_UPGRADE_UI
        )

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var coroutineScopeOverride: CoroutineScope? = null

    private val workScope: CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    @VisibleForTesting
    internal var pairAndUpgradeAction: suspend (Context, Int, Int, String) -> PromotionResult =
        { ctx, pairingPort, connectPort, code ->
            DeviceOwnerPromoter.pairAndUpgradeSilentPermissions(
                ctx,
                pairingPort,
                connectPort,
                code,
                owner = ActivationOperationOwner.SILENT_UPGRADE_UI
            )
        }

    @VisibleForTesting
    internal var upgradeIfAlreadyPairedAction: suspend (Context, Int, Int?) -> PromotionResult =
        { ctx, connectPort, resumeAttempt ->
            DeviceOwnerPromoter.upgradeSilentPermissionsIfAlreadyPaired(
                ctx,
                connectPort,
                resumeAttempt,
                owner = ActivationOperationOwner.SILENT_UPGRADE_UI
            )
        }

    @VisibleForTesting
    internal var postUpgradeAction: (Context, Boolean) -> SilentUpgradePostResult =
        { ctx, allowDirectEnable ->
            SilentUpgradePostProcessor.applyPostUpgradeActions(ctx, allowDirectEnable)
        }

    @VisibleForTesting
    internal var stopPairingServiceAction: (Context) -> Unit =
        { ctx -> AdbPairingNotificationService.stopIfOwnedBy(ctx, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE) }

    @VisibleForTesting
    internal var isPromotionActiveCheck: () -> Boolean = { operationCoordinator.state.value.isActive }

    @VisibleForTesting
    internal var connectRecoveryStageReader: (Context) -> ConnectRecoveryStore.Stage? = { ctx ->
        ConnectRecoveryStore.readStage(ctx, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
    }

    @VisibleForTesting
    internal var hasSavedPairingKeyCheck: (Context) -> Boolean = { ctx ->
        com.drmohammed.antiporn.provisioning.engine.AdbPairingKeyStore.isResumableSavedKey(safeAppContext(ctx))
    }

    @VisibleForTesting
    internal var oemPreFlightInspector: (Context) -> OemPreFlightInspection = { ctx ->
        OemPermissionMonitorHelper.inspect(ctx)
    }

    private val keyStateSeq = AtomicLong(0L)
    private val recoveryReadSeq = AtomicLong(0L)
    private var envRefreshJob: Job? = null
    private var oemRefreshJob: Job? = null
    private var savedKeyRefreshJob: Job? = null
    private var recoveryLoadJob: Job? = null
    private var userCollapsedManualPorts: Boolean = false

    private val _uiState = MutableStateFlow(SilentUpgradeUiState())
    val uiState: StateFlow<SilentUpgradeUiState> = _uiState.asStateFlow()

    private val _events = Channel<SilentUpgradeEvent>(Channel.BUFFERED)
    val events: Flow<SilentUpgradeEvent> = _events.receiveAsFlow()

    fun refreshEnvironmentState(context: Context) {
        val appCtx = safeAppContext(context)
        val seq = keyStateSeq.incrementAndGet()
        envRefreshJob?.cancel()
        envRefreshJob = workScope.launch(ioDispatcher) {
            val current = _uiState.value
            val resolver = runCatching { appCtx.contentResolver }.getOrNull()
            val devOptsEnabled = if (resolver != null) {
                try {
                    Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed reading DEVELOPMENT_SETTINGS_ENABLED")
                    current.isDeveloperOptionsEnabled
                }
            } else {
                false
            }
            val wirelessDebuggingEnabled = if (resolver != null) {
                try {
                    Settings.Global.getInt(resolver, SETTING_ADB_WIFI_ENABLED, 0) == 1
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed reading adb_wifi_enabled")
                    current.isWirelessDebuggingEnabled
                }
            } else {
                false
            }
            val hasKey = try {
                hasSavedPairingKeyCheck(appCtx)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed checking saved pairing key")
                current.hasSavedPairingKey
            }
            val preFlight = try {
                oemPreFlightInspector(appCtx)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed inspecting OEM pre-flight state")
                OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null)
            }
            currentCoroutineContext().ensureActive()
            _uiState.update { state ->
                val clearedPort = if (!wirelessDebuggingEnabled) 0 else state.connectPort
                if (seq >= keyStateSeq.get()) {
                    state.copy(
                        isDeveloperOptionsEnabled = devOptsEnabled,
                        isWirelessDebuggingEnabled = wirelessDebuggingEnabled,
                        connectPort = clearedPort,
                        hasSavedPairingKey = hasKey,
                        oemPreFlight = preFlight
                    )
                } else {
                    state.copy(
                        isDeveloperOptionsEnabled = devOptsEnabled,
                        isWirelessDebuggingEnabled = wirelessDebuggingEnabled,
                        connectPort = clearedPort,
                        oemPreFlight = preFlight
                    )
                }
            }
        }
    }

    fun refreshOemPreFlight(context: Context) {
        val appCtx = safeAppContext(context)
        oemRefreshJob?.cancel()
        oemRefreshJob = workScope.launch(ioDispatcher) {
            val preFlight = try {
                oemPreFlightInspector(appCtx)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed refreshing OEM pre-flight state")
                return@launch
            }
            _uiState.update { it.copy(oemPreFlight = preFlight) }
        }
    }

    fun updateWifiConnected(connected: Boolean) {
        _uiState.update { it.copy(isWifiConnected = connected) }
    }

    fun updateSplitScreen(inSplitScreen: Boolean) {
        _uiState.update { it.copy(isInSplitScreen = inSplitScreen) }
    }

    fun updateDiscoveredPorts(
        pairingPort: Int,
        connectPort: Int,
        connectServiceLost: Boolean = false
    ) {
        _uiState.update { current ->
            current.copy(
                pairingPort = if (pairingPort in 0..65535) pairingPort else current.pairingPort,
                connectPort = when {
                    connectServiceLost -> 0
                    connectPort in 1..65535 -> connectPort
                    else -> current.connectPort
                }
            )
        }
    }

    fun setConnectDiscoveryAttempt(attempt: Int) {
        _uiState.update { it.copy(connectDiscoveryAttempt = attempt) }
    }

    private fun invalidatePendingRecoveryLoad() {
        recoveryReadSeq.incrementAndGet()
        recoveryLoadJob?.cancel()
    }

    private fun applyEnterConnectRecoveryState() {
        _uiState.update {
            if (it.isConnectRecovery && it.resumeConnectDiscoveryAttempt == null) it
            else it.copy(
                isConnectRecovery = true,
                resumeConnectDiscoveryAttempt = null,
                isManualPortsExpanded = true,
                connectDiscoveryAttempt = 0
            )
        }
    }

    private fun applyOfferConnectDiscoveryResumeState(attempt: Int) {
        if (attempt !in 1..2 || _uiState.value.isPromoting || isPromotionActiveCheck()) return
        _uiState.update {
            it.copy(
                isConnectRecovery = true,
                resumeConnectDiscoveryAttempt = attempt,
                isManualPortsExpanded = true
            )
        }
    }

    private fun applyExitConnectRecoveryState() {
        _uiState.update {
            it.copy(
                isConnectRecovery = false,
                resumeConnectDiscoveryAttempt = null,
                connectDiscoveryAttempt = 0
            )
        }
    }

    fun enterConnectRecovery() {
        invalidatePendingRecoveryLoad()
        applyEnterConnectRecoveryState()
    }

    /**
     * Reads [ConnectRecoveryStore] off the Main thread with sequence protection so stale reads
     * never overwrite newer edits or active operations.
     */
    fun loadConnectRecoveryStateAsync(context: Context) {
        if (_uiState.value.isPromoting || isPromotionActiveCheck()) return
        val appCtx = safeAppContext(context)
        val seq = recoveryReadSeq.incrementAndGet()
        recoveryLoadJob?.cancel()
        recoveryLoadJob = workScope.launch(ioDispatcher) {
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

    fun exitConnectRecovery() {
        invalidatePendingRecoveryLoad()
        applyExitConnectRecoveryState()
    }

    fun updateManualPorts(pairingPort: Int, connectPort: Int) {
        if (connectPort in 1..65535) {
            invalidatePendingRecoveryLoad()
        }
        _uiState.update {
            it.copy(
                manualPairingPort = if (pairingPort in 1..65535) pairingPort else 0,
                manualConnectPort = if (connectPort in 1..65535) connectPort else 0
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

    fun setManualPortsExpanded(expanded: Boolean) {
        userCollapsedManualPorts = !expanded
        _uiState.update {
            if (it.isManualPortsExpanded == expanded) it else it.copy(isManualPortsExpanded = expanded)
        }
    }

    /**
     * One-time state transition invoked when discovery is terminally denied or unavailable.
     * Expands manual port fields in ViewModel state while respecting an explicit user hide afterward.
     */
    fun onDiscoveryTerminallyStopped() {
        _uiState.update { state ->
            if (state.isManualPortsExpanded || userCollapsedManualPorts) {
                state
            } else {
                state.copy(isManualPortsExpanded = true)
            }
        }
    }

    fun toggleManualPortsExpanded() {
        _uiState.update { state ->
            val next = !state.isManualPortsExpanded
            userCollapsedManualPorts = !next
            state.copy(isManualPortsExpanded = next)
        }
    }

    fun submitPairingCode(context: Context, code: String, allowDirectEnable: Boolean) {
        val appCtx = safeAppContext(context)
        val state = _uiState.value
        if (state.isPromoting || isPromotionActiveCheck()) return

        if (!state.isWifiConnected) {
            val msg = safeString(appCtx, R.string.silent_upgrade_error_wifi_required, "Wi-Fi connection required.")
            emitError(msg)
            return
        }
        val sanitizedCode = ActivationInputValidator.validatePairingCode(code).validCodeOrNull
        if (sanitizedCode == null) {
            val msg = safeString(appCtx, R.string.silent_upgrade_error_invalid_code, "Invalid 6-digit pairing code.")
            emitError(msg)
            return
        }
        if (state.hasInvalidExpandedManualPort()) {
            val msg = safeString(appCtx, R.string.provisioning_manual_port_invalid_range, "Invalid port range.")
            emitError(msg)
            return
        }
        if (state.hasMatchingManualPorts()) {
            val msg = safeString(appCtx, R.string.provisioning_manual_ports_same_warning, "Pairing and connect ports cannot match.")
            emitError(msg)
            return
        }
        val pairingPort = state.effectivePairingPort()
        if (pairingPort !in 1..65535) {
            val msg = safeString(appCtx, R.string.silent_upgrade_error_missing_port, "Pairing port not detected.")
            emitError(msg)
            return
        }
        val connectPort = state.explicitManualConnectPort()

        _uiState.update {
            it.copy(
                isPromoting = true,
                errorMessage = null,
                oemGuidance = null
            )
        }

        workScope.launch {
            try {
                // W08: Only post-success cleanup runs inside NonCancellable so pressing Back cancels hung pairing.
                val outcome = withContext(ioDispatcher) {
                    pairAndUpgradeAction(appCtx, pairingPort, connectPort, sanitizedCode)
                }
                val postResult = if (outcome is PromotionResult.Success) {
                    withContext(ioDispatcher + NonCancellable) {
                        val post = postUpgradeAction(appCtx, allowDirectEnable)
                        stopPairingServiceAction(appCtx)
                        post
                    }
                } else {
                    null
                }
                handlePromotionResult(appCtx, outcome, postResult)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Timber.tag(TAG).e(t, "Unexpected error during silent upgrade pairing")
                val err = safeString(appCtx, R.string.provisioning_error_unknown, "Unexpected error.")
                emitError(err)
            } finally {
                val seq = keyStateSeq.incrementAndGet()
                val hasKey = safeCheckHasSavedPairingKey(appCtx)
                _uiState.update {
                    it.copy(
                        isPromoting = false,
                        hasSavedPairingKey = if (seq >= keyStateSeq.get()) hasKey else it.hasSavedPairingKey
                    )
                }
            }
        }
    }

    fun retryWithExistingPairing(context: Context, allowDirectEnable: Boolean) {
        val appCtx = safeAppContext(context)
        val state = _uiState.value
        if (state.isPromoting || isPromotionActiveCheck()) return

        if (!state.isWifiConnected) {
            val msg = safeString(appCtx, R.string.silent_upgrade_error_wifi_required, "Wi-Fi connection required.")
            emitError(msg)
            return
        }
        val resumeAttempt = state.resumeConnectDiscoveryAttempt
        val connectFieldActive = (state.isManualPortsExpanded || state.isConnectRecovery) && resumeAttempt == null
        if (connectFieldActive && state.isManualConnectPortInputInvalid) {
            val msg = safeString(appCtx, R.string.provisioning_manual_port_invalid_range, "Invalid port range.")
            emitError(msg)
            return
        }
        if (resumeAttempt == null && state.hasMatchingManualPorts()) {
            val msg = safeString(appCtx, R.string.provisioning_manual_ports_same_warning, "Pairing and connect ports cannot match.")
            emitError(msg)
            return
        }

        val connectPort = state.explicitManualConnectPort()
        if (state.isConnectRecovery && resumeAttempt == null && state.effectiveConnectPort() !in 1..65535) {
            val msg = safeString(appCtx, R.string.provisioning_disabled_missing_connect_port, "Connect port required.")
            emitError(msg)
            return
        }

        _uiState.update {
            it.copy(
                isPromoting = true,
                resumeConnectDiscoveryAttempt = null,
                errorMessage = null,
                oemGuidance = null
            )
        }

        workScope.launch {
            try {
                // W08: Only post-success cleanup runs inside NonCancellable so pressing Back cancels hung connect.
                val outcome = withContext(ioDispatcher) {
                    upgradeIfAlreadyPairedAction(appCtx, connectPort, resumeAttempt)
                }
                val postResult = if (outcome is PromotionResult.Success) {
                    withContext(ioDispatcher + NonCancellable) {
                        val post = postUpgradeAction(appCtx, allowDirectEnable)
                        stopPairingServiceAction(appCtx)
                        post
                    }
                } else {
                    null
                }
                handlePromotionResult(appCtx, outcome, postResult)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Timber.tag(TAG).e(t, "Unexpected error during silent upgrade fast-path retry")
                val err = safeString(appCtx, R.string.provisioning_error_unknown, "Unexpected error.")
                emitError(err)
            } finally {
                val seq = keyStateSeq.incrementAndGet()
                val hasKey = safeCheckHasSavedPairingKey(appCtx)
                _uiState.update {
                    it.copy(
                        isPromoting = false,
                        hasSavedPairingKey = if (seq >= keyStateSeq.get()) hasKey else it.hasSavedPairingKey
                    )
                }
            }
        }
    }

    fun onExternalResult(
        success: Boolean,
        oemType: OemPermissionType?,
        errorMsg: String?,
        connectRecovery: Boolean = false,
        externalPostResult: SilentUpgradePostResult? = null
    ) {
        if (!success && (_uiState.value.isPromoting || isPromotionActiveCheck())) {
            Timber.tag(TAG).i("Ignoring stale external failure broadcast while another upgrade operation is active")
            return
        }
        if (success) {
            // AdbPairingOutcomeDispatcher already executed SilentUpgradePostProcessor.applyPostUpgradeActions.
            _uiState.update {
                it.copy(
                    isPromoting = false,
                    isCompleted = true,
                    isConnectRecovery = false,
                    resumeConnectDiscoveryAttempt = null,
                    connectDiscoveryAttempt = 0,
                    oemGuidance = null,
                    errorMessage = null,
                    postUpgradeResult = externalPostResult
                )
            }
            workScope.launch {
                _events.send(SilentUpgradeEvent.Completed(externalPostResult, ranPostProcessorLocally = false))
            }
        } else if (oemType != null) {
            _uiState.update {
                it.copy(
                    isPromoting = false,
                    oemGuidance = oemType,
                    errorMessage = null
                )
            }
            refreshSavedPairingKeyAsync()
        } else if (connectRecovery) {
            val msg = errorMsg?.takeIf { it.isNotBlank() }
            _uiState.update {
                it.copy(
                    isPromoting = false,
                    isConnectRecovery = true,
                    resumeConnectDiscoveryAttempt = null,
                    isManualPortsExpanded = true,
                    connectDiscoveryAttempt = 0,
                    errorMessage = msg
                )
            }
            refreshSavedPairingKeyAsync()
            if (msg != null) {
                workScope.launch {
                    _events.send(SilentUpgradeEvent.ShowError(msg))
                }
            }
        } else {
            val msg = errorMsg?.takeIf { it.isNotBlank() }
            _uiState.update {
                it.copy(
                    isPromoting = false,
                    isConnectRecovery = false,
                    resumeConnectDiscoveryAttempt = null,
                    connectDiscoveryAttempt = 0,
                    errorMessage = msg
                )
            }
            refreshSavedPairingKeyAsync()
            if (msg != null) {
                workScope.launch {
                    _events.send(SilentUpgradeEvent.ShowError(msg))
                }
            }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun clearOemGuidance() {
        _uiState.update { it.copy(oemGuidance = null) }
    }

    private suspend fun handlePromotionResult(
        appCtx: Context,
        result: PromotionResult,
        postResult: SilentUpgradePostResult? = null
    ) {
        when (result) {
            is PromotionResult.Success -> {
                _uiState.update {
                    it.copy(
                        isCompleted = true,
                        isConnectRecovery = false,
                        resumeConnectDiscoveryAttempt = null,
                        connectDiscoveryAttempt = 0,
                        oemGuidance = null,
                        errorMessage = null,
                        postUpgradeResult = postResult
                    )
                }
                _events.send(SilentUpgradeEvent.Completed(postResult, ranPostProcessorLocally = true))
            }
            is PromotionResult.PartialSuccess -> {
                emitError(result.message.ifBlank { safeString(appCtx, R.string.provisioning_error_unknown, "Unknown error") })
            }
            is PromotionResult.OemPermissionRequired -> {
                _uiState.update {
                    it.copy(
                        oemGuidance = result.oemType,
                        errorMessage = null
                    )
                }
            }
            is PromotionResult.Failure -> {
                if (ActivationFailureRouter.isBusyFailure(result)) {
                    Timber.tag(TAG).i("Ignoring concurrent BUSY lock rejection because another promotion is active")
                    return
                }
                when (ActivationFailureRouter.resolveNextStep(result.reason)) {
                    ActivationNextStep.ENTER_CONNECT_PORT -> enterConnectRecovery()
                    else -> if (!ActivationFailureRouter.shouldPreserveConnectRecovery(result.reason)) {
                        exitConnectRecovery()
                    }
                }
                emitError(result.message)
            }
            is PromotionResult.SecondaryUsersBlocking,
            is PromotionResult.AccountsBlocking -> {
                val msg = safeString(appCtx, R.string.provisioning_error_unknown, "Unexpected error.")
                emitError(msg)
            }
        }
    }

    private fun emitError(message: String) {
        _uiState.update { it.copy(errorMessage = message) }
        workScope.launch {
            _events.send(SilentUpgradeEvent.ShowError(message))
        }
    }

    private suspend fun safeCheckHasSavedPairingKey(appCtx: Context): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            runCatching { hasSavedPairingKeyCheck(appCtx) }
                .onFailure { e -> Timber.tag(TAG).w(e, "Failed re-checking saved pairing key") }
                .getOrDefault(_uiState.value.hasSavedPairingKey)
        }

    private fun refreshSavedPairingKeyAsync() {
        val appCtx = safeAppContext(getApplication())
        val seq = keyStateSeq.incrementAndGet()
        savedKeyRefreshJob?.cancel()
        savedKeyRefreshJob = workScope.launch(ioDispatcher) {
            val hasKey = try {
                hasSavedPairingKeyCheck(appCtx)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed re-checking saved pairing key after external result")
                _uiState.value.hasSavedPairingKey
            }
            currentCoroutineContext().ensureActive()
            _uiState.update { state ->
                if (seq >= keyStateSeq.get()) state.copy(hasSavedPairingKey = hasKey) else state
            }
        }
    }

    private fun safeString(context: Context, resId: Int, fallback: String): String =
        runCatching { context.getString(resId) }.getOrNull() ?: fallback

    private fun safeAppContext(context: Context): Context =
        runCatching { context.applicationContext }.getOrNull() ?: context

    companion object {
        private const val TAG = "AntiPorn_SilentUpgradeVM"
        private const val SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled"
    }
}
