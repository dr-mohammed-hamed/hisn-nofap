package com.drmohammed.antiporn.provisioning

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.provisioning.engine.AdbMdnsDiscovery
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.provisioning.engine.PairingHandshakeProof
import com.drmohammed.antiporn.provisioning.engine.SerialResolveCoordinator
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.drmohammed.antiporn.provisioning.service.AdbPairingPromptState
import com.drmohammed.antiporn.provisioning.ui.SplitScreenGuideDialogHelper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for Wireless Debugging provisioning flow helpers:
 * 1. Smart pairing code sanitization (ASCII, Arabic, Persian numerals, stripping noise).
 * 2. Active port liveness probe (ServerSocket bind test for stale cache elimination).
 * 3. OEM manufacturer detection helpers.
 */
class ProvisioningFlowUnitTest {

    @Test
    fun testSanitizePairingCode_nullOrBlank() {
        assertEquals("", PairingCodeReceiver.sanitizePairingCode(null))
        assertEquals("", PairingCodeReceiver.sanitizePairingCode(""))
        assertEquals("", PairingCodeReceiver.sanitizePairingCode("   "))
    }

    @Test
    fun testSanitizePairingCode_standardAscii() {
        assertEquals("123456", PairingCodeReceiver.sanitizePairingCode("123456"))
        assertEquals("098765", PairingCodeReceiver.sanitizePairingCode("098765"))
    }

    @Test
    fun testSanitizePairingCode_easternArabicNumerals() {
        // ١ ٢ ٣ ٤ ٥ ٦ -> 1 2 3 4 5 6
        assertEquals("123456", PairingCodeReceiver.sanitizePairingCode("١٢٣٤٥٦"))
        assertEquals("078912", PairingCodeReceiver.sanitizePairingCode("٠٧٨٩١٢"))
    }

    @Test
    fun testSanitizePairingCode_persianNumerals() {
        // ۱ ۲ ۳ ۴ ۵ ۶ -> 1 2 3 4 5 6
        assertEquals("123456", PairingCodeReceiver.sanitizePairingCode("۱۲۳۴۵۶"))
        assertEquals("078912", PairingCodeReceiver.sanitizePairingCode("۰۷۸۹۱۲"))
    }

    @Test
    fun testSanitizePairingCode_withNoiseAndWhitespace() {
        assertEquals("123456", PairingCodeReceiver.sanitizePairingCode(" 12 - 34 - 56 "))
        assertEquals("123456", PairingCodeReceiver.sanitizePairingCode("Code: 123456."))
        assertEquals("123456", PairingCodeReceiver.sanitizePairingCode("١٢ - ٣٤ ٥٦"))
    }

    @Test
    fun testIsPortActuallyListening_invalidPorts() {
        assertFalse(AdbMdnsDiscovery.isPortActuallyListening(0))
        assertFalse(AdbMdnsDiscovery.isPortActuallyListening(-1))
        assertFalse(AdbMdnsDiscovery.isPortActuallyListening(70000))
    }

    @Test
    fun testIsPortActuallyListening_activeVsDeadPort() {
        // Spin up a temporary ServerSocket on an ephemeral port
        val server = ServerSocket(0)
        val port = server.localPort
        try {
            // When server is listening, binding should fail (EADDRINUSE) -> returns true!
            assertTrue("Active socket must report listening=true", AdbMdnsDiscovery.isPortActuallyListening(port))
        } finally {
            server.close()
        }

        // When closed, connect probe must fail -> returns false (nothing is listening)!
        assertFalse("Closed socket must report listening=false", AdbMdnsDiscovery.isPortActuallyListening(port))
        assertFalse(
            "Closed socket with unreachable fallback host must report listening=false",
            AdbMdnsDiscovery.isPortActuallyListening(port, "127.0.0.1")
        )
    }

    @Test
    fun testPromotionTimeoutMs_extendsTo90sOnAndroid11Only() {
        assertEquals(90_000L, DeviceOwnerPromoter.promotionTimeoutMs(30))
        assertEquals(65_000L, DeviceOwnerPromoter.promotionTimeoutMs(31))
        assertEquals(65_000L, DeviceOwnerPromoter.promotionTimeoutMs(34))
        assertEquals(65_000L, DeviceOwnerPromoter.promotionTimeoutMs(29))
    }

