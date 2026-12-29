package com.drmohammed.antiporn.core.engine

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.ShieldResult
import com.drmohammed.antiporn.core.network.dns.DnsResilienceManager
import com.drmohammed.antiporn.shields.DnsShield
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unit tests verifying that [ProtectionEngine.applyAllSync] isolates fast local shields
 * inside [ProtectionTransitionGuard.runInternalTransition], executes [DnsShield] outside the
 * guard, and bounds slow OS DoT probes without blocking the engine.
 */
class ProtectionEngineDnsNonBlockingTest {

    private lateinit var fakeContext: FakeEngineContext

    @Before
    fun setUp() {
        ProtectionTransitionGuard.resetForTest()
        fakeContext = FakeEngineContext()
    }

    @After
    fun tearDown() {
        runBlocking {
            ProtectionEngine.awaitIdleForTeardown(2_000L)
        }
        DnsResilienceManager.resetStateSync()
        ProtectionTransitionGuard.resetForTest()
    }

    @Test
    fun applyAllSync_appliesLocalShieldsInsideTransitionGuardAndDnsShieldOutside() {
        var transitionActiveDuringLocal: Boolean? = null
        var transitionActiveDuringDns: Boolean? = null
        var capturedLocalIds: List<String> = emptyList()
        var baselineMarked = false
        var watchdogEnsured = false

        val results = ProtectionEngine.applyAllSyncInternal(
            context = fakeContext,
            isDeviceOwnerFn = { true },
            applyLocalShieldsFn = { _, localShields ->
                transitionActiveDuringLocal = ProtectionTransitionGuard.hasActiveTransitions()
                capturedLocalIds = localShields.map { it.id }
                localShields.map { ShieldResult(shieldId = it.id, success = true, message = "ok") }
            },
            applyDnsShieldBoundedFn = { _, _, _, _ ->
                transitionActiveDuringDns = ProtectionTransitionGuard.hasActiveTransitions()
                ShieldResult(shieldId = DnsShield.id, success = true, message = "dns_ok")
            },
            markInitialBaselineFn = { baselineMarked = true },
            ensureWatchdogFn = { watchdogEnsured = true }
        )

        assertEquals(true, transitionActiveDuringLocal)
        assertEquals(false, transitionActiveDuringDns)
        assertEquals(
            listOf("system_tamper", "vpn", "curfew", "browser", "app_suspension"),
            capturedLocalIds
        )
        assertEquals(ProtectionEngine.shields.map { it.id }, results.map { it.shieldId })
        assertTrue(results.all { it.success })
        assertTrue(baselineMarked)
        assertTrue(watchdogEnsured)
        assertFalse(ProtectionTransitionGuard.hasActiveTransitions())
    }

