package com.drmohammed.antiporn.provisioning.ui

import android.app.Application
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.provisioning.engine.BlockingSecondaryUser
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.PromotionResult
import com.drmohammed.antiporn.provisioning.engine.PromotionFailureReason
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

data class ProvisioningWizardUiState(
    val discoveredPairingPort: Int = 0,
    val discoveredConnectPort: Int = 0,
    val manualPairingPort: Int? = null,
    val manualConnectPort: Int? = null,
    val isAutoDiscoveryExhausted: Boolean = false,
    val isManualPortExpanded: Boolean = false,
    val isConnectRecovery: Boolean = false,
    val connectDiscoveryAttempt: Int = 0,
    val resumeConnectDiscoveryAttempt: Int? = null,
    val isPromoting: Boolean = false,
    val isCleaningSecondaryUsers: Boolean = false,
    val pendingBlockingUsersJson: String? = null,
    val unsubmittedPortCaptureCount: Int = 0,
    val isSplitScreenEscalationDismissed: Boolean = false
) {
    fun shouldSuggestSplitScreenFallback(): Boolean =
        unsubmittedPortCaptureCount >= 2 && !isPromoting && !isSplitScreenEscalationDismissed
    fun effectivePairingPort(): Int =
        discoveredPairingPort.takeIf { it in 1..65535 }
            ?: manualPairingPort?.takeIf { it in 1..65535 }
            ?: 0

    fun effectiveConnectPort(): Int =
        (if (isManualPortExpanded) manualConnectPort?.takeIf { it in 1..65535 } else null)
            ?: discoveredConnectPort.takeIf { it in 1..65535 }
            ?: manualConnectPort?.takeIf { it in 1..65535 }
            ?: 0
}