    @Test
    fun testOemHelper_manufacturerChecks() {
        // Check OEM helper manufacturer string logic
        val manufacturer = OemProvisioningHelper.manufacturer
        // Just verify it doesn't throw and returns lower case
        assertEquals(manufacturer.lowercase(), manufacturer)
    }

    @Test
    fun testSanitizeDnsHostForAdb_acceptsValidHostsAndRejectsMalformedOrInjectionPayloads() {
        val fallback = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST

        // Valid hostnames (including leading/trailing whitespace trimming)
        assertEquals("family.cloudflare-dns.com", DeviceOwnerPromoter.sanitizeDnsHostForAdb("family.cloudflare-dns.com"))
        assertEquals(
            "family-filter-dns.cleanbrowsing.org",
            DeviceOwnerPromoter.sanitizeDnsHostForAdb("  family-filter-dns.cleanbrowsing.org  ")
        )
        assertEquals("a.b", DeviceOwnerPromoter.sanitizeDnsHostForAdb("a.b"))

        // Malformed & shell-injection payloads must fall back safely
        val invalidInputs = listOf(
            null,
            "",
            "   ",
            "localhost",
            ".family.cloudflare-dns.com",
            "family.cloudflare-dns.com.",
            "-bad.example.com",
            "bad-.example.com",
            "foo..bar.com",
            "foo.-bar.com",
            "family.cloudflare-dns.com; rm -rf /",
            "family.cloudflare-dns.com && id",
            "$(whoami).example.com",
            "`id`.example.com",
            "bad host.example.com",
            "${"a".repeat(64)}.example.com",
            ("${"a".repeat(50)}.").repeat(6) + "com"
        )
        for (invalid in invalidInputs) {
            assertEquals(
                "Invalid host '$invalid' must fall back to Cloudflare Family DNS",
                fallback,
                DeviceOwnerPromoter.sanitizeDnsHostForAdb(invalid)
            )
        }
    }

    @Test
    fun testSerialResolveCoordinator_timeoutAdvancesQueueAndIgnoresLateCallback() {
        val dispatched = mutableListOf<String>()
        lateinit var firstAttempt: SerialResolveCoordinator.ResolveAttemptHandle
        val secondLatch = CountDownLatch(1)
        val thirdLatch = CountDownLatch(1)

        val coordinator = SerialResolveCoordinator<String>(
            timeoutMs = 120L,
            busyRetryDelayMs = 50L,
            labelOf = { it }
        ) { item, attempt ->
            dispatched.add(item)
            when (item) {
                "first" -> firstAttempt = attempt // stall until timeout
                "second" -> secondLatch.countDown() // hold without finishing until late callback test
                "third" -> {
                    if (attempt.tryClaim()) {
                        attempt.finishClaimed(scheduleBusyRetry = false)
                    }
                    thirdLatch.countDown()
                }
            }
        }
        try {
            coordinator.enqueue("first")
            coordinator.enqueue("second")
            assertTrue("Second item must dispatch after first times out", secondLatch.await(2, TimeUnit.SECONDS))
            // Late completion from timed-out 'first' must NOT claim ownership or corrupt 'second'
            assertFalse("Timed-out first attempt must fail tryClaim()", firstAttempt.tryClaim())
            assertFalse("Third item must wait until active 'second' finishes", thirdLatch.await(150, TimeUnit.MILLISECONDS))
            assertEquals(listOf("first", "second"), dispatched)
        } finally {
            coordinator.stopAndClear()
        }
    }

