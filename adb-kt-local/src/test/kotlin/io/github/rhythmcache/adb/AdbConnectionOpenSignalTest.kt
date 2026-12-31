package io.github.rhythmcache.adb

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * Permanent regression tests for the `AdbConnection.open()` `openSignal` race fix
 * (upstream adb-kt v1.0.13 NPE at AdbConnection.kt:334) and open timeout/cancel cleanup.
 */
class AdbConnectionOpenSignalTest {

    private class ControlledTransport(
        private val delayOpenReturnUntilResponseQueued: Boolean = false,
        private val mode: Mode = Mode.OKAY
    ) : PacketTransport {
        enum class Mode { OKAY, REJECT_CLSE, SILENT_ON_FIRST_THEN_OKAY }

        private val inbound: BlockingQueue<AdbPacket> = LinkedBlockingQueue()
        val openSendCount = AtomicInteger(0)
        val closeSendCount = AtomicInteger(0)
        private val cnxnBanner = "device::features=shell_v2\u0000".toByteArray(Charsets.UTF_8)

        init {
            inbound.put(AdbPacket(AdbCmd.CNXN, ADB_VERSION, 1_048_576, cnxnBanner))
        }

        override fun send(pkt: AdbPacket) {
            when (pkt.command) {
                AdbCmd.OPEN -> {
                    val count = openSendCount.incrementAndGet()
                    when {
                        mode == Mode.SILENT_ON_FIRST_THEN_OKAY && count == 1 -> return
                        mode == Mode.REJECT_CLSE -> {
                            inbound.put(AdbPacket(AdbCmd.CLSE, 99, pkt.arg0, ByteArray(0)))
                        }
                        else -> {
                            inbound.put(AdbPacket(AdbCmd.OKAY, 77 + count, pkt.arg0, ByteArray(0)))
                        }
                    }
                    if (delayOpenReturnUntilResponseQueued) {
                        // Force readerJob to dequeue OKAY/CLSE and null out entry.openSignal
                        // while open() is still resuming from openChannel.send().
                        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                        while (inbound.isNotEmpty() && System.nanoTime() < deadlineNs) {
                            Thread.sleep(1L)
                        }
                        Thread.sleep(25L)
                    }
                }
                AdbCmd.CLSE -> closeSendCount.incrementAndGet()
            }
        }

        override fun recv(): AdbPacket {
            return inbound.take()
        }

        override fun close() {
            inbound.offer(AdbPacket(AdbCmd.CLSE, 0, 0, ByteArray(0)))
        }
    }

    @Test
    fun open_whenImmediateOkayArrivesBeforeAwait_succeedsWithoutNpeAndSendsOpenOnce() = runBlocking {
        val kp = MemoryKeyProvider()
        val transport = ControlledTransport(delayOpenReturnUntilResponseQueued = true, mode = ControlledTransport.Mode.OKAY)
        val conn = AdbConnection.connect(transport, kp, handshakeTimeoutMs = 3_000L, skipInitialCnxn = true)
        try {
            val stream = conn.open("shell:echo ok", openTimeoutMs = 2_000L)
            assertEquals(78, stream.remoteId)
            assertEquals("A_OPEN must be sent strictly once", 1, transport.openSendCount.get())
            stream.close()
        } finally {
            conn.close()
        }
    }

    @Test
    fun open_whenImmediateClseArrivesBeforeAwait_throwsRemoteFailureWithoutNpe() = runBlocking {
        val kp = MemoryKeyProvider()
        val transport = ControlledTransport(delayOpenReturnUntilResponseQueued = true, mode = ControlledTransport.Mode.REJECT_CLSE)
        val conn = AdbConnection.connect(transport, kp, handshakeTimeoutMs = 3_000L, skipInitialCnxn = true)
        try {
            try {
                conn.open("shell:echo reject", openTimeoutMs = 2_000L)
                fail("Expected AdbException.RemoteFailure when peer rejects A_OPEN with A_CLSE")
            } catch (_: AdbException.RemoteFailure) {
                // expected
            }
            assertEquals("A_OPEN must be sent strictly once", 1, transport.openSendCount.get())
        } finally {
            conn.close()
        }
    }

    @Test
    fun open_normalOkayAndClsePaths_workDeterministically() = runBlocking {
        val kp = MemoryKeyProvider()
        val okTransport = ControlledTransport(delayOpenReturnUntilResponseQueued = false, mode = ControlledTransport.Mode.OKAY)
        val okConn = AdbConnection.connect(okTransport, kp, handshakeTimeoutMs = 3_000L, skipInitialCnxn = true)
        try {
            val stream = okConn.open("shell:echo normal", openTimeoutMs = 2_000L)
            assertEquals(78, stream.remoteId)
            stream.close()
        } finally {
            okConn.close()
        }

        val rejectTransport = ControlledTransport(delayOpenReturnUntilResponseQueued = false, mode = ControlledTransport.Mode.REJECT_CLSE)
        val rejectConn = AdbConnection.connect(rejectTransport, kp, handshakeTimeoutMs = 3_000L, skipInitialCnxn = true)
        try {
            try {
                rejectConn.open("shell:echo reject", openTimeoutMs = 2_000L)
                fail("Expected AdbException.RemoteFailure")
            } catch (_: AdbException.RemoteFailure) {
                // expected
            }
        } finally {
            rejectConn.close()
        }
    }

