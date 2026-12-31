package com.drmohammed.antiporn.provisioning.ui

/**
 * Pure, Activity-independent validation for Wireless ADB pairing codes and manual ports.
 * Shared as the single source of truth across [ProvisioningWizardActivity] (normal & split-screen)
 * and [SilentActivationUpgradeActivity].
 *
 * Contract:
 * - Normalizes Arabic-Indic (`٠-٩`), Eastern Arabic/Persian (`۰-۹`), and ASCII (`0-9`) digits.
 * - Preserves leading zeros in 6-digit pairing codes.
 * - Enforces a strict port-only paste policy (`1..65535`): never merges IP digits, never strips
 *   letters embedded in digits, and never silently truncates longer pasted text into a different
 *   valid value.
 */
object ActivationInputValidator {

    const val PAIRING_CODE_LENGTH = 6
    const val MIN_PORT = 1
    const val MAX_PORT = 65535

    sealed class PairingCodeResult {
        data object Empty : PairingCodeResult()
        data class TooShort(val digitCount: Int) : PairingCodeResult()
        data class TooLong(val digitCount: Int) : PairingCodeResult()
        data object InvalidCharacters : PairingCodeResult()
        data class Valid(val normalizedCode: String) : PairingCodeResult()

        val validCodeOrNull: String?
            get() = (this as? Valid)?.normalizedCode
    }

    sealed class PortResult {
        data object Empty : PortResult()
        data object IpAddressNotAllowed : PortResult()
        data object InvalidFormat : PortResult()
        data object OutOfRange : PortResult()
        data class Valid(val port: Int) : PortResult()

        val validPortOrNull: Int?
            get() = (this as? Valid)?.port

        val isInvalid: Boolean
            get() = this !is Empty && this !is Valid
    }

    data class SessionInputValidation(
        val codeResult: PairingCodeResult,
        val manualPairingPortResult: PortResult,
        val manualConnectPortResult: PortResult,
        val effectivePairingPort: Int,
        val effectiveConnectPort: Int,
        val explicitManualConnectPort: Int,
        val isEffectivePairingPortManual: Boolean,
        val isEffectiveConnectPortManual: Boolean,
        val hasMatchingSessionPorts: Boolean
    ) {
        val isManualPairingPortInvalid: Boolean
            get() = manualPairingPortResult.isInvalid

        val isManualConnectPortInvalid: Boolean
            get() = manualConnectPortResult.isInvalid
    }

