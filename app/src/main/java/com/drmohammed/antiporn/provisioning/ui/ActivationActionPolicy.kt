package com.drmohammed.antiporn.provisioning.ui

import com.drmohammed.antiporn.provisioning.engine.ActivationBlockReason
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationStage
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationState
import com.drmohammed.antiporn.provisioning.engine.DiscoveryAccessPolicy
import com.drmohammed.antiporn.provisioning.engine.DiscoveryStopReason
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode

/**
 * Visible inline reason explaining why an activation CTA is currently disabled or waiting.
 * Ensures no screen ever renders a greyed-out button without a clear next step.
 */
enum class ActivationDisabledReason {
    NONE,
    WIFI_REQUIRED,
    CRITICAL_FREEZE_RECOVERY,
    OPERATION_IN_PROGRESS_SELF,
    OPERATION_IN_PROGRESS_OTHER,
    ENTER_PAIRING_CODE,
    PAIRING_CODE_INCOMPLETE,
    PAIRING_CODE_TOO_LONG,
    PAIRING_CODE_INVALID_CHARS,
    MISSING_PAIRING_PORT,
    INVALID_PAIRING_PORT_IP,
    INVALID_PAIRING_PORT_RANGE,
    MISSING_CONNECT_PORT,
    INVALID_CONNECT_PORT_IP,
    INVALID_CONNECT_PORT_RANGE,
    MATCHING_PAIRING_AND_CONNECT_PORTS,
    WIRELESS_DEBUGGING_OFF
}

enum class FastPathActionMode {
    HIDDEN,
    OPEN_DEV_OPTIONS,
    OPEN_WIRELESS_DEBUGGING,
    TRY_CONNECT
}

data class ActivationActionInput(
    val flowMode: WirelessAdbFlowMode,
    val screenOwner: ActivationOperationOwner,
    val isWifiConnected: Boolean,
    val isDevOptionsEnabled: Boolean,
    val isWirelessDebuggingEnabled: Boolean,
    val hasSavedPairingKey: Boolean,
    val isConnectRecovery: Boolean,
    val resumeConnectDiscoveryAttempt: Int?,
    val hasPendingFreezeRecovery: Boolean = false,
    val discoveredPairingPort: Int,
    val discoveredConnectPort: Int,
    val rawPairingCode: String,
    val rawManualPairingPort: String,
    val rawManualConnectPort: String,
    val isManualPortsExpanded: Boolean,
    val isAutoDiscoveryExhausted: Boolean = false,
    val isLocalPromoting: Boolean = false,
    val operationState: ActivationOperationState = ActivationOperationState()
)

data class ActivationActionDecision(
    val isBusy: Boolean,
    val isOwnedByCurrentScreen: Boolean,
    val primaryActionEnabled: Boolean,
    val primaryDisabledReason: ActivationDisabledReason,
    val showFastPathCard: Boolean,
    val fastPathMode: FastPathActionMode,
    val fastPathEnabled: Boolean,
    val fastPathDisabledReason: ActivationDisabledReason,
    val showFastPathManualPortAction: Boolean,
    val shouldAutoExpandManualSection: Boolean,
    val shouldAutoExpandManualPorts: Boolean,
    val showManualPortsInputs: Boolean,
    val showManualPortsToggle: Boolean,
    val showCancelAction: Boolean,
    val cancelOperationId: Long,
    val showNonCancellableProgressNote: Boolean,
    val isPairingDiscoveryDenied: Boolean,
    val isConnectDiscoveryDenied: Boolean,
    val isDiscoveryUnavailable: Boolean,
    val validation: ActivationInputValidator.SessionInputValidation
)

/**
 * Pure, shared action & UI-state policy for both [ProvisioningWizardActivity]
 * (standard + split-screen) and [SilentActivationUpgradeActivity].
 */
object ActivationActionPolicy {

