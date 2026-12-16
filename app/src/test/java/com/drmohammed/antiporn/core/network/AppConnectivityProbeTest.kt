package com.drmohammed.antiporn.core.network

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import com.drmohammed.antiporn.core.network.dns.LinkIpFamilies
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ConnectException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AppConnectivityProbeTest {

    private val fakeContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    @Before
    fun setUp() {
        AppConnectivityProbe.resetForTesting()
        AppNetworkHealthMonitor.resetForTesting()
        DataSaverGuard.resetForTesting()
        DataSaverGuard.restrictStatusOverride = { ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED }
    }

    @After
    fun tearDown() {
        AppConnectivityProbe.resetForTesting()
        AppNetworkHealthMonitor.resetForTesting()
        DataSaverGuard.resetForTesting()
    }

    @Test
    fun selectProbeEndpointsHandlesIpv4Ipv6AndDualStack() {
        assertEquals(
            listOf("2606:4700:4700::1113", "2001:4860:4860::8888"),
            AppConnectivityProbe.selectProbeEndpoints(LinkIpFamilies(hasIpv4 = false, hasIpv6 = true))
        )
        assertEquals(
            listOf("1.1.1.3", "8.8.8.8"),
            AppConnectivityProbe.selectProbeEndpoints(LinkIpFamilies(hasIpv4 = true, hasIpv6 = false))
        )
        assertEquals(
            listOf("1.1.1.3", "8.8.8.8", "2606:4700:4700::1113", "2001:4860:4860::8888"),
            AppConnectivityProbe.selectProbeEndpoints(LinkIpFamilies(hasIpv4 = true, hasIpv6 = true))
        )
    }

    @Test
    fun probeClearsFailureStateOnFirstSuccessAndFallsBackToSecondEndpoint() = runBlocking {
        AppNetworkHealthMonitor.onNetworkStateChanged(
            validated = true,
            captive = false,
            metered = false,
            blocked = true,
            externalVpn = false,
            transport = "WIFI",
            context = fakeContext
        )

        val attemptedHosts = CopyOnWriteArrayList<String>()
        AppConnectivityProbe.socketConnectOverride = { host, port, timeoutMs ->
            assertEquals(443, port)
            assertEquals(2000, timeoutMs)
            attemptedHosts += host
            if (host == "1.1.1.3") {
                throw ConnectException("refused")
            }
        }

        val ok = AppConnectivityProbe.probeAndUpdateHealth(fakeContext)
        assertTrue(ok)
        assertEquals(listOf("1.1.1.3", "8.8.8.8"), attemptedHosts.toList())
        assertNull(AppNetworkHealthMonitor.state.value.activeIssue)
        assertFalse(AppNetworkHealthMonitor.state.value.isBlockedByOs)
    }

    @Test
    fun probeReportsManualRecheckFailureWhenAllEndpointsFail() = runBlocking {
        val attemptedHosts = CopyOnWriteArrayList<String>()
        AppConnectivityProbe.socketConnectOverride = { host, _, _ ->
            attemptedHosts += host
            throw ConnectException("EACCES")
        }

        val ok = AppConnectivityProbe.probeAndUpdateHealth(fakeContext)
        assertFalse(ok)
        assertEquals(listOf("1.1.1.3", "8.8.8.8"), attemptedHosts.toList())
        assertEquals("manual_recheck", AppNetworkHealthMonitor.state.value.lastFailureSource)
    }

    @Test
    fun probeDeduplicatesConcurrentCalls() = runBlocking {
        val enteredFirst = CountDownLatch(1)
        val releaseFirst = CompletableDeferred<Unit>()
        val callCount = AtomicInteger(0)

        AppConnectivityProbe.socketConnectOverride = { _, _, _ ->
            callCount.incrementAndGet()
            enteredFirst.countDown()
            runBlocking { releaseFirst.await() }
        }

        val first = async(Dispatchers.Default) {
            AppConnectivityProbe.probeAndUpdateHealth(fakeContext)
        }
        assertTrue(enteredFirst.await(2, TimeUnit.SECONDS))

        val second = AppConnectivityProbe.probeAndUpdateHealth(fakeContext)
        assertFalse(second)
        assertEquals(1, callCount.get())

        releaseFirst.complete(Unit)
        assertTrue(first.await())
    }
}