    @Test
    fun applyAllSync_slowDnsProbeExceedingBoundedWait_returnsPromptlyAndCompletesInBackground() {
        val dnsStarted = CountDownLatch(1)
        val allowDnsToFinish = CountDownLatch(1)
        val dnsFinishedInBackground = AtomicBoolean(false)
        var transitionActiveInsideBackgroundDns: Boolean? = null
        var baselineMarked = false
        var watchdogEnsured = false
        val dnsTimedOutObserved = AtomicBoolean(false)

        val startNanos = System.nanoTime()
        val results = ProtectionEngine.applyAllSyncInternal(
            context = fakeContext,
            isDeviceOwnerFn = { true },
            applyLocalShieldsFn = { _, localShields ->
                localShields.map { ShieldResult(shieldId = it.id, success = true, message = "ok") }
            },
            applyDnsShieldBoundedFn = { ctx, timeoutMs, onTimeout, onLateComplete ->
                ProtectionEngine.applyDnsShieldWithBoundedWait(
                    appContext = ctx,
                    timeoutMs = timeoutMs,
                    dnsApplyAction = {
                        transitionActiveInsideBackgroundDns = ProtectionTransitionGuard.hasActiveTransitions()
                        dnsStarted.countDown()
                        allowDnsToFinish.await(5, TimeUnit.SECONDS)
                        dnsFinishedInBackground.set(true)
                        ShieldResult(shieldId = DnsShield.id, success = true, message = "background_done")
                    },
                    onTimeoutOccurred = {
                        dnsTimedOutObserved.set(true)
                        onTimeout()
                    },
                    onBackgroundCompleteAfterTimeout = onLateComplete
                )
            },
            markInitialBaselineFn = { baselineMarked = true },
            ensureWatchdogFn = { watchdogEnsured = true },
            dnsWaitTimeoutMs = 150L
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertTrue("DNS action must have started on background scope", dnsStarted.await(1, TimeUnit.SECONDS))
        assertEquals(false, transitionActiveInsideBackgroundDns)
        assertTrue("applyAllSync must not wait for 30-48s OS DoT probe (elapsed=${elapsedMs}ms)", elapsedMs < 1_500L)
        assertFalse("Background DNS task should still be running on return", dnsFinishedInBackground.get())
        assertTrue("Bounded wait timeout callback must have fired", dnsTimedOutObserved.get())
        assertEquals(ProtectionEngine.shields.map { it.id }, results.map { it.shieldId })
        assertTrue("Non-blocking DNS timeout must return pending-success result", results.first { it.shieldId == DnsShield.id }.success)
        assertFalse("Initial baseline must NOT be marked while DNS is still pending in background", baselineMarked)
        assertTrue(watchdogEnsured)

        allowDnsToFinish.countDown()
        runBlocking {
            ProtectionEngine.awaitIdleForTeardown(2_000L)
        }
        assertTrue("Background DNS task must finish cleanly after unblocking", dnsFinishedInBackground.get())
        assertTrue("Initial baseline must be marked once background DNS succeeds", baselineMarked)
    }

    @Test
    fun applyAllSync_fastDnsFailureWithinBoundedWait_preservesFailureAndSkipsInitialBaseline() {
        var baselineMarked = false

        val results = ProtectionEngine.applyAllSyncInternal(
            context = fakeContext,
            isDeviceOwnerFn = { true },
            applyLocalShieldsFn = { _, localShields ->
                localShields.map { ShieldResult(shieldId = it.id, success = true, message = "ok") }
            },
            applyDnsShieldBoundedFn = { ctx, timeoutMs, onTimeout, onLateComplete ->
                ProtectionEngine.applyDnsShieldWithBoundedWait(
                    appContext = ctx,
                    timeoutMs = timeoutMs,
                    dnsApplyAction = {
                        ShieldResult(shieldId = DnsShield.id, success = false, message = "dns_failed")
                    },
                    onTimeoutOccurred = onTimeout,
                    onBackgroundCompleteAfterTimeout = onLateComplete
                )
            },
            markInitialBaselineFn = { baselineMarked = true },
            ensureWatchdogFn = {},
            dnsWaitTimeoutMs = 2_000L
        )

        val dnsResult = results.first { it.shieldId == DnsShield.id }
        assertFalse(dnsResult.success)
        assertEquals("dns_failed", dnsResult.message)
        assertFalse("Critical DNS fast failure must NOT mark initial baseline completed", baselineMarked)
    }

    @Test
    fun shouldSkipDnsShieldFastPath_whenLocalVpnExpectedAndDnsAndTunnelHealthy_skips() {
        assertTrue(
            ProtectionEngine.shouldSkipDnsShieldFastPath(
                isEvaluationInProgress = false,
                isRestoringPrimary = false,
                isLocalVpnExpectedActive = true,
                isLocalVpnDnsModeHealthy = true,
                isTunnelHealthy = true
            )
        )
    }

    @Test
    fun shouldSkipDnsShieldFastPath_whenLocalVpnExpectedAndPrivateDnsMismatch_doesNotSkip() {
        assertFalse(
            ProtectionEngine.shouldSkipDnsShieldFastPath(
                isEvaluationInProgress = false,
                isRestoringPrimary = false,
                isLocalVpnExpectedActive = true,
                isLocalVpnDnsModeHealthy = false,
                isTunnelHealthy = true
            )
        )
    }

    @Test
    fun shouldSkipDnsShieldFastPath_whenLocalVpnExpectedAndTunnelUnhealthy_doesNotSkip() {
        assertFalse(
            ProtectionEngine.shouldSkipDnsShieldFastPath(
                isEvaluationInProgress = false,
                isRestoringPrimary = false,
                isLocalVpnExpectedActive = true,
                isLocalVpnDnsModeHealthy = true,
                isTunnelHealthy = false
            )
        )
    }

    @Test
    fun shouldSkipDnsShieldFastPath_whenEvaluationInProgress_skipsToAvoidInterruptingProbe() {
        assertTrue(
            ProtectionEngine.shouldSkipDnsShieldFastPath(
                isEvaluationInProgress = true,
                isRestoringPrimary = false,
                isLocalVpnExpectedActive = true,
                isLocalVpnDnsModeHealthy = false,
                isTunnelHealthy = false
            )
        )
        assertTrue(
            ProtectionEngine.shouldSkipDnsShieldFastPath(
                isEvaluationInProgress = false,
                isRestoringPrimary = true,
                isLocalVpnExpectedActive = true,
                isLocalVpnDnsModeHealthy = false,
                isTunnelHealthy = false
            )
        )
    }

    @Test
    fun shouldSkipDnsShieldFastPath_inSteadyStateDohFallbackWithDnsMismatch_doesNotSkip() {
        DnsResilienceManager.setStateForTest(
            mode = DnsResilienceManager.DnsResilienceMode.FALLBACK_LOCAL_VPN_DOH,
            netId = "net_1",
            transport = "WIFI",
            triggerClass = DnsResilienceManager.FailoverTriggerClass.PORT_853_BLOCKED,
            restoringPrimary = false
        )

        assertTrue(DnsResilienceManager.isLocalVpnFallbackActive())
        assertTrue(DnsResilienceManager.isEvaluationOrDohFallbackActive())
        assertFalse(DnsResilienceManager.isEvaluationInProgress())
        assertFalse(DnsResilienceManager.isRestoringPrimaryNow())

        assertFalse(
            ProtectionEngine.shouldSkipDnsShieldFastPath(
                isEvaluationInProgress = DnsResilienceManager.isEvaluationInProgress(),
                isRestoringPrimary = DnsResilienceManager.isRestoringPrimaryNow(),
                isLocalVpnExpectedActive = true,
                isLocalVpnDnsModeHealthy = false,
                isTunnelHealthy = true
            )
        )
    }

    private class FakeEngineContext : ContextWrapper(null) {
        private val fakeResources: Resources by lazy {
            @Suppress("DEPRECATION")
            object : Resources(null, null, null) {
                override fun getString(id: Int): String = resolveString(id)
                override fun getString(id: Int, vararg formatArgs: Any): String = resolveString(id, *formatArgs)
            }
        }

        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getResources(): Resources = fakeResources

        private fun resolveString(resId: Int, vararg formatArgs: Any): String {
            return when (resId) {
                R.string.toast_not_device_owner -> "not_device_owner"
                R.string.toast_dpm_missing -> "dpm_missing"
                R.string.shield_dns_fallback_active -> "dns_fallback_active"
                R.string.card_dns_inactive -> "dns_inactive"
                R.string.toast_error_applying -> "error_applying:${formatArgs.firstOrNull() ?: ""}"
                else -> "res_$resId"
            }
        }
    }
}
