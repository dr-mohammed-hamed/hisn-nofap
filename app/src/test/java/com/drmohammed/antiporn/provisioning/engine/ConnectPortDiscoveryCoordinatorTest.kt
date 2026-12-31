package com.drmohammed.antiporn.provisioning.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectPortDiscoveryCoordinatorTest {
    @Test fun `restored second attempt runs only one round`() = runBlocking {
        var time = 0L
        val attempts = mutableListOf<Int>()
        val result = ConnectPortDiscoveryCoordinator.resolve(0, { 0 }, {}, { time }, { time += it }, { attempts.add(it) }, 2)
        assertEquals(0, result)
        assertEquals(listOf(2), attempts)
        assertEquals(8_000L, time)
    }

    @Test fun `missing port triggers exactly two attempts`() = runBlocking {
        var time = 0L
        var refreshes = 0
        val result = ConnectPortDiscoveryCoordinator.resolve(0, { 0 }, { refreshes++ }, { time }, { time += it })
        assertEquals(0, result)
        assertEquals(2, refreshes)
        assertEquals(16_000L, time)
    }

    @Test fun `port arriving during second attempt completes discovery`() = runBlocking {
        var time = 0L
        var refreshes = 0
        val result = ConnectPortDiscoveryCoordinator.resolve(0, { if (time >= 8_500) 43210 else 0 }, { refreshes++ }, { time }, { time += it })
        assertEquals(43210, result)
        assertEquals(2, refreshes)
    }

    @Test fun `existing explicit port needs no discovery`() = runBlocking {
        var refreshes = 0
        val result = ConnectPortDiscoveryCoordinator.resolve(32123, { 0 }, { refreshes++ }, { 0 }, {})
        assertEquals(32123, result)
        assertEquals(0, refreshes)
    }

    @Test fun `resolveWithCandidates skips fallback when mDNS succeeds`() = runBlocking {
        var time = 0L
        var fallbackCalls = 0
        val res = ConnectPortDiscoveryCoordinator.resolveWithCandidates(
            explicitPort = 0,
            currentPort = { if (time >= 8_500) 41111 else 0 },
            refresh = {},
            now = { time },
            wait = { time += it },
            fallbackCandidatesProvider = {
                fallbackCalls++
                listOf(42222, 43333)
            }
        )
        assertEquals(DiscoveryResolution(primaryPort = 41111, fallbackPorts = emptyList()), res)
        assertEquals(0, fallbackCalls)
    }

    @Test fun `resolveWithCandidates invokes fallback only after mDNS fails and orders distinct valid ports`() = runBlocking {
        var time = 0L
        var refreshes = 0
        var fallbackCalls = 0
        val res = ConnectPortDiscoveryCoordinator.resolveWithCandidates(
            explicitPort = 0,
            currentPort = { 0 },
            refresh = { refreshes++ },
            now = { time },
            wait = { time += it },
            fallbackCandidatesProvider = {
                assertEquals("Fallback must run only after both mDNS attempts fail", 2, refreshes)
                fallbackCalls++
                listOf(0, 70000, 42222, 43333, 42222, 44444)
            }
        )
        assertEquals(1, fallbackCalls)
        assertEquals(DiscoveryResolution(primaryPort = 42222, fallbackPorts = listOf(43333, 44444), reason = ConnectDiscoveryResolutionReason.LOOPBACK_FALLBACK), res)
    }

    @Test fun `n03 denied discovery exits immediately with zero rounds and zero loopback fallback`() = runBlocking {
        var refreshes = 0
        var fallbackCalls = 0
        var waited = 0L
        val res = ConnectPortDiscoveryCoordinator.resolveWithCandidates(
            explicitPort = 0,
            currentPort = { 0 },
            refresh = { refreshes++ },
            now = { waited },
            wait = { waited += it },
            fallbackCandidatesProvider = {
                fallbackCalls++
                listOf(42222)
            },
            isDiscoveryDenied = { true }
        )
        assertEquals(DiscoveryResolution(0, emptyList(), ConnectDiscoveryResolutionReason.PERMISSION_DENIED), res)
        assertEquals(0, refreshes)
        assertEquals(0, fallbackCalls)
        assertEquals(0L, waited)
    }

    @Test fun `n09 unavailable discovery service exits immediately without burning two rounds`() = runBlocking {
        var refreshes = 0
        var waited = 0L
        val res = ConnectPortDiscoveryCoordinator.resolveWithCandidates(
            explicitPort = 0,
            currentPort = { 0 },
            refresh = { refreshes++ },
            now = { waited },
            wait = { waited += it },
            isDiscoveryUnavailable = { true }
        )
        assertEquals(DiscoveryResolution(0, emptyList(), ConnectDiscoveryResolutionReason.DISCOVERY_UNAVAILABLE), res)
        assertEquals(0, refreshes)
        assertEquals(0L, waited)
    }

    @Test fun `c01 explicit manual port wins even when discovery is denied`() = runBlocking {
        var refreshes = 0
        var fallbackCalls = 0
        val res = ConnectPortDiscoveryCoordinator.resolveWithCandidates(
            explicitPort = 39999,
            currentPort = { 0 },
            refresh = { refreshes++ },
            now = { 0L },
            wait = {},
            fallbackCandidatesProvider = {
                fallbackCalls++
                listOf(42222)
            },
            isDiscoveryDenied = { true }
        )
        assertEquals(DiscoveryResolution(39999, emptyList(), ConnectDiscoveryResolutionReason.EXPLICIT_PORT), res)
        assertEquals(0, refreshes)
        assertEquals(0, fallbackCalls)
    }

    @Test fun `n03 mid-wait denial wakes immediately without waiting full 8s or running round 2`() = runBlocking {
        var time = 0L
        var refreshes = 0
        var fallbackCalls = 0
        val res = ConnectPortDiscoveryCoordinator.resolveWithCandidates(
            explicitPort = 0,
            currentPort = { 0 },
            refresh = { refreshes++ },
            now = { time },
            wait = { time += it },
            fallbackCandidatesProvider = {
                fallbackCalls++
                listOf(42222)
            },
            isDiscoveryDenied = { time >= 500L }
        )
        assertEquals(DiscoveryResolution(0, emptyList(), ConnectDiscoveryResolutionReason.PERMISSION_DENIED), res)
        assertEquals(1, refreshes)
        assertEquals(0, fallbackCalls)
        assertEquals(500L, time)
    }

    @Test fun `p31 invalid configuration exits immediately with zero rounds and zero fallback`() = runBlocking {
        var refreshes = 0
        var fallbackCalls = 0
        var waited = 0L
        val res = ConnectPortDiscoveryCoordinator.resolveWithCandidates(
            explicitPort = 0,
            currentPort = { 0 },
            refresh = { refreshes++ },
            now = { waited },
            wait = { waited += it },
            fallbackCandidatesProvider = {
                fallbackCalls++
                listOf(42222)
            },
            isDiscoveryInvalidConfig = { true }
        )
        assertEquals(DiscoveryResolution(0, emptyList(), ConnectDiscoveryResolutionReason.INVALID_CONFIGURATION), res)
        assertEquals(0, refreshes)
        assertEquals(0, fallbackCalls)
        assertEquals(0L, waited)
    }

    @Test fun `shouldTreatConnectFailureAsPortTimeout returns true only for pure loopback fallback`() {
        assertTrue(
            DeviceOwnerPromoter.shouldTreatConnectFailureAsPortTimeout(
                hasExplicitPort = false,
                primaryPort = 42222,
                probedLoopbackPorts = setOf(42222, 43333),
                additionalMdnsPorts = emptyList()
            )
        )
        assertFalse(
            DeviceOwnerPromoter.shouldTreatConnectFailureAsPortTimeout(
                hasExplicitPort = true,
                primaryPort = 42222,
                probedLoopbackPorts = setOf(42222),
                additionalMdnsPorts = emptyList()
            )
        )
        assertFalse(
            DeviceOwnerPromoter.shouldTreatConnectFailureAsPortTimeout(
                hasExplicitPort = false,
                primaryPort = 41111,
                probedLoopbackPorts = setOf(42222),
                additionalMdnsPorts = emptyList()
            )
        )
        assertFalse(
            DeviceOwnerPromoter.shouldTreatConnectFailureAsPortTimeout(
                hasExplicitPort = false,
                primaryPort = 42222,
                probedLoopbackPorts = setOf(42222),
                additionalMdnsPorts = listOf(45555)
            )
        )
        assertFalse(
            DeviceOwnerPromoter.shouldTreatConnectFailureAsPortTimeout(
                hasExplicitPort = false,
                primaryPort = 42222,
                probedLoopbackPorts = emptySet(),
                additionalMdnsPorts = emptyList()
            )
        )
    }

    @Test fun `computeLoopbackCandidateTimeoutMs respects reserve budget for fallback candidates`() {
        val reserve = DeviceOwnerPromoter.MIN_PROMOTION_CONNECT_RESERVE_MS
        assertEquals(
            null,
            DeviceOwnerPromoter.computeLoopbackCandidateTimeoutMs(
                candidateIndex = 1,
                remainingBudgetMs = reserve,
                reserveBudgetMs = reserve
            )
        )
        assertEquals(
            1_500L,
            DeviceOwnerPromoter.computeLoopbackCandidateTimeoutMs(
                candidateIndex = 1,
                remainingBudgetMs = reserve + 1_500L,
                reserveBudgetMs = reserve
            )
        )
        assertEquals(
            2_500L,
            DeviceOwnerPromoter.computeLoopbackCandidateTimeoutMs(
                candidateIndex = 1,
                remainingBudgetMs = reserve + 5_000L,
                reserveBudgetMs = reserve
            )
        )
        assertEquals(
            null,
            DeviceOwnerPromoter.computeLoopbackCandidateTimeoutMs(
                candidateIndex = 1,
                remainingBudgetMs = reserve + 100L,
                reserveBudgetMs = reserve
            )
        )
        assertEquals(
            2_500L,
            DeviceOwnerPromoter.computeLoopbackCandidateTimeoutMs(
                candidateIndex = 0,
                remainingBudgetMs = 4_000L,
                reserveBudgetMs = reserve
            )
        )
        assertEquals(
            2_500L,
            DeviceOwnerPromoter.computeLoopbackCandidateTimeoutMs(
                candidateIndex = 1,
                remainingBudgetMs = Long.MAX_VALUE,
                reserveBudgetMs = reserve
            )
        )
    }
}
