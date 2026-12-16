package com.drmohammed.antiporn.core.network

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor.NetworkHealthIssue
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor.PostUpdateBootState
import com.drmohammed.antiporn.core.network.dns.WifiRecoveryNotice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ConnectException
import java.net.SocketException
import java.util.concurrent.atomic.AtomicLong

class AppNetworkHealthMonitorTest {

    private val fakeContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private val elapsedClock = AtomicLong(10_000L)
    private val wallClock = AtomicLong(1_700_000_000_000L)

    @Before
    fun setUp() {
        AppNetworkHealthMonitor.resetForTesting()
        DataSaverGuard.resetForTesting()
        DataSaverGuard.restrictStatusOverride = { ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED }
        AppNetworkHealthMonitor.elapsedClockMs = { elapsedClock.get() }
        AppNetworkHealthMonitor.wallClockMs = { wallClock.get() }
        AppNetworkHealthMonitor.isHisnVpnActiveProvider = { false }
        AppNetworkHealthMonitor.wifiRecoveryIssueProvider = { null }
        AppNetworkHealthMonitor.postUpdateBootStateProvider = {
            PostUpdateBootState(lastOtaBootCount = -1, lastOtaTimestampMs = 0L, currentBootCount = 10)
        }
    }

    @After
    fun tearDown() {
        AppNetworkHealthMonitor.resetForTesting()
        DataSaverGuard.resetForTesting()
    }

    @Test
    fun postUpdateUidLockoutTriggersOnSameBootWithExplicitEaccesOrTwoHostsFastRefusal() {
        AppNetworkHealthMonitor.postUpdateBootStateProvider = {
            PostUpdateBootState(
                lastOtaBootCount = 42,
                lastOtaTimestampMs = wallClock.get() - 60_000L,
                currentBootCount = 42
            )
        }
        AppNetworkHealthMonitor.onNetworkStateChanged(
            validated = true,
            captive = false,
            metered = false,
            blocked = false,
            externalVpn = false,
            transport = "WIFI",
            context = fakeContext
        )

        // Single host fast refusal is not enough
        val first = AppNetworkHealthMonitor.reportOutboundFailure(
            context = fakeContext,
            source = "doh",
            error = ConnectException("refused"),
            elapsedMs = 15L,
            host = "1.1.1.3"
        )
        assertNull(first.activeIssue)
        assertTrue(first.isPostUpdateSameBoot)

        // Second independent host fast refusal triggers POST_UPDATE_UID_LOCKOUT
        val second = AppNetworkHealthMonitor.reportOutboundFailure(
            context = fakeContext,
            source = "dot",
            error = ConnectException("refused"),
            elapsedMs = 20L,
            host = "9.9.9.9"
        )
        assertEquals(NetworkHealthIssue.POST_UPDATE_UID_LOCKOUT, second.activeIssue)

        // Outbound success clears it immediately
        val cleared = AppNetworkHealthMonitor.reportOutboundSuccess("doh", fakeContext)
        assertNull(cleared.activeIssue)
    }

    @Test
    fun externalVpnConflictTakesPriorityOverDataSaverAndClearsOnSuccess() {
        DataSaverGuard.restrictStatusOverride = { ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED }
        AppNetworkHealthMonitor.onNetworkStateChanged(
            validated = true,
            captive = false,
            metered = false,
            blocked = false,
            externalVpn = true,
            transport = "WIFI",
            context = fakeContext
        )

        val snap = AppNetworkHealthMonitor.reportOutboundFailure(
            context = fakeContext,
            source = "ota",
            error = SocketException("EPERM"),
            elapsedMs = 12L,
            host = "ota.example.com"
        )
        assertEquals(NetworkHealthIssue.EXTERNAL_VPN_CONFLICT, snap.activeIssue)
        assertEquals("EPERM", snap.lastErrno)

        // Outbound success clears EXTERNAL_VPN_CONFLICT and falls through to DATA_SAVER_BLOCKED
        val afterSuccess = AppNetworkHealthMonitor.reportOutboundSuccess("ota", fakeContext)
        assertEquals(NetworkHealthIssue.DATA_SAVER_BLOCKED, afterSuccess.activeIssue)
    }