    @Test
    fun open_whenPeerSilent_timesOutCleanlyAndSubsequentOpenSucceeds() = runBlocking {
        val kp = MemoryKeyProvider()
        val transport = ControlledTransport(
            delayOpenReturnUntilResponseQueued = false,
            mode = ControlledTransport.Mode.SILENT_ON_FIRST_THEN_OKAY
        )
        val conn = AdbConnection.connect(transport, kp, handshakeTimeoutMs = 3_000L, skipInitialCnxn = true)
        try {
            try {
                conn.open("shell:echo slow", openTimeoutMs = 120L)
                fail("Expected AdbException.Timeout when peer never replies to A_OPEN")
            } catch (_: AdbException.Timeout) {
                // expected
            }
            val nextStream = conn.open("shell:echo recovered", openTimeoutMs = 2_000L)
            assertEquals(79, nextStream.remoteId)
            nextStream.close()
        } finally {
            conn.close()
        }
    }

    @Test
    fun open_whenCancelledWhileWaiting_throwsCancellationAndKeepsConnectionUsable() = runBlocking {
        val kp = MemoryKeyProvider()
        val openObserved = CountDownLatch(1)
        val transport = object : PacketTransport {
            private val inbound: BlockingQueue<AdbPacket> = LinkedBlockingQueue()
            private val opens = AtomicInteger(0)

            init {
                inbound.put(AdbPacket(AdbCmd.CNXN, ADB_VERSION, 1_048_576, "device::\u0000".toByteArray()))
            }

            override fun send(pkt: AdbPacket) {
                if (pkt.command == AdbCmd.OPEN) {
                    val idx = opens.incrementAndGet()
                    if (idx == 1) {
                        openObserved.countDown()
                    } else {
                        inbound.put(AdbPacket(AdbCmd.OKAY, 100 + idx, pkt.arg0, ByteArray(0)))
                    }
                }
            }

            override fun recv(): AdbPacket = inbound.take()
            override fun close() {
                inbound.offer(AdbPacket(AdbCmd.CLSE, 0, 0, ByteArray(0)))
            }
        }
        val conn = AdbConnection.connect(transport, kp, handshakeTimeoutMs = 3_000L, skipInitialCnxn = true)
        try {
            val job = async(Dispatchers.IO) {
                conn.open("shell:echo cancel", openTimeoutMs = 5_000L)
            }
            assertTrue("First A_OPEN must be sent before cancel", openObserved.await(2, TimeUnit.SECONDS))
            delay(20L)
            job.cancel()
            try {
                job.await()
                fail("Expected CancellationException")
            } catch (_: CancellationException) {
                // expected
            }
            val nextStream = conn.open("shell:echo after-cancel", openTimeoutMs = 2_000L)
            assertEquals(102, nextStream.remoteId)
            nextStream.close()
        } finally {
            conn.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun open_fullQueueEarlyReplyHandledBeforeCallerResumes_succeedsOnOkayAndThrowsRemoteFailureOnClse() = runBlocking {
        suspend fun runFullQueueEarlyReply(reject: Boolean) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val handled = CountDownLatch(1)
            val targetLocalId = AtomicInteger(-1)
            val targetOpenCount = AtomicInteger(0)
            val inbound: BlockingQueue<AdbPacket> = LinkedBlockingQueue()
            inbound.put(AdbPacket(AdbCmd.CNXN, ADB_VERSION, 1_048_576, "device::features=shell_v2\u0000".toByteArray()))

            val transport = object : PacketTransport {
                @Volatile var readTargetReply = false

                override fun send(pkt: AdbPacket) {
                    if (pkt.command != AdbCmd.OPEN) return
                    val label = String(pkt.payload, Charsets.UTF_8).trimEnd('\u0000')
                    if (label == "test:hold") {
                        entered.countDown()
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw IllegalStateException("hold timed out")
                        }
                    }
                    if (label == "test:target") {
                        targetOpenCount.incrementAndGet()
                        targetLocalId.set(pkt.arg0)
                    }
                    val replyCmd = if (reject && targetLocalId.get() == pkt.arg0) AdbCmd.CLSE else AdbCmd.OKAY
                    inbound.put(AdbPacket(replyCmd, 100 + pkt.arg0, pkt.arg0, ByteArray(0)))
                }

                override fun recv(): AdbPacket {
                    if (readTargetReply) {
                        // Reader finished dispatching target's reply and moved on to next recv().
                        handled.countDown()
                    }
                    val pkt = inbound.poll(8, TimeUnit.SECONDS)
                    if (pkt == null || pkt.command == 0) throw IllegalStateException("test finished")
                    if (pkt.arg1 == targetLocalId.get() && targetLocalId.get() > 0) {
                        readTargetReply = true
                    }
                    return pkt
                }

                override fun close() {
                    release.countDown()
                    inbound.offer(AdbPacket(0, 0, 0, ByteArray(0)))
                }
            }

            val pausedTasks: BlockingQueue<Runnable> = LinkedBlockingQueue()
            val stoppedCaller = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    pausedTasks.add(block)
                }
            }
            fun stepCaller() {
                val next = pausedTasks.poll(2, TimeUnit.SECONDS)
                assertNotNull("Expected queued caller continuation", next)
                next.run()
            }