sealed class ProvisioningWizardEvent {
    data object PromotionSucceeded : ProvisioningWizardEvent()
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
    application: Application
) : AndroidViewModel(application) {

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var coroutineScopeOverride: CoroutineScope? = null

    private val workScope: CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    @VisibleForTesting
    internal var pairAndPromoteAction: suspend (Int, Int, String) -> PromotionResult =
        { pairingPort, connectPort, code ->
            DeviceOwnerPromoter.pairAndPromote(getApplication(), pairingPort, connectPort, code)
        }

    @VisibleForTesting
    internal var removeSecondaryUsersAndPromoteAction: suspend (Int, Set<Int>) -> PromotionResult =
        { connectPort, approvedUserIds ->
            DeviceOwnerPromoter.removeSecondaryUsersAndPromote(
                context = getApplication(),
                connectPort = connectPort,
                approvedUserIds = approvedUserIds,
                explicitUserConsentConfirmed = true
            )
        }

    @VisibleForTesting
    internal var promoteIfAlreadyPairedAction: suspend (Int) -> PromotionResult = { connectPort ->
        DeviceOwnerPromoter.promoteIfAlreadyPaired(getApplication(), connectPort)
    }

    @VisibleForTesting
    internal var resumeConnectDiscoveryAction: suspend (Int) -> PromotionResult = { attempt ->
        DeviceOwnerPromoter.promoteIfAlreadyPaired(getApplication(), 0, resumeAttempt = attempt)
    }

    @VisibleForTesting
    internal var isPromotionActiveCheck: () -> Boolean = { DeviceOwnerPromoter.isPromotionActive }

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

    fun setAutoDiscoveryExhausted(exhausted: Boolean) {
        _uiState.update { it.copy(isAutoDiscoveryExhausted = exhausted) }
    }

    fun setManualPortExpanded(expanded: Boolean) {
        _uiState.update { it.copy(isManualPortExpanded = expanded) }
    }

    fun exitConnectRecovery() {
        _uiState.update {
            if (!it.isConnectRecovery && it.resumeConnectDiscoveryAttempt == null) it
            else it.copy(isConnectRecovery = false, resumeConnectDiscoveryAttempt = null,
                isManualPortExpanded = false, manualConnectPort = null, connectDiscoveryAttempt = 0)
        }
    }

    fun enterConnectRecovery() {
        _uiState.update { it.copy(isConnectRecovery = true, resumeConnectDiscoveryAttempt = null, connectDiscoveryAttempt = 0, isManualPortExpanded = true, manualConnectPort = null, discoveredConnectPort = 0) }
    }

    fun offerConnectDiscoveryResume(attempt: Int) {
        if (attempt !in 1..2 || _uiState.value.isPromoting || isPromotionActiveCheck()) return
        _uiState.update { it.copy(resumeConnectDiscoveryAttempt = attempt, isConnectRecovery = false, discoveredConnectPort = 0, manualConnectPort = null) }
    }

    fun setConnectDiscoveryAttempt(attempt: Int) {
        if (attempt in 0..2) _uiState.update { it.copy(connectDiscoveryAttempt = attempt) }
    }

    fun updateManualPorts(pairingPort: Int?, connectPort: Int?) {
        _uiState.update {
            it.copy(
                manualPairingPort = pairingPort?.takeIf { p -> p in 1..65535 },
                manualConnectPort = connectPort?.takeIf { p -> p in 1..65535 }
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
                _uiState.update { it.copy(pendingBlockingUsersJson = BlockingSecondaryUser.listToJson(blockingUsers)) }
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
        workScope.launch {
            when {
                blockingUsers.isNotEmpty() -> {
                    _uiState.update {
                        it.copy(pendingBlockingUsersJson = BlockingSecondaryUser.listToJson(blockingUsers))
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
        if (_uiState.value.isPromoting || isPromotionActiveCheck()) return
        val resumeAttempt = _uiState.value.resumeConnectDiscoveryAttempt
        if (_uiState.value.isConnectRecovery && _uiState.value.manualConnectPort == null) return
        val connectPort = _uiState.value.effectiveConnectPort().takeIf { it > 0 }
            ?: AdbPairingNotificationService.capturedConnectPort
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
                val result = withContext(ioDispatcher + NonCancellable) {
                    if (resumeAttempt != null) resumeConnectDiscoveryAction(resumeAttempt)
                    else promoteIfAlreadyPairedAction(connectPort)
                }
                handlePromotionResult(result)
                if (result is PromotionResult.Failure && result.reason != PromotionFailureReason.CONNECT_PORT_TIMEOUT) {
                    exitConnectRecovery()
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Timber.tag(TAG).e(t, "Unexpected error during already-paired retry")
                exitConnectRecovery()
                _events.send(ProvisioningWizardEvent.UnexpectedError(t.javaClass.simpleName, t.message))
            } finally {
                _uiState.update { it.copy(isPromoting = false, isCleaningSecondaryUsers = false, connectDiscoveryAttempt = 0) }
            }
        }
    }

    fun startPairingAndPromotion(code: String) {
        val state = _uiState.value
        if (state.isPromoting || isPromotionActiveCheck()) return

        _uiState.update {
            it.copy(
                isPromoting = true,
                isCleaningSecondaryUsers = false,
                unsubmittedPortCaptureCount = 0
            )
        }
        val pairingPort = state.effectivePairingPort()
        // Zero lets the engine use live discovery and retry alternate candidates.
        val connectPort = if (state.isManualPortExpanded || state.discoveredConnectPort <= 0) {
            state.manualConnectPort ?: 0
        } else 0

        workScope.launch {
            try {
                val result = withContext(ioDispatcher + NonCancellable) {
                    pairAndPromoteAction(pairingPort, connectPort, code)
                }
                handlePromotionResult(result)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Timber.tag(TAG).e(t, "Unexpected error in wizard activation")
                _events.send(ProvisioningWizardEvent.UnexpectedError(t.javaClass.simpleName, t.message))
            } finally {
                _uiState.update { it.copy(isPromoting = false, isCleaningSecondaryUsers = false, connectDiscoveryAttempt = 0) }
            }
        }
    }

    fun startRemoveSecondaryUsersAndPromote(approvedUserIds: Set<Int>) {
        val state = _uiState.value
        if (state.isPromoting || isPromotionActiveCheck()) return

        _uiState.update {
            it.copy(
                isPromoting = true,
                isCleaningSecondaryUsers = true,
                pendingBlockingUsersJson = null,
                unsubmittedPortCaptureCount = 0
            )
        }
        val effectiveConnectPort = state.effectiveConnectPort().takeIf { it > 0 }
            ?: AdbPairingNotificationService.capturedConnectPort

        workScope.launch {
            try {
                val result = withContext(ioDispatcher + NonCancellable) {
                    removeSecondaryUsersAndPromoteAction(effectiveConnectPort, approvedUserIds)
                }
                handlePromotionResult(result)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Timber.tag(TAG).e(t, "Unexpected error during secondary user removal and activation")
                _events.send(ProvisioningWizardEvent.UnexpectedError(t.javaClass.simpleName, t.message))
            } finally {
                _uiState.update { it.copy(isPromoting = false, isCleaningSecondaryUsers = false, connectDiscoveryAttempt = 0) }
            }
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
            is PromotionResult.SecondaryUsersBlocking -> {
                _uiState.update {
                    it.copy(pendingBlockingUsersJson = BlockingSecondaryUser.listToJson(result.users))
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
                if (result.reason == PromotionFailureReason.CONNECT_PORT_TIMEOUT) enterConnectRecovery()
                else _events.send(ProvisioningWizardEvent.PromotionFailed(result.message))
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_WizardVM"
    }
}
