package com.drmohammed.antiporn.provisioning.engine

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Deterministic clock & resource-ownership tests for [AdbSocketDeadline], [OwnedSocketGuard],
 * and [AdbConnectSessionController.computeLoopbackCandidateTimeoutMs] (C06, C07, C08).
 */
class AdbSocketDeadlineTest {

    @Test
    fun c06_deadline_neverReturnsZeroOrNegativeTimeoutForSocketCalls() {
        var now = 1_000L
        val deadline = AdbSocketDeadline(timeoutMs = 2_500L, nowMs = { now })
        assertEquals(2_500, deadline.requireRemainingIntMs("SOCKET_CONNECT"))

        now = 2_750L
        assertEquals(750L, deadline.remainingMs())
        assertEquals(750, deadline.requireRemainingIntMs("READ_STLS_HEADER"))

        now = 3_500L
        assertEquals(0L, deadline.remainingMs())
        assertTrue(deadline.isExpired())
        try {
            deadline.requireRemainingIntMs("TLS_HANDSHAKE")
            fail("Expected SocketTimeoutException when deadline is expired")
        } catch (_: SocketTimeoutException) {
            // expected
        }
    }

    @Test
    fun c06_computeLoopbackCandidateTimeoutMs_neverExceedsRemainingOrReturnsZero() {
        // First candidate also respects zero and sub-500ms budgets.
        assertNull(AdbConnectSessionController.computeLoopbackCandidateTimeoutMs(0, 0L, 8_000L))
        assertNull(AdbConnectSessionController.computeLoopbackCandidateTimeoutMs(0, 499L, 8_000L))
        assertEquals(500L, AdbConnectSessionController.computeLoopbackCandidateTimeoutMs(0, 500L, 8_000L))
        assertEquals(1_200L, AdbConnectSessionController.computeLoopbackCandidateTimeoutMs(0, 1_200L, 8_000L))
        assertEquals(2_500L, AdbConnectSessionController.computeLoopbackCandidateTimeoutMs(0, 9_000L, 8_000L))

        // Subsequent candidates deduct reserveBudgetMs and stop when below 500ms.
        assertNull(AdbConnectSessionController.computeLoopbackCandidateTimeoutMs(1, 8_000L, 8_000L))
        assertNull(AdbConnectSessionController.computeLoopbackCandidateTimeoutMs(1, 8_499L, 8_000L))
        assertEquals(500L, AdbConnectSessionController.computeLoopbackCandidateTimeoutMs(1, 8_500L, 8_000L))
        assertEquals(2_500L, AdbConnectSessionController.computeLoopbackCandidateTimeoutMs(1, 20_000L, 8_000L))
    }

    @Test
    fun c07_handoffToSession_disarmsWatchdogAndClearsSoTimeout() {
        val socket = Socket()
        try {
            socket.soTimeout = 1_500
            val guard = OwnedSocketGuard(socket, AdbSocketDeadline(timeoutMs = 150L))
            guard.armWatchdog()
            guard.handoffToSession()
            assertEquals("Healthy handed-off session must have SO_TIMEOUT cleared", 0, socket.soTimeout)
            Thread.sleep(250L)
            assertFalse("Disarmed watchdog must NOT close healthy session socket", socket.isClosed)
            assertFalse(guard.timedOut)
        } finally {
            socket.close()
        }
    }

    @Test
    fun c08_cancelBeforeHandoff_closesSocketAndThrowsCancellationOnHandoffRace() {
        val socket = Socket()
        val guard = OwnedSocketGuard(socket, AdbSocketDeadline(timeoutMs = 5_000L))
        guard.armWatchdog()
        guard.cancelFromCoroutine()
        assertTrue(socket.isClosed)
        assertTrue(guard.cancelled)
        try {
            guard.handoffToSession()
            fail("Expected CancellationException when cancel raced ahead of handoff")
        } catch (_: CancellationException) {
            assertTrue(socket.isClosed)
        }
    }

    @Test
    fun c08_delayedWatchdogRunnable_cannotCloseAlreadyHandedOffSession() {
        val socket = Socket()
        try {
            val guard = OwnedSocketGuard(socket, AdbSocketDeadline(timeoutMs = 5_000L))
            guard.handoffToSession()
            assertEquals(OwnedSocketGuard.GuardState.HANDED_OFF, guard.currentState)
            // Simulate a watchdog task that read ACTIVE before handoff and runs afterward.
            guard.onWatchdogExpired()
            assertEquals(OwnedSocketGuard.GuardState.HANDED_OFF, guard.currentState)
            assertFalse("Delayed watchdog must NEVER close a handed-off session socket", socket.isClosed)
            assertFalse(guard.timedOut)
            guard.closeSession()
            assertTrue(socket.isClosed)
            assertEquals(OwnedSocketGuard.GuardState.CLOSED, guard.currentState)
        } finally {
            socket.close()
        }
    }