            val kp = MemoryKeyProvider()
            val conn = AdbConnection.connect(transport, kp, handshakeTimeoutMs = 2_000L, skipInitialCnxn = true)
            val callerScope = CoroutineScope(SupervisorJob() + stoppedCaller)
            val fillers = mutableListOf<Deferred<AdbStream>>()
            try {
                // Occupy transport.send (0) + fill all 16 buffer slots of openChannel (1..16).
                for (i in 0..16) {
                    val label = if (i == 0) "test:hold" else "test:fill-$i"
                    fillers.add(
                        callerScope.async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                            conn.open(label, openTimeoutMs = 7_000L)
                        }
                    )
                    if (i == 0) {
                        assertTrue("test:hold must enter transport.send", entered.await(2, TimeUnit.SECONDS))
                    }
                }

                // Queue 18th request on StoppedCaller so it suspends on full openChannel.send().
                val target = callerScope.async(stoppedCaller, start = CoroutineStart.DEFAULT) {
                    conn.open("test:target", openTimeoutMs = 7_000L)
                }
                stepCaller()

                // Release queue so regJob transmits test:target and readerJob processes OKAY/CLSE
                // completely BEFORE target resumes from openChannel.send() to reach openSignal.await().
                release.countDown()
                assertTrue("Reader must finish handling target reply before caller resumes", handled.await(2, TimeUnit.SECONDS))

                // Resume target caller and assert deterministic result with zero NPE.
                stepCaller()
                assertTrue("Target caller must finish immediately on resumed reply", target.isCompleted)
                val completionError = target.getCompletionExceptionOrNull()
                if (reject) {
                    assertTrue(
                        "Expected AdbException.RemoteFailure on early CLSE, got $completionError",
                        completionError is AdbException.RemoteFailure
                    )
                } else {
                    assertNull("Expected OPEN_OK on early OKAY, got $completionError", completionError)
                    target.await().close()
                }
                assertEquals("A_OPEN for test:target must be sent strictly once", 1, targetOpenCount.get())
                fillers.forEach { it.await().close() }
            } finally {
                callerScope.cancel()
                conn.close()
                transport.close()
            }
        }

        runFullQueueEarlyReply(reject = false)
        runFullQueueEarlyReply(reject = true)
    }

    @Test
    fun finalReview_c1_cancelledOrTimedOutHandshake_stopsReaderAndClosesTransportWithoutSpin() = runBlocking {
        val readerEntered = CountDownLatch(1)
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        val recvCalls = AtomicInteger(0)
        val readerExited = CountDownLatch(1)

        val transport = object : PacketTransport {
            override fun send(pkt: AdbPacket) = Unit
            override fun recv(): AdbPacket {
                recvCalls.incrementAndGet()
                readerEntered.countDown()
                try {
                    while (!closed.get()) {
                        Thread.sleep(5)
                    }
                    throw AdbException.Transport("Socket closed")
                } finally {
                    readerExited.countDown()
                }
            }

            override fun close() {
                closed.set(true)
            }
        }

        val kp = MemoryKeyProvider()
        val connectJob = launch(Dispatchers.IO) {
            AdbConnection.connect(transport, kp, handshakeTimeoutMs = 10_000L, skipInitialCnxn = true)
        }
        assertTrue("readerJob must start receiving", readerEntered.await(2, TimeUnit.SECONDS))
        connectJob.cancel()
        connectJob.join()

        assertTrue("Cancelling AdbConnection.connect must close transport", closed.get())
        assertTrue("Cancelling AdbConnection.connect must stop readerJob cleanly", readerExited.await(2, TimeUnit.SECONDS))
        assertEquals("Closed transport must terminate reader on first recv without spinning", 1, recvCalls.get())
    }
}