    fun evaluate(input: ActivationActionInput): ActivationActionDecision {
        val opState = input.operationState
        val isBusy = input.isLocalPromoting || opState.isActive
        val isOwnedByCurrentScreen = opState.isActive && opState.owner == input.screenOwner

        val isPairingDenied = DiscoveryAccessPolicy.isDeniedStopReason(opState.pairingDiscoveryStopReason)
        val isConnectDenied = DiscoveryAccessPolicy.isDeniedStopReason(opState.connectDiscoveryStopReason)
        val isPairingUnavailable = opState.pairingDiscoveryStopReason == DiscoveryStopReason.INVALID_CONFIGURATION ||
            opState.pairingDiscoveryStopReason == DiscoveryStopReason.UNAVAILABLE
        val isConnectUnavailable = opState.connectDiscoveryStopReason == DiscoveryStopReason.INVALID_CONFIGURATION ||
            opState.connectDiscoveryStopReason == DiscoveryStopReason.UNAVAILABLE
        val isAnyDiscoveryDenied = isPairingDenied || isConnectDenied ||
            opState.blockReason == ActivationBlockReason.DISCOVERY_DENIED
        val isAnyDiscoveryUnavailable = isPairingUnavailable || isConnectUnavailable ||
            opState.blockReason == ActivationBlockReason.DISCOVERY_UNAVAILABLE

        val inResumeDiscovery = input.resumeConnectDiscoveryAttempt != null
        val shouldAutoExpandManualPorts = input.isConnectRecovery ||
            (!inResumeDiscovery && (isPairingDenied || isPairingUnavailable || input.isAutoDiscoveryExhausted)) ||
            (!inResumeDiscovery && input.hasSavedPairingKey && (isConnectDenied || isConnectUnavailable))

        // Single source of truth shared between display and ViewModel execution:
        // Auto-expansion is a real state transition in ViewModel; collapsed manual fields are
        // NEVER visually forced or read by policy when ViewModel considers them collapsed.
        val effectiveManualPortsExpanded = input.isManualPortsExpanded || input.isConnectRecovery
        val showManualPortsInputs = effectiveManualPortsExpanded && !inResumeDiscovery
        val validation = ActivationInputValidator.validateSessionInputs(
            rawPairingCode = input.rawPairingCode,
            rawManualPairingPort = input.rawManualPairingPort,
            rawManualConnectPort = input.rawManualConnectPort,
            discoveredPairingPort = input.discoveredPairingPort,
            discoveredConnectPort = input.discoveredConnectPort,
            isManualPortsExpanded = effectiveManualPortsExpanded,
            isConnectRecovery = input.isConnectRecovery
        )

        val shouldAutoExpandManualSection = input.isConnectRecovery ||
            inResumeDiscovery ||
            effectiveManualPortsExpanded ||
            validation.effectivePairingPort > 0 ||
            input.rawPairingCode.isNotBlank()

        val showManualPortsToggle = !input.isConnectRecovery && !inResumeDiscovery

        val busyReason = if (isOwnedByCurrentScreen || input.isLocalPromoting) {
            ActivationDisabledReason.OPERATION_IN_PROGRESS_SELF
        } else {
            ActivationDisabledReason.OPERATION_IN_PROGRESS_OTHER
        }

        val primaryDisabledReason = resolvePrimaryDisabledReason(
            input = input,
            isBusy = isBusy,
            busyReason = busyReason,
            inResumeDiscovery = inResumeDiscovery,
            validation = validation
        )
        val primaryEnabled = primaryDisabledReason == ActivationDisabledReason.NONE

        val showFastPathCard = !isBusy &&
            !input.isConnectRecovery &&
            !inResumeDiscovery &&
            input.hasSavedPairingKey

        val fastPathReady = input.isWirelessDebuggingEnabled || validation.effectiveConnectPort > 0
        val fastPathMode = when {
            !showFastPathCard -> FastPathActionMode.HIDDEN
            fastPathReady -> FastPathActionMode.TRY_CONNECT
            input.isDevOptionsEnabled -> FastPathActionMode.OPEN_WIRELESS_DEBUGGING
            else -> FastPathActionMode.OPEN_DEV_OPTIONS
        }
        val fastPathDisabledReason = resolveFastPathDisabledReason(
            input = input,
            isBusy = isBusy,
            busyReason = busyReason,
            fastPathMode = fastPathMode,
            validation = validation
        )
        val fastPathEnabled = showFastPathCard && fastPathDisabledReason == ActivationDisabledReason.NONE

        // Allow users with a saved key to jump straight to manual connect port entry (especially
        // when mDNS discovery is denied/unavailable, without falsely promising pairing validity).
        val showFastPathManualPortAction = showFastPathCard && !effectiveManualPortsExpanded

        val showCancelAction = opState.isActive &&
            opState.isCancellable &&
            !opState.cancellationRequested &&
            opState.operationId > 0L &&
            isOwnedByCurrentScreen

        val showNonCancellableProgressNote = opState.isActive &&
            opState.stage.isSystemMutationOrBeyond()

        return ActivationActionDecision(
            isBusy = isBusy,
            isOwnedByCurrentScreen = isOwnedByCurrentScreen,
            primaryActionEnabled = primaryEnabled,
            primaryDisabledReason = primaryDisabledReason,
            showFastPathCard = showFastPathCard,
            fastPathMode = fastPathMode,
            fastPathEnabled = fastPathEnabled,
            fastPathDisabledReason = fastPathDisabledReason,
            showFastPathManualPortAction = showFastPathManualPortAction,
            shouldAutoExpandManualSection = shouldAutoExpandManualSection,
            shouldAutoExpandManualPorts = shouldAutoExpandManualPorts,
            showManualPortsInputs = showManualPortsInputs,
            showManualPortsToggle = showManualPortsToggle,
            showCancelAction = showCancelAction,
            cancelOperationId = if (showCancelAction) opState.operationId else 0L,
            showNonCancellableProgressNote = showNonCancellableProgressNote,
            isPairingDiscoveryDenied = isPairingDenied || isAnyDiscoveryDenied && !isConnectDenied,
            isConnectDiscoveryDenied = isConnectDenied || isAnyDiscoveryDenied && !isPairingDenied,
            isDiscoveryUnavailable = isAnyDiscoveryUnavailable,
            validation = validation
        )
    }

