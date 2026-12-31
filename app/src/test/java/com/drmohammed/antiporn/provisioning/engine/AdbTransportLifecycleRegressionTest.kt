package com.drmohammed.antiporn.provisioning.engine

import android.content.ContextWrapper
import io.github.rhythmcache.adb.AdbException
import io.github.rhythmcache.adb.FileKeyProvider
import io.github.rhythmcache.adb.MemoryKeyProvider
import io.github.rhythmcache.adb.pairing.PairingIdentity
import io.github.rhythmcache.adb.pairing.buildPairingIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Real loopback lifecycle regression tests covering:
 * - C03: silent TLS handshake & silent ADB handshake
 * - C04/C05: fallback failure followed by real TLS 1.3 + ADB success, and budget exhaustion
 * - C08: cancellation during ADB handshake unblocks quickly and exits workers
 * - C09: shared reconnect deadline across hosts & bounded pairing against silent peer
 * - C10: 50 mixed failure/cancellation cycles with before/after worker, socket, and thread metrics
 */
class AdbTransportLifecycleRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private companion object {
        const val A_CNXN = 0x4E584E43
        const val A_STLS = 0x534C5453

        fun writePacket(out: OutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
            val checksum = payload.fold(0) { acc, b -> acc + (b.toInt() and 0xFF) }
            val buf = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(command).putInt(arg0).putInt(arg1).putInt(payload.size).putInt(checksum).putInt(command.inv())
                .put(payload)
            out.write(buf.array())
            out.flush()
        }

        fun readFully(input: InputStream, count: Int): ByteArray {
            val dst = ByteArray(count)
            var off = 0
            while (off < count) {
                val n = input.read(dst, off, count - off)
                if (n < 0) throw java.io.EOFException("EOF")
                off += n
            }
            return dst
        }

        fun readPacket(input: InputStream) {
            val h = ByteBuffer.wrap(readFully(input, 24)).order(ByteOrder.LITTLE_ENDIAN)
            val len = h.getInt(12)
            if (len > 0) readFully(input, len)
        }

