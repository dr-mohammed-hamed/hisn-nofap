package com.drmohammed.antiporn.provisioning.ui

import android.content.Context
import androidx.core.widget.doAfterTextChanged
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * Synchronizes pairing code and manual port inputs between the standard
 * and split-screen layouts of [ProvisioningWizardActivity].
 */
internal class ProvisioningWizardInputSyncHelper(
    private val etPairingCode: TextInputEditText,
    private val etSplitPairingCode: TextInputEditText,
    private val etManualPairingPort: TextInputEditText,
    private val etSplitManualPairingPort: TextInputEditText,
    private val etManualConnectPort: TextInputEditText,
    private val etSplitManualConnectPort: TextInputEditText,
    private val tilManualPairingPort: TextInputLayout,
    private val tilSplitManualPairingPort: TextInputLayout,
    private val tilManualConnectPort: TextInputLayout,
    private val tilSplitManualConnectPort: TextInputLayout
) {
    private var isSyncingInputs = false

    fun bind(
        context: Context,
        onCodeChanged: () -> Unit,
        onManualPortsChanged: (pairingPort: Int?, connectPort: Int?) -> Unit,
        onManualPortErrorsChanged: (pairingInvalid: Boolean, connectInvalid: Boolean) -> Unit = { _, _ -> }
    ) {
        bindMirroredInput(etPairingCode, etSplitPairingCode, onCodeChanged)
        bindMirroredInput(etManualPairingPort, etSplitManualPairingPort) {
            emitManualPorts(context, onManualPortsChanged, onManualPortErrorsChanged)
        }
        bindMirroredInput(etManualConnectPort, etSplitManualConnectPort) {
            emitManualPorts(context, onManualPortsChanged, onManualPortErrorsChanged)
        }
    }

    fun restoreManualPortFieldsIfNeeded(state: ProvisioningWizardUiState) {
        isSyncingInputs = true
        try {
            state.manualPairingPort?.toString()?.let { expected ->
                if (!etManualPairingPort.isFocused && !etSplitManualPairingPort.isFocused) {
                    syncInputText(etManualPairingPort, expected)
                    syncInputText(etSplitManualPairingPort, expected)
                }
            }
            state.manualConnectPort?.toString()?.let { expected ->
                if (!etManualConnectPort.isFocused && !etSplitManualConnectPort.isFocused) {
                    syncInputText(etManualConnectPort, expected)
                    syncInputText(etSplitManualConnectPort, expected)
                }
            }
        } finally {
            isSyncingInputs = false
        }
    }

    fun syncForMultiWindowMode(isInMultiWindow: Boolean) {
        isSyncingInputs = true
        try {
            if (isInMultiWindow) {
                syncInputText(etSplitPairingCode, etPairingCode.text?.toString().orEmpty())
                syncInputText(etSplitManualPairingPort, etManualPairingPort.text?.toString().orEmpty())
                syncInputText(etSplitManualConnectPort, etManualConnectPort.text?.toString().orEmpty())
            } else {
                syncInputText(etPairingCode, etSplitPairingCode.text?.toString().orEmpty())
                syncInputText(etManualPairingPort, etSplitManualPairingPort.text?.toString().orEmpty())
                syncInputText(etManualConnectPort, etSplitManualConnectPort.text?.toString().orEmpty())
            }
        } finally {
            isSyncingInputs = false
        }
    }

    private fun bindMirroredInput(
        primary: TextInputEditText,
        mirror: TextInputEditText,
        onChanged: () -> Unit
    ) {
        primary.doAfterTextChanged {
            if (isSyncingInputs) return@doAfterTextChanged
            isSyncingInputs = true
            try {
                syncInputText(mirror, it?.toString().orEmpty())
            } finally {
                isSyncingInputs = false
            }
            onChanged()
        }
        mirror.doAfterTextChanged {
            if (isSyncingInputs) return@doAfterTextChanged
            isSyncingInputs = true
            try {
                syncInputText(primary, it?.toString().orEmpty())
            } finally {
                isSyncingInputs = false
            }
            onChanged()
        }
    }

    private fun emitManualPorts(
        context: Context,
        onManualPortsChanged: (pairingPort: Int?, connectPort: Int?) -> Unit,
        onManualPortErrorsChanged: (pairingInvalid: Boolean, connectInvalid: Boolean) -> Unit
    ) {
        val rawPairing = PairingCodeReceiver.sanitizePairingCode(etManualPairingPort.text?.toString())
        val inputConnect = etManualConnectPort.text?.toString().orEmpty()
        val rawConnect = inputConnect.map { ch ->
            Character.digit(ch, 10).let { if (it >= 0) ('0'.code + it).toChar() else ch }
        }.joinToString("")
        val pairingPort = rawPairing.toIntOrNull()
        val connectPort = rawConnect.takeIf { it.length in 1..5 && it.all { ch -> ch in '0'..'9' } }?.toIntOrNull()

        val pairingInvalid = rawPairing.isNotEmpty() && pairingPort !in 1..65535
        val connectInvalid = rawConnect.isNotEmpty() && (connectPort == null || connectPort !in 1..65535)
        val samePorts = pairingPort != null &&
            connectPort != null &&
            pairingPort in 1..65535 &&
            pairingPort == connectPort

        val pairingErr = if (pairingInvalid) {
            context.getString(R.string.provisioning_manual_port_invalid_range)
        } else null
        val connectErr = when {
            connectInvalid -> context.getString(R.string.provisioning_manual_port_invalid_range)
            samePorts -> context.getString(R.string.provisioning_manual_ports_same_warning)
            else -> null
        }
        tilManualPairingPort.error = pairingErr
        tilSplitManualPairingPort.error = pairingErr
        tilManualConnectPort.error = connectErr
        tilSplitManualConnectPort.error = connectErr

        onManualPortErrorsChanged(pairingInvalid, connectInvalid)
        onManualPortsChanged(pairingPort, connectPort)
    }

    private fun syncInputText(target: TextInputEditText, value: String) {
        if (target.text?.toString() != value) {
            target.setText(value)
            target.setSelection(value.length)
        }
    }
}
