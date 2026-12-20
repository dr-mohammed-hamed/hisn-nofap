package com.drmohammed.antiporn.provisioning.engine

import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DeviceOwnerPromoterTimeoutRecoveryTest {

    private lateinit var context: FakeProvisioningContext

    @Before
    fun setUp() {
        context = FakeProvisioningContext()
    }

    @After
    fun tearDown() {
        BlackBoxRecorder.awaitPendingWritesBlocking()
    }

    private suspend fun createTimeoutException(): TimeoutCancellationException {
        return try {
            withTimeout(1L) {
                kotlinx.coroutines.delay(5_000L)
            }
            error("Expected TimeoutCancellationException")
        } catch (te: TimeoutCancellationException) {
            te
        }
    }

    @Test
    fun resolveTimeoutRecoveryOutcome_confirmedDoWithCleanLedger_returnsSuccessAndRepairs() = runBlocking {
        val te = createTimeoutException()
        var repaired = false
        var finalized = false

        val result = DeviceOwnerPromoter.resolveTimeoutRecoveryOutcome(
            appContext = context,
            te = te,
            totalDurationMs = 66_000L,
            timeoutMs = 65_000L,
            allowDoTimeoutSuccessRecovery = true,
            setupStateRepair = { repaired = true },
            isDeviceOwnerChecker = { true },
            pendingLedgerProvider = { null },
            finalizeLocalActivation = { finalized = true }
        )

        assertTrue("Expected Success when Device Owner is active and freeze ledger is clean", result is PromotionResult.Success)
        assertTrue("Expected setup state repair to run after timeout", repaired)
        assertTrue("Expected local finalization to run on confirmed DO recovery", finalized)
    }

    @Test
    fun resolveTimeoutRecoveryOutcome_confirmedDoWithPendingLedger_returnsFailure() = runBlocking {
        val te = createTimeoutException()
        var repaired = false
        var finalized = false
        val pendingLedger = FreezeRecoveryLedger(
            userId = 0,
            packages = listOf("com.whatsapp"),
            recordedAtMs = 1_000L
        )

        val result = DeviceOwnerPromoter.resolveTimeoutRecoveryOutcome(
            appContext = context,
            te = te,
            totalDurationMs = 66_000L,
            timeoutMs = 65_000L,
            allowDoTimeoutSuccessRecovery = true,
            setupStateRepair = { repaired = true },
            isDeviceOwnerChecker = { true },
            pendingLedgerProvider = { pendingLedger },
            finalizeLocalActivation = { finalized = true }
        )

        assertTrue("Expected Failure when freeze ledger is still pending", result is PromotionResult.Failure)
        result as PromotionResult.Failure
        assertEquals(te, result.cause)
        assertTrue("Expected setup state repair to run after timeout", repaired)
        assertFalse("Must NOT finalize as success while packages remain stranded", finalized)
    }

    @Test
    fun resolveTimeoutRecoveryOutcome_deviceOwnerFalse_returnsFailureAndRepairs() = runBlocking {
        val te = createTimeoutException()
        var repaired = false
        var finalized = false

        val result = DeviceOwnerPromoter.resolveTimeoutRecoveryOutcome(
            appContext = context,
            te = te,
            totalDurationMs = 66_000L,
            timeoutMs = 65_000L,
            allowDoTimeoutSuccessRecovery = true,
            setupStateRepair = { repaired = true },
            isDeviceOwnerChecker = { false },
            pendingLedgerProvider = { null },
            finalizeLocalActivation = { finalized = true }
        )

        assertTrue("Expected Failure when Device Owner is not active", result is PromotionResult.Failure)
        result as PromotionResult.Failure
        assertEquals(te, result.cause)
        assertTrue("Expected setup state repair to run after timeout", repaired)
        assertFalse("Must NOT finalize when Device Owner is false", finalized)
    }

    @Test
    fun resolveTimeoutRecoveryOutcome_recoveryDisabledForSilentUpgrade_returnsFailureEvenIfDoActive() = runBlocking {
        val te = createTimeoutException()
        var repaired = false
        var finalized = false

        val result = DeviceOwnerPromoter.resolveTimeoutRecoveryOutcome(
            appContext = context,
            te = te,
            totalDurationMs = 66_000L,
            timeoutMs = 65_000L,
            allowDoTimeoutSuccessRecovery = false,
            setupStateRepair = { repaired = true },
            isDeviceOwnerChecker = { true },
            pendingLedgerProvider = { null },
            finalizeLocalActivation = { finalized = true }
        )

        assertTrue("Expected Failure when DO timeout recovery is disabled", result is PromotionResult.Failure)
        assertTrue("Expected setup state repair to run after timeout", repaired)
        assertFalse("Must NOT finalize when recovery is disabled", finalized)
    }

    @Test
    fun resolveTimeoutRecoveryOutcome_ledgerReadError_failsClosed() = runBlocking {
        val te = createTimeoutException()
        var repaired = false
        var finalized = false

        val result = DeviceOwnerPromoter.resolveTimeoutRecoveryOutcome(
            appContext = context,
            te = te,
            totalDurationMs = 66_000L,
            timeoutMs = 65_000L,
            allowDoTimeoutSuccessRecovery = true,
            setupStateRepair = { repaired = true },
            isDeviceOwnerChecker = { true },
            pendingLedgerProvider = { throw IllegalStateException("Corrupt freeze recovery JSON") },
            finalizeLocalActivation = { finalized = true }
        )

        assertTrue("Must fail closed when ledger read throws", result is PromotionResult.Failure)
        assertTrue("Expected setup state repair to run after timeout", repaired)
        assertFalse("Must NOT finalize when ledger cannot be verified", finalized)
    }
}
