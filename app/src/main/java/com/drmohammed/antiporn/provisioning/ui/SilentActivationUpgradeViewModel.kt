package com.drmohammed.antiporn.provisioning.ui

import android.app.Application
import android.content.Context
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.OemPermissionMonitorHelper
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightInspection
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightStatus
import com.drmohammed.antiporn.provisioning.engine.PromotionResult
import com.drmohammed.antiporn.provisioning.engine.SilentUpgradePostProcessor
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import java.io.File

data class SilentUpgradeUiState(
    val isWifiConnected: Boolean = false,
    val isDeveloperOptionsEnabled: Boolean = false,
    val isWirelessDebuggingEnabled: Boolean = false,
    val hasSavedPairingKey: Boolean = false,
    val pairingPort: Int = 0,
    val connectPort: Int = 0,
    val manualPairingPort: Int = 0,
    val manualConnectPort: Int = 0,
    val isManualPortsExpanded: Boolean = false,
    val isPromoting: Boolean = false,
    val isInSplitScreen: Boolean = false,
    val oemPreFlight: OemPreFlightInspection = OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null),
    val oemGuidance: OemPermissionType? = null,
    val errorMessage: String? = null,
    val isCompleted: Boolean = false
) {
    fun effectivePairingPort(): Int =
        (if (isManualPortsExpanded) manualPairingPort.takeIf { it in 1..65535 } else null)
            ?: pairingPort.takeIf { it in 1..65535 }
            ?: manualPairingPort.takeIf { it in 1..65535 }
            ?: 0

    fun effectiveConnectPort(): Int =
        (if (isManualPortsExpanded) manualConnectPort.takeIf { it in 1..65535 } else null)
            ?: connectPort.takeIf { it in 1..65535 }
            ?: manualConnectPort.takeIf { it in 1..65535 }
            ?: 0

    fun canSubmitPairingCode(code: String): Boolean {
        val sanitized = PairingCodeReceiver.sanitizePairingCode(code)
        return !isPromoting &&
            isWifiConnected &&
            sanitized.length == 6 &&
            effectivePairingPort() in 1..65535
    }

    fun canFastPathRetry(): Boolean =
        !isPromoting &&
            isWifiConnected &&
            hasSavedPairingKey &&
            effectiveConnectPort() in 1..65535
}

sealed class SilentUpgradeEvent {
    data object Completed : SilentUpgradeEvent()
    data class ShowError(val message: String) : SilentUpgradeEvent()
}

/**
 * State and execution holder for [SilentActivationUpgradeActivity].
 * Runs pairing, silent permission grant, and post-upgrade activation in [viewModelScope]
 * so configuration changes do not interrupt an active upgrade.
 */