    @Test
    fun c08_expiredDeadlineBeforeWatchdogRuns_rejectsHandoffAndClosesSocket() {
        var now = 100L
        val socket = Socket()
        try {
            val guard = OwnedSocketGuard(socket, AdbSocketDeadline(timeoutMs = 500L, nowMs = { now }))
            // Advance past deadline WITHOUT running the watchdog runnable.
            now = 600L
            try {
                guard.handoffToSession()
                fail("Expected SocketTimeoutException when deadline already expired")
            } catch (_: SocketTimeoutException) {
                assertTrue("Socket must be closed when expired handoff is rejected", socket.isClosed)
                assertTrue(guard.timedOut)
                assertEquals(OwnedSocketGuard.GuardState.TIMED_OUT, guard.currentState)
            }
        } finally {
            socket.close()
        }
    }

    @Test
    fun p42_closeSession_preservesTimedOutAndCancelledCauses() {
        val timedOutSocket = Socket()
        try {
            val guard = OwnedSocketGuard(timedOutSocket, AdbSocketDeadline(timeoutMs = 5_000L))
            guard.onWatchdogExpired()
            assertEquals(OwnedSocketGuard.GuardState.TIMED_OUT, guard.currentState)
            assertTrue(timedOutSocket.isClosed)

            guard.closeSession()
            assertEquals("closeSession() must preserve TIMED_OUT cause", OwnedSocketGuard.GuardState.TIMED_OUT, guard.currentState)
            assertTrue(guard.timedOut)
            assertFalse(guard.cancelled)
            assertTrue(timedOutSocket.isClosed)
        } finally {
            timedOutSocket.close()
        }

        val cancelledSocket = Socket()
        try {
            val guard = OwnedSocketGuard(cancelledSocket, AdbSocketDeadline(timeoutMs = 5_000L))
            guard.cancelFromCoroutine()
            assertEquals(OwnedSocketGuard.GuardState.CANCELLED, guard.currentState)
            assertTrue(cancelledSocket.isClosed)

            guard.closeSession()
            assertEquals("closeSession() must preserve CANCELLED cause", OwnedSocketGuard.GuardState.CANCELLED, guard.currentState)
            assertTrue(guard.cancelled)
            assertFalse(guard.timedOut)
            assertTrue(cancelledSocket.isClosed)
        } finally {
            cancelledSocket.close()
        }
    }

    @Test
    fun p42_arbitrateCompletion_detectsExpiredActiveBeforeWatchdogAndPreservesTerminalCauses() {
        var now = 1_000L
        val expiredSocket = Socket()
        try {
            val guard = OwnedSocketGuard(expiredSocket, AdbSocketDeadline(timeoutMs = 200L, nowMs = { now }))
            now = 1_250L
            val state = guard.arbitrateCompletion()
            assertEquals(OwnedSocketGuard.GuardState.TIMED_OUT, state)
            assertTrue(guard.timedOut)
            assertTrue(expiredSocket.isClosed)
        } finally {
            expiredSocket.close()
        }

        val activeSocket = Socket()
        try {
            val guard = OwnedSocketGuard(activeSocket, AdbSocketDeadline(timeoutMs = 5_000L, nowMs = { 1_000L }))
            val state = guard.arbitrateCompletion()
            assertEquals(OwnedSocketGuard.GuardState.CLOSED, state)
            assertFalse(guard.timedOut)
            assertFalse(guard.cancelled)
            assertTrue(activeSocket.isClosed)
        } finally {
            activeSocket.close()
        }

        val cancelledSocket = Socket()
        try {
            val guard = OwnedSocketGuard(cancelledSocket, AdbSocketDeadline(timeoutMs = 5_000L, nowMs = { 1_000L }))
            guard.cancelFromCoroutine()
            assertEquals(OwnedSocketGuard.GuardState.CANCELLED, guard.arbitrateCompletion())
            assertTrue(guard.cancelled)
        } finally {
            cancelledSocket.close()
        }
    }
}
