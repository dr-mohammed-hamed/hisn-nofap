package com.drmohammed.antiporn.core.network

import android.net.VpnService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.Socket

class VpnSocketProtectorTest {

    @After
    fun tearDown() {
        VpnSocketProtector.resetForTesting()
    }

    @Test
    fun succeedsOnFirstAttemptWithoutSleeping() {
        val sleeps = mutableListOf<Long>()
        VpnSocketProtector.sleeper = { sleeps += it }

        val vpn = object : VpnService() {
            override fun protect(socket: Socket?): Boolean = true
        }
        Socket().use { socket ->
            val outcome = VpnSocketProtector.protectSocketWithFallback(
                vpnService = vpn,
                socket = socket,
                underlyingNetwork = null
            )
            assertTrue(outcome.protected)
            assertFalse(outcome.usedBindFallback)
            assertEquals(1, outcome.attempts)
            assertNull(outcome.failureReason)
            assertTrue(sleeps.isEmpty())
        }
    }

    @Test
    fun retriesWithBackoffAndSucceedsOnThirdAttemptForSocketAndDatagramSocket() {
        val sleeps = mutableListOf<Long>()
        VpnSocketProtector.sleeper = { sleeps += it }

        var tcpCalls = 0
        var udpCalls = 0
        val vpn = object : VpnService() {
            override fun protect(socket: Socket?): Boolean {
                tcpCalls++
                return tcpCalls >= 3
            }

            override fun protect(socket: DatagramSocket?): Boolean {
                udpCalls++
                return udpCalls >= 2
            }
        }

        Socket().use { tcp ->
            val tcpOutcome = VpnSocketProtector.protectSocketWithFallback(
                vpnService = vpn,
                socket = tcp,
                underlyingNetwork = null
            )
            assertTrue(tcpOutcome.protected)
            assertFalse(tcpOutcome.usedBindFallback)
            assertEquals(3, tcpOutcome.attempts)
            assertEquals(listOf(50L, 150L), sleeps)
        }

        sleeps.clear()
        DatagramSocket().use { udp ->
            val udpOutcome = VpnSocketProtector.protectSocketWithFallback(
                vpnService = vpn,
                socket = udp,
                underlyingNetwork = null
            )
            assertTrue(udpOutcome.protected)
            assertFalse(udpOutcome.usedBindFallback)
            assertEquals(2, udpOutcome.attempts)
            assertEquals(listOf(50L), sleeps)
        }
    }

    @Test
    fun returnsFailureWhenAllAttemptsFailAndNoUnderlyingNetwork() {
        val sleeps = mutableListOf<Long>()
        VpnSocketProtector.sleeper = { sleeps += it }

        val vpn = object : VpnService() {
            override fun protect(socket: Socket?): Boolean = false
        }

        Socket().use { socket ->
            val outcome = VpnSocketProtector.protectSocketWithFallback(
                vpnService = vpn,
                socket = socket,
                underlyingNetwork = null
            )
            assertFalse(outcome.protected)
            assertFalse(outcome.usedBindFallback)
            assertEquals(3, outcome.attempts)
            assertEquals("vpn_protect_false", outcome.failureReason)
            assertEquals(listOf(50L, 150L), sleeps)
        }
    }

    @Test
    fun bindSocketFallbackSucceedsWhenProtectFails() {
        val sleeps = mutableListOf<Long>()
        VpnSocketProtector.sleeper = { sleeps += it }
        var bindInvoked = false

        val outcome = VpnSocketProtector.protectWithFallbackInternal(
            protectCall = { false },
            bindCall = { bindInvoked = true }
        )

        assertTrue(bindInvoked)
        assertTrue(outcome.protected)
        assertTrue(outcome.usedBindFallback)
        assertEquals(3, outcome.attempts)
        assertNull(outcome.failureReason)
        assertEquals(listOf(50L, 150L), sleeps)
    }

    @Test
    fun bindSocketFallbackReportsBindFailureOnIoOrSecurityException() {
        VpnSocketProtector.sleeper = {}

        val ioOutcome = VpnSocketProtector.protectWithFallbackInternal(
            protectCall = { false },
            bindCall = { throw java.io.IOException("EPERM") }
        )
        assertFalse(ioOutcome.protected)
        assertFalse(ioOutcome.usedBindFallback)
        assertEquals("bind_failed:IOException:EPERM", ioOutcome.failureReason)

        val secOutcome = VpnSocketProtector.protectWithFallbackInternal(
            protectCall = { false },
            bindCall = { throw SecurityException("denied") }
        )
        assertFalse(secOutcome.protected)
        assertFalse(secOutcome.usedBindFallback)
        assertEquals("bind_failed:SecurityException:denied", secOutcome.failureReason)
    }
}
