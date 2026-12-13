package com.drmohammed.antiporn.provisioning.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
}
