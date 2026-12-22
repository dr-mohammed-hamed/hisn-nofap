package com.drmohammed.antiporn.provisioning.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupStateRecoveryGuardTest {

    @Test
    fun repairIfStuck_lockedUser_defersWithoutClearingSentinel() {
        val context = FakeProvisioningContext()
        assertTrue(SetupStateRecoveryGuard.markPending(context))
        var writeCalls = 0

        val repaired = SetupStateRecoveryGuard.repairIfStuck(
            context = context,
            userSetupReader = { error("Must not read settings while locked") },
            deviceProvisionedReader = { error("Must not read settings while locked") },
            userSetupWriter = { _, _ -> writeCalls++; true },
            isUserUnlockedChecker = { false }
        )

        assertFalse(repaired)
        assertEquals(0, writeCalls)
        assertTrue(SetupStateRecoveryGuard.isPending(context))
    }

    @Test
    fun repairIfStuck_setupCompleteOneWithPendingSentinel_clearsSentinelWithoutWriting() {
        val context = FakeProvisioningContext()
        assertTrue(SetupStateRecoveryGuard.markPending(context))
        var writeCalls = 0

        val repaired = SetupStateRecoveryGuard.repairIfStuck(
            context = context,
            userSetupReader = { 1 },
            deviceProvisionedReader = { 1 },
            userSetupWriter = { _, _ -> writeCalls++; true },
            isUserUnlockedChecker = { true }
        )

        assertFalse(repaired)
        assertEquals(0, writeCalls)
        assertFalse(SetupStateRecoveryGuard.isPending(context))
    }

    @Test
    fun repairIfStuck_pendingAndSetupZero_repairsToOneAndClearsSentinelOnlyWhenConfirmed() {
        val context = FakeProvisioningContext()
        assertTrue(SetupStateRecoveryGuard.markPending(context))
        var currentSetup = 0

        val repaired = SetupStateRecoveryGuard.repairIfStuck(
            context = context,
            userSetupReader = { currentSetup },
            deviceProvisionedReader = { 0 },
            userSetupWriter = { _, value ->
                currentSetup = value
                true
            },
            isUserUnlockedChecker = { true }
        )

        assertTrue(repaired)
        assertEquals(1, currentSetup)
        assertFalse(SetupStateRecoveryGuard.isPending(context))
    }

    @Test
    fun repairIfStuck_notPendingSetupZeroProvisionedOne_repairsToOne() {
        val context = FakeProvisioningContext()
        assertFalse(SetupStateRecoveryGuard.isPending(context))
        var currentSetup = 0

        val repaired = SetupStateRecoveryGuard.repairIfStuck(
            context = context,
            userSetupReader = { currentSetup },
            deviceProvisionedReader = { 1 },
            userSetupWriter = { _, value ->
                currentSetup = value
                true
            },
            isUserUnlockedChecker = { true }
        )

        assertTrue(repaired)
        assertEquals(1, currentSetup)
        assertFalse(SetupStateRecoveryGuard.isPending(context))
    }

    @Test
    fun repairIfStuck_notPendingSetupZeroProvisionedZero_doesNotWrite() {
        val context = FakeProvisioningContext()
        var writeCalls = 0

        val repaired = SetupStateRecoveryGuard.repairIfStuck(
            context = context,
            userSetupReader = { 0 },
            deviceProvisionedReader = { 0 },
            userSetupWriter = { _, _ -> writeCalls++; true },
            isUserUnlockedChecker = { true }
        )

        assertFalse(repaired)
        assertEquals(0, writeCalls)
    }

    @Test
    fun repairIfStuck_failedWrite_keepsSentinelIntact() {
        val context = FakeProvisioningContext()
        assertTrue(SetupStateRecoveryGuard.markPending(context))

        val repaired = SetupStateRecoveryGuard.repairIfStuck(
            context = context,
            userSetupReader = { 0 },
            deviceProvisionedReader = { 1 },
            userSetupWriter = { _, _ -> false },
            isUserUnlockedChecker = { true }
        )

        assertFalse(repaired)
        assertTrue(SetupStateRecoveryGuard.isPending(context))
    }

    @Test
    fun repairIfStuck_writeReturnsTrueButReadbackStillZero_keepsSentinel() {
        val context = FakeProvisioningContext()
        assertTrue(SetupStateRecoveryGuard.markPending(context))

        val repaired = SetupStateRecoveryGuard.repairIfStuck(
            context = context,
            userSetupReader = { 0 },
            deviceProvisionedReader = { 1 },
            userSetupWriter = { _, _ -> true },
            isUserUnlockedChecker = { true }
        )

        assertFalse(repaired)
        assertTrue(SetupStateRecoveryGuard.isPending(context))
    }

    @Test
    fun repairIfStuck_writeReturnsTrueAndReadbackThrows_confirmsFallbackAndClearsSentinel() {
        val context = FakeProvisioningContext()
        assertTrue(SetupStateRecoveryGuard.markPending(context))
        var reads = 0

        val repaired = SetupStateRecoveryGuard.repairIfStuck(
            context = context,
            userSetupReader = {
                reads++
                if (reads == 1) 0 else error("Simulated readback failure")
            },
            deviceProvisionedReader = { 1 },
            userSetupWriter = { _, _ -> true },
            isUserUnlockedChecker = { true }
        )

        assertTrue(repaired)
        assertFalse(SetupStateRecoveryGuard.isPending(context))
    }

    @Test
    fun repairOnLockedBootIfPending_whenPendingAndStuckZero_repairsAndRetainsSentinelUntilUnlock() {
        val context = FakeProvisioningContext()
        assertTrue(SetupStateRecoveryGuard.markPending(context))
        var currentSetup = 0
        var writeCalls = 0

        val repaired = SetupStateRecoveryGuard.repairOnLockedBootIfPending(
            context = context,
            userSetupReader = { currentSetup },
            userSetupWriter = { _, value ->
                writeCalls++
                currentSetup = value
                true
            },
            isPendingDirectBootChecker = { true }
        )

        assertTrue(repaired)
        assertEquals(1, currentSetup)
        assertEquals(1, writeCalls)
        assertTrue("Sentinel must remain pending while user is locked", SetupStateRecoveryGuard.isPending(context))

        // Once unlocked, repairIfStuck confirms user_setup_complete == 1 and clears the sentinel
        val repairedAfterUnlock = SetupStateRecoveryGuard.repairIfStuck(
            context = context,
            userSetupReader = { currentSetup },
            deviceProvisionedReader = { 1 },
            userSetupWriter = { _, _ -> error("Should not need to write again when already 1") },
            isUserUnlockedChecker = { true }
        )
        assertFalse(repairedAfterUnlock)
        assertFalse(SetupStateRecoveryGuard.isPending(context))
    }

    @Test
    fun repairOnLockedBootIfPending_whenNotPending_doesNotTouchSettings() {
        val context = FakeProvisioningContext()
        var writeCalls = 0

        val repaired = SetupStateRecoveryGuard.repairOnLockedBootIfPending(
            context = context,
            userSetupReader = { error("Must not read when DE sentinel is not pending") },
            userSetupWriter = { _, _ -> writeCalls++; true },
            isPendingDirectBootChecker = { false }
        )

        assertFalse(repaired)
        assertEquals(0, writeCalls)
    }

    @Test
    fun repairOnLockedBootIfPending_whenAlreadyOne_doesNotWriteAndRetainsSentinel() {
        val context = FakeProvisioningContext()
        assertTrue(SetupStateRecoveryGuard.markPending(context))
        var writeCalls = 0

        val repaired = SetupStateRecoveryGuard.repairOnLockedBootIfPending(
            context = context,
            userSetupReader = { 1 },
            userSetupWriter = { _, _ -> writeCalls++; true },
            isPendingDirectBootChecker = { true }
        )

        assertFalse(repaired)
        assertEquals(0, writeCalls)
        assertTrue(SetupStateRecoveryGuard.isPending(context))
    }

    @Test
    fun isolatedBootRecoveryProcessName_matchesOnlyBootRecoverySuffix() {
        assertTrue(com.drmohammed.antiporn.AntiPornApplication.isIsolatedBootRecoveryProcessName("com.drmohammed.antiporn:boot_recovery"))
        assertTrue(com.drmohammed.antiporn.AntiPornApplication.isIsolatedStartupProcessName("com.drmohammed.antiporn:boot_recovery"))
        assertTrue(com.drmohammed.antiporn.AntiPornApplication.isIsolatedStartupProcessName("com.drmohammed.antiporn:ai_probe"))
        assertTrue(com.drmohammed.antiporn.AntiPornApplication.isIsolatedCrashReporterProcessName("com.drmohammed.antiporn:crash_reporter"))
        assertTrue(com.drmohammed.antiporn.AntiPornApplication.isIsolatedStartupProcessName("com.drmohammed.antiporn:crash_reporter"))
        assertFalse(com.drmohammed.antiporn.AntiPornApplication.isIsolatedBootRecoveryProcessName("com.drmohammed.antiporn"))
        assertFalse(com.drmohammed.antiporn.AntiPornApplication.isIsolatedCrashReporterProcessName("com.drmohammed.antiporn"))
        assertFalse(com.drmohammed.antiporn.AntiPornApplication.isIsolatedStartupProcessName("com.drmohammed.antiporn"))
        assertFalse(com.drmohammed.antiporn.AntiPornApplication.isIsolatedBootRecoveryProcessName("com.drmohammed.antiporn:boot_recovery_other"))
        assertFalse(com.drmohammed.antiporn.AntiPornApplication.isIsolatedCrashReporterProcessName("com.drmohammed.antiporn:crash_reporter_other"))
        assertFalse(com.drmohammed.antiporn.AntiPornApplication.isIsolatedBootRecoveryProcessName(null))
        assertFalse(com.drmohammed.antiporn.AntiPornApplication.isIsolatedBootRecoveryProcessName("   "))
    }
}