class SilentActivationUpgradeViewModel(
    application: Application
) : AndroidViewModel(application) {

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var coroutineScopeOverride: CoroutineScope? = null

    private val workScope: CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    @VisibleForTesting
    internal var pairAndUpgradeAction: suspend (Context, Int, Int, String) -> PromotionResult =
        { ctx, pairingPort, connectPort, code ->
            DeviceOwnerPromoter.pairAndUpgradeSilentPermissions(ctx, pairingPort, connectPort, code)
        }

    @VisibleForTesting
    internal var upgradeIfAlreadyPairedAction: suspend (Context, Int) -> PromotionResult =
        { ctx, connectPort ->
            DeviceOwnerPromoter.upgradeSilentPermissionsIfAlreadyPaired(ctx, connectPort)
        }

    @VisibleForTesting
    internal var postUpgradeAction: (Context, Boolean) -> Unit =
        { ctx, allowDirectEnable ->
            SilentUpgradePostProcessor.applyPostUpgradeActions(ctx, allowDirectEnable)
        }

    @VisibleForTesting
    internal var stopPairingServiceAction: (Context) -> Unit =
        { ctx -> AdbPairingNotificationService.stop(ctx) }

    @VisibleForTesting
    internal var isPromotionActiveCheck: () -> Boolean = { DeviceOwnerPromoter.isPromotionActive }

    @VisibleForTesting
    internal var hasSavedPairingKeyCheck: (Context) -> Boolean = { ctx ->
        val appCtx = safeAppContext(ctx)
        val filesDir = appCtx.filesDir
        filesDir != null && File(filesDir, ADB_KEY_FILENAME).exists()
    }

    @VisibleForTesting
    internal var oemPreFlightInspector: (Context) -> OemPreFlightInspection = { ctx ->
        OemPermissionMonitorHelper.inspect(ctx)
    }

    private var envRefreshJob: Job? = null
    private var oemRefreshJob: Job? = null

    private val _uiState = MutableStateFlow(SilentUpgradeUiState())
    val uiState: StateFlow<SilentUpgradeUiState> = _uiState.asStateFlow()

    private val _events = Channel<SilentUpgradeEvent>(Channel.BUFFERED)
    val events: Flow<SilentUpgradeEvent> = _events.receiveAsFlow()

    fun refreshEnvironmentState(context: Context) {
        val appCtx = safeAppContext(context)
        envRefreshJob?.cancel()
        envRefreshJob = workScope.launch(ioDispatcher) {
            val resolver = appCtx.contentResolver
            val devOptsEnabled = if (resolver != null) {
                try {
                    Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed reading DEVELOPMENT_SETTINGS_ENABLED")
                    false
                }
            } else {
                false
            }
            val wirelessDebuggingEnabled = if (resolver != null) {
                try {
                    Settings.Global.getInt(resolver, SETTING_ADB_WIFI_ENABLED, 0) == 1
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed reading adb_wifi_enabled")
                    false
                }
            } else {
                false
            }
            val hasKey = try {
                hasSavedPairingKeyCheck(appCtx)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed checking saved pairing key")
                false
            }
            val preFlight = try {
                oemPreFlightInspector(appCtx)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed inspecting OEM pre-flight state")
                OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null)
            }
            _uiState.update {
                it.copy(
                    isDeveloperOptionsEnabled = devOptsEnabled,
                    isWirelessDebuggingEnabled = wirelessDebuggingEnabled,
                    hasSavedPairingKey = hasKey,
                    oemPreFlight = preFlight
                )
            }
        }
    }

    fun refreshOemPreFlight(context: Context) {
        val appCtx = safeAppContext(context)
        oemRefreshJob?.cancel()
        oemRefreshJob = workScope.launch(ioDispatcher) {
            val preFlight = try {
                oemPreFlightInspector(appCtx)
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

    fun updateDiscoveredPorts(pairingPort: Int, connectPort: Int) {
        _uiState.update { current ->
            current.copy(
                pairingPort = if (pairingPort in 0..65535) pairingPort else current.pairingPort,
                connectPort = if (connectPort in 1..65535) connectPort else current.connectPort
            )
        }
    }

    fun updateManualPorts(pairingPort: Int, connectPort: Int) {
        _uiState.update {
            it.copy(
                manualPairingPort = if (pairingPort in 1..65535) pairingPort else 0,
                manualConnectPort = if (connectPort in 1..65535) connectPort else 0
            )
        }
    }

    fun toggleManualPortsExpanded() {
        _uiState.update { it.copy(isManualPortsExpanded = !it.isManualPortsExpanded) }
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
        val sanitizedCode = PairingCodeReceiver.sanitizePairingCode(code)
        if (sanitizedCode.length != 6) {
            val msg = safeString(appCtx, R.string.silent_upgrade_error_invalid_code, "Invalid 6-digit pairing code.")
            emitError(msg)
            return
        }
        val pairingPort = state.effectivePairingPort()
        if (pairingPort !in 1..65535) {
            val msg = safeString(appCtx, R.string.silent_upgrade_error_missing_port, "Pairing port not detected.")
            emitError(msg)
            return
        }
        val connectPort = state.effectiveConnectPort()

        _uiState.update {
            it.copy(
                isPromoting = true,
                errorMessage = null,
                oemGuidance = null
            )
        }

        workScope.launch {
            try {
                val result = withContext(ioDispatcher + NonCancellable) {
                    val outcome = pairAndUpgradeAction(appCtx, pairingPort, connectPort, sanitizedCode)
                    if (outcome is PromotionResult.Success) {
                        postUpgradeAction(appCtx, allowDirectEnable)
                        stopPairingServiceAction(appCtx)
                    }
                    outcome
                }
                handlePromotionResult(appCtx, result)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Timber.tag(TAG).e(t, "Unexpected error during silent upgrade pairing")
                val err = safeString(appCtx, R.string.provisioning_error_unknown, "Unexpected error.")
                emitError(err)
            } finally {
                _uiState.update {
                    it.copy(
                        isPromoting = isPromotionActiveCheck(),
                        hasSavedPairingKey = runCatching { hasSavedPairingKeyCheck(appCtx) }
                            .onFailure { e -> Timber.tag(TAG).w(e, "Failed re-checking saved pairing key after pairing") }
                            .getOrDefault(it.hasSavedPairingKey)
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

        val connectPort = state.effectiveConnectPort().takeIf { it in 1..65535 }
            ?: AdbPairingNotificationService.capturedConnectPort.takeIf { it in 1..65535 }
            ?: 0

        _uiState.update {
            it.copy(
                isPromoting = true,
                errorMessage = null,
                oemGuidance = null
            )
        }

        workScope.launch {
            try {
                val result = withContext(ioDispatcher + NonCancellable) {
                    val outcome = upgradeIfAlreadyPairedAction(appCtx, connectPort)
                    if (outcome is PromotionResult.Success) {
                        postUpgradeAction(appCtx, allowDirectEnable)
                        stopPairingServiceAction(appCtx)
                    }
                    outcome
                }
                handlePromotionResult(appCtx, result)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Timber.tag(TAG).e(t, "Unexpected error during silent upgrade fast-path retry")
                val err = safeString(appCtx, R.string.provisioning_error_unknown, "Unexpected error.")
                emitError(err)
            } finally {
                _uiState.update { it.copy(isPromoting = isPromotionActiveCheck()) }
            }
        }
    }

    fun onExternalResult(success: Boolean, oemType: OemPermissionType?, errorMsg: String?) {
        if (success) {
            // AdbPairingOutcomeDispatcher already executed SilentUpgradePostProcessor.applyPostUpgradeActions.
            _uiState.update {
                it.copy(
                    isPromoting = false,
                    isCompleted = true,
                    oemGuidance = null,
                    errorMessage = null
                )
            }
            workScope.launch {
                _events.send(SilentUpgradeEvent.Completed)
            }
        } else if (oemType != null) {
            _uiState.update {
                it.copy(
                    isPromoting = false,
                    oemGuidance = oemType,
                    errorMessage = null
                )
            }
        } else {
            val msg = errorMsg?.takeIf { it.isNotBlank() }
            _uiState.update {
                it.copy(
                    isPromoting = false,
                    errorMessage = msg
                )
            }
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
        result: PromotionResult
    ) {
        when (result) {
            is PromotionResult.Success -> {
                _uiState.update {
                    it.copy(
                        isCompleted = true,
                        oemGuidance = null,
                        errorMessage = null
                    )
                }
                _events.send(SilentUpgradeEvent.Completed)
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
                val alreadyInProgress = safeString(appCtx, R.string.provisioning_error_already_in_progress, "")
                if (isPromotionActiveCheck() && alreadyInProgress.isNotEmpty() && result.message == alreadyInProgress) {
                    Timber.tag(TAG).i("Ignoring concurrent lock rejection because another promotion is active")
                    return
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

    private fun safeString(context: Context, resId: Int, fallback: String): String =
        runCatching { context.getString(resId) }.getOrNull() ?: fallback

    private fun safeAppContext(context: Context): Context =
        runCatching { context.applicationContext }.getOrNull() ?: context

    companion object {
        private const val TAG = "AntiPorn_SilentUpgradeVM"
        private const val ADB_KEY_FILENAME = "antiporn_adb.key"
        private const val SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled"
    }
}
