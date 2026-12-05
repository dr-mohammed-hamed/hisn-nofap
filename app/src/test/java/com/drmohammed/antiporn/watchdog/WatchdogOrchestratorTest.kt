package com.drmohammed.antiporn.watchdog

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.HisnDeviceAdminService
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.system.measureTimeMillis

/**
 * Unit tests for [WatchdogOrchestrator] verifying non-blocking execution,
 * teardown safety invariants, and bound-state fallback avoidance.
 */
class WatchdogOrchestratorTest {

    private val fakeCtx = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSystemService(name: String): Any? = null
    }

    @Before
    fun setUp() {
        ProtectionTransitionGuard.isTeardownInProgress = false
        WatchdogOrchestrator.stopAll(fakeCtx)
    }

    @After
    fun tearDown() {
        ProtectionTransitionGuard.isTeardownInProgress = false
        WatchdogOrchestrator.stopAll(fakeCtx)
    }

    @Test
    fun testTeardownInProgress_ensureActiveBypassesExecutionImmediately() {
        ProtectionTransitionGuard.isTeardownInProgress = true

        val elapsedMs = measureTimeMillis {
            WatchdogOrchestrator.ensureActive(fakeCtx)
        }

        // Must return immediately (< 50ms) without any blocking sleep or fallback launch
        assertTrue("ensureActive must be non-blocking during teardown", elapsedMs < 100L)
        assertFalse(ProtectionWatchdogRuntime.isRunning)
    }

    @Test
    fun testNonBlockingExecutionInvariant() {
        // ensureActive MUST return immediately even when fallback check coroutine is spawned
        val elapsedMs = measureTimeMillis {
            WatchdogOrchestrator.ensureActive(fakeCtx)
        }

        assertTrue("ensureActive must return immediately (< 100ms) without blocking the calling thread", elapsedMs < 100L)
    }

    @Test
    fun testStopAll_forcesRuntimeStop() {
        // Simulate running state
        val isRunningField = ProtectionWatchdogRuntime::class.java.getDeclaredField("isRunning")
        isRunningField.isAccessible = true
        isRunningField.set(ProtectionWatchdogRuntime, true)

        assertTrue(ProtectionWatchdogRuntime.isRunning)

        WatchdogOrchestrator.stopAll(fakeCtx)

        assertFalse("stopAll must unconditionally halt watchdog runtime", ProtectionWatchdogRuntime.isRunning)
        assertEquals(ProtectionWatchdogRuntime.WatchdogHost.NONE, ProtectionWatchdogRuntime.activeHost)
    }

    @Test
    fun testShouldRunKeepAliveWatchdogFgs_respectsVpnIdleAndKeepAliveFlag() {
        val sdk = android.os.Build.VERSION_CODES.O
        assertTrue(
            WatchdogOrchestrator.shouldRunKeepAliveWatchdogFgs(
                context = fakeCtx,
                sdkInt = sdk,
                isDeviceOwnerProvider = { true },
                isKeepAliveEnabledProvider = { true },
                requiredVpnModeProvider = { com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode.IDLE }
            )
        )
        assertFalse(
            WatchdogOrchestrator.shouldRunKeepAliveWatchdogFgs(
                context = fakeCtx,
                sdkInt = sdk,
                isDeviceOwnerProvider = { true },
                isKeepAliveEnabledProvider = { true },
                requiredVpnModeProvider = { com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY }
            )
        )
        assertFalse(
            WatchdogOrchestrator.shouldRunKeepAliveWatchdogFgs(
                context = fakeCtx,
                sdkInt = sdk,
                isDeviceOwnerProvider = { true },
                isKeepAliveEnabledProvider = { false },
                requiredVpnModeProvider = { com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode.IDLE }
            )
        )
    }

    @Test
    fun testShouldRunKeepAliveWatchdogFgs_restoresWhenVpnTransitionsToIdleAndRespectsTeardown() {
        val sdk = android.os.Build.VERSION_CODES.O
        var currentMode = com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY

        // While VPN is active, Keep-Alive FGS yields to VPN
        assertFalse(
            WatchdogOrchestrator.shouldRunKeepAliveWatchdogFgs(
                context = fakeCtx,
                sdkInt = sdk,
                isDeviceOwnerProvider = { true },
                isKeepAliveEnabledProvider = { true },
                requiredVpnModeProvider = { currentMode }
            )
        )

        // When VPN transitions back to IDLE, Keep-Alive FGS must be restored
        currentMode = com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode.IDLE
        assertTrue(
            WatchdogOrchestrator.shouldRunKeepAliveWatchdogFgs(
                context = fakeCtx,
                sdkInt = sdk,
                isDeviceOwnerProvider = { true },
                isKeepAliveEnabledProvider = { true },
                requiredVpnModeProvider = { currentMode }
            )
        )

        // During teardown, Keep-Alive FGS must NOT be restored even in IDLE
        ProtectionTransitionGuard.isTeardownInProgress = true
        assertFalse(
            WatchdogOrchestrator.shouldRunKeepAliveWatchdogFgs(
                context = fakeCtx,
                sdkInt = sdk,
                isDeviceOwnerProvider = { true },
                isKeepAliveEnabledProvider = { true },
                requiredVpnModeProvider = { currentMode }
            )
        )
    }

    @Test
    fun testStartKeepAliveFgs_handlesExceptionWithoutCrashing() {
        var appCtxQueries = 0
        val throwingCtx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context {
                appCtxQueries++
                return this
            }
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun getSystemService(name: String): Any? = null
            override fun startService(service: android.content.Intent?): android.content.ComponentName? {
                throw RuntimeException("Simulated FGS start failure")
            }
            override fun startForegroundService(service: android.content.Intent?): android.content.ComponentName? {
                throw RuntimeException("Simulated FGS start failure")
            }
        }
        WatchdogOrchestrator.startKeepAliveFgs(throwingCtx)
        assertTrue("Expected BlackBoxRecorder in catch block to query applicationContext", appCtxQueries > 0)
        assertFalse(com.drmohammed.antiporn.DnsWatchdogService.isRunning)
    }
}
