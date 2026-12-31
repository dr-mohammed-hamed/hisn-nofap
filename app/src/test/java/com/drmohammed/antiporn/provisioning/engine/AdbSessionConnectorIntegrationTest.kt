package com.drmohammed.antiporn.provisioning.engine

import io.github.rhythmcache.adb.AdbAuth
import io.github.rhythmcache.adb.AdbException
import io.github.rhythmcache.adb.FileKeyProvider
import io.github.rhythmcache.adb.pairing.buildPairingIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real loopback TCP socket tests verifying silent peers, trickling partial headers,
 * cancellation, and repeated teardown hygiene (C02, C03, C08, C10).
 *
 * Only connects to ephemeral `ServerSocket(0)` instances owned by this test class.
 */
class AdbSessionConnectorIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun prepareIdentity(): FileKeyProvider {
        val dir = tempFolder.newFolder("adb_test_key_${System.nanoTime()}")
        val keyFile = File(dir, AdbPairingKeyStore.ADB_KEY_FILENAME)
        val kp = AdbAuth.generateKey()
        keyFile.writeBytes(kp.private.encoded)
        return FileKeyProvider(keyFile)
    }

    @Test
    fun c02_silentPeer_timesOutBeforeOuterWrapperAndRescueAndClosesSocket() = runBlocking {
        val keyProvider = prepareIdentity()
        // Warm identity generation OUTSIDE timing measurement (C12).
        val identity = buildPairingIdentity(keyProvider)
        val accepted = CountDownLatch(1)
        val peerSawEof = CountDownLatch(1)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val rescueTriggered = AtomicBoolean(false)

        val serverThread = Thread {
            try {
                server.accept().use { client ->
                    accepted.countDown()
                    val buf = ByteArray(64)
                    val input = client.getInputStream()
                    // Drain A_CNXN, then stay completely silent until client closes or 6s rescue fires.
                    input.read(buf)
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
                    client.soTimeout = 200
                    while (System.nanoTime() < deadline) {
                        try {
                            if (input.read(buf) == -1) {
                                peerSawEof.countDown()
                                return@use
                            }
                        } catch (_: java.net.SocketTimeoutException) {
                            // keep waiting silently
                        }
                    }
                    rescueTriggered.set(true)
                }
            } catch (_: Exception) {
                // server closed in finally
            }
        }.apply { isDaemon = true; start() }

        try {
            val startNs = System.nanoTime()
            var timedOut = false
            try {
                // Candidate timeout = 600ms, outer wrapper = 2500ms, server rescue = 6000ms.
                withTimeout(2_500L) {
                    val guard = OwnedSocketGuard(Socket(), AdbSocketDeadline(600L))
                    AdbSessionConnector.openTransportBounded("127.0.0.1", port, identity, guard)
                }
            } catch (_: AdbException.Timeout) {
                timedOut = true
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue("Server must have accepted TCP connection", accepted.await(2, TimeUnit.SECONDS))
            assertTrue("Silent peer must trigger inner AdbException.Timeout before outer 2500ms wrapper", timedOut)
            assertTrue("Expected timeout well under outer 2500ms wrapper, took ${elapsedMs}ms", elapsedMs < 2_000L)
            assertTrue("Peer must observe socket close/EOF after client timeout", peerSawEof.await(2, TimeUnit.SECONDS))
            assertTrue("Server 6s rescue must NOT have fired", !rescueTriggered.get())
        } finally {
            server.close()
            serverThread.join(1_000L)
        }
    }

    @Test
    fun c03_tricklingPartialHeader_enforcesAbsoluteDeadlineWithoutExtension() = runBlocking {
        val keyProvider = prepareIdentity()
        val identity = buildPairingIdentity(keyProvider)
        val accepted = CountDownLatch(1)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        val serverThread = Thread {
            try {
                server.accept().use { client ->
                    accepted.countDown()
                    val buf = ByteArray(1024)
                    client.getInputStream().read(buf)
                    val out = client.getOutputStream()
                    // Send 1 byte every 200ms (well below a per-read 600ms timeout!) to verify absolute deadline.
                    repeat(20) {
                        out.write(0x41)
                        out.flush()
                        Thread.sleep(200L)
                    }
                }
            } catch (_: Exception) {
                // expected when client closes socket at absolute deadline
            }
        }.apply { isDaemon = true; start() }

        try {
            val startNs = System.nanoTime()
            var timedOut = false
            try {
                val guard = OwnedSocketGuard(Socket(), AdbSocketDeadline(600L))
                AdbSessionConnector.openTransportBounded("127.0.0.1", port, identity, guard)
            } catch (_: AdbException.Timeout) {
                timedOut = true
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue(accepted.await(2, TimeUnit.SECONDS))
            assertTrue("Trickling partial header must still hit absolute deadline", timedOut)
            assertTrue("Absolute deadline must fire near 600ms (not extend per byte), took ${elapsedMs}ms", elapsedMs < 1_500L)
        } finally {
            server.close()
            serverThread.join(1_000L)
        }
    }

    @Test
    fun c08_coroutineCancellation_immediatelyClosesBlockedSilentSocket() = runBlocking {
        val keyProvider = prepareIdentity()
        val identity = buildPairingIdentity(keyProvider)
        val accepted = CountDownLatch(1)
        val peerSawEof = CountDownLatch(1)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        val serverThread = Thread {
            try {
                server.accept().use { client ->
                    accepted.countDown()
                    val buf = ByteArray(1024)
                    val input = client.getInputStream()
                    input.read(buf)
                    client.soTimeout = 100
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (System.nanoTime() < deadline) {
                        try {
                            if (input.read(buf) == -1) {
                                peerSawEof.countDown()
                                return@use
                            }
                        } catch (_: java.net.SocketTimeoutException) {
                            // keep silent
                        }
                    }
                }
            } catch (_: Exception) {
                // closed
            }
        }.apply { isDaemon = true; start() }

        try {
            val job = async(Dispatchers.IO) {
                val guard = OwnedSocketGuard(Socket(), AdbSocketDeadline(5_000L))
                AdbSessionConnector.openTransportBounded("127.0.0.1", port, identity, guard)
            }
            assertTrue(accepted.await(2, TimeUnit.SECONDS))
            delay(100L)
            val cancelStartNs = System.nanoTime()
            job.cancel()
            try {
                job.await()
                fail("Expected CancellationException")
            } catch (_: CancellationException) {
                // expected
            }
            val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartNs)
            assertTrue("Cancellation must unblock quickly, took ${cancelElapsedMs}ms", cancelElapsedMs < 1_000L)
            assertTrue("Peer must observe EOF immediately on cancellation", peerSawEof.await(2, TimeUnit.SECONDS))
        } finally {
            server.close()
            serverThread.join(1_000L)
        }
    }

    @Test
    fun c10_repeatedTimeoutCycles_completeCleanlyWithoutLeakingThreads() = runBlocking {
        val keyProvider = prepareIdentity()
        val identity = buildPairingIdentity(keyProvider)
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val running = AtomicBoolean(true)
        val acceptedCount = AtomicInteger(0)

        val serverThread = Thread {
            while (running.get()) {
                try {
                    val client = server.accept()
                    acceptedCount.incrementAndGet()
                    Thread {
                        try {
                            client.use { c ->
                                c.soTimeout = 400
                                val buf = ByteArray(256)
                                while (c.getInputStream().read(buf) != -1) {
                                    // silently drain until client closes
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }.apply { isDaemon = true; start() }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val threadsBefore = Thread.activeCount()
            repeat(20) {
                var timedOut = false
                try {
                    val guard = OwnedSocketGuard(Socket(), AdbSocketDeadline(100L))
                    AdbSessionConnector.openTransportBounded("127.0.0.1", port, identity, guard)
                } catch (_: AdbException.Timeout) {
                    timedOut = true
                }
                assertTrue(timedOut)
            }
            delay(300L)
            val threadsAfter = Thread.activeCount()
            assertTrue("Expected server to accept all 20 attempts", acceptedCount.get() == 20)
            assertTrue(
                "Thread count should stay bounded after 20 silent timeouts (before=$threadsBefore, after=$threadsAfter)",
                threadsAfter <= threadsBefore + 6
            )
        } finally {
            running.set(false)
            server.close()
            serverThread.join(1_000L)
        }
    }
}
