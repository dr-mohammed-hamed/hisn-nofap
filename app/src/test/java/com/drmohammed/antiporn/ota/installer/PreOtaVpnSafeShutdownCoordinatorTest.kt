package com.drmohammed.antiporn.ota.installer

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode
import com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PreOtaVpnSafeShutdownCoordinatorTest {

    private lateinit var fakeContext: Context
    private var storedState = OtaInstallCompletionTracker.PreOtaVpnState(false, false, 0L)
    private var pendingInstall = false
    private var nowWallMs = 1_000_000L
    private val events = mutableListOf<String>()
    private val recordedNetworkEvents = mutableListOf<Pair<String, String?>>()

    @Before
    fun setUp() {
        PreOtaVpnSafeShutdownCoordinator.resetForTesting()
        storedState = OtaInstallCompletionTracker.PreOtaVpnState(false, false, 0L)
        pendingInstall = false
        nowWallMs = 1_000_000L
        events.clear()
        recordedNetworkEvents.clear()

        fakeContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
        }

        PreOtaVpnSafeShutdownCoordinator.saveStateProvider = { _, pending, hadAlwaysOn, pausedAtMs ->
            storedState = OtaInstallCompletionTracker.PreOtaVpnState(pending, hadAlwaysOn, pausedAtMs)
        }
        PreOtaVpnSafeShutdownCoordinator.readStateProvider = { storedState }
        PreOtaVpnSafeShutdownCoordinator.clearStateProvider = {
            storedState = storedState.copy(pendingRestore = false, hadAlwaysOn = false, pausedAtMs = 0L)
        }
        PreOtaVpnSafeShutdownCoordinator.hasPendingInstallProvider = { pendingInstall }
        PreOtaVpnSafeShutdownCoordinator.wallClockMsProvider = { nowWallMs }
        PreOtaVpnSafeShutdownCoordinator.recordBootMarkerProvider = { events.add("bootMarker") }
        PreOtaVpnSafeShutdownCoordinator.recordNetworkEventProvider = { _, action, _, details, _ ->
            recordedNetworkEvents.add(action to details)
        }
    }

    @After
    fun tearDown() {
        PreOtaVpnSafeShutdownCoordinator.resetForTesting()
    }

    @Test
    fun prepareForOtaInstall_whenVpnAndAlwaysOnInactive_returnsFalseAndSkipsTeardown() {
        PreOtaVpnSafeShutdownCoordinator.isVpnActiveProvider = { false }
        PreOtaVpnSafeShutdownCoordinator.getAlwaysOnVpnPackageProvider = { null }
        PreOtaVpnSafeShutdownCoordinator.clearAlwaysOnVpnPackageProvider = {
            events.add("clearAlwaysOn")
            true
        }
        PreOtaVpnSafeShutdownCoordinator.stopVpnServiceProvider = {
            events.add("stopVpn")
            true
        }

        val paused = PreOtaVpnSafeShutdownCoordinator.prepareForOtaInstall(fakeContext)

        assertFalse(paused)
        assertFalse(storedState.pendingRestore)
        assertEquals(listOf("bootMarker"), events)
        assertTrue(recordedNetworkEvents.isEmpty())
    }

    @Test
    fun prepareForOtaInstall_whenVpnAndAlwaysOnActive_locksDnsThenClearsAlwaysOnStopsVpnAndSleeps() {
        PreOtaVpnSafeShutdownCoordinator.isVpnActiveProvider = { true }
        PreOtaVpnSafeShutdownCoordinator.getAlwaysOnVpnPackageProvider = { "com.drmohammed.antiporn" }
        PreOtaVpnSafeShutdownCoordinator.ensurePrivateDnsInvariantProvider = { events.add("ensurePrivateDns") }
        PreOtaVpnSafeShutdownCoordinator.clearAlwaysOnVpnPackageProvider = {
            events.add("clearAlwaysOn")
            true
        }
        PreOtaVpnSafeShutdownCoordinator.stopVpnServiceProvider = {
            events.add("stopVpn")
            true
        }
        PreOtaVpnSafeShutdownCoordinator.sleepMsProvider = { ms -> events.add("sleep:$ms") }

        val paused = PreOtaVpnSafeShutdownCoordinator.prepareForOtaInstall(fakeContext)

        assertTrue(paused)
        assertTrue(storedState.pendingRestore)
        assertTrue(storedState.hadAlwaysOn)
        assertEquals(nowWallMs, storedState.pausedAtMs)
        assertEquals(
            listOf("bootMarker", "ensurePrivateDns", "clearAlwaysOn", "stopVpn", "sleep:350"),
            events
        )
        assertEquals(1, recordedNetworkEvents.size)
        assertEquals("PRE_OTA_VPN_PAUSED", recordedNetworkEvents[0].first)
    }

    @Test
    fun restoreVpnAfterOtaIfNeeded_isIdempotentAndClearsStateBeforeRestore() {
        storedState = OtaInstallCompletionTracker.PreOtaVpnState(
            pendingRestore = true,
            hadAlwaysOn = true,
            pausedAtMs = 500_000L
        )
        PreOtaVpnSafeShutdownCoordinator.restoreVpnAndPolicyProvider = {
            // State must already be cleared before restore triggers syncPolicy/evaluateRequiredMode
            assertFalse(storedState.pendingRestore)
            events.add("restoreVpn")
        }

        val first = PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(fakeContext, "OTA_SUCCESS")
        val second = PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(fakeContext, "APP_STARTUP")

        assertTrue(first)
        assertFalse(second)
        assertFalse(storedState.pendingRestore)
        assertEquals(listOf("restoreVpn"), events)
        assertEquals(1, recordedNetworkEvents.size)
        assertEquals("POST_OTA_VPN_RESTORED", recordedNetworkEvents[0].first)
        assertTrue(recordedNetworkEvents[0].second?.contains("source=OTA_SUCCESS") == true)
    }

    @Test
    fun restoreIfStaleTimeoutElapsed_respectsActiveInstallAndTimeoutThreshold() {
        storedState = OtaInstallCompletionTracker.PreOtaVpnState(
            pendingRestore = true,
            hadAlwaysOn = false,
            pausedAtMs = 1_000_000L
        )
        PreOtaVpnSafeShutdownCoordinator.restoreVpnAndPolicyProvider = { events.add("restoreVpn") }

        // 1. Active install session present -> do not restore even if > 2 minutes
        pendingInstall = true
        nowWallMs = 1_200_000L
        assertFalse(PreOtaVpnSafeShutdownCoordinator.restoreIfStaleTimeoutElapsed(fakeContext))
        assertTrue(storedState.pendingRestore)

        // 2. No active install, but < 2 minutes elapsed -> do not restore
        pendingInstall = false
        nowWallMs = 1_060_000L
        assertFalse(PreOtaVpnSafeShutdownCoordinator.restoreIfStaleTimeoutElapsed(fakeContext))
        assertTrue(storedState.pendingRestore)

        // 3. No active install and >= 2 minutes elapsed -> restore!
        nowWallMs = 1_120_000L
        assertTrue(PreOtaVpnSafeShutdownCoordinator.restoreIfStaleTimeoutElapsed(fakeContext))
        assertFalse(storedState.pendingRestore)
        assertEquals(listOf("restoreVpn"), events)
        assertEquals("POST_OTA_VPN_RESTORED", recordedNetworkEvents.single().first)
        assertTrue(recordedNetworkEvents.single().second?.contains("source=STALE_TIMEOUT") == true)

        // 4. Abandoned install (pendingInstall remains true) >= 10 minutes elapsed -> restore!
        storedState = OtaInstallCompletionTracker.PreOtaVpnState(
            pendingRestore = true,
            hadAlwaysOn = false,
            pausedAtMs = 1_000_000L
        )
        pendingInstall = true
        nowWallMs = 1_600_000L
        assertTrue(PreOtaVpnSafeShutdownCoordinator.restoreIfStaleTimeoutElapsed(fakeContext))
        assertFalse(storedState.pendingRestore)
    }

    @Test
    fun isPreOtaPauseActive_returnsTrueInsideActiveWindow() {
        storedState = OtaInstallCompletionTracker.PreOtaVpnState(
            pendingRestore = true,
            hadAlwaysOn = false,
            pausedAtMs = 1_000_000L
        )
        PreOtaVpnSafeShutdownCoordinator.restoreVpnAndPolicyProvider = { events.add("restoreVpn") }

        pendingInstall = false
        nowWallMs = 1_000_000L + PreOtaVpnSafeShutdownCoordinator.DEFAULT_MAX_PENDING_MS - 1L
        assertTrue(PreOtaVpnSafeShutdownCoordinator.isPreOtaPauseActive(fakeContext))
        assertTrue(storedState.pendingRestore)
        assertTrue(events.isEmpty())

        pendingInstall = true
        nowWallMs = 1_000_000L + PreOtaVpnSafeShutdownCoordinator.ACTIVE_INSTALL_PAUSE_MAX_MS - 1L
        assertTrue(PreOtaVpnSafeShutdownCoordinator.isPreOtaPauseActive(fakeContext))
        assertTrue(storedState.pendingRestore)
        assertTrue(events.isEmpty())
    }

    @Test
    fun isPreOtaPauseActive_returnsFalseAndRestoresWhenExpiredWithoutPendingInstall() {
        storedState = OtaInstallCompletionTracker.PreOtaVpnState(
            pendingRestore = true,
            hadAlwaysOn = true,
            pausedAtMs = 1_000_000L
        )
        PreOtaVpnSafeShutdownCoordinator.restoreVpnAndPolicyProvider = { events.add("restoreVpn") }

        pendingInstall = false
        nowWallMs = 1_000_000L + PreOtaVpnSafeShutdownCoordinator.DEFAULT_MAX_PENDING_MS

        assertFalse(PreOtaVpnSafeShutdownCoordinator.isPreOtaPauseActive(fakeContext))
        assertFalse(storedState.pendingRestore)
        assertEquals(listOf("restoreVpn"), events)
        assertEquals("POST_OTA_VPN_RESTORED", recordedNetworkEvents.single().first)
        assertTrue(recordedNetworkEvents.single().second?.contains("source=PAUSE_GUARD_EXPIRED") == true)
    }

    @Test
    fun isPreOtaPauseActive_returnsFalseAndRestoresWhenExpiredWithPendingInstall() {
        storedState = OtaInstallCompletionTracker.PreOtaVpnState(
            pendingRestore = true,
            hadAlwaysOn = false,
            pausedAtMs = 1_000_000L
        )
        PreOtaVpnSafeShutdownCoordinator.restoreVpnAndPolicyProvider = { events.add("restoreVpn") }

        pendingInstall = true
        nowWallMs = 1_000_000L + PreOtaVpnSafeShutdownCoordinator.ACTIVE_INSTALL_PAUSE_MAX_MS

        assertFalse(PreOtaVpnSafeShutdownCoordinator.isPreOtaPauseActive(fakeContext))
        assertFalse(storedState.pendingRestore)
        assertEquals(listOf("restoreVpn"), events)
        assertEquals("POST_OTA_VPN_RESTORED", recordedNetworkEvents.single().first)
        assertTrue(recordedNetworkEvents.single().second?.contains("source=PAUSE_GUARD_EXPIRED") == true)
    }

    @Test
    fun evaluateRequiredMode_returnsIdleWhilePreOtaPauseIsActive() {
        storedState = OtaInstallCompletionTracker.PreOtaVpnState(
            pendingRestore = true,
            hadAlwaysOn = true,
            pausedAtMs = 1_000_000L
        )
        pendingInstall = true
        nowWallMs = 1_060_000L

        val mode = CurfewVpnStateCoordinator.evaluateRequiredMode(
            context = fakeContext,
            fallbackOnFailure = VpnMode.CURFEW_BLACKHOLE
        )

        assertEquals(VpnMode.IDLE, mode)
    }

    @Test
    fun isPreOtaPauseActive_whenExpiredAndRestoreReentersPauseCheck_doesNotStackOverflow() {
        storedState = OtaInstallCompletionTracker.PreOtaVpnState(
            pendingRestore = true,
            hadAlwaysOn = true,
            pausedAtMs = 1_000_000L
        )
        pendingInstall = false
        nowWallMs = 1_000_000L + PreOtaVpnSafeShutdownCoordinator.DEFAULT_MAX_PENDING_MS

        PreOtaVpnSafeShutdownCoordinator.restoreVpnAndPolicyProvider = { ctx ->
            events.add("restoreVpn")
            // Simulates CurfewBlackholeVpnService.syncPolicy -> evaluateRequiredMode -> isPreOtaPauseActive
            assertFalse(PreOtaVpnSafeShutdownCoordinator.isPreOtaPauseActive(ctx))
            CurfewVpnStateCoordinator.evaluateRequiredMode(ctx, fallbackOnFailure = VpnMode.IDLE)
        }

        assertFalse(PreOtaVpnSafeShutdownCoordinator.isPreOtaPauseActive(fakeContext))
        assertFalse(storedState.pendingRestore)
        assertEquals(listOf("restoreVpn"), events)
    }

    @Test
    fun isPreOtaPauseActive_whenClearStateFailsToPersist_reentrancyGuardPreventsStackOverflow() {
        storedState = OtaInstallCompletionTracker.PreOtaVpnState(
            pendingRestore = true,
            hadAlwaysOn = true,
            pausedAtMs = 1_000_000L
        )
        pendingInstall = false
        nowWallMs = 1_000_000L + PreOtaVpnSafeShutdownCoordinator.DEFAULT_MAX_PENDING_MS

        // Simulate clearStateProvider failing to clear pendingRestore
        PreOtaVpnSafeShutdownCoordinator.clearStateProvider = { /* no-op */ }
        PreOtaVpnSafeShutdownCoordinator.restoreVpnAndPolicyProvider = { ctx ->
            events.add("restoreVpn")
            assertFalse(PreOtaVpnSafeShutdownCoordinator.isPreOtaPauseActive(ctx))
            assertFalse(PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(ctx, "REENTRANT"))
        }

        assertFalse(PreOtaVpnSafeShutdownCoordinator.isPreOtaPauseActive(fakeContext))
        assertEquals(listOf("restoreVpn"), events)
    }
}
