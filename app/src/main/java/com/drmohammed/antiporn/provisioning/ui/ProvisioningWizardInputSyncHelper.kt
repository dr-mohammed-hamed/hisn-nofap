package com.drmohammed.antiporn.provisioning.ui

import android.content.Context
import android.text.InputType
import android.text.TextWatcher
import androidx.core.widget.doAfterTextChanged
import com.drmohammed.antiporn.R
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * Synchronizes pairing code and manual port inputs between the standard
 * and split-screen layouts of [ProvisioningWizardActivity], using
 * [ActivationInputValidator] as the single strict validation engine.
 */
internal class ProvisioningWizardInputSyncHelper(
    private val etPairingCode: TextInputEditText,
    private val etSplitPairingCode: TextInputEditText,
    private val etManualPairingPort: TextInputEditText,
    private val etSplitManualPairingPort: TextInputEditText,
    private val etManualConnectPort: TextInputEditText,
    private val etSplitManualConnectPort: TextInputEditText,
    private val tilPairingCode: TextInputLayout,
    private val tilSplitPairingCode: TextInputLayout,
    private val tilManualPairingPort: TextInputLayout,
    private val tilSplitManualPairingPort: TextInputLayout,
    private val tilManualConnectPort: TextInputLayout,
    private val tilSplitManualConnectPort: TextInputLayout
) {
    private var isSyncingInputs = false
    private val attachedWatchers = mutableListOf<Pair<TextInputEditText, TextWatcher>>()

    fun bind(
        context: Context,
        onCodeChanged: () -> Unit,
        onManualPortsChanged: (pairingPort: Int?, connectPort: Int?) -> Unit,
        onManualPortErrorsChanged: (pairingInvalid: Boolean, connectInvalid: Boolean) -> Unit = { _, _ -> }
    ) {
        detachWatchers()
        listOf(
            etPairingCode,
            etSplitPairingCode,
            etManualPairingPort,
            etSplitManualPairingPort,
            etManualConnectPort,
            etSplitManualConnectPort
        ).forEach { field ->
            // Show numeric keypad without installing a character-stripping DigitsKeyListener
            // so pasted IP:port or long strings reach ActivationInputValidator intact.
            field.setRawInputType(InputType.TYPE_CLASS_NUMBER)
        }
        bindMirroredInput(etPairingCode, etSplitPairingCode, onCodeChanged)
        bindMirroredInput(etManualPairingPort, etSplitManualPairingPort) {
            emitManualPorts(context, onManualPortsChanged, onManualPortErrorsChanged)
        }
        bindMirroredInput(etManualConnectPort, etSplitManualConnectPort) {
            emitManualPorts(context, onManualPortsChanged, onManualPortErrorsChanged)
        }
    }

    fun rawPairingCode(isSplit: Boolean): String =
        (if (isSplit) etSplitPairingCode else etPairingCode).text?.toString().orEmpty()

    fun rawManualPairingPort(isSplit: Boolean): String =
        (if (isSplit) etSplitManualPairingPort else etManualPairingPort).text?.toString().orEmpty()

    fun rawManualConnectPort(isSplit: Boolean): String =
        (if (isSplit) etSplitManualConnectPort else etManualConnectPort).text?.toString().orEmpty()

    fun renderValidationErrors(
        context: Context,
        validation: ActivationInputValidator.SessionInputValidation,
        isConnectRecovery: Boolean
    ) {
        val codeErr = if (isConnectRecovery) {
            null
        } else {
            ActivationActionUiStrings.pairingCodeFieldError(validation.codeResult)
                ?.let { context.getString(it) }
        }
        val pairingErr = if (isConnectRecovery) {
            null
        } else {
            ActivationActionUiStrings.portFieldError(validation.manualPairingPortResult)
                ?.let { context.getString(it) }
        }
        val connectErr = when {
            validation.isManualConnectPortInvalid ->
                ActivationActionUiStrings.portFieldError(validation.manualConnectPortResult)
                    ?.let { context.getString(it) }
            validation.hasMatchingSessionPorts ->
                context.getString(R.string.provisioning_manual_ports_same_warning)
            else -> null
        }

        if (tilPairingCode.error?.toString() != codeErr) tilPairingCode.error = codeErr
        if (tilSplitPairingCode.error?.toString() != codeErr) tilSplitPairingCode.error = codeErr
        if (tilManualPairingPort.error?.toString() != pairingErr) tilManualPairingPort.error = pairingErr
        if (tilSplitManualPairingPort.error?.toString() != pairingErr) tilSplitManualPairingPort.error = pairingErr
        if (tilManualConnectPort.error?.toString() != connectErr) tilManualConnectPort.error = connectErr
        if (tilSplitManualConnectPort.error?.toString() != connectErr) tilSplitManualConnectPort.error = connectErr
    }

    fun restoreManualPortFieldsIfNeeded(state: ProvisioningWizardUiState) {
        isSyncingInputs = true
        try {
            if (!state.isManualPairingPortInputInvalid) {
                state.manualPairingPort?.toString()?.let { expected ->
                    if (!etManualPairingPort.isFocused && !etSplitManualPairingPort.isFocused &&
                        etManualPairingPort.text.isNullOrEmpty() && etSplitManualPairingPort.text.isNullOrEmpty()
                    ) {
                        syncInputText(etManualPairingPort, expected)
                        syncInputText(etSplitManualPairingPort, expected)
                    }
                }
            }
            if (!state.isManualConnectPortInputInvalid) {
                state.manualConnectPort?.toString()?.let { expected ->
                    if (!etManualConnectPort.isFocused && !etSplitManualConnectPort.isFocused &&
                        etManualConnectPort.text.isNullOrEmpty() && etSplitManualConnectPort.text.isNullOrEmpty()
                    ) {
                        syncInputText(etManualConnectPort, expected)
                        syncInputText(etSplitManualConnectPort, expected)
                    }
                }
            }
        } finally {
            isSyncingInputs = false
        }
    }

    fun clearPairingCodeSilently() {
        isSyncingInputs = true
        try {
            if (!etPairingCode.text.isNullOrEmpty()) etPairingCode.setText("")
            if (!etSplitPairingCode.text.isNullOrEmpty()) etSplitPairingCode.setText("")
        } finally {
            isSyncingInputs = false
        }
    }

    fun clearConnectPortSilentlyIfUnfocused() {
        if (etManualConnectPort.isFocused || etSplitManualConnectPort.isFocused) return
        isSyncingInputs = true
        try {
            if (!etManualConnectPort.text.isNullOrEmpty()) etManualConnectPort.setText("")
            if (!etSplitManualConnectPort.text.isNullOrEmpty()) etSplitManualConnectPort.setText("")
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

    private fun detachWatchers() {
        attachedWatchers.forEach { (field, watcher) -> field.removeTextChangedListener(watcher) }
        attachedWatchers.clear()
    }

    private fun bindMirroredInput(
        primary: TextInputEditText,
        mirror: TextInputEditText,
        onChanged: () -> Unit
    ) {
        val primaryWatcher = primary.doAfterTextChanged {
            if (isSyncingInputs) return@doAfterTextChanged
            isSyncingInputs = true
            try {
                syncInputText(mirror, it?.toString().orEmpty())
            } finally {
                isSyncingInputs = false
            }
            onChanged()
        }
        val mirrorWatcher = mirror.doAfterTextChanged {
            if (isSyncingInputs) return@doAfterTextChanged
            isSyncingInputs = true
            try {
                syncInputText(primary, it?.toString().orEmpty())
            } finally {
                isSyncingInputs = false
            }
            onChanged()
        }
        attachedWatchers.add(primary to primaryWatcher)
        attachedWatchers.add(mirror to mirrorWatcher)
    }

    private fun emitManualPorts(
        context: Context,
        onManualPortsChanged: (pairingPort: Int?, connectPort: Int?) -> Unit,
        onManualPortErrorsChanged: (pairingInvalid: Boolean, connectInvalid: Boolean) -> Unit
    ) {
        val pairingResult = ActivationInputValidator.validatePort(etManualPairingPort.text?.toString())
        val connectResult = ActivationInputValidator.validatePort(etManualConnectPort.text?.toString())

        val pairingPort = pairingResult.validPortOrNull
        val connectPort = connectResult.validPortOrNull
        val pairingInvalid = pairingResult.isInvalid
        val connectInvalid = connectResult.isInvalid
        val samePorts = pairingPort != null && connectPort != null && pairingPort == connectPort

        val pairingErr = ActivationActionUiStrings.portFieldError(pairingResult)
            ?.let { context.getString(it) }
        val connectErr = when {
            connectInvalid -> ActivationActionUiStrings.portFieldError(connectResult)
                ?.let { context.getString(it) }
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
            val prevSelection = target.selectionStart.coerceIn(0, value.length)
            target.setText(value)
            target.setSelection(if (target.isFocused) prevSelection else value.length)
        }
    }
}
