package com.drmohammed.antiporn.provisioning.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 6 regression tests for [ActivationInputValidator] covering U03 and U04.
 */
class ActivationInputValidatorTest {

    @Test
    fun u04_validatePairingCode_normalizesArabicPersianLatinAndPreservesLeadingZeros() {
        assertEquals(
            ActivationInputValidator.PairingCodeResult.Valid("001234"),
            ActivationInputValidator.validatePairingCode("001234")
        )
        assertEquals(
            ActivationInputValidator.PairingCodeResult.Valid("001234"),
            ActivationInputValidator.validatePairingCode("٠٠١٢٣٤")
        )
        assertEquals(
            ActivationInputValidator.PairingCodeResult.Valid("012345"),
            ActivationInputValidator.validatePairingCode("۰۱۲۳۴۵")
        )
        assertEquals(
            ActivationInputValidator.PairingCodeResult.Valid("012345"),
            ActivationInputValidator.validatePairingCode(" 012-345 ")
        )
        assertEquals(
            ActivationInputValidator.PairingCodeResult.Valid("012345"),
            ActivationInputValidator.validatePairingCode("012 345")
        )
    }

    @Test
    fun u04_validatePairingCode_rejectsShortLongAndNonDigitWithoutSilentTruncation() {
        assertEquals(
            ActivationInputValidator.PairingCodeResult.Empty,
            ActivationInputValidator.validatePairingCode("   ")
        )
        assertEquals(
            ActivationInputValidator.PairingCodeResult.TooShort(5),
            ActivationInputValidator.validatePairingCode("12345")
        )
        assertEquals(
            ActivationInputValidator.PairingCodeResult.TooLong(7),
            ActivationInputValidator.validatePairingCode("1234567")
        )
        assertEquals(
            ActivationInputValidator.PairingCodeResult.InvalidCharacters,
            ActivationInputValidator.validatePairingCode("12a456")
        )
        assertEquals(
            ActivationInputValidator.PairingCodeResult.InvalidCharacters,
            ActivationInputValidator.validatePairingCode("192.168.1.5:41234")
        )
    }

    @Test
    fun u04_validatePort_enforcesStrictPortOnlyPolicyAndBoundaries() {
        assertEquals(ActivationInputValidator.PortResult.Empty, ActivationInputValidator.validatePort("  "))
        assertEquals(ActivationInputValidator.PortResult.Valid(1), ActivationInputValidator.validatePort("1"))
        assertEquals(ActivationInputValidator.PortResult.Valid(65535), ActivationInputValidator.validatePort("65535"))
        assertEquals(ActivationInputValidator.PortResult.Valid(37123), ActivationInputValidator.validatePort("٣٧١٢٣"))
        assertEquals(ActivationInputValidator.PortResult.Valid(41234), ActivationInputValidator.validatePort("۴۱۲۳۴"))

        assertEquals(ActivationInputValidator.PortResult.OutOfRange, ActivationInputValidator.validatePort("0"))
        assertEquals(ActivationInputValidator.PortResult.OutOfRange, ActivationInputValidator.validatePort("0000"))
        assertEquals(ActivationInputValidator.PortResult.OutOfRange, ActivationInputValidator.validatePort("65536"))
        assertEquals(
            "Long pasted number must never silently truncate into a valid 5-digit port",
            ActivationInputValidator.PortResult.OutOfRange,
            ActivationInputValidator.validatePort("412345")
        )
        assertEquals(
            ActivationInputValidator.PortResult.IpAddressNotAllowed,
            ActivationInputValidator.validatePort("192.168.1.10:41234")
        )
        assertEquals(
            ActivationInputValidator.PortResult.IpAddressNotAllowed,
            ActivationInputValidator.validatePort("[::1]:41234")
        )
        assertEquals(
            ActivationInputValidator.PortResult.InvalidFormat,
            ActivationInputValidator.validatePort("41a23")
        )
        assertEquals(
            ActivationInputValidator.PortResult.InvalidFormat,
            ActivationInputValidator.validatePort("41 234")
        )
    }

    @Test
    fun u03_validateSessionInputs_detectsSameSessionPortConflictsAcrossManualAndDiscovered() {
        // Both manual equal
        val bothManual = ActivationInputValidator.validateSessionInputs(
            rawPairingCode = "123456",
            rawManualPairingPort = "41234",
            rawManualConnectPort = "41234",
            discoveredPairingPort = 0,
            discoveredConnectPort = 0,
            isManualPortsExpanded = true,
            isConnectRecovery = false
        )
        assertTrue(bothManual.hasMatchingSessionPorts)

        // Manual connect matches discovered pairing port in same session
        val mixedConflict = ActivationInputValidator.validateSessionInputs(
            rawPairingCode = "123456",
            rawManualPairingPort = "",
            rawManualConnectPort = "37123",
            discoveredPairingPort = 37123,
            discoveredConnectPort = 0,
            isManualPortsExpanded = true,
            isConnectRecovery = false
        )
        assertTrue(mixedConflict.hasMatchingSessionPorts)

        // Collapsed manual fields are completely ignored
        val collapsed = ActivationInputValidator.validateSessionInputs(
            rawPairingCode = "123456",
            rawManualPairingPort = "192.168.1.1:37123",
            rawManualConnectPort = "37123",
            discoveredPairingPort = 37123,
            discoveredConnectPort = 41234,
            isManualPortsExpanded = false,
            isConnectRecovery = false
        )
        assertFalse(collapsed.isManualPairingPortInvalid)
        assertFalse(collapsed.isManualConnectPortInvalid)
        assertFalse(collapsed.hasMatchingSessionPorts)
        assertEquals(37123, collapsed.effectivePairingPort)
        assertEquals(41234, collapsed.effectiveConnectPort)
        assertEquals(0, collapsed.explicitManualConnectPort)

        // Connect recovery ignores hidden pairing code and pairing port errors completely
        val recovery = ActivationInputValidator.validateSessionInputs(
            rawPairingCode = "bad",
            rawManualPairingPort = "41234",
            rawManualConnectPort = "41234",
            discoveredPairingPort = 41234,
            discoveredConnectPort = 0,
            isManualPortsExpanded = true,
            isConnectRecovery = true
        )
        assertFalse(recovery.isManualPairingPortInvalid)
        assertFalse(recovery.hasMatchingSessionPorts)
        assertEquals(0, recovery.effectivePairingPort)
        assertEquals(41234, recovery.effectiveConnectPort)
        assertEquals(41234, recovery.explicitManualConnectPort)
    }

    @Test
    fun u05_invalidExpandedManualInput_neverFallsBackSilentlyToDiscoveredPort() {
        val invalidManual = ActivationInputValidator.validateSessionInputs(
            rawPairingCode = "123456",
            rawManualPairingPort = "192.168.1.2:37123",
            rawManualConnectPort = "41a23",
            discoveredPairingPort = 37123,
            discoveredConnectPort = 41234,
            isManualPortsExpanded = true,
            isConnectRecovery = false
        )
        assertTrue(invalidManual.isManualPairingPortInvalid)
        assertTrue(invalidManual.isManualConnectPortInvalid)
        assertEquals(0, invalidManual.effectivePairingPort)
        assertEquals(0, invalidManual.effectiveConnectPort)
        assertEquals(0, invalidManual.explicitManualConnectPort)
    }
}
