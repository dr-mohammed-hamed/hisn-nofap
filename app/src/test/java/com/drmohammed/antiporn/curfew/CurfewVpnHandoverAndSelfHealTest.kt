package com.drmohammed.antiporn.curfew

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.PhysicalNetworkResolver
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnCommand
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode
import com.drmohammed.antiporn.curfew.CurfewVpnPolicyHelper.CachePolicySignature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class CurfewVpnHandoverAndSelfHealTest {

    @Test
    fun shouldRebuildForIpv6Change_ignoresOfflineNetLostAndRebuildsOnlyWhenActiveFamilyChanges() {
        assertFalse(
            CurfewBlackholeVpnService.shouldRebuildForIpv6Change(
                hasActivePhysicalNetwork = false,
                lastAppliedHasIpv6 = true,
                currentHasIpv6 = false
            )
        )
        assertFalse(
            CurfewBlackholeVpnService.shouldRebuildForIpv6Change(
                hasActivePhysicalNetwork = true,
                lastAppliedHasIpv6 = null,
                currentHasIpv6 = true
            )
        )
        assertFalse(
            CurfewBlackholeVpnService.shouldRebuildForIpv6Change(
                hasActivePhysicalNetwork = true,
                lastAppliedHasIpv6 = true,
                currentHasIpv6 = true
            )
        )
        assertTrue(
            CurfewBlackholeVpnService.shouldRebuildForIpv6Change(
                hasActivePhysicalNetwork = true,
                lastAppliedHasIpv6 = true,
                currentHasIpv6 = false
            )
        )
        assertTrue(
            CurfewBlackholeVpnService.shouldRebuildForIpv6Change(
                hasActivePhysicalNetwork = true,
                lastAppliedHasIpv6 = false,
                currentHasIpv6 = true
            )
        )
    }

    @Test
    fun coalesceNextVpnCommands_mergesStartOrUpdateAndNeverDropsStopOrForceTeardown() {
        // Merge multiple StartOrUpdate and OR forceRebuild
        val mergeQueue = ArrayDeque<VpnCommand>().apply {
            addLast(VpnCommand.StartOrUpdate(forceRebuild = false))
            addLast(VpnCommand.StartOrUpdate(forceRebuild = true))
            addLast(VpnCommand.StartOrUpdate(forceRebuild = false))
        }
        val merged = CurfewBlackholeVpnService.coalesceNextVpnCommands(
            initial = VpnCommand.StartOrUpdate(forceRebuild = false),
            tryReceiveNext = { mergeQueue.pollFirst() }
        )
        assertEquals(VpnCommand.StartOrUpdate(forceRebuild = true), merged.executeNow)
        assertNull(merged.followUp)
        assertTrue(mergeQueue.isEmpty())

        // Preserve StopIfAllowed as followUp without consuming commands queued after it
        val stopQueue = ArrayDeque<VpnCommand>().apply {
            addLast(VpnCommand.StartOrUpdate(forceRebuild = false))
            addLast(VpnCommand.StopIfAllowed(startId = 7))
            addLast(VpnCommand.StartOrUpdate(forceRebuild = true))
        }
        val beforeStop = CurfewBlackholeVpnService.coalesceNextVpnCommands(
            initial = VpnCommand.StartOrUpdate(forceRebuild = false),
            tryReceiveNext = { stopQueue.pollFirst() }
        )
        assertEquals(VpnCommand.StartOrUpdate(forceRebuild = false), beforeStop.executeNow)
        assertEquals(VpnCommand.StopIfAllowed(startId = 7), beforeStop.followUp)
        assertEquals(1, stopQueue.size)

        // ForceTeardown supersedes preceding StartOrUpdate and leaves post-teardown command untouched
        val teardownQueue = ArrayDeque<VpnCommand>().apply {
            addLast(VpnCommand.StartOrUpdate(forceRebuild = true))
            addLast(VpnCommand.ForceTeardown)
            addLast(VpnCommand.StartOrUpdate(forceRebuild = false))
        }
        val jumpedToTeardown = CurfewBlackholeVpnService.coalesceNextVpnCommands(
            initial = VpnCommand.StartOrUpdate(forceRebuild = false),
            tryReceiveNext = { teardownQueue.pollFirst() }
        )
        assertEquals(VpnCommand.ForceTeardown, jumpedToTeardown.executeNow)
        assertNull(jumpedToTeardown.followUp)
        assertEquals(1, teardownQueue.size)

        // Non-StartOrUpdate initial command must not peek ahead
        val stopFirstQueue = ArrayDeque<VpnCommand>().apply {
            addLast(VpnCommand.StartOrUpdate(forceRebuild = true))
        }
        val stopFirst = CurfewBlackholeVpnService.coalesceNextVpnCommands(
            initial = VpnCommand.StopIfAllowed(startId = 3),
            tryReceiveNext = { stopFirstQueue.pollFirst() }
        )
        assertEquals(VpnCommand.StopIfAllowed(startId = 3), stopFirst.executeNow)
        assertNull(stopFirst.followUp)
        assertEquals(1, stopFirstQueue.size)
    }

    @Test
    fun shouldRestartWorkerOnCompletion_suppressesExpectedHandoverClose() {
        val expectedClose = AtomicBoolean(true)
        assertFalse(
            CurfewBlackholeVpnService.shouldRestartWorkerOnCompletion(
                cause = null,
                expectedClose = expectedClose.get(),
                isServiceDestroyed = false,
                isServiceRevoked = false,
                currentMode = VpnMode.DNS_FILTERING_ONLY,
                activeTunnelGen = 2L,
                workerTunnelGen = 2L,
                isSameInterface = true
            )
        )
        assertFalse(
            CurfewBlackholeVpnService.shouldRestartWorkerOnCompletion(
                cause = null,
                expectedClose = false,
                isServiceDestroyed = false,
                isServiceRevoked = false,
                currentMode = VpnMode.DNS_FILTERING_ONLY,
                activeTunnelGen = 3L,
                workerTunnelGen = 2L,
                isSameInterface = true
            )
        )
        assertFalse(
            CurfewBlackholeVpnService.shouldRestartWorkerOnCompletion(
                cause = null,
                expectedClose = false,
                isServiceDestroyed = false,
                isServiceRevoked = false,
                currentMode = VpnMode.DNS_FILTERING_ONLY,
                activeTunnelGen = 2L,
                workerTunnelGen = 2L,
                isSameInterface = false
            )
        )
        assertFalse(
            CurfewBlackholeVpnService.shouldRestartWorkerOnCompletion(
                cause = CancellationException("cancelled"),
                expectedClose = false,
                isServiceDestroyed = false,
                isServiceRevoked = false,
                currentMode = VpnMode.DNS_FILTERING_ONLY,
                activeTunnelGen = 2L,
                workerTunnelGen = 2L,
                isSameInterface = true
            )
        )
        assertTrue(
            CurfewBlackholeVpnService.shouldRestartWorkerOnCompletion(
                cause = IllegalStateException("unexpected tunnel crash"),
                expectedClose = false,
                isServiceDestroyed = false,
                isServiceRevoked = false,
                currentMode = VpnMode.DNS_FILTERING_ONLY,
                activeTunnelGen = 2L,
                workerTunnelGen = 2L,
                isSameInterface = true
            )
        )
    }

    @Test
    fun selfHealCoordinator_suppressesProtectFailureWhenUnvalidatedWithoutConsumingBudget_andKeepsSocketEaccesImmediate() {
        val fakeClock = AtomicLong(10_000L)
        val networkReady = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var rebuilds = 0
        var fallbacks = 0
        val appContext: Context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }

        try {
            val coordinator = CurfewVpnSelfHealCoordinator(
                clockMs = { fakeClock.get() },
                physicalNetworkReadyProvider = { networkReady.get() }
            )

            // Unvalidated network suppresses non-socket_eacces reasons without consuming attempt or cooldown
            coordinator.handleTunnelSelfHealRequest(
                appContext = appContext,
                reason = "vpn_protect_false",
                serviceScope = scope,
                onScheduleForceRebuild = { rebuilds++ },
                onStopAfterPrivateDnsFallback = { fallbacks++ }
            )
            coordinator.handleTunnelSelfHealRequest(
                appContext = appContext,
                reason = "bind_failed:IOException:EPERM",
                serviceScope = scope,
                onScheduleForceRebuild = { rebuilds++ },
                onStopAfterPrivateDnsFallback = { fallbacks++ }
            )
            assertEquals(0, rebuilds)
            assertEquals(0, fallbacks)

            // Immediately after network validates (0ms elapsed!), attempt 1 fires (cooldown NOT consumed!)
            networkReady.set(true)
            coordinator.handleTunnelSelfHealRequest(
                appContext = appContext,
                reason = "vpn_protect_false",
                serviceScope = scope,
                onScheduleForceRebuild = { rebuilds++ },
                onStopAfterPrivateDnsFallback = { fallbacks++ }
            )
            assertEquals(1, rebuilds)

            // Inside 15s cooldown window: suppressed
            fakeClock.addAndGet(5_000L)
            coordinator.handleTunnelSelfHealRequest(
                appContext = appContext,
                reason = "vpn_protect_false",
                serviceScope = scope,
                onScheduleForceRebuild = { rebuilds++ },
                onStopAfterPrivateDnsFallback = { fallbacks++ }
            )
            assertEquals(1, rebuilds)

            // socket_eacces bypasses the unvalidated-network gate immediately
            val eaccesCoordinator = CurfewVpnSelfHealCoordinator(
                clockMs = { fakeClock.get() },
                physicalNetworkReadyProvider = { false }
            )
            var eaccesRebuilds = 0
            eaccesCoordinator.handleTunnelSelfHealRequest(
                appContext = appContext,
                reason = "socket_eacces",
                serviceScope = scope,
                onScheduleForceRebuild = { eaccesRebuilds++ },
                onStopAfterPrivateDnsFallback = { fallbacks++ }
            )
            assertEquals(1, eaccesRebuilds)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun unvalidatedGraceTracker_suppressesOfflineAndGraceWindow_escalatesAfterGrace_andResetsOnNewNetwork() {
        val tracker = PhysicalNetworkResolver.UnvalidatedNetworkGraceTracker(defaultGraceMs = 10_000L)

        // Physically offline: always suppressed
        assertFalse(tracker.isReadyForProtectFailure(networkKey = null, isValidated = false, nowElapsedMs = 1_000L))
        assertFalse(tracker.isReadyForProtectFailure(networkKey = null, isValidated = false, nowElapsedMs = 60_000L))

        // First observation of unvalidated network starts grace window
        assertFalse(tracker.isReadyForProtectFailure(networkKey = "net-1", isValidated = false, nowElapsedMs = 10_000L))
        assertFalse(tracker.isReadyForProtectFailure(networkKey = "net-1", isValidated = false, nowElapsedMs = 19_999L))

        // Once the same unvalidated network persists past the grace window, escalate
        assertTrue(tracker.isReadyForProtectFailure(networkKey = "net-1", isValidated = false, nowElapsedMs = 20_000L))

        // Switching to a different unvalidated network resets the grace window
        assertFalse(tracker.isReadyForProtectFailure(networkKey = "net-2", isValidated = false, nowElapsedMs = 21_000L))
        assertFalse(tracker.isReadyForProtectFailure(networkKey = "net-2", isValidated = false, nowElapsedMs = 30_999L))
        assertTrue(tracker.isReadyForProtectFailure(networkKey = "net-2", isValidated = false, nowElapsedMs = 31_000L))

        // Going offline clears state so reattaching unvalidated gets a fresh grace window
        assertFalse(tracker.isReadyForProtectFailure(networkKey = null, isValidated = false, nowElapsedMs = 32_000L))
        assertFalse(tracker.isReadyForProtectFailure(networkKey = "net-2", isValidated = false, nowElapsedMs = 33_000L))

        // Validated network is immediately ready and clears grace state
        assertTrue(tracker.isReadyForProtectFailure(networkKey = "net-2", isValidated = true, nowElapsedMs = 34_000L))
        assertFalse(tracker.isReadyForProtectFailure(networkKey = "net-2", isValidated = false, nowElapsedMs = 35_000L))
    }

    @Test
    fun selfHealCoordinator_neverSuppressesBindSecurityExceptionOrSocketEacces_whileSuppressingBindIoException() {
        val fakeClock = AtomicLong(10_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val appContext: Context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }

        try {
            var ioRebuilds = 0
            val ioCoordinator = CurfewVpnSelfHealCoordinator(
                clockMs = { fakeClock.get() },
                physicalNetworkReadyProvider = { false }
            )
            ioCoordinator.handleTunnelSelfHealRequest(
                appContext = appContext,
                reason = "bind_failed:IOException:EPERM",
                serviceScope = scope,
                onScheduleForceRebuild = { ioRebuilds++ },
                onStopAfterPrivateDnsFallback = {}
            )
            assertEquals(0, ioRebuilds)

            var secRebuilds = 0
            val secCoordinator = CurfewVpnSelfHealCoordinator(
                clockMs = { fakeClock.get() },
                physicalNetworkReadyProvider = { false }
            )
            secCoordinator.handleTunnelSelfHealRequest(
                appContext = appContext,
                reason = "bind_failed:SecurityException:not allowed",
                serviceScope = scope,
                onScheduleForceRebuild = { secRebuilds++ },
                onStopAfterPrivateDnsFallback = {}
            )
            assertEquals(1, secRebuilds)

            var eaccesRebuilds = 0
            val eaccesCoordinator = CurfewVpnSelfHealCoordinator(
                clockMs = { fakeClock.get() },
                physicalNetworkReadyProvider = { false }
            )
            eaccesCoordinator.handleTunnelSelfHealRequest(
                appContext = appContext,
                reason = "socket_eacces",
                serviceScope = scope,
                onScheduleForceRebuild = { eaccesRebuilds++ },
                onStopAfterPrivateDnsFallback = {}
            )
            assertEquals(1, eaccesRebuilds)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cachePolicySignature_avoidsDelimiterCollisionsIgnoresForceGoogleSearchAndCopiesSetsDefensively() {
        val base = DevicePolicyBundle.defaultPolicy()
        val sigA = CachePolicySignature.fromPolicy(
            base.copy(
                customBlockedUrls = setOf("a\u0002\u0001b"),
                customAllowedUrls = setOf("c")
            )
        )
        val sigB = CachePolicySignature.fromPolicy(
            base.copy(
                customBlockedUrls = setOf("a"),
                customAllowedUrls = setOf("b\u0002\u0001c")
            )
        )
        assertNotEquals("Control characters inside URLs must not collide signatures", sigA, sigB)

        val googleTrue = CachePolicySignature.fromPolicy(base.copy(isForceGoogleSearchEnabled = true))
        val googleFalse = CachePolicySignature.fromPolicy(base.copy(isForceGoogleSearchEnabled = false))
        assertEquals("isForceGoogleSearchEnabled does not alter DNS evaluation", googleTrue, googleFalse)

        assertNotEquals(googleTrue, CachePolicySignature.fromPolicy(base.copy(dnsHost = "other.dns.example")))
        assertNotEquals(googleTrue, CachePolicySignature.fromPolicy(base.copy(isAdBlockingEnabled = !base.isAdBlockingEnabled)))
        assertNotEquals(
            googleTrue,
            CachePolicySignature.fromPolicy(base.copy(isYouTubeRestrictedModeEnabled = !base.isYouTubeRestrictedModeEnabled))
        )

        val mutableBlocked = hashSetOf("one.example")
        val snapshot = CachePolicySignature.fromPolicy(base.copy(customBlockedUrls = mutableBlocked))
        mutableBlocked.add("two.example")
        assertEquals(setOf("one.example"), snapshot.customBlockedUrls)
    }
}
