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
        assertEquals(DiscoveryResolution(primaryPort = 42222, fallbackPorts = listOf(43333, 44444)), res)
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
            500L,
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