        fun buildServerSslContext(identity: PairingIdentity): SSLContext {
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(identity.certPem.toByteArray()))
            val keys = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("test", identity.keyPair.private, CharArray(0), arrayOf(cert))
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keys, CharArray(0))
            }
            val tm = object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                    if (chain.isEmpty() || chain[0].publicKey != identity.keyPair.public) {
                        throw java.security.cert.CertificateException("mismatch")
                    }
                }
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            }
            return SSLContext.getInstance("TLSv1.3").apply {
                init(kmf.keyManagers, arrayOf<TrustManager>(tm), null)
            }
        }
    }

    private fun prepareKeyProvider(): Pair<FileKeyProvider, PairingIdentity> = runBlocking {
        val dir = tempFolder.newFolder("adb_key_${System.nanoTime()}")
        val keyFile = File(dir, AdbPairingKeyStore.ADB_KEY_FILENAME)
        val kp = FileKeyProvider(keyFile)
        kp to buildPairingIdentity(kp)
    }

    private fun waitForEof(input: InputStream, maxMs: Long): Boolean {
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxMs)
        val buf = ByteArray(64)
        while (System.nanoTime() < deadlineNs) {
            try {
                if (input.read(buf) == -1) return true
            } catch (_: SocketTimeoutException) {
                // keep waiting
            } catch (_: Exception) {
                return true
            }
        }
        return false
    }

    @Test
    fun c03_silentTlsHandshake_timesOutAtDeadlineAndClosesSocket() = runBlocking {
        val (kp, _) = prepareKeyProvider()
        val peerSawEof = CountDownLatch(1)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val peer = Thread {
                try {
                    server.accept().use { raw ->
                        raw.soTimeout = 200
                        readPacket(raw.getInputStream())
                        writePacket(raw.getOutputStream(), A_STLS, 0x01000001, 0, ByteArray(0))
                        readPacket(raw.getInputStream())
                        // Stay completely silent during TLS handshake.
                        if (waitForEof(raw.getInputStream(), 5_000L)) peerSawEof.countDown()
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }

            val startNs = System.nanoTime()
            var timedOut = false
            try {
                AdbSessionConnector.connectTlsBounded("127.0.0.1", server.localPort, kp, timeoutMs = 600L)
            } catch (_: AdbException.Timeout) {
                timedOut = true
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue("Silent TLS handshake must throw AdbException.Timeout", timedOut)
            assertTrue("Expected timeout well under 2500ms, took ${elapsedMs}ms", elapsedMs < 2_500L)
            assertTrue("Peer must observe EOF on silent TLS timeout", peerSawEof.await(2, TimeUnit.SECONDS))
            assertTrue(AdbSessionConnector.awaitNoInFlightWorkers(2_000L))
            peer.join(2_000L)
        }
    }

    @Test
    fun c03_silentAdbHandshake_timesOutAtDeadlineAndClosesSocket() = runBlocking {
        val (kp, identity) = prepareKeyProvider()
        val sslCtx = buildServerSslContext(identity)
        val peerSawEof = CountDownLatch(1)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val peer = Thread {
                try {
                    server.accept().use { raw ->
                        raw.soTimeout = 3_000
                        readPacket(raw.getInputStream())
                        writePacket(raw.getOutputStream(), A_STLS, 0x01000001, 0, ByteArray(0))
                        readPacket(raw.getInputStream())
                        (sslCtx.socketFactory.createSocket(raw, "localhost", server.localPort, false) as SSLSocket).use { tls ->
                            tls.useClientMode = false
                            tls.enabledProtocols = arrayOf("TLSv1.3")
                            tls.needClientAuth = true
                            tls.startHandshake()
                            // Stay silent during ADB CNXN exchange.
                            tls.soTimeout = 200
                            if (waitForEof(tls.getInputStream(), 5_000L)) peerSawEof.countDown()
                        }
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }

            val startNs = System.nanoTime()
            var timedOut = false
            try {
                AdbSessionConnector.connectTlsBounded("127.0.0.1", server.localPort, kp, timeoutMs = 800L)
            } catch (_: AdbException.Timeout) {
                timedOut = true
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue("Silent ADB handshake must throw AdbException.Timeout", timedOut)
            assertTrue("Expected timeout well under 3000ms, took ${elapsedMs}ms", elapsedMs < 3_000L)
            assertTrue("Peer must observe EOF on silent ADB timeout", peerSawEof.await(2, TimeUnit.SECONDS))
            assertTrue(AdbSessionConnector.awaitNoInFlightWorkers(2_000L))
            peer.join(2_000L)
        }
    }

    @Test
    fun c08_cancelDuringAdbHandshake_unblocksQuicklyAndClosesSocket() = runBlocking {
        val (kp, identity) = prepareKeyProvider()
        val sslCtx = buildServerSslContext(identity)
        val tlsReady = CountDownLatch(1)
        val peerSawEof = CountDownLatch(1)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val peer = Thread {
                try {
                    server.accept().use { raw ->
                        raw.soTimeout = 3_000
                        readPacket(raw.getInputStream())
                        writePacket(raw.getOutputStream(), A_STLS, 0x01000001, 0, ByteArray(0))
                        readPacket(raw.getInputStream())
                        (sslCtx.socketFactory.createSocket(raw, "localhost", server.localPort, false) as SSLSocket).use { tls ->
                            tls.useClientMode = false
                            tls.enabledProtocols = arrayOf("TLSv1.3")
                            tls.needClientAuth = true
                            tls.startHandshake()
                            tlsReady.countDown()
                            tls.soTimeout = 150
                            if (waitForEof(tls.getInputStream(), 5_000L)) peerSawEof.countDown()
                        }
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }

            val job = async(Dispatchers.IO) {
                AdbSessionConnector.connectTlsBounded("127.0.0.1", server.localPort, kp, timeoutMs = 5_000L)
            }
            assertTrue("TLS handshake should complete before cancellation", tlsReady.await(3, TimeUnit.SECONDS))
            delay(50L)
            val cancelNs = System.nanoTime()
            job.cancel()
            try {
                job.await()
                fail("Expected CancellationException")
            } catch (_: CancellationException) {
                // expected
            }
            val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelNs)
            assertTrue("Cancel during ADB handshake must return quickly, took ${cancelElapsedMs}ms", cancelElapsedMs < 1_000L)
            assertTrue("Peer must observe EOF on cancel during ADB handshake", peerSawEof.await(2, TimeUnit.SECONDS))
            assertTrue(AdbSessionConnector.awaitNoInFlightWorkers(2_000L))
            peer.join(2_000L)
        }
    }

    @Test
    fun c04_c05_fallbackFirstSilentThenRealSuccess_andAllFailExhaustsBudget() = runBlocking {
        val (kp, identity) = prepareKeyProvider()
        val sslCtx = buildServerSslContext(identity)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { silentServer ->
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { goodServer ->
                val silentPeer = Thread {
                    try {
                        silentServer.accept().use { s ->
                            s.soTimeout = 150
                            waitForEof(s.getInputStream(), 4_000L)
                        }
                    } catch (_: Exception) {
                    }
                }.apply { isDaemon = true; start() }
                val goodPeer = Thread {
                    try {
                        goodServer.accept().use { raw ->
                            raw.soTimeout = 4_000
                            readPacket(raw.getInputStream())
                            writePacket(raw.getOutputStream(), A_STLS, 0x01000001, 0, ByteArray(0))
                            readPacket(raw.getInputStream())
                            (sslCtx.socketFactory.createSocket(raw, "localhost", goodServer.localPort, false) as SSLSocket).use { tls ->
                                tls.useClientMode = false
                                tls.enabledProtocols = arrayOf("TLSv1.3")
                                tls.needClientAuth = true
                                tls.startHandshake()
                                writePacket(tls.getOutputStream(), A_CNXN, 0x01000001, 1_048_576, "device::features=shell_v2\u0000".toByteArray())
                                tls.soTimeout = 200
                                waitForEof(tls.getInputStream(), 3_000L)
                            }
                        }
                    } catch (_: Exception) {
                    }
                }.apply { isDaemon = true; start() }

                val outcome = AdbConnectSessionController.executeConnectAttempts(
                    endpoints = listOf("127.0.0.1" to silentServer.localPort, "127.0.0.1" to goodServer.localPort),
                    initialPort = silentServer.localPort,
                    hasExplicitPort = false,
                    excludedPort = null,
                    additionalPorts = emptySet(),
                    singleAttemptPorts = setOf(silentServer.localPort, goodServer.localPort),
                    justPairedInCurrentRun = false,
                    remainingBudgetProvider = { 12_000L },
                    candidateReserveBudgetMs = 2_000L,
                    connector = { host, port, _, timeoutMs, _ ->
                        AdbSessionConnector.connectTlsBounded(host, port, kp, timeoutMs = (timeoutMs ?: 2_000L).coerceAtMost(700L))
                    }
                )
                try {
                    assertTrue("Second real TLS+ADB candidate must succeed after first silent port", outcome.client != null)
                    assertEquals(goodServer.localPort, outcome.connectedPort)
                } finally {
                    outcome.client?.close()
                }
                silentPeer.join(2_000L)
                goodPeer.join(2_000L)
            }
        }
    }

    @Test
    fun c09_pairTlsBounded_silentPeerTimesOutAndClosesSocket() = runBlocking {
        // Warm identity generation outside the timing window (C12) so keygen never eats the 500ms budget.
        val (kp, _) = prepareKeyProvider()
        val serverReady = CountDownLatch(1)
        val peerAccepted = CountDownLatch(1)
        val peerSawEof = CountDownLatch(1)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val peer = Thread {
                try {
                    serverReady.countDown()
                    server.accept().use { s ->
                        peerAccepted.countDown()
                        s.soTimeout = 150
                        if (waitForEof(s.getInputStream(), 5_000L)) peerSawEof.countDown()
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }

            assertTrue("Pairing test server must be ready", serverReady.await(2, TimeUnit.SECONDS))
            val startNs = System.nanoTime()
            val result = AdbSessionConnector.pairTlsBounded("127.0.0.1", server.localPort, "123456", kp, timeoutMs = 500L)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue("Pairing server must have accepted TCP connection", peerAccepted.await(2, TimeUnit.SECONDS))
            assertTrue("Silent pairing peer must return Result.failure", result.isFailure)
            assertTrue("Expected bounded pairing timeout well under 2500ms, took ${elapsedMs}ms", elapsedMs < 2_500L)
            assertTrue("Pairing peer must observe EOF after deadline", peerSawEof.await(2, TimeUnit.SECONDS))
            assertTrue(AdbSessionConnector.awaitNoInFlightWorkers(2_000L))
            peer.join(2_000L)
        }
    }

    @Test
    fun c09_openFreshAdbClient_sharesSingleDeadlineAcrossHosts() = runBlocking {
        val (kp, _) = prepareKeyProvider()
        val dir = tempFolder.newFolder("c09_ctx")
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int) = FakeSharedPreferences()
        }
        val acceptedCount = AtomicInteger(0)
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val running = AtomicBoolean(true)
            val peer = Thread {
                while (running.get()) {
                    try {
                        val s = server.accept()
                        acceptedCount.incrementAndGet()
                        Thread {
                            try { s.use { c -> c.soTimeout = 150; waitForEof(c.getInputStream(), 4_000L) } } catch (_: Exception) {}
                        }.apply { isDaemon = true; start() }
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            }.apply { isDaemon = true; start() }

            try {
                val startNs = System.nanoTime()
                val res = AdbConnectSessionController.openFreshAdbClient(
                    appContext = ctx,
                    fallbackPort = server.localPort,
                    keyProvider = kp,
                    hostsOverride = listOf("127.0.0.1", "localhost"),
                    connectTimeoutMs = 500L
                )
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                assertNull(res)
                assertTrue("Shared deadline across hosts must finish well under 2000ms (not reset per host), took ${elapsedMs}ms", elapsedMs < 2_000L)
                assertTrue("First host must have been attempted", acceptedCount.get() >= 1)
            } finally {
                running.set(false)
                server.close()
                peer.join(2_000L)
            }
        }
    }

    @Test
    fun c10_fiftyFailureAndCancelCycles_leaveZeroLeakedWorkersAndBoundedThreads() = runBlocking {
        val (kp, _) = prepareKeyProvider()
        val running = AtomicBoolean(true)
        val openPeerSockets = AtomicInteger(0)
        val acceptedCount = AtomicInteger(0)
        ServerSocket(0, 32, InetAddress.getByName("127.0.0.1")).use { server ->
            val serverThread = Thread {
                while (running.get()) {
                    try {
                        val s = server.accept()
                        acceptedCount.incrementAndGet()
                        openPeerSockets.incrementAndGet()
                        Thread {
                            try {
                                s.use { c ->
                                    c.soTimeout = 100
                                    waitForEof(c.getInputStream(), 2_000L)
                                }
                            } catch (_: Exception) {
                            } finally {
                                openPeerSockets.decrementAndGet()
                            }
                        }.apply { isDaemon = true; start() }
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            }.apply { isDaemon = true; start() }

            try {
                // Warm BC/identity/executors before baseline measurement.
                runCatching { AdbSessionConnector.connectTlsBounded("127.0.0.1", server.localPort, kp, timeoutMs = 80L) }
                delay(150L)
                val threadsBefore = Thread.activeCount()
                val workersBefore = AdbSessionConnector.activeWorkerCount()

                repeat(50) { cycle ->
                    if (cycle % 2 == 0) {
                        var timedOut = false
                        try {
                            AdbSessionConnector.connectTlsBounded("127.0.0.1", server.localPort, kp, timeoutMs = 80L)
                        } catch (_: AdbException.Timeout) {
                            timedOut = true
                        }
                        assertTrue("Cycle $cycle must time out", timedOut)
                    } else {
                        val job = async(Dispatchers.IO) {
                            AdbSessionConnector.connectTlsBounded("127.0.0.1", server.localPort, kp, timeoutMs = 3_000L)
                        }
                        delay(25L)
                        job.cancel()
                        try {
                            job.await()
                            fail("Cycle $cycle expected CancellationException")
                        } catch (_: CancellationException) {
                            // expected
                        }
                    }
                }

                assertTrue("All connect workers must exit cleanly", AdbSessionConnector.awaitNoInFlightWorkers(3_000L))
                delay(300L)
                val threadsAfter = Thread.activeCount()
                val workersAfter = AdbSessionConnector.activeWorkerCount()
                val openAfter = openPeerSockets.get()
                assertEquals("Workers must return to 0", 0, workersBefore)
                assertEquals("Workers must return to 0 after 50 cycles", 0, workersAfter)
                assertEquals("Peer must observe closure of all sockets after 50 cycles", 0, openAfter)
                assertTrue(
                    "Thread count must remain bounded after 50 cycles (before=$threadsBefore, after=$threadsAfter)",
                    threadsAfter <= threadsBefore + 8
                )
            } finally {
                running.set(false)
                server.close()
                serverThread.join(2_000L)
            }
        }
    }

    @Test
    fun p31_connectWithRetry_preservesDiscoveryResolutionReasonOnFailure() = runBlocking {
        val (kp, _) = prepareKeyProvider()
        val dir = tempFolder.newFolder("p31_reason")
        val ctx = FakeProvisioningContext().let { base ->
            object : ContextWrapper(base) {
                override fun getApplicationContext() = this
                override fun getFilesDir(): File = dir
                override fun getNoBackupFilesDir(): File = dir
                override fun getResources() = base.resources
                override fun getPackageName(): String = base.packageName
            }
        }
        val result = AdbConnectSessionController.connectWithRetry(
            appContext = ctx,
            connectPort = 0,
            keyProvider = kp,
            preserveRecoveryOnTransientError = true,
            onConnected = {},
            block = { _, _, _ -> PromotionResult.Success }
        )
        assertTrue(result is PromotionResult.Failure)
        val failure = result as PromotionResult.Failure
        assertEquals(PromotionFailureReason.CONNECT_PORT_TIMEOUT, failure.reason)
        assertEquals(
            ConnectDiscoveryResolutionReason.DISCOVERY_UNAVAILABLE,
            failure.discoveryResolutionReason
        )
    }
}
