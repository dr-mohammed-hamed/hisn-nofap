package com.drmohammed.antiporn.provisioning.engine

import io.github.rhythmcache.adb.AdbAuth
import io.github.rhythmcache.adb.FileKeyProvider
import io.github.rhythmcache.adb.pairing.PairingException
import io.github.rhythmcache.adb.pairing.PairingResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ConnectException

/**
 * Verifies P0.1 / P01-P04 / P08 against the explicit [AdbPairingGateway] contract,
 * the production [Result<PairingResult>] adapter, nested timeout cancellation, and
 * [DeviceOwnerPromoter.runWithPromotionLockAndTimeout].
 */
class AdbPairingGatewayTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val localProvider: () -> Set<String> = { setOf("192.168.1.50") }

    @After
    fun tearDown() {
        AdbMdnsDiscovery.lastDiscoveredPairingHost = null
        AdbMdnsDiscovery.lastDiscoveredConnectHost = null
        AdbMdnsDiscovery.lastDiscoveredHost = null
    }

    @Test
    fun p01_valueReturnedFailure_mustFailAndNotReportFakeSuccess() = runBlocking {
        AdbMdnsDiscovery.lastDiscoveredPairingHost = "192.168.1.50"
        val attemptedHosts = mutableListOf<String>()
        var threwFailure = false
        try {
            DeviceOwnerPromoter.pairWithHostFallback(
                pairingPort = 37111,
                pairingCode = "123456",
                localAddressesProvider = localProvider
            ) { host, _, _ ->
                attemptedHosts.add(host)
                Result.failure(ConnectException("Connection refused"))
            }
        } catch (_: ConnectException) {
            threwFailure = true
        }
        assertTrue("Value-returned Result.failure must fail instead of succeeding", threwFailure)
        assertEquals(listOf("127.0.0.1", "192.168.1.50"), attemptedHosts)
    }

    @Test
    fun p01_productionAdapter_resultFailureNeverVerifiesKeyOrStartsConnectInBothFlows() = runBlocking {
        val dir = tempFolder.newFolder("p01_adapter")
        val keyProvider = FileKeyProvider(File(dir, AdbPairingKeyStore.ADB_KEY_FILENAME))
        val flows = listOf(
            WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING to PairingPhaseEvents("PAIR_TLS_START", "PAIR_TLS_SUCCESS"),
            WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE to PairingPhaseEvents(
                "SILENT_UPGRADE_PAIR_TLS_START",
                "SILENT_UPGRADE_PAIR_TLS_SUCCESS"
            )
        )
        for ((flowMode, events) in flows) {
            val keyStore = RecordingKeyStore(initiallyVerified = false)
            val recordedEvents = mutableListOf<String>()
            var connectStarted = false
            var threw = false
            val productionCaller = AdbPairingGateway.productionCaller(keyProvider) { _, _, _, _, _ ->
                Result.failure<PairingResult>(ConnectException("Connection refused"))
            }
            try {
                AdbPairingGateway.executePairingPhase(
                    pairingPort = 37111,
                    pairingCode = "123456",
                    keyStore = keyStore,
                    caller = productionCaller,
                    events = events,
                    eventSink = PairingEventSink { action, _, _, _ -> recordedEvents.add(action) },
                    startTimeMs = 100L,
                    nowMs = { 150L },
                    localAddressesProvider = localProvider,
                    onPairingSucceeded = { connectStarted = true }
                )
            } catch (_: ConnectException) {
                threw = true
            }
            assertTrue("Expected failure for $flowMode", threw)
            assertFalse("Connect must not start after Result.failure in $flowMode", connectStarted)
            assertFalse("markVerified must not run after Result.failure in $flowMode", keyStore.markVerifiedCalled)
            assertTrue("Unverified temp key must be deleted after failure in $flowMode", keyStore.deleteCalled)
            assertFalse(
                "Success event ${events.successEvent} must never emit on failure in $flowMode",
                recordedEvents.contains(events.successEvent)
            )
            assertEquals(listOf(events.startEvent), recordedEvents)
        }
    }

    @Test
    fun p02_valueReturnedAndThrownWrongCode_matchAndStopAfterFirstHost() = runBlocking {
        AdbMdnsDiscovery.lastDiscoveredPairingHost = "192.168.1.50"
        val wrongCodeMsg = "Failed to decrypt peer's PeerInfo -- likely wrong pairing code"
        val modes = listOf("value", "throw")
        for (mode in modes) {
            val attemptedHosts = mutableListOf<String>()
            val keyStore = RecordingKeyStore(initiallyVerified = false)
            val recordedEvents = mutableListOf<String>()
            val outcome = AdbPairingGateway.executePairingPhase(
                pairingPort = 37111,
                pairingCode = "000000",
                keyStore = keyStore,
                caller = PairingTransportCaller { host, _, _ ->
                    attemptedHosts.add(host)
                    if (mode == "value") {
                        Result.failure(PairingException(wrongCodeMsg))
                    } else {
                        throw PairingException(wrongCodeMsg)
                    }
                },
                events = PairingPhaseEvents("PAIR_TLS_START", "PAIR_TLS_SUCCESS"),
                eventSink = PairingEventSink { action, _, _, _ -> recordedEvents.add(action) },
                startTimeMs = 0L,
                nowMs = { 25L },
                localAddressesProvider = localProvider
            )
            assertTrue("Mode=$mode must return WrongPairingCode", outcome is PairingPhaseOutcome.WrongPairingCode)
            assertEquals("Mode=$mode must not try fallback host on wrong code", listOf("127.0.0.1"), attemptedHosts)
            assertFalse("Mode=$mode must not mark key verified", keyStore.markVerifiedCalled)
            assertTrue("Mode=$mode must clean temp unverified key", keyStore.deleteCalled)
            assertEquals(listOf("PAIR_TLS_START", "PAIR_TLS_CODE_FAILED"), recordedEvents)
        }
    }

    @Test
    fun c09_pairWithHostFallback_sharesTotalBudgetAcrossMultipleHostsWithoutResetting() = runBlocking {
        AdbMdnsDiscovery.lastDiscoveredPairingHost = "192.168.1.50"
        var nowMs = 1_000L
        val budgetsSeen = mutableListOf<Long>()
        val caller = object : BudgetedPairingTransportCaller {
            override suspend fun pairWithTimeout(
                host: String,
                port: Int,
                pairingCode: String,
                timeoutMs: Long
            ): Result<PairingHandshakeProof> {
                budgetsSeen.add(timeoutMs)
                // Consume 18s of the 25s total budget on host 1; host 2 must only see 7s (NOT 20s!).
                nowMs += 18_000L
                return Result.failure(ConnectException("refused"))
            }
        }
        var threw = false
        try {
            AdbPairingGateway.pairWithHostFallback(
                pairingPort = 37111,
                pairingCode = "123456",
                localAddressesProvider = localProvider,
                perHostTimeoutMs = 20_000L,
                totalTimeoutMs = 25_000L,
                nowMs = { nowMs },
                caller = caller
            )
        } catch (_: ConnectException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(listOf(20_000L, 7_000L), budgetsSeen)
    }

    @Test
    fun p03_cancellationInsideValueReturnedResult_mustRethrowCancellation() = runBlocking {
        AdbMdnsDiscovery.lastDiscoveredPairingHost = "192.168.1.50"
        val attemptedHosts = mutableListOf<String>()
        val keyStore = RecordingKeyStore(initiallyVerified = false)
        val recordedEvents = mutableListOf<String>()
        try {
            AdbPairingGateway.executePairingPhase(
                pairingPort = 37111,
                pairingCode = "123456",
                keyStore = keyStore,
                caller = PairingTransportCaller { host, _, _ ->
                    attemptedHosts.add(host)
                    Result.failure(CancellationException("parent cancelled"))
                },
                events = PairingPhaseEvents("PAIR_TLS_START", "PAIR_TLS_SUCCESS"),
                eventSink = PairingEventSink { action, _, _, _ -> recordedEvents.add(action) },
                startTimeMs = 0L,
                nowMs = { 10L },
                localAddressesProvider = localProvider
            )
            fail("CancellationException inside Result.failure must propagate")
        } catch (_: CancellationException) {
            assertEquals(listOf("127.0.0.1"), attemptedHosts)
            assertFalse("Must not emit wrong-code or success on cancellation", recordedEvents.contains("PAIR_TLS_CODE_FAILED"))
            assertFalse(recordedEvents.contains("PAIR_TLS_SUCCESS"))
            assertFalse(keyStore.markVerifiedCalled)
            assertTrue(keyStore.deleteCalled)
        }
    }

    @Test
    fun p03_nestedParentTimeout_propagatesOutOfLockWithoutFakeOutcomeAndUnlocksMutex() = runBlocking {
        val ctx = FakeProvisioningContext()
        assertFalse(DeviceOwnerPromoter.isPromotionActive)
        var blockInvocations = 0
        var parentTimedOut = false
        try {
            withTimeout(250L) {
                DeviceOwnerPromoter.runWithPromotionLockAndTimeout(
                    appContext = ctx,
                    timeoutMs = 5_000L,
                    checkDangerAck = false,
                    operationName = "nestedTimeoutTest",
                    exceptionEventName = "NESTED_TIMEOUT_TEST",
                    ownsRecovery = false,
                    applyOuterTimeout = true,
                    allowDoTimeoutSuccessRecovery = true,
                    nowMs = { 100L }
                ) {
                    blockInvocations++
                    delay(2_000L)
                    PromotionResult.Success
                }
            }
        } catch (_: TimeoutCancellationException) {
            parentTimedOut = true
        }
        assertTrue("Parent withTimeout must propagate instead of converting to PromotionResult", parentTimedOut)
        assertEquals("Must not trigger retry on parent cancellation", 1, blockInvocations)
        assertFalse("promotionMutex must be released in finally after parent timeout", DeviceOwnerPromoter.isPromotionActive)
    }

    @Test
    fun p03_nestedParentTimeoutDuringPairing_propagatesWithoutWrongCodeOrSuccess() = runBlocking {
        val keyStore = RecordingKeyStore(initiallyVerified = false)
        val recordedEvents = mutableListOf<String>()
        var succeededCalled = false
        var parentTimedOut = false
        try {
            withTimeout(40L) {
                AdbPairingGateway.executePairingPhase(
                    pairingPort = 37111,
                    pairingCode = "123456",
                    keyStore = keyStore,
                    caller = PairingTransportCaller { _, _, _ ->
                        delay(2_000L)
                        Result.success(PairingHandshakeProof.Verified)
                    },
                    events = PairingPhaseEvents("PAIR_TLS_START", "PAIR_TLS_SUCCESS"),
                    eventSink = PairingEventSink { action, _, _, _ -> recordedEvents.add(action) },
                    startTimeMs = 0L,
                    nowMs = { 50L },
                    pairingTimeoutMs = 5_000L,
                    localAddressesProvider = localProvider,
                    onPairingSucceeded = { succeededCalled = true }
                )
            }
        } catch (_: TimeoutCancellationException) {
            parentTimedOut = true
        }
        assertTrue("Parent timeout must propagate out of executePairingPhase", parentTimedOut)
        assertFalse("Must not invoke onPairingSucceeded on parent timeout", succeededCalled)
        assertFalse("Must not mark key verified on parent timeout", keyStore.markVerifiedCalled)
        assertTrue("Must clean unverified temp key on parent timeout", keyStore.deleteCalled)
        assertEquals(listOf("PAIR_TLS_START"), recordedEvents)
    }

    @Test
    fun p04_firstHostTransportFailure_fallsBackToSecondHostAndStartsConnectOnce() = runBlocking {
        AdbMdnsDiscovery.lastDiscoveredPairingHost = "192.168.1.50"
        val realKey = AdbAuth.generateKey().private.encoded
        val attemptedHosts = mutableListOf<String>()
        val keyStore = RecordingKeyStore(initiallyVerified = false, expectedKeyMatch = true)
        val recordedEvents = mutableListOf<String>()
        var connectCalls = 0
        var resumableFlag: Boolean? = null

        val outcome = AdbPairingGateway.executePairingPhase(
            pairingPort = 37111,
            pairingCode = "123456",
            keyStore = keyStore,
            caller = PairingTransportCaller { host, _, _ ->
                attemptedHosts.add(host)
                if (host == "127.0.0.1") {
                    Result.failure(ConnectException("Connection refused"))
                } else {
                    Result.success(PairingHandshakeProof.Verified)
                }
            },
            events = PairingPhaseEvents("PAIR_TLS_START", "PAIR_TLS_SUCCESS"),
            eventSink = PairingEventSink { action, _, _, _ -> recordedEvents.add(action) },
            startTimeMs = 100L,
            nowMs = { 240L },
            localAddressesProvider = localProvider,
            livePrivateKeyBytesProvider = { realKey },
            onPairingSucceeded = { resumable ->
                connectCalls++
                resumableFlag = resumable
            }
        )

        assertEquals(PairingPhaseOutcome.Paired(keyVerified = true, keyResumable = true, pairDurationMs = 140L), outcome)
        assertEquals(listOf("127.0.0.1", "192.168.1.50"), attemptedHosts)
        assertEquals("Connect phase must start exactly once", 1, connectCalls)
        assertEquals(true, resumableFlag)
        assertTrue(keyStore.markUnverifiedCalled)
        assertTrue(keyStore.markVerifiedCalled)
        assertFalse(keyStore.deleteCalled)
        assertEquals(listOf("PAIR_TLS_START", "PAIR_TLS_SUCCESS"), recordedEvents)
    }

    @Test
    fun p01_p04_runPairAndConnectFlow_zeroConnectOnFailureAndOneConnectOnFallbackSuccess() = runBlocking {
        AdbMdnsDiscovery.lastDiscoveredPairingHost = "192.168.1.50"
        val ctx = FakeProvisioningContext()
        val realKey = AdbAuth.generateKey().private.encoded

        // P01: Result.failure through orchestrator -> 0 connect invocations
        var failedConnectCalls = 0
        var threwFailure = false
        try {
            DeviceOwnerPromoter.runPairAndConnectFlow(
                appContext = ctx,
                pairingPort = 37111,
                pairingCode = "123456",
                keyStore = RecordingKeyStore(initiallyVerified = false),
                caller = PairingTransportCaller { _, _, _ -> Result.failure(ConnectException("refused")) },
                events = PairingPhaseEvents("PAIR_TLS_START", "PAIR_TLS_SUCCESS"),
                eventSink = PairingEventSink { _, _, _, _ -> },
                startTimeMs = 0L,
                timeoutMs = 5_000L,
                allowDoTimeoutSuccessRecovery = false,
                nowMs = { 50L },
                localAddressesProvider = localProvider
            ) {
                failedConnectCalls++
                PromotionResult.Success
            }
        } catch (_: ConnectException) {
            threwFailure = true
        }
        assertTrue(threwFailure)
        assertEquals("Connect phase must NEVER run after pairing failure", 0, failedConnectCalls)

        // P04: First host transport failure, second host succeeds -> exactly 1 connect invocation
        var successConnectCalls = 0
        val result = DeviceOwnerPromoter.runPairAndConnectFlow(
            appContext = ctx,
            pairingPort = 37111,
            pairingCode = "123456",
            keyStore = RecordingKeyStore(initiallyVerified = false, expectedKeyMatch = true),
            caller = PairingTransportCaller { host, _, _ ->
                if (host == "127.0.0.1") Result.failure(ConnectException("refused"))
                else Result.success(PairingHandshakeProof.Verified)
            },
            events = PairingPhaseEvents("PAIR_TLS_START", "PAIR_TLS_SUCCESS"),
            eventSink = PairingEventSink { _, _, _, _ -> },
            startTimeMs = 0L,
            timeoutMs = 5_000L,
            allowDoTimeoutSuccessRecovery = false,
            nowMs = { 50L },
            localAddressesProvider = localProvider,
            livePrivateKeyBytesProvider = { realKey }
        ) { resumable ->
            assertTrue(resumable)
            successConnectCalls++
            PromotionResult.Success
        }
        assertEquals(PromotionResult.Success, result)
        assertEquals("Connect phase must run exactly ONCE after fallback success", 1, successConnectCalls)
    }

    @Test
    fun p08_nonWrongCodeAndGenericAuthPairingExceptions_areNotMisclassifiedAsWrongCode() {
        assertTrue(
            DeviceOwnerPromoter.isRecoverableWrongPairingCode(
                PairingException("Failed to decrypt peer's PeerInfo -- likely wrong pairing code")
            )
        )
        assertTrue(
            DeviceOwnerPromoter.isRecoverableWrongPairingCode(
                PairingException("Wrong pairing code")
            )
        )
        assertFalse(
            "Generic authentication failed must not be blamed on pairing code",
            DeviceOwnerPromoter.isRecoverableWrongPairingCode(
                PairingException("authentication failed")
            )
        )
        assertFalse(
            "Cipher init failure must not be blamed on pairing code",
            DeviceOwnerPromoter.isRecoverableWrongPairingCode(
                PairingException("Failed to initialize pairing cipher")
            )
        )
        assertFalse(
            "Encrypting our PeerInfo failure must not be blamed on pairing code",
            DeviceOwnerPromoter.isRecoverableWrongPairingCode(
                PairingException("Failed to encrypt our PeerInfo")
            )
        )
        assertFalse(
            "Decrypted PeerInfo wrong size must not be blamed on pairing code",
            DeviceOwnerPromoter.isRecoverableWrongPairingCode(
                PairingException("Decrypted PeerInfo has wrong size: 42")
            )
        )
        assertFalse(
            "Unexpected frame type must not be blamed on pairing code",
            DeviceOwnerPromoter.isRecoverableWrongPairingCode(
                PairingException("Expected SPAKE2_MSG, got type=9")
            )
        )
        assertFalse(
            "Unexpected PEER_INFO frame type must not be blamed on pairing code",
            DeviceOwnerPromoter.isRecoverableWrongPairingCode(
                PairingException("Expected PEER_INFO, got type=9")
            )
        )
    }

    @Test
    fun finalReview_m4_socketTimeoutFromHostFallback_classifiesAsPairingTimedOut() = runBlocking {
        AdbMdnsDiscovery.lastDiscoveredPairingHost = "192.168.1.50"
        val keyStore = RecordingKeyStore(initiallyVerified = false, hasFile = true)
        val slowCaller = object : BudgetedPairingTransportCaller {
            override suspend fun pairWithTimeout(
                host: String,
                port: Int,
                pairingCode: String,
                timeoutMs: Long
            ): Result<PairingHandshakeProof> {
                throw java.net.SocketTimeoutException("SPAKE2 peer silent")
            }
        }

        val outcome = AdbPairingGateway.executePairingPhase(
            pairingPort = 37123,
            pairingCode = "123456",
            keyStore = keyStore,
            caller = slowCaller,
            events = PairingPhaseEvents("PAIR_START", "PAIR_OK"),
            eventSink = { _, _, _, _ -> },
            startTimeMs = 1_000L,
            nowMs = { 2_000L },
            pairingTimeoutMs = 30_000L,
            localAddressesProvider = localProvider
        )
        assertTrue("SocketTimeoutException in pairing phase must return PairingPhaseOutcome.TimedOut, got $outcome", outcome is PairingPhaseOutcome.TimedOut)
        assertTrue("Unverified key must be cleaned up on pairing timeout", keyStore.deleteCalled)
    }

    private class RecordingKeyStore(
        private val initiallyVerified: Boolean,
        private val hasFile: Boolean = true,
        private val expectedKeyMatch: Boolean = true,
        private val markUnverifiedResult: Boolean = true,
        private val markVerifiedResult: Boolean = true
    ) : PairingKeyStorePort {
        var markUnverifiedCalled = false
        var markVerifiedCalled = false
        var deleteCalled = false

        override fun hasVerifiedKey(): Boolean = initiallyVerified
        override fun hasNonEmptyKeyFile(): Boolean = hasFile
        override fun verifyPersistedKeyMatches(expectedPrivateKeyBytes: ByteArray?): Boolean = expectedKeyMatch
        override fun markUnverified(): Boolean {
            markUnverifiedCalled = true
            return markUnverifiedResult
        }

        override fun markVerified(): Boolean {
            markVerifiedCalled = true
            return markVerifiedResult
        }

        override fun deleteUnverifiedKey() {
            deleteCalled = true
        }
    }
}
