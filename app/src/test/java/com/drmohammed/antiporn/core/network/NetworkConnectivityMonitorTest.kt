package com.drmohammed.antiporn.core.network

import android.content.Context
import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NetworkConnectivityMonitorTest {

    private val fakeContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    @Before
    fun setUp() {
        NetworkConnectivityMonitor.resetForTesting()
    }

    @After
    fun tearDown() {
        NetworkConnectivityMonitor.resetForTesting()
    }

    @Test
    fun evaluateOnline_returnsTrue_whenActiveNetworkIsValidatedNonCaptive() {
        val snapshot = NetworkConnectivityMonitor.NetworkSnapshot(
            hasActiveInternet = true,
            isActiveValidated = true,
            isActiveCaptivePortal = false,
            hasPhysicalInternet = false,
            isPhysicalValidated = false,
            isPhysicalCaptivePortal = false
        )
        assertTrue(NetworkConnectivityMonitor.evaluateOnline(snapshot, isCurfewBlackholeActive = false))
    }

    @Test
    fun evaluateOnline_returnsTrue_whenActiveIsUnvalidatedVpnButPhysicalIsValidated() {
        val snapshot = NetworkConnectivityMonitor.NetworkSnapshot(
            hasActiveInternet = true,
            isActiveValidated = false,
            isActiveCaptivePortal = false,
            hasPhysicalInternet = true,
            isPhysicalValidated = true,
            isPhysicalCaptivePortal = false
        )
        assertTrue(NetworkConnectivityMonitor.evaluateOnline(snapshot, isCurfewBlackholeActive = false))
        assertTrue(NetworkConnectivityMonitor.evaluateOnline(snapshot, isCurfewBlackholeActive = true))
    }

    @Test
    fun evaluateOnline_returnsTrueDuringCurfewBlackhole_whenPhysicalHasInternetButLacksValidatedFlag() {
        val snapshot = NetworkConnectivityMonitor.NetworkSnapshot(
            hasActiveInternet = true,
            isActiveValidated = false,
            isActiveCaptivePortal = false,
            hasPhysicalInternet = true,
            isPhysicalValidated = false,
            isPhysicalCaptivePortal = false
        )
        assertTrue(NetworkConnectivityMonitor.evaluateOnline(snapshot, isCurfewBlackholeActive = true))
    }

    @Test
    fun evaluateOnline_returnsFalseOutsideCurfewBlackhole_whenPhysicalLacksValidatedFlag() {
        val snapshot = NetworkConnectivityMonitor.NetworkSnapshot(
            hasActiveInternet = true,
            isActiveValidated = false,
            isActiveCaptivePortal = false,
            hasPhysicalInternet = true,
            isPhysicalValidated = false,
            isPhysicalCaptivePortal = false
        )
        assertFalse(NetworkConnectivityMonitor.evaluateOnline(snapshot, isCurfewBlackholeActive = false))
    }

    @Test
    fun evaluateOnline_returnsFalse_whenPhysicalIsCaptivePortalEvenDuringCurfewBlackhole() {
        val snapshot = NetworkConnectivityMonitor.NetworkSnapshot(
            hasActiveInternet = false,
            isActiveValidated = false,
            isActiveCaptivePortal = false,
            hasPhysicalInternet = true,
            isPhysicalValidated = false,
            isPhysicalCaptivePortal = true
        )
        assertFalse(NetworkConnectivityMonitor.evaluateOnline(snapshot, isCurfewBlackholeActive = true))
    }

    @Test
    fun evaluateOnline_returnsFalse_whenDeviceIsPhysicallyOfflineEvenDuringCurfewBlackhole() {
        val snapshot = NetworkConnectivityMonitor.NetworkSnapshot(
            hasActiveInternet = false,
            isActiveValidated = false,
            isActiveCaptivePortal = false,
            hasPhysicalInternet = false,
            isPhysicalValidated = false,
            isPhysicalCaptivePortal = false
        )
        assertFalse(NetworkConnectivityMonitor.evaluateOnline(snapshot, isCurfewBlackholeActive = true))
    }

    @Test
    fun isOnlineNow_usesBlackholeProviderAndSnapshotOverride() {
        NetworkConnectivityMonitor.snapshotProviderOverride = {
            NetworkConnectivityMonitor.NetworkSnapshot(
                hasActiveInternet = true,
                isActiveValidated = false,
                isActiveCaptivePortal = false,
                hasPhysicalInternet = true,
                isPhysicalValidated = false,
                isPhysicalCaptivePortal = false
            )
        }
        NetworkConnectivityMonitor.curfewBlackholeActiveProvider = { true }
        assertTrue(NetworkConnectivityMonitor.isOnlineNow(fakeContext))

        NetworkConnectivityMonitor.curfewBlackholeActiveProvider = { false }
        assertFalse(NetworkConnectivityMonitor.isOnlineNow(fakeContext))
    }

    @Test
    fun evaluateOnline_skipsFastPath_whenActiveNetworkHasCaptivePortalFlag() {
        val snapshot = NetworkConnectivityMonitor.NetworkSnapshot(
            hasActiveInternet = true,
            isActiveValidated = true,
            isActiveCaptivePortal = true,
            hasPhysicalInternet = false,
            isPhysicalValidated = false,
            isPhysicalCaptivePortal = false
        )
        assertFalse(NetworkConnectivityMonitor.evaluateOnline(snapshot, isCurfewBlackholeActive = false))
        assertFalse(NetworkConnectivityMonitor.evaluateOnline(snapshot, isCurfewBlackholeActive = true))
    }

    @Test
    fun isOnlineNow_failsClosedToFalse_whenSnapshotProviderThrows() {
        NetworkConnectivityMonitor.snapshotProviderOverride = {
            throw RuntimeException("simulated connectivity service failure")
        }
        NetworkConnectivityMonitor.curfewBlackholeActiveProvider = { true }
        assertFalse(NetworkConnectivityMonitor.isOnlineNow(fakeContext))
    }
}