    @Test
    fun dataSaverBlockedTakesPriorityOverOemFirewallBlockedRegardlessOfMetered() {
        DataSaverGuard.restrictStatusOverride = { ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED }
        AppNetworkHealthMonitor.onNetworkStateChanged(
            validated = true,
            captive = false,
            metered = false, // Wi-Fi unmetered
            blocked = true,
            externalVpn = false,
            transport = "WIFI",
            context = fakeContext
        )
        assertEquals(NetworkHealthIssue.DATA_SAVER_BLOCKED, AppNetworkHealthMonitor.state.value.activeIssue)

        // Disable Data Saver -> OEM_FIREWALL_BLOCKED surfaces
        DataSaverGuard.restrictStatusOverride = { ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED }
        val snap = AppNetworkHealthMonitor.evaluate(fakeContext)
        assertEquals(NetworkHealthIssue.OEM_FIREWALL_BLOCKED, snap.activeIssue)
    }

    @Test
    fun dnsUncertainIsLowestPriorityAndTelemetryDescribesSnapshot() {
        AppNetworkHealthMonitor.wifiRecoveryIssueProvider = { WifiRecoveryNotice.Issue.UNCERTAIN }
        AppNetworkHealthMonitor.onNetworkStateChanged(
            validated = false,
            captive = false,
            metered = true,
            blocked = false,
            externalVpn = false,
            transport = "CELLULAR",
            context = fakeContext
        )
        val snap = AppNetworkHealthMonitor.state.value
        assertEquals(NetworkHealthIssue.DNS_UNCERTAIN, snap.activeIssue)
        val telemetry = AppNetworkHealthMonitor.describeForTelemetry(fakeContext)
        assertTrue(telemetry.contains("issue=DNS_UNCERTAIN"))
        assertTrue(telemetry.contains("transport=CELLULAR"))
        assertTrue(telemetry.contains("metered=true"))
    }

    @Test
    fun transportChangeResetsStaleFailureAndFastRefusalEvidence() {
        AppNetworkHealthMonitor.postUpdateBootStateProvider = {
            PostUpdateBootState(
                lastOtaBootCount = 42,
                lastOtaTimestampMs = wallClock.get() - 60_000L,
                currentBootCount = 42
            )
        }
        AppNetworkHealthMonitor.onNetworkStateChanged(
            validated = true,
            captive = false,
            metered = false,
            blocked = false,
            externalVpn = false,
            transport = "WIFI",
            context = fakeContext
        )

        val wifiFail = AppNetworkHealthMonitor.reportOutboundFailure(
            context = fakeContext,
            source = "doh",
            error = SocketException("EACCES"),
            elapsedMs = 10L,
            host = "1.1.1.3"
        )
        assertEquals(NetworkHealthIssue.POST_UPDATE_UID_LOCKOUT, wifiFail.activeIssue)
        assertEquals("doh", wifiFail.lastFailureSource)
        assertEquals("EACCES", wifiFail.lastErrno)

        // Same-transport update preserves failure state
        val sameTransport = AppNetworkHealthMonitor.onNetworkStateChanged(
            validated = true,
            captive = false,
            metered = false,
            blocked = false,
            externalVpn = false,
            transport = "WIFI",
            context = fakeContext
        )
        assertEquals(NetworkHealthIssue.POST_UPDATE_UID_LOCKOUT, sameTransport.activeIssue)

        // Switching WIFI -> CELLULAR resets stale failure state and fast refusal hosts
        val switched = AppNetworkHealthMonitor.onNetworkStateChanged(
            validated = true,
            captive = false,
            metered = true,
            blocked = false,
            externalVpn = false,
            transport = "CELLULAR",
            context = fakeContext
        )
        assertNull(switched.activeIssue)
        assertNull(switched.lastFailureSource)
        assertNull(switched.lastErrno)

        // Single fast refusal on CELLULAR must not combine with cleared WIFI host
        val singleCellRefusal = AppNetworkHealthMonitor.reportOutboundFailure(
            context = fakeContext,
            source = "doh",
            error = ConnectException("refused"),
            elapsedMs = 10L,
            host = "8.8.8.8"
        )
        assertNull(singleCellRefusal.activeIssue)
    }
}
