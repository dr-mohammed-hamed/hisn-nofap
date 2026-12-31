package com.drmohammed.antiporn.provisioning.engine

import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.AdbException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.SocketTimeoutException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun classifyConnectFailure_distinguishesNotPairedFromTransientSocketErrors() {
        val notPaired = DeviceOwnerPromoter.classifyConnectFailure(
            appContext = context,
            lastException = AdbException.NotPaired("revoked", null),
            usedLoopbackFallbackOnly = true,
            preserveRecoveryOnTransientError = true
        )
        assertEquals(PromotionFailureReason.NOT_PAIRED, notPaired?.reason)

        val staleSocket = DeviceOwnerPromoter.classifyConnectFailure(
            appContext = context,
            lastException = SocketTimeoutException("timed out"),
            usedLoopbackFallbackOnly = false,
            preserveRecoveryOnTransientError = true
        )
        assertEquals(PromotionFailureReason.CONNECT_PORT_TIMEOUT, staleSocket?.reason)

        val adbIo = DeviceOwnerPromoter.classifyConnectFailure(
            appContext = context,
            lastException = AdbException.Io("reset", null),
            usedLoopbackFallbackOnly = false,
            preserveRecoveryOnTransientError = true
        )
        assertEquals(PromotionFailureReason.CONNECT_PORT_TIMEOUT, adbIo?.reason)
    }

    @Test
    fun nextPostPairingNotPairedDelayMs_appliesBoundedBackoffOnlyWhenJustPaired() {
        assertNull(
            AdbConnectSessionController.nextPostPairingNotPairedDelayMs(
                justPairedInCurrentRun = false,
                isFallbackPort = false,
                retryIndex = 0,
                remainingBudgetMs = 30_000L,
                reserveBudgetMs = 5_000L
            )
        )
        assertNull(
            AdbConnectSessionController.nextPostPairingNotPairedDelayMs(
                justPairedInCurrentRun = true,
                isFallbackPort = true,
                retryIndex = 0,
                remainingBudgetMs = 30_000L,
                reserveBudgetMs = 5_000L
            )
        )
        val expectedDelays = listOf(800L, 1_200L, 1_800L, 2_500L)
        expectedDelays.forEachIndexed { index, expected ->
            assertEquals(
                expected,
                AdbConnectSessionController.nextPostPairingNotPairedDelayMs(
                    justPairedInCurrentRun = true,
                    isFallbackPort = false,
                    retryIndex = index,
                    remainingBudgetMs = 30_000L,
                    reserveBudgetMs = 5_000L
                )
            )
        }
        assertNull(
            AdbConnectSessionController.nextPostPairingNotPairedDelayMs(
                justPairedInCurrentRun = true,
                isFallbackPort = false,
                retryIndex = 4,
                remainingBudgetMs = 30_000L,
                reserveBudgetMs = 5_000L
            )
        )
        assertNull(
            AdbConnectSessionController.nextPostPairingNotPairedDelayMs(
                justPairedInCurrentRun = true,
                isFallbackPort = false,
                retryIndex = 0,
                remainingBudgetMs = 5_800L,
                reserveBudgetMs = 5_000L
            )
        )
        assertNull(
            AdbConnectSessionController.nextPostPairingNotPairedDelayMs(
                justPairedInCurrentRun = true,
                isFallbackPort = false,
                retryIndex = -1,
                remainingBudgetMs = 30_000L,
                reserveBudgetMs = 5_000L
            )
        )
        assertNull(
            AdbConnectSessionController.nextPostPairingNotPairedDelayMs(
                justPairedInCurrentRun = true,
                isFallbackPort = false,
                retryIndex = 0,
                remainingBudgetMs = Long.MIN_VALUE,
                reserveBudgetMs = 5_000L
            )
        )
        assertEquals(
            800L,
            AdbConnectSessionController.nextPostPairingNotPairedDelayMs(
                justPairedInCurrentRun = true,
                isFallbackPort = false,
                retryIndex = 0,
                remainingBudgetMs = Long.MAX_VALUE,
                reserveBudgetMs = 5_000L
            )
        )
        assertEquals(
            800L,
            AdbConnectSessionController.nextPostPairingNotPairedDelayMs(
                justPairedInCurrentRun = true,
                isFallbackPort = false,
                retryIndex = 0,
                remainingBudgetMs = 5_801L,
                reserveBudgetMs = 5_000L
            )
        )
        assertNull(
            AdbConnectSessionController.nextPostPairingNotPairedDelayMs(
                justPairedInCurrentRun = true,
                isFallbackPort = false,
                retryIndex = 0,
                remainingBudgetMs = 30_000L,
                reserveBudgetMs = 5_000L,
                backoffScheduleMs = longArrayOf(0L)
            )
        )
    }

    @Test
    fun classifyConnectFailure_usesDelayedKeySyncMessageWhenJustPaired() {
        val justPairedFailure = DeviceOwnerPromoter.classifyConnectFailure(
            appContext = context,
            lastException = AdbException.NotPaired("rejected", null),
            usedLoopbackFallbackOnly = false,
            preserveRecoveryOnTransientError = true,
            justPairedInCurrentRun = true
        )
        assertEquals(PromotionFailureReason.NOT_PAIRED, justPairedFailure?.reason)
        assertEquals(
            context.resources.getString(R.string.provisioning_error_adb_key_sync_delayed),
            justPairedFailure?.message
        )

        val unverifiedKeyFailure = DeviceOwnerPromoter.classifyConnectFailure(
            appContext = context,
            lastException = AdbException.NotPaired("rejected", null),
            usedLoopbackFallbackOnly = false,
            preserveRecoveryOnTransientError = true,
            justPairedInCurrentRun = true,
            keyVerifiedForRetry = false
        )
        assertEquals(PromotionFailureReason.NOT_PAIRED, unverifiedKeyFailure?.reason)
        assertEquals(
            context.resources.getString(R.string.provisioning_error_adb_not_paired),
            unverifiedKeyFailure?.message
        )

        val fallbackNotPairedFailure = AdbConnectSessionController.classifyConnectFailure(
            appContext = context,
            lastException = AdbException.NotPaired("rejected", null),
            usedLoopbackFallbackOnly = false,
            preserveRecoveryOnTransientError = true,
            lastExceptionIsFallback = true,
            justPairedInCurrentRun = true
        )
        assertEquals(PromotionFailureReason.CONNECT_PORT_TIMEOUT, fallbackNotPairedFailure?.reason)

        val staleKeyFailure = DeviceOwnerPromoter.classifyConnectFailure(
            appContext = context,
            lastException = AdbException.NotPaired("rejected", null),
            usedLoopbackFallbackOnly = false,
            preserveRecoveryOnTransientError = true,
            justPairedInCurrentRun = false
        )
        assertEquals(PromotionFailureReason.NOT_PAIRED, staleKeyFailure?.reason)
        assertEquals(
            context.resources.getString(R.string.provisioning_error_adb_not_paired),
            staleKeyFailure?.message
        )
    }

    @Test
    fun executeConnectAttempts_stopsAfterFourBackoffRetriesAndPreservesPrimaryNotPaired() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val calls = mutableListOf<Triple<String, Int, Long?>>()

        val outcome = AdbConnectSessionController.executeConnectAttempts<String>(
            endpoints = listOf("127.0.0.1" to 40001, "127.0.0.1" to 40002),
            initialPort = 40001,
            hasExplicitPort = false,
            excludedPort = null,
            additionalPorts = emptySet(),
            singleAttemptPorts = setOf(40002),
            justPairedInCurrentRun = true,
            remainingBudgetProvider = { 40_000L },
            candidateReserveBudgetMs = 5_000L,
            sleeper = { sleeps.add(it) },
            connector = { host, port, isFallback, timeoutMs, _ ->
                calls.add(Triple(host, port, timeoutMs))
                if (isFallback) throw java.net.ConnectException("fallback down")
                throw AdbException.NotPaired("still syncing", null)
            }
        )

        assertNull(outcome.client)
        assertEquals(listOf(800L, 1_200L, 1_800L, 2_500L), sleeps)
        assertEquals(5, calls.count { it.second == 40001 })
        assertEquals(30_000L, calls.first().third)
        assertTrue(outcome.lastException is AdbException.NotPaired)
        assertFalse(outcome.lastExceptionIsFallback)
    }

    @Test
    fun executeConnectAttempts_budgetCutoffSkipsTrailingSleepAndCapsNonFallbackTimeout() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val observedTimeouts = mutableListOf<Long?>()
        var attempts = 0

        val outcome = AdbConnectSessionController.executeConnectAttempts<String>(
            endpoints = listOf("127.0.0.1" to 40001),
            initialPort = 40001,
            hasExplicitPort = false,
            excludedPort = null,
            additionalPorts = emptySet(),
            singleAttemptPorts = emptySet(),
            justPairedInCurrentRun = true,
            remainingBudgetProvider = { if (attempts == 0) 12_000L else 5_500L },
            candidateReserveBudgetMs = 5_000L,
            sleeper = { sleeps.add(it) },
            connector = { _, _, _, timeoutMs, _ ->
                observedTimeouts.add(timeoutMs)
                attempts++
                throw AdbException.NotPaired("rejected", null)
            }
        )

        assertNull(outcome.client)
        assertEquals(1, attempts)
        assertEquals(listOf(7_000L), observedTimeouts)
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun executeConnectAttempts_appliesSingleBackoffBudgetWhenSecondEndpointFirstGetsNotPaired() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val calls = mutableListOf<String>()

        val outcome = AdbConnectSessionController.executeConnectAttempts<String>(
            endpoints = listOf("127.0.0.1" to 40001, "192.168.1.5" to 40001),
            initialPort = 40001,
            hasExplicitPort = false,
            excludedPort = null,
            additionalPorts = emptySet(),
            singleAttemptPorts = emptySet(),
            justPairedInCurrentRun = true,
            remainingBudgetProvider = { 40_000L },
            candidateReserveBudgetMs = 5_000L,
            sleeper = { sleeps.add(it) },
            connector = { host, _, _, _, _ ->
                calls.add(host)
                if (host == "127.0.0.1") throw java.net.ConnectException("loopback refused")
                if (calls.count { it == "192.168.1.5" } >= 3) {
                    "ok"
                } else {
                    throw AdbException.NotPaired("syncing", null)
                }
            }
        )

        assertEquals("ok", outcome.client)
        assertEquals(listOf(500L, 800L, 1_200L), sleeps)
    }

    @Test
    fun recordPromotionOutcome_accountsBlockingLogsTypesCountOnlyNotRawTypes() {
        val secretType = "com.example.privatecorp.account"
        var capturedDetails: String? = null
        var capturedAction: String? = null
        DeviceOwnerTimeoutRecovery.recordPromotionOutcome(
            appContext = context,
            result = PromotionResult.AccountsBlocking(
                accountLabels = listOf("Work"),
                accountTypes = listOf(secretType),
                message = "blocked"
            ),
            durationMs = 100L,
            afterCleanup = false,
            pairingLogger = { action, _, _, details, _ ->
                capturedAction = action
                capturedDetails = details
            }
        )
        assertEquals("PROMOTION_PAUSED_ACCOUNTS_BLOCKING", capturedAction)
        assertEquals("count=1, typesCount=1", capturedDetails)
        assertFalse("Must NOT log raw account type names into BlackBoxRecorder", capturedDetails.orEmpty().contains(secretType))
    }

    @Test
    fun isRecoverableWrongPairingCode_matchesCodeOrDecryptErrorsOnly() {
        assertTrue(
            DeviceOwnerPromoter.isRecoverableWrongPairingCode(
                io.github.rhythmcache.adb.pairing.PairingException("Wrong pairing code or peer rejected")
            )
        )
        assertTrue(
            DeviceOwnerPromoter.isRecoverableWrongPairingCode(
                io.github.rhythmcache.adb.pairing.PairingException("Failed to decrypt peer info")
            )
        )
        assertFalse(
            DeviceOwnerPromoter.isRecoverableWrongPairingCode(
                io.github.rhythmcache.adb.pairing.PairingException("Cipher initialization failed")
            )
        )
    }

    @Test
    fun healStrandedPackagesViaAdb_failsClosedOnCorruptLedgerInsteadOfNothingToHeal() = runBlocking {
        val prefs = context.getSharedPreferences(ProvisioningFreezeRecoveryStore.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("freeze_recovery_ledger_json", "{corrupt_json").commit()

        val outcome = DeviceOwnerPromoter.healStrandedPackagesViaAdb(context, connectPort = 0)
        assertTrue("Corrupt ledger must return Failed, never NothingToHeal", outcome is HealingOutcome.Failed)
        assertTrue((outcome as HealingOutcome.Failed).message.isNotBlank())
        assertTrue(
            "Corrupt ledger must remain preserved",
            ProvisioningFreezeRecoveryStore.readPendingLedgerResult(context) is LedgerReadResult.Corrupt
        )
    }

    @Test
    fun finalReview_m3_minor1_exhaustedConnectBudgetAndPreConnectTimeout_unifyConnectRecoveryWithoutOvergeneralizing() = runBlocking {
        // Minor 1: Remaining budget <= reserve on index 0 must yield SocketTimeoutException (not null / IllegalStateException).
        val exhaustedOutcome = AdbConnectSessionController.executeConnectAttempts<String>(
            endpoints = listOf("127.0.0.1" to 40001),
            initialPort = 40001,
            hasExplicitPort = false,
            excludedPort = null,
            additionalPorts = emptySet(),
            singleAttemptPorts = emptySet(),
            justPairedInCurrentRun = true,
            remainingBudgetProvider = { 5_000L },
            candidateReserveBudgetMs = 8_000L,
            sleeper = {},
            connector = { _, _, _, _, _ -> error("Should not connect when budget is exhausted") }
        )
        assertNull(exhaustedOutcome.client)
        assertTrue("Exhausted connect budget must record SocketTimeoutException", exhaustedOutcome.lastException is SocketTimeoutException)

        val classifiedResumable = AdbConnectSessionController.classifyConnectFailure(
            appContext = context,
            lastException = exhaustedOutcome.lastException,
            usedLoopbackFallbackOnly = false,
            preserveRecoveryOnTransientError = true,
            justPairedInCurrentRun = true,
            keyVerifiedForRetry = true
        )
        assertEquals(PromotionFailureReason.CONNECT_PORT_TIMEOUT, classifiedResumable?.reason)

        // Guardrail: unverified/unsaved key must NEVER enter CONNECT_PORT_TIMEOUT recovery.
        val classifiedUnsavedKey = AdbConnectSessionController.classifyConnectFailure(
            appContext = context,
            lastException = exhaustedOutcome.lastException,
            usedLoopbackFallbackOnly = false,
            preserveRecoveryOnTransientError = true,
            justPairedInCurrentRun = true,
            keyVerifiedForRetry = false
        )
        assertEquals(PromotionFailureReason.PAIRING_KEY_STORAGE_FAILED, classifiedUnsavedKey?.reason)

        // Guardrail: confirmed DO with pending freeze ledger timeout must stay OTHER (not CONNECT_PORT_TIMEOUT).
        val te = createTimeoutException()
        val freezePendingResult = DeviceOwnerPromoter.resolveTimeoutRecoveryOutcome(
            appContext = context,
            te = te,
            totalDurationMs = 66_000L,
            timeoutMs = 65_000L,
            allowDoTimeoutSuccessRecovery = true,
            setupStateRepair = {},
            isDeviceOwnerChecker = { true },
            pendingLedgerProvider = { FreezeRecoveryLedger(0, listOf("com.whatsapp"), 1_000L) },
            finalizeLocalActivation = {}
        )
        assertTrue(freezePendingResult is PromotionResult.Failure)
        assertEquals(PromotionFailureReason.OTHER, (freezePendingResult as PromotionResult.Failure).reason)
    }
}
