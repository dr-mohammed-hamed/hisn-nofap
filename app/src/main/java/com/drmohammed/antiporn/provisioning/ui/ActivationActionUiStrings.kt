package com.drmohammed.antiporn.provisioning.ui

import androidx.annotation.StringRes
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationStage

/**
 * Maps pure [ActivationDisabledReason], [ActivationOperationStage], and
 * [ActivationInputValidator] results to localized string resources shared by
 * both [ProvisioningWizardActivity] and [SilentActivationUpgradeActivity].
 */
internal object ActivationActionUiStrings {

    @StringRes
    fun disabledReasonMessage(
        reason: ActivationDisabledReason,
        stage: ActivationOperationStage = ActivationOperationStage.IDLE
    ): Int? = when (reason) {
        ActivationDisabledReason.NONE -> null
        ActivationDisabledReason.WIFI_REQUIRED -> R.string.provisioning_disabled_wifi_required
        ActivationDisabledReason.CRITICAL_FREEZE_RECOVERY -> R.string.provisioning_disabled_freeze_recovery
        ActivationDisabledReason.OPERATION_IN_PROGRESS_SELF ->
            if (stage.isSystemMutationOrBeyond()) {
                R.string.provisioning_non_cancellable_note
            } else {
                stageLabel(stage) ?: R.string.provisioning_disabled_busy_self
            }
        ActivationDisabledReason.OPERATION_IN_PROGRESS_OTHER -> R.string.provisioning_disabled_busy_other
        ActivationDisabledReason.ENTER_PAIRING_CODE -> R.string.provisioning_disabled_enter_code
        ActivationDisabledReason.PAIRING_CODE_INCOMPLETE -> R.string.provisioning_disabled_code_incomplete
        ActivationDisabledReason.PAIRING_CODE_TOO_LONG -> R.string.provisioning_code_error_too_long
        ActivationDisabledReason.PAIRING_CODE_INVALID_CHARS -> R.string.provisioning_code_error_invalid_chars
        ActivationDisabledReason.MISSING_PAIRING_PORT -> R.string.provisioning_disabled_missing_pairing_port
        ActivationDisabledReason.INVALID_PAIRING_PORT_IP -> R.string.provisioning_manual_port_ip_error
        ActivationDisabledReason.INVALID_PAIRING_PORT_RANGE -> R.string.provisioning_manual_port_invalid_range
        ActivationDisabledReason.MISSING_CONNECT_PORT -> R.string.provisioning_disabled_missing_connect_port
        ActivationDisabledReason.INVALID_CONNECT_PORT_IP -> R.string.provisioning_manual_port_ip_error
        ActivationDisabledReason.INVALID_CONNECT_PORT_RANGE -> R.string.provisioning_manual_port_invalid_range
        ActivationDisabledReason.MATCHING_PAIRING_AND_CONNECT_PORTS -> R.string.provisioning_manual_ports_same_warning
        ActivationDisabledReason.WIRELESS_DEBUGGING_OFF -> R.string.provisioning_fast_path_desc_enable_wireless
    }

    @StringRes
    fun stageLabel(stage: ActivationOperationStage): Int? = when (stage) {
        ActivationOperationStage.PREPARING -> R.string.provisioning_stage_preparing
        ActivationOperationStage.PAIRING -> R.string.provisioning_stage_pairing
        ActivationOperationStage.CONNECT_DISCOVERY -> R.string.provisioning_stage_connect_discovery
        ActivationOperationStage.CONNECTING -> R.string.provisioning_stage_connecting
        ActivationOperationStage.MUTATING_SYSTEM,
        ActivationOperationStage.RECOVERING -> R.string.provisioning_stage_recovering
        ActivationOperationStage.VERIFYING -> R.string.provisioning_stage_verifying
        ActivationOperationStage.IDLE,
        ActivationOperationStage.COMPLETED,
        ActivationOperationStage.CANCELLED,
        ActivationOperationStage.FAILED -> null
    }

    @StringRes
    fun portFieldError(result: ActivationInputValidator.PortResult): Int? = when (result) {
        ActivationInputValidator.PortResult.Empty,
        is ActivationInputValidator.PortResult.Valid -> null
        ActivationInputValidator.PortResult.IpAddressNotAllowed -> R.string.provisioning_manual_port_ip_error
        ActivationInputValidator.PortResult.InvalidFormat -> R.string.provisioning_manual_port_invalid_format
        ActivationInputValidator.PortResult.OutOfRange -> R.string.provisioning_manual_port_invalid_range
    }

    @StringRes
    fun pairingCodeFieldError(result: ActivationInputValidator.PairingCodeResult): Int? = when (result) {
        ActivationInputValidator.PairingCodeResult.Empty,
        is ActivationInputValidator.PairingCodeResult.TooShort,
        is ActivationInputValidator.PairingCodeResult.Valid -> null
        is ActivationInputValidator.PairingCodeResult.TooLong -> R.string.provisioning_code_error_too_long
        ActivationInputValidator.PairingCodeResult.InvalidCharacters -> R.string.provisioning_code_error_invalid_chars
    }
}