    private fun resolvePrimaryDisabledReason(
        input: ActivationActionInput,
        isBusy: Boolean,
        busyReason: ActivationDisabledReason,
        inResumeDiscovery: Boolean,
        validation: ActivationInputValidator.SessionInputValidation
    ): ActivationDisabledReason {
        if (isBusy) return busyReason
        if (input.hasPendingFreezeRecovery) return ActivationDisabledReason.CRITICAL_FREEZE_RECOVERY
        if (!input.isWifiConnected) return ActivationDisabledReason.WIFI_REQUIRED

        if (inResumeDiscovery) {
            return ActivationDisabledReason.NONE
        }

        if (input.isConnectRecovery) {
            return when (validation.manualConnectPortResult) {
                ActivationInputValidator.PortResult.IpAddressNotAllowed ->
                    ActivationDisabledReason.INVALID_CONNECT_PORT_IP
                ActivationInputValidator.PortResult.InvalidFormat,
                ActivationInputValidator.PortResult.OutOfRange ->
                    ActivationDisabledReason.INVALID_CONNECT_PORT_RANGE
                ActivationInputValidator.PortResult.Empty ->
                    if (validation.effectiveConnectPort > 0) ActivationDisabledReason.NONE
                    else ActivationDisabledReason.MISSING_CONNECT_PORT
                is ActivationInputValidator.PortResult.Valid ->
                    ActivationDisabledReason.NONE
            }
        }

        when (validation.codeResult) {
            ActivationInputValidator.PairingCodeResult.Empty ->
                return ActivationDisabledReason.ENTER_PAIRING_CODE
            is ActivationInputValidator.PairingCodeResult.TooShort ->
                return ActivationDisabledReason.PAIRING_CODE_INCOMPLETE
            is ActivationInputValidator.PairingCodeResult.TooLong ->
                return ActivationDisabledReason.PAIRING_CODE_TOO_LONG
            ActivationInputValidator.PairingCodeResult.InvalidCharacters ->
                return ActivationDisabledReason.PAIRING_CODE_INVALID_CHARS
            is ActivationInputValidator.PairingCodeResult.Valid -> Unit
        }

        when (validation.manualPairingPortResult) {
            ActivationInputValidator.PortResult.IpAddressNotAllowed ->
                return ActivationDisabledReason.INVALID_PAIRING_PORT_IP
            ActivationInputValidator.PortResult.InvalidFormat,
            ActivationInputValidator.PortResult.OutOfRange ->
                return ActivationDisabledReason.INVALID_PAIRING_PORT_RANGE
            ActivationInputValidator.PortResult.Empty,
            is ActivationInputValidator.PortResult.Valid -> Unit
        }

        when (validation.manualConnectPortResult) {
            ActivationInputValidator.PortResult.IpAddressNotAllowed ->
                return ActivationDisabledReason.INVALID_CONNECT_PORT_IP
            ActivationInputValidator.PortResult.InvalidFormat,
            ActivationInputValidator.PortResult.OutOfRange ->
                return ActivationDisabledReason.INVALID_CONNECT_PORT_RANGE
            ActivationInputValidator.PortResult.Empty,
            is ActivationInputValidator.PortResult.Valid -> Unit
        }

        if (validation.effectivePairingPort !in ActivationInputValidator.MIN_PORT..ActivationInputValidator.MAX_PORT) {
            return ActivationDisabledReason.MISSING_PAIRING_PORT
        }

        if (validation.hasMatchingSessionPorts) {
            return ActivationDisabledReason.MATCHING_PAIRING_AND_CONNECT_PORTS
        }

        return ActivationDisabledReason.NONE
    }