    /**
     * Converts Arabic-Indic (`٠-٩`) and Persian/Eastern Arabic (`۰-۹`) numerals to ASCII digits
     * while leaving all other characters untouched so invalid characters are never silently stripped.
     */
    fun normalizeDigits(raw: String): String {
        if (raw.isEmpty()) return raw
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                in '٠'..'٩' -> sb.append(('0'.code + (ch - '٠')).toChar())
                in '۰'..'۹' -> sb.append(('0'.code + (ch - '۰')).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Validates a 6-digit pairing code while preserving leading zeros and rejecting extra digits
     * or unexpected non-digit characters. Allows only harmless whitespace or hyphen grouping
     * (e.g. `012 345` or `012-345`).
     */
    fun validatePairingCode(raw: String?): PairingCodeResult {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return PairingCodeResult.Empty

        val normalized = normalizeDigits(trimmed)
        val digitsOnly = StringBuilder(normalized.length)
        for (ch in normalized) {
            when {
                ch in '0'..'9' -> digitsOnly.append(ch)
                ch == ' ' || ch == '-' -> Unit
                else -> return PairingCodeResult.InvalidCharacters
            }
        }
        val code = digitsOnly.toString()
        if (code.isEmpty()) return PairingCodeResult.InvalidCharacters
        return when {
            code.length < PAIRING_CODE_LENGTH -> PairingCodeResult.TooShort(code.length)
            code.length > PAIRING_CODE_LENGTH -> PairingCodeResult.TooLong(code.length)
            else -> PairingCodeResult.Valid(code)
        }
    }

    /**
     * Strictly validates a standalone TCP port (`1..65535`).
     * Rejects full `IP:port` strings with [PortResult.IpAddressNotAllowed], rejects mid-digit
     * letters or spaces with [PortResult.InvalidFormat], and rejects `0` or values `> 65535`
     * with [PortResult.OutOfRange].
     */
    fun validatePort(raw: String?): PortResult {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return PortResult.Empty

        val normalized = normalizeDigits(trimmed)
        if (normalized.contains(':') || normalized.contains('.')) {
            return PortResult.IpAddressNotAllowed
        }
        for (ch in normalized) {
            if (ch !in '0'..'9') {
                return PortResult.InvalidFormat
            }
        }
        // Prevent Long overflow on very long pasted numeric strings without silently truncating.
        val strippedLeadingZeros = normalized.trimStart('0')
        if (strippedLeadingZeros.isEmpty()) {
            return PortResult.OutOfRange
        }
        if (strippedLeadingZeros.length > 5) {
            return PortResult.OutOfRange
        }
        val parsed = strippedLeadingZeros.toIntOrNull() ?: return PortResult.OutOfRange
        return if (parsed in MIN_PORT..MAX_PORT) {
            PortResult.Valid(parsed)
        } else {
            PortResult.OutOfRange
        }
    }

    /**
     * Evaluates pairing code, manual port inputs, and discovered ports together for the current session:
     * - Collapsed manual fields are completely ignored (never block or submit stale hidden text).
     * - In connect-recovery mode, pairing code and pairing port (including errors) are ignored.
     * - When the user types invalid text into an active manual port field, we NEVER fall back to
     *   a background auto-discovered port for that channel.
     * - Compares effective pairing and connect ports within the same session when pairing (even if
     *   one came from mDNS and the other was entered manually) and rejects identical ports.
     */
    fun validateSessionInputs(
        rawPairingCode: String?,
        rawManualPairingPort: String?,
        rawManualConnectPort: String?,
        discoveredPairingPort: Int,
        discoveredConnectPort: Int,
        isManualPortsExpanded: Boolean,
        isConnectRecovery: Boolean
    ): SessionInputValidation {
        val livePairingPort = discoveredPairingPort.takeIf { it in MIN_PORT..MAX_PORT } ?: 0
        val liveConnectPort = discoveredConnectPort.takeIf { it in MIN_PORT..MAX_PORT } ?: 0

        val codeResult = if (isConnectRecovery) {
            PairingCodeResult.Empty
        } else {
            validatePairingCode(rawPairingCode)
        }

        val pairingFieldActive = !isConnectRecovery && isManualPortsExpanded
        val connectFieldActive = isConnectRecovery || isManualPortsExpanded

        val manualPairingResult = if (pairingFieldActive) {
            validatePort(rawManualPairingPort)
        } else {
            PortResult.Empty
        }
        val manualConnectResult = if (connectFieldActive) {
            validatePort(rawManualConnectPort)
        } else {
            PortResult.Empty
        }

        val effectivePairingPort = when {
            isConnectRecovery -> 0
            manualPairingResult is PortResult.Valid -> manualPairingResult.port
            manualPairingResult.isInvalid -> 0 // Never silently fall back to mDNS when user entered invalid text.
            else -> livePairingPort
        }

        val effectiveConnectPort = when {
            manualConnectResult is PortResult.Valid -> manualConnectResult.port
            manualConnectResult.isInvalid -> 0 // Never silently fall back to mDNS when user entered invalid text.
            else -> liveConnectPort
        }

        val explicitManualConnectPort = when {
            connectFieldActive && manualConnectResult is PortResult.Valid -> manualConnectResult.port
            else -> 0
        }

        val hasMatchingSessionPorts = !isConnectRecovery &&
            effectivePairingPort in MIN_PORT..MAX_PORT &&
            effectiveConnectPort in MIN_PORT..MAX_PORT &&
            effectivePairingPort == effectiveConnectPort

        return SessionInputValidation(
            codeResult = codeResult,
            manualPairingPortResult = manualPairingResult,
            manualConnectPortResult = manualConnectResult,
            effectivePairingPort = effectivePairingPort,
            effectiveConnectPort = effectiveConnectPort,
            explicitManualConnectPort = explicitManualConnectPort,
            isEffectivePairingPortManual = pairingFieldActive && manualPairingResult is PortResult.Valid,
            isEffectiveConnectPortManual = connectFieldActive && manualConnectResult is PortResult.Valid,
            hasMatchingSessionPorts = hasMatchingSessionPorts
        )
    }
}