    @Test
    fun testSerialResolveCoordinator_busyFailureRetriesOnceAndStopsOnClear() {
        val attempts = AtomicInteger(0)
        val doneLatch = CountDownLatch(1)
        val coordinator = SerialResolveCoordinator<String>(
            timeoutMs = 2_000L,
            busyRetryDelayMs = 60L,
            labelOf = { it }
        ) { _, attempt ->
            attempts.incrementAndGet()
            if (attempt.tryClaim()) {
                attempt.finishClaimed(scheduleBusyRetry = true)
            }
            if (attempts.get() >= 2) doneLatch.countDown()
        }
        try {
            coordinator.enqueue("svc")
            assertTrue("Busy failure must retry once", doneLatch.await(2, TimeUnit.SECONDS))
            Thread.sleep(150L)
            assertEquals("Must only retry once after FAILURE_ALREADY_ACTIVE", 2, attempts.get())
        } finally {
            coordinator.stopAndClear()
        }
    }

    @Test
    fun testDeviceOwnerPromoter_candidateHostIsolationAndPairFallback() = runBlocking {
        AdbMdnsDiscovery.lastDiscoveredPairingHost = "192.168.1.50"
        AdbMdnsDiscovery.lastDiscoveredConnectHost = "192.168.1.60"
        AdbMdnsDiscovery.lastDiscoveredHost = "192.168.1.60"
        val localProvider = { setOf("192.168.1.50", "192.168.1.60") }
        try {
            assertEquals(
                listOf("127.0.0.1", "192.168.1.50", "192.168.1.60"),
                DeviceOwnerPromoter.pairingCandidateHosts(localAddressesProvider = localProvider)
            )
            assertEquals(
                listOf("127.0.0.1", "192.168.1.60"),
                DeviceOwnerPromoter.connectCandidateHosts(localAddressesProvider = localProvider)
            )
            // Remote non-local IP must be filtered out
            assertEquals(
                listOf("127.0.0.1"),
                DeviceOwnerPromoter.pairingCandidateHosts(
                    pairingHost = "10.99.99.99",
                    legacyHost = "evil.example.com",
                    localAddressesProvider = localProvider
                )
            )

            // Transport ConnectException falls back to pairing host and succeeds
            val triedTransport = mutableListOf<String>()
            val proof = DeviceOwnerPromoter.pairWithHostFallback(37111, "123456", localAddressesProvider = localProvider) { host, _, _ ->
                triedTransport.add(host)
                if (host == "127.0.0.1") {
                    Result.failure(ConnectException("Connection refused"))
                } else {
                    Result.success(PairingHandshakeProof.Verified)
                }
            }
            assertEquals(PairingHandshakeProof.Verified, proof)
            assertEquals(listOf("127.0.0.1", "192.168.1.50"), triedTransport)

            // Non-transport SPAKE2 auth failure must NOT retry wrong pairing code on other hosts
            val triedAuthFail = mutableListOf<String>()
            var threwAuth = false
            try {
                DeviceOwnerPromoter.pairWithHostFallback(37111, "000000", localAddressesProvider = localProvider) { host, _, _ ->
                    triedAuthFail.add(host)
                    Result.failure(IllegalStateException("SPAKE2 authentication failed"))
                }
            } catch (_: IllegalStateException) {
                threwAuth = true
            }
            assertTrue(threwAuth)
            assertEquals(listOf("127.0.0.1"), triedAuthFail)
        } finally {
            AdbMdnsDiscovery.lastDiscoveredPairingHost = null
            AdbMdnsDiscovery.lastDiscoveredConnectHost = null
            AdbMdnsDiscovery.lastDiscoveredHost = null
        }
    }

    @Test
    fun testAdbMdnsDiscovery_safeCallbackExecutorAfterStopDiscovery_doesNotThrowOrRun() {
        val dummyContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = null
        }
        val discovery = AdbMdnsDiscovery(
            context = dummyContext,
            onPairingPortDiscovered = {},
            onConnectPortDiscovered = {}
        )
        val liveExecutor = discovery.initProbeExecutorForTest()
        val initialExecutor = discovery.createSafeCallbackExecutor(0L)

        // Active epoch executes normally and swallows callback runtime exceptions
        val ranLatch = CountDownLatch(1)
        initialExecutor.execute {
            ranLatch.countDown()
            throw IllegalStateException("simulated callback failure")
        }
        assertTrue("Active epoch callback must run", ranLatch.await(2, TimeUnit.SECONDS))