    private fun resolveFastPathDisabledReason(
        input: ActivationActionInput,
        isBusy: Boolean,
        busyReason: ActivationDisabledReason,
        fastPathMode: FastPathActionMode,
        validation: ActivationInputValidator.SessionInputValidation
    ): ActivationDisabledReason {
        if (fastPathMode == FastPathActionMode.HIDDEN) return ActivationDisabledReason.NONE
        if (isBusy) return busyReason
        if (input.hasPendingFreezeRecovery) return ActivationDisabledReason.CRITICAL_FREEZE_RECOVERY

        if (fastPathMode == FastPathActionMode.OPEN_DEV_OPTIONS ||
            fastPathMode == FastPathActionMode.OPEN_WIRELESS_DEBUGGING
        ) {
            return ActivationDisabledReason.NONE
        }

        if (!input.isWifiConnected) return ActivationDisabledReason.WIFI_REQUIRED
        when (validation.manualConnectPortResult) {
            ActivationInputValidator.PortResult.IpAddressNotAllowed ->
                return ActivationDisabledReason.INVALID_CONNECT_PORT_IP
            ActivationInputValidator.PortResult.InvalidFormat,
            ActivationInputValidator.PortResult.OutOfRange ->
                return ActivationDisabledReason.INVALID_CONNECT_PORT_RANGE
            ActivationInputValidator.PortResult.Empty,
            is ActivationInputValidator.PortResult.Valid -> Unit
        }
        if (validation.hasMatchingSessionPorts) {
            return ActivationDisabledReason.MATCHING_PAIRING_AND_CONNECT_PORTS
        }
        return ActivationDisabledReason.NONE
    }

    fun isStageLabelActive(stage: ActivationOperationStage): Boolean = stage.isActive()
}
