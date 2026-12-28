package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.content.ContextWrapper
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AdbMdnsDiscoveryTest {

    private fun fakeContext(): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = null
    }

    @Before
    fun setUp() {
        AdbMdnsDiscovery.lastDiscoveredHost = null
        AdbMdnsDiscovery.lastDiscoveredPairingHost = null
        AdbMdnsDiscovery.lastDiscoveredConnectHost = null
    }

    @After
    fun tearDown() {
        AdbMdnsDiscovery.lastDiscoveredHost = null
        AdbMdnsDiscovery.lastDiscoveredPairingHost = null
        AdbMdnsDiscovery.lastDiscoveredConnectHost = null
    }

    @Test
    fun pairingServiceMap_losingOneServiceFallsBackToOtherActivePairingService() {
        val discovered = mutableListOf<Int>()
        var lostCount = 0
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = { discovered.add(it) },
            onConnectPortDiscovered = {},
            onPairingServiceLost = { lostCount++ }
        )
        val exec = discovery.initProbeExecutorForTest()
        try {
            discovery.registerPairingServiceForTest("svcA")
            discovery.registerPairingServiceForTest("svcB")

            discovery.handleDiscoveredPairingPort(37001, "127.0.0.1", 0L, "svcA", { emptySet() }) { _, _ -> true }
            discovery.handleDiscoveredPairingPort(37002, "127.0.0.1", 0L, "svcB", { emptySet() }) { _, _ -> true }
            exec.submit {}.get(2, TimeUnit.SECONDS)
            assertEquals(listOf(37001, 37002), discovered)

            discovery.handlePairingServiceLost("svcB", 0L)
            assertEquals(0, lostCount)
            assertEquals(37001, discovered.last())

            discovery.handlePairingServiceLost("svcA", 0L)
            assertEquals(1, lostCount)
            assertNull(AdbMdnsDiscovery.lastDiscoveredPairingHost)
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun pairingServiceLostBeforeAsyncProbeCompletes_dropsLateProbeResult() {
        val discovered = mutableListOf<Int>()
        val probeEntered = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = { discovered.add(it) },
            onConnectPortDiscovered = {}
        )
        val exec = discovery.initProbeExecutorForTest()
        try {
            discovery.registerPairingServiceForTest("svcLate")
            discovery.handleDiscoveredPairingPort(37999, "127.0.0.1", 0L, "svcLate", { emptySet() }) { _, _ ->
                probeEntered.countDown()
                releaseProbe.await(2, TimeUnit.SECONDS)
                true
            }
            assertTrue(probeEntered.await(2, TimeUnit.SECONDS))
            // Service lost while TCP probe is in flight
            discovery.handlePairingServiceLost("svcLate", 0L)
            releaseProbe.countDown()
            exec.submit {}.get(2, TimeUnit.SECONDS)
            assertTrue("Late probe for lost pairing service must not publish port", discovered.isEmpty())
        } finally {
            releaseProbe.countDown()
            discovery.stopDiscovery()
        }
    }

    @Test
    fun serviceKeyAndCallbackIdentityAndMultiAddressSelection() {
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {}
        )
        assertEquals(
            "adb_pair__adb-tls-pairing_net123",
            discovery.buildServiceKey("adb_pair", "_adb-tls-pairing", "123")
        )
        assertFalse(
            discovery.buildServiceKey("adb_pair", "_adb-tls-pairing", "123") ==
                discovery.buildServiceKey("adb_pair", "_adb-tls-pairing", "456")
        )

        val preferred = discovery.selectPreferredHost(
            candidates = listOf("10.0.0.9", "192.168.1.42", "127.0.0.1"),
            localAddressesProvider = { setOf("192.168.1.42") }
        )
        assertEquals("127.0.0.1", preferred)

        val localOnly = discovery.selectPreferredHost(
            candidates = listOf("10.0.0.9", "fe80::abcd%wlan0"),
            localAddressesProvider = { setOf("fe80::abcd%wlan0") }
        )
        assertEquals("fe80::abcd%wlan0", localOnly)

        val oldCb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {}
            override fun onServiceLost() {}
            override fun onServiceInfoCallbackUnregistered() {}
        }
        val newCb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {}
            override fun onServiceLost() {}
            override fun onServiceInfoCallbackUnregistered() {}
        }
        discovery.putCallbackForTest("k", oldCb)
        assertTrue(discovery.isCallbackCurrentForTest("k", oldCb))
        discovery.putCallbackForTest("k", newCb)
        assertFalse("Superseded callback must fail identity check", discovery.isCallbackCurrentForTest("k", oldCb))
        assertTrue(discovery.isCallbackCurrentForTest("k", newCb))
    }

    @Test
    fun api34ServiceLost_atomicClaimAndUnregisterNeverDropOrDoubleReport() {
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {}
        )
        fun newCb() = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {}
            override fun onServiceLost() {}
            override fun onServiceInfoCallbackUnregistered() {}
        }

        // Case 1: Callback claims loss first -> duplicate claim rejected; unregister reports alreadyReported=true
        val cb1 = newCb()
        discovery.putCallbackForTest("k1", cb1)
        assertTrue(discovery.claimCallbackLoss("k1", cb1))
        assertFalse("Duplicate callback loss must return false", discovery.claimCallbackLoss("k1", cb1))
        assertTrue("Unregister after callback loss must report alreadyReported=true", discovery.unregisterCallbackByKeyForTest("k1"))

        // Case 2: Unregister runs first -> returns alreadyReported=false; late callback claim returns false
        val cb2 = newCb()
        discovery.putCallbackForTest("k2", cb2)
        assertFalse("Unregister winning race must report alreadyReported=false so listener handles loss", discovery.unregisterCallbackByKeyForTest("k2"))
        assertFalse("Late superseded callback must not claim loss after unregister", discovery.claimCallbackLoss("k2", cb2))

        // Case 3: Old callback superseded by new callback -> old callback cannot consume new callback's loss
        val oldCb = newCb()
        val newCb = newCb()
        discovery.putCallbackForTest("k3", oldCb)
        discovery.putCallbackForTest("k3", newCb)
        assertFalse("Superseded callback must not win loss claim", discovery.claimCallbackLoss("k3", oldCb))
        assertTrue("Active replacement callback must still win loss claim", discovery.claimCallbackLoss("k3", newCb))
    }

    @Test
    fun isPortActuallyListening_retriesAndSucceedsWhenSocketWarmsUpOnSecondAttempt() {
        var calls = 0
        val result = AdbMdnsDiscovery.isPortActuallyListening(
            port = 37123,
            host = null,
            localAddressesProvider = { emptySet() },
            maxAttempts = 3,
            retryDelayMs = 0L,
            singleProbe = { _, _, _ ->
                calls++
                calls == 2
            }
        )
        assertTrue(result)
        assertEquals(2, calls)
    }

    @Test
    fun isPortActuallyListening_retriesAndSucceedsWhenSocketWarmsUpOnThirdAttemptUsingDefaults() {
        assertEquals(3, AdbMdnsDiscovery.SOCKET_PROBE_MAX_ATTEMPTS)
        assertEquals(150L, AdbMdnsDiscovery.SOCKET_PROBE_RETRY_DELAY_MS)
        var calls = 0
        val result = AdbMdnsDiscovery.isPortActuallyListening(
            port = 37123,
            host = null,
            localAddressesProvider = { emptySet() },
            maxAttempts = AdbMdnsDiscovery.SOCKET_PROBE_MAX_ATTEMPTS,
            retryDelayMs = 0L,
            singleProbe = { _, _, _ ->
                calls++
                calls == 3
            }
        )
        assertTrue(result)
        assertEquals(3, calls)
    }

    @Test
    fun modernCallbackFirstUpdateTimeout_retriesBoundedTimesThenStops() {
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {}
        )
        try {
            assertEquals(null, AdbMdnsDiscovery.computeModernCallbackRetryDelayMs(0))
            assertEquals(600L, AdbMdnsDiscovery.computeModernCallbackRetryDelayMs(1))
            assertEquals(1_200L, AdbMdnsDiscovery.computeModernCallbackRetryDelayMs(2))
            assertEquals(null, AdbMdnsDiscovery.computeModernCallbackRetryDelayMs(3))

            val retryAttempts = java.util.concurrent.atomic.AtomicInteger(0)
            val secondRetryLatch = CountDownLatch(2)
            fun newCb() = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {}
                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() {}
            }

            discovery.registerPairingServiceForTest("svcTimeout")
            fun registerAttempt() {
                val cb = newCb()
                discovery.putCallbackForTest("svcTimeout", cb)
                discovery.registerModernCallbackTimeoutForTest("svcTimeout", cb, isPairing = true, timeoutMs = 20L) {
                    retryAttempts.incrementAndGet()
                    secondRetryLatch.countDown()
                    registerAttempt()
                }
            }

            registerAttempt()
            assertTrue("Expected bounded retries to run after first-update timeouts", secondRetryLatch.await(5, TimeUnit.SECONDS))
            // Give enough time for a 3rd retry if it were unbounded (it must NOT fire).
            Thread.sleep(150L)
            assertEquals(AdbMdnsDiscovery.MAX_MODERN_CALLBACK_RETRIES, retryAttempts.get())

            // Resetting retry budget on fresh discovery/loss allows retrying again.
            val resetLatch = CountDownLatch(1)
            discovery.resetModernCallbackRetryAttemptsForTest("svcTimeout")
            val freshCb = newCb()
            discovery.putCallbackForTest("svcTimeout", freshCb)
            discovery.registerModernCallbackTimeoutForTest("svcTimeout", freshCb, isPairing = true, timeoutMs = 20L) {
                resetLatch.countDown()
            }
            assertTrue("Fresh discovery after budget reset must retry", resetLatch.await(3, TimeUnit.SECONDS))
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun stopDiscovery_cancelsPendingDelayedModernCallbackRetry() {
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {}
        )
        val retryFired = CountDownLatch(1)
        val cb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {}
            override fun onServiceLost() {}
            override fun onServiceInfoCallbackUnregistered() {}
        }
        discovery.registerPairingServiceForTest("svcCancel")
        discovery.putCallbackForTest("svcCancel", cb)
        // First-update timeout fires in 20ms, scheduling retry 1 after 600ms.
        discovery.registerModernCallbackTimeoutForTest("svcCancel", cb, isPairing = true, timeoutMs = 20L) {
            retryFired.countDown()
        }
        Thread.sleep(80L)
        discovery.stopDiscovery()
        assertFalse(
            "Pending delayed retry must be cancelled and never fire after stopDiscovery()",
            retryFired.await(900L, TimeUnit.MILLISECONDS)
        )
    }

    @Test
    fun pairingChannelFailureAlone_firesOnPairingDiscoveryFailedOnceEvenWhenConnectSucceeds() {
        var pairingFailedCount = 0
        var allFailedCount = 0
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            onAllDiscoveryFailed = { allFailedCount++ },
            onPairingDiscoveryFailed = { pairingFailedCount++ }
        )
        try {
            discovery.handleTerminalChannelStartFailure(isPairing = true, epoch = 0L)
            discovery.handleTerminalChannelStartFailure(isPairing = true, epoch = 0L)
            assertEquals(1, pairingFailedCount)
            assertEquals(0, allFailedCount)

            discovery.handleTerminalChannelStartFailure(isPairing = false, epoch = 0L)
            discovery.handleTerminalChannelStartFailure(isPairing = false, epoch = 0L)
            assertEquals(1, pairingFailedCount)
            assertEquals(1, allFailedCount)
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun repeatedOnServiceFoundForActiveKey_doesNotResetRetryBudget() {
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {}
        )
        try {
            val isNewFirst = discovery.recordServiceFound("svcRepeat", isPairing = true, epoch = 0L)
            assertTrue(isNewFirst)
            discovery.setModernCallbackRetryAttemptsForTest("svcRepeat", 2)

            val isNewSecond = discovery.recordServiceFound("svcRepeat", isPairing = true, epoch = 0L)
            assertFalse("Repeated onServiceFound for active key must not be treated as new", isNewSecond)
            assertEquals(
                "Repeated onServiceFound must NOT reset retry budget",
                2,
                discovery.getModernCallbackRetryAttemptsForTest("svcRepeat")
            )

            // Different key (newly added) starts with clean budget.
            discovery.setModernCallbackRetryAttemptsForTest("svcFresh", 2)
            assertTrue(discovery.recordServiceFound("svcFresh", isPairing = true, epoch = 0L))
            assertEquals(0, discovery.getModernCallbackRetryAttemptsForTest("svcFresh"))

            // Active service with a registered callback must NOT re-register on duplicate onServiceFound.
            val liveCb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {}
                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() {}
            }
            discovery.putCallbackForTest("svcRepeat", liveCb)
            assertFalse(discovery.shouldRegisterModernCallbackOnServiceFound("svcRepeat", isNew = false))
            assertTrue(discovery.shouldRegisterModernCallbackOnServiceFound("svcRepeat", isNew = true))
            assertTrue(discovery.shouldRegisterModernCallbackOnServiceFound("svcNoCallbackYet", isNew = false))
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun supersededCallbackProbeResult_isDroppedAndNeverPublished() {
        val discovered = mutableListOf<Int>()
        val probeEntered = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = { discovered.add(it) },
            onConnectPortDiscovered = {}
        )
        fun newCb() = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {}
            override fun onServiceLost() {}
            override fun onServiceInfoCallbackUnregistered() {}
        }
        val exec = discovery.initProbeExecutorForTest()
        try {
            discovery.recordServiceFound("svcSuperseded", isPairing = true, epoch = 0L)
            val oldCb = newCb()
            val newCb = newCb()
            discovery.putCallbackForTest("svcSuperseded", oldCb)

            discovery.handleDiscoveredPairingPort(
                port = 37888,
                host = "127.0.0.1",
                epoch = 0L,
                serviceKey = "svcSuperseded",
                localAddressesProvider = { emptySet() },
                expectedCallback = oldCb
            ) { _, _ ->
                probeEntered.countDown()
                releaseProbe.await(2, TimeUnit.SECONDS)
                true
            }
            assertTrue(probeEntered.await(2, TimeUnit.SECONDS))
            // Replace active callback while old probe is still in flight.
            discovery.putCallbackForTest("svcSuperseded", newCb)
            releaseProbe.countDown()
            exec.submit {}.get(2, TimeUnit.SECONDS)
            assertTrue("Probe result from superseded callback must never be published", discovered.isEmpty())
        } finally {
            releaseProbe.countDown()
            discovery.stopDiscovery()
        }
    }

    @Test
    fun callbackExecutorIsDecoupledFromBlockedProbeExecutor() {
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {}
        )
        val probeStarted = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val probeFinished = java.util.concurrent.atomic.AtomicBoolean(false)
        val callbackRan = CountDownLatch(1)
        val probeWasStillBlocked = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            val probeExec = discovery.initProbeExecutorForTest()
            discovery.initCallbackExecutorForTest()
            probeExec.execute {
                probeStarted.countDown()
                releaseProbe.await(5, TimeUnit.SECONDS)
                probeFinished.set(true)
            }
            assertTrue(probeStarted.await(2, TimeUnit.SECONDS))

            val callbackExecutor = discovery.createSafeCallbackExecutor(epoch = 0L)
            callbackExecutor.execute {
                probeWasStillBlocked.set(!probeFinished.get())
                callbackRan.countDown()
            }
            assertTrue(
                "Callback executor must run while probeExecutor is blocked",
                callbackRan.await(3, TimeUnit.SECONDS)
            )
            assertTrue("Callback must complete before blocked probe finishes", probeWasStillBlocked.get())
        } finally {
            releaseProbe.countDown()
            discovery.stopDiscovery()
        }
    }

    @Test
    fun api34PortProbeRejected_schedulesSingleRetryNoDoubleRetryWithTimeoutAndVerifiedPortClearsBudget() {
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {}
        )
        fun newCb() = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {}
            override fun onServiceLost() {}
            override fun onServiceInfoCallbackUnregistered() {}
        }
        try {
            discovery.recordServiceFound("svcProbeRetry", isPairing = true, epoch = 0L)
            val cb1 = newCb()
            discovery.putCallbackForTest("svcProbeRetry", cb1)
            val timeoutRetryLatch = CountDownLatch(1)
            discovery.registerModernCallbackTimeoutForTest("svcProbeRetry", cb1, isPairing = true, timeoutMs = 150L) {
                timeoutRetryLatch.countDown()
            }

            val retryCount = java.util.concurrent.atomic.AtomicInteger(0)
            val unregisterCount = java.util.concurrent.atomic.AtomicInteger(0)
            val retryLatch = CountDownLatch(1)

            // First rejected probe atomically claims callback, cancels timeout, unregisters once, and schedules 1 retry.
            discovery.handleModernPairingProbeOutcome(
                serviceKey = "svcProbeRetry",
                callback = cb1,
                accepted = false,
                epoch = 0L,
                unregisterCallback = { unregisterCount.incrementAndGet() },
                retryAction = {
                    retryCount.incrementAndGet()
                    retryLatch.countDown()
                }
            )
            // Second rejected probe on the SAME callback must NOT schedule a duplicate retry or unregister again.
            discovery.handleModernPairingProbeOutcome(
                serviceKey = "svcProbeRetry",
                callback = cb1,
                accepted = false,
                epoch = 0L,
                unregisterCallback = { unregisterCount.incrementAndGet() },
                retryAction = { retryCount.incrementAndGet() }
            )

            assertEquals(1, unregisterCount.get())
            assertEquals(1, discovery.getModernCallbackRetryAttemptsForTest("svcProbeRetry"))
            assertTrue("Rejected port probe must trigger bounded retry", retryLatch.await(2, TimeUnit.SECONDS))
            assertFalse("Armed first-update timeout must be cancelled after rejected probe", timeoutRetryLatch.await(250, TimeUnit.MILLISECONDS))
            assertEquals("Must schedule at most one retry per callback registration", 1, retryCount.get())

            // Later verified outcome on replacement callback clears retry budget and timers cleanly.
            val cb2 = newCb()
            discovery.putCallbackForTest("svcProbeRetry", cb2)
            discovery.handleModernPairingProbeOutcome(
                serviceKey = "svcProbeRetry",
                callback = cb2,
                accepted = true,
                epoch = 0L,
                retryAction = {}
            )
            assertEquals(0, discovery.getModernCallbackRetryAttemptsForTest("svcProbeRetry"))

            // Rejection after stopDiscovery schedules nothing.
            val afterStopFired = CountDownLatch(1)
            discovery.stopDiscovery()
            discovery.handleModernPairingProbeOutcome(
                serviceKey = "svcProbeRetry",
                callback = cb2,
                accepted = false,
                epoch = 0L,
                retryAction = { afterStopFired.countDown() }
            )
            assertFalse(afterStopFired.await(800, TimeUnit.MILLISECONDS))
        } finally {
            discovery.stopDiscovery()
        }
    }

    @Test
    fun startSingleChannelDiscovery_transientExceptionRetriesUntilBudgetExhausted_securityExceptionIsImmediateTerminal() {
        var pairingFailedCount = 0
        val discovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            onPairingDiscoveryFailed = { pairingFailedCount++ }
        )
        try {
            // Transient exception on attempts 1..3 schedules retry without firing terminal failure.
            for (attempt in 1..AdbMdnsDiscovery.MAX_START_DISCOVERY_RETRIES) {
                val started = discovery.startSingleChannelDiscoveryForTest(isPairing = true, epoch = 0L) {
                    throw IllegalStateException("transient nsd error #$attempt")
                }
                assertFalse(started)
                assertEquals("Should not terminate while retry budget remains (attempt=$attempt)", 0, pairingFailedCount)
            }
            // Attempt 4 exhausts budget and fires terminal failure once.
            val exhausted = discovery.startSingleChannelDiscoveryForTest(isPairing = true, epoch = 0L) {
                throw IllegalStateException("transient nsd error #4")
            }
            assertFalse(exhausted)
            assertEquals(1, pairingFailedCount)
        } finally {
            discovery.stopDiscovery()
        }

        // SecurityException must terminate immediately without waiting for retries.
        var securityFailedCount = 0
        val secDiscovery = AdbMdnsDiscovery(
            context = fakeContext(),
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {},
            onPairingDiscoveryFailed = { securityFailedCount++ }
        )
        try {
            val started = secDiscovery.startSingleChannelDiscoveryForTest(isPairing = true, epoch = 0L) {
                throw SecurityException("missing permission")
            }
            assertFalse(started)
            assertEquals(1, securityFailedCount)
        } finally {
            secDiscovery.stopDiscovery()
        }
    }

    @Test
    fun isPortActuallyListening_returnsFalseAfterExhaustingAllAttempts() {
        val candidateHosts = LocalAdbEndpointPolicy.filterAllowedHosts(
            candidates = listOf(LocalAdbEndpointPolicy.LOOPBACK_IPV4, "192.168.1.42"),
            localAddressesProvider = { setOf("192.168.1.42") }
        )
        var calls = 0
        val result = AdbMdnsDiscovery.isPortActuallyListening(
            port = 37123,
            host = "192.168.1.42",
            localAddressesProvider = { setOf("192.168.1.42") },
            maxAttempts = 3,
            retryDelayMs = 0L,
            singleProbe = { _, _, _ ->
                calls++
                false
            }
        )
        assertFalse(result)
        assertEquals(3 * candidateHosts.size, calls)
    }

    @Test
    fun computeStartRetryDelayMs_usesLinearBackoffUpToMaxRetriesThenReturnsNull() {
        assertEquals(null, AdbMdnsDiscovery.computeStartRetryDelayMs(0))
        assertEquals(1_000L, AdbMdnsDiscovery.computeStartRetryDelayMs(1))
        assertEquals(2_000L, AdbMdnsDiscovery.computeStartRetryDelayMs(2))
        assertEquals(3_000L, AdbMdnsDiscovery.computeStartRetryDelayMs(3))
        assertEquals(null, AdbMdnsDiscovery.computeStartRetryDelayMs(4))
    }
}