        // stopDiscovery shuts down live probeExecutor and increments epoch
        discovery.stopDiscovery()
        assertTrue("probeExecutor must be shut down after stopDiscovery()", liveExecutor.isShutdown)

        val executedAfterStop = AtomicBoolean(false)
        initialExecutor.execute { executedAfterStop.set(true) }
        discovery.createSafeCallbackExecutor(1L).execute { executedAfterStop.set(true) }
        assertFalse("Callback must not run after stopDiscovery()", executedAfterStop.get())

        // Even after starting a new session (isStopped = false), stale epoch 0L remains blocked
        val restartedExecutor = discovery.initProbeExecutorForTest()
        try {
            initialExecutor.execute { executedAfterStop.set(true) }
            assertFalse("Stale epoch callback must not run after restart", executedAfterStop.get())
        } finally {
            restartedExecutor.shutdownNow()
        }
    }

    @Test
    fun testAdbPairingPromptState_unsubmittedPortCaptureCountLifecycle() {
        val state = AdbPairingPromptState()
        assertEquals(0, state.currentUnsubmittedCaptureCount())

        val first = state.onPairingPortDiscovered(37001)
        assertTrue(first.shouldPrompt)
        assertEquals(1, first.unsubmittedPortCaptureCount)
        assertEquals(1, state.currentUnsubmittedCaptureCount())

        // Duplicate same port must NOT increment count
        val duplicate = state.onPairingPortDiscovered(37001)
        assertFalse(duplicate.shouldPrompt)
        assertEquals(1, duplicate.unsubmittedPortCaptureCount)
        assertEquals(1, state.currentUnsubmittedCaptureCount())

        // Distinct port increments count
        val second = state.onPairingPortDiscovered(37002)
        assertTrue(second.shouldPrompt)
        assertEquals(2, second.unsubmittedPortCaptureCount)
        assertEquals(2, state.currentUnsubmittedCaptureCount())

        // tryBeginPromotion resets count
        assertTrue(state.tryBeginPromotion())
        assertEquals(0, state.currentUnsubmittedCaptureCount())

        // markPromotionSuccess resets count (simulate failure/new capture before success)
        state.markStickyOutcome(37002)
        val third = state.onPairingPortDiscovered(37003)
        assertTrue(third.shouldPrompt)
        assertEquals(1, state.currentUnsubmittedCaptureCount())
        state.markPromotionSuccess()
        assertEquals(0, state.currentUnsubmittedCaptureCount())

        // External promotion active suppresses prompt & count increment
        val duringExternal = state.onPairingPortDiscovered(37005, isExternalPromotionActive = true)
        assertFalse(duringExternal.shouldPrompt)
        assertEquals(0, duringExternal.unsubmittedPortCaptureCount)

        // reset() resets count
        state.onPairingPortDiscovered(37004)
        assertEquals(1, state.currentUnsubmittedCaptureCount())
        state.reset()
        assertEquals(0, state.currentUnsubmittedCaptureCount())
    }

    @Test
    fun testSplitScreenGuideDialogHelper_resolveGuideMessageRes() {
        assertEquals(
            R.string.provisioning_split_guide_desc_realme,
            SplitScreenGuideDialogHelper.resolveGuideMessageRes(
                isXiaomi = false,
                isRealmeOrOppo = true,
                isSamsung = false
            )
        )
        assertEquals(
            R.string.provisioning_split_guide_desc_xiaomi,
            SplitScreenGuideDialogHelper.resolveGuideMessageRes(
                isXiaomi = true,
                isRealmeOrOppo = false,
                isSamsung = false
            )
        )
        assertEquals(
            R.string.provisioning_split_guide_desc_samsung,
            SplitScreenGuideDialogHelper.resolveGuideMessageRes(
                isXiaomi = false,
                isRealmeOrOppo = false,
                isSamsung = true
            )
        )
        assertEquals(
            R.string.provisioning_split_guide_desc_generic,
            SplitScreenGuideDialogHelper.resolveGuideMessageRes(
                isXiaomi = false,
                isRealmeOrOppo = false,
                isSamsung = false
            )
        )
    }
}
