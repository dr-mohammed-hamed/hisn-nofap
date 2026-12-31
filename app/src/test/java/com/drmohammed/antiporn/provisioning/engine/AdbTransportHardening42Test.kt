package com.drmohammed.antiporn.provisioning.engine

import io.github.rhythmcache.adb.AdbCmd
import io.github.rhythmcache.adb.AdbConnection
import io.github.rhythmcache.adb.AdbException
import io.github.rhythmcache.adb.AdbPacket
import io.github.rhythmcache.adb.ADB_VERSION
import io.github.rhythmcache.adb.FileKeyProvider
import io.github.rhythmcache.adb.MemoryKeyProvider
import io.github.rhythmcache.adb.PacketTransport
import io.github.rhythmcache.adb.pairing.PairingIdentity
import io.github.rhythmcache.adb.pairing.buildPairingIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Package 4.2 permanent regression suite:
 * - App-classpath verification of the patched `AdbConnection.open()` `openSignal` race fix
 * - `pairTlsBounded` cancellation & deadline arbitration preserving exact causes
 * - `openTransportBounded` cancellation cleanup
 * - Dedicated C05 (all candidates fail + budget exhaustion without over-budget attempts)
 * - Real loopback C11 (wrong explicit manual port -> NotPaired -> key preserved -> right port succeeds)
 */
class AdbTransportHardening42Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private companion object {
        const val A_CNXN = 0x4E584E43
        const val A_STLS = 0x534C5453
        const val A_OPEN = 0x4E45504F
        const val A_OKAY = 0x59414B4F
        const val A_WRTE = 0x45545257
        const val A_CLSE = 0x45534C43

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

        data class RawPacket(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

        fun readPacket(input: InputStream): RawPacket {
            val h = ByteBuffer.wrap(readFully(input, 24)).order(ByteOrder.LITTLE_ENDIAN)
            val cmd = h.getInt(0)
            val arg0 = h.getInt(4)
            val arg1 = h.getInt(8)
            val len = h.getInt(12)
            val payload = if (len > 0) readFully(input, len) else ByteArray(0)
            return RawPacket(cmd, arg0, arg1, payload)
        }

        fun buildServerSslContext(identity: PairingIdentity, rejectClientCert: Boolean): SSLContext {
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
                    if (rejectClientCert || chain.isEmpty() || chain[0].publicKey != identity.keyPair.public) {
                        throw CertificateException("certificate_unknown")
                    }
                }
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            }
            return SSLContext.getInstance("TLSv1.3").apply {
                init(kmf.keyManagers, arrayOf<TrustManager>(tm), null)
            }
        }
    }

    private fun prepareSavedKey(): Pair<File, FileKeyProvider> {
        val dir = tempFolder.newFolder("saved_key_${System.nanoTime()}")
        val keyFile = File(dir, AdbPairingKeyStore.ADB_KEY_FILENAME)
        return keyFile to FileKeyProvider(keyFile)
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
    fun p42_appClasspath_adbConnectionOpenSignalRace_succeedsAndHandlesEarlyClseWithoutNpe() = runBlocking {
        val kp = MemoryKeyProvider()

        suspend fun runOrderedCase(reject: Boolean) {
            val inbound: BlockingQueue<AdbPacket> = LinkedBlockingQueue()
            inbound.put(AdbPacket(AdbCmd.CNXN, ADB_VERSION, 1_048_576, "device::\u0000".toByteArray()))
            val openCount = AtomicInteger(0)
            val transport = object : PacketTransport {
                override fun send(pkt: AdbPacket) {
                    if (pkt.command == AdbCmd.OPEN) {
                        openCount.incrementAndGet()
                        val reply = if (reject) {
                            AdbPacket(AdbCmd.CLSE, 55, pkt.arg0, ByteArray(0))
                        } else {
                            AdbPacket(AdbCmd.OKAY, 55, pkt.arg0, ByteArray(0))
                        }
                        inbound.put(reply)
                        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                        while (inbound.isNotEmpty() && System.nanoTime() < deadlineNs) {
                            Thread.sleep(1L)
                        }
                        Thread.sleep(20L)
                    }
                }
                override fun recv(): AdbPacket = inbound.take()
                override fun close() {
                    inbound.offer(AdbPacket(AdbCmd.CLSE, 0, 0, ByteArray(0)))
                }
            }
            val conn = AdbConnection.connect(transport, kp, handshakeTimeoutMs = 3_000L, skipInitialCnxn = true)
            try {
                if (reject) {
                    try {
                        conn.open("shell:echo reject", openTimeoutMs = 2_000L)
                        fail("Expected AdbException.RemoteFailure")
                    } catch (_: AdbException.RemoteFailure) {
                        // expected
                    }
                } else {
                    val stream = conn.open("shell:echo ok", openTimeoutMs = 2_000L)
                    assertEquals(55, stream.remoteId)
                    stream.close()
                }
                assertEquals(1, openCount.get())
            } finally {
                conn.close()
            }
        }

        runOrderedCase(reject = false)
        runOrderedCase(reject = true)
    }

    @Test
    fun p42_pairTlsBounded_cancelledDuringSilentPeer_throwsCancellationExceptionAndClosesSocket() = runBlocking {
        val (_, kp) = prepareSavedKey()
        buildPairingIdentity(kp)
        val peerAccepted = CountDownLatch(1)
        val peerSawEof = CountDownLatch(1)

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val peer = Thread {
                try {
                    server.accept().use { s ->
                        peerAccepted.countDown()
                        s.soTimeout = 100
                        if (waitForEof(s.getInputStream(), 5_000L)) peerSawEof.countDown()
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }

            val job = async(Dispatchers.IO) {
                AdbSessionConnector.pairTlsBounded("127.0.0.1", server.localPort, "123456", kp, timeoutMs = 5_000L)
            }
            assertTrue("Pairing peer must accept TCP connection", peerAccepted.await(2, TimeUnit.SECONDS))
            delay(40L)
            job.cancel()
            try {
                job.await()
                fail("Expected CancellationException when pairTlsBounded is cancelled")
            } catch (_: CancellationException) {
                // expected
            }
            assertTrue("Peer must observe EOF after pairTlsBounded cancel", peerSawEof.await(2, TimeUnit.SECONDS))
            assertTrue(AdbSessionConnector.awaitNoInFlightWorkers(2_000L))
            peer.join(2_000L)
        }
    }

    @Test
    fun p42_pairTlsBounded_silentPeerTimeout_returnsSocketTimeoutExceptionCause() = runBlocking {
        val (_, kp) = prepareSavedKey()
        buildPairingIdentity(kp)
        val peerSawEof = CountDownLatch(1)

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val peer = Thread {
                try {
                    server.accept().use { s ->
                        s.soTimeout = 100
                        if (waitForEof(s.getInputStream(), 5_000L)) peerSawEof.countDown()
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }

            val result = AdbSessionConnector.pairTlsBounded("127.0.0.1", server.localPort, "123456", kp, timeoutMs = 350L)
            assertTrue("Expected failure on silent pairing timeout", result.isFailure)
            assertTrue(
                "Timeout cause must be preserved as SocketTimeoutException, got ${result.exceptionOrNull()}",
                result.exceptionOrNull() is SocketTimeoutException
            )
            assertTrue(peerSawEof.await(2, TimeUnit.SECONDS))
            assertTrue(AdbSessionConnector.awaitNoInFlightWorkers(2_000L))
            peer.join(2_000L)
        }
    }

    @Test
    fun c05_allCandidatesFailAndBudgetExhausted_stopsWithinBudgetAndClassifiesSingleRecovery() = runBlocking {
        val ctx = FakeProvisioningContext()
        var remainingBudgetMs = 4_500L
        val attemptedPorts = mutableListOf<Int>()
        val attemptedTimeouts = mutableListOf<Long?>()

        val outcome = AdbConnectSessionController.executeConnectAttempts<String>(
            endpoints = listOf(
                "127.0.0.1" to 40001,
                "127.0.0.1" to 40002,
                "127.0.0.1" to 40003,
                "127.0.0.1" to 40004
            ),
            initialPort = 40001,
            hasExplicitPort = false,
            excludedPort = null,
            additionalPorts = emptySet(),
            singleAttemptPorts = setOf(40001, 40002, 40003, 40004),
            justPairedInCurrentRun = false,
            remainingBudgetProvider = { remainingBudgetMs },
            candidateReserveBudgetMs = 2_000L,
            connector = { _, port, _, timeoutMs, _ ->
                attemptedPorts += port
                attemptedTimeouts += timeoutMs
                remainingBudgetMs = (remainingBudgetMs - 1_500L).coerceAtLeast(0L)
                throw AdbException.Timeout("silent candidate $port")
            }
        )

        assertTrue("All candidates failed so client must be null", outcome.client == null)
        assertEquals("Must stop strictly when remaining budget hits reserve without over-budget attempts", listOf(40001, 40002), attemptedPorts)
        assertTrue("Every attempted candidate must have bounded positive timeout", attemptedTimeouts.all { it != null && it in 500L..2_500L })

        val failure = AdbConnectSessionController.classifyConnectFailure(
            appContext = ctx,
            lastException = outcome.lastException,
            usedLoopbackFallbackOnly = true,
            preserveRecoveryOnTransientError = true,
            lastExceptionIsFallback = outcome.lastExceptionIsFallback,
            justPairedInCurrentRun = false,
            hasExplicitPort = false,
            discoveryResolutionReason = ConnectDiscoveryResolutionReason.LOOPBACK_FALLBACK
        )
        assertTrue("Must classify exhausted fallback as single manual recovery failure", failure != null)
        assertEquals(PromotionFailureReason.CONNECT_PORT_TIMEOUT, failure?.reason)
        assertEquals(false, failure?.allowKeyInvalidation)
    }

    @Test
    fun c11_realLoopback_wrongExplicitPortReturnsNotPairedThenCorrectManualPortSucceedsWithSameSavedKey() = runBlocking {
        val (keyFile, keyProvider) = prepareSavedKey()
        val identity = buildPairingIdentity(keyProvider)
        val savedKeyBytesBefore = keyFile.readBytes()
        assertTrue("Saved key must exist on disk before C11 test", savedKeyBytesBefore.isNotEmpty())

        val rejectSslCtx = buildServerSslContext(identity, rejectClientCert = true)
        val acceptSslCtx = buildServerSslContext(identity, rejectClientCert = false)
        val ctx = FakeProvisioningContext()

        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { wrongServer ->
            ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { rightServer ->
                val wrongRunning = AtomicBoolean(true)
                val wrongThread = Thread {
                    while (wrongRunning.get()) {
                        try {
                            val raw = wrongServer.accept()
                            Thread {
                                try {
                                    raw.use { s ->
                                        s.soTimeout = 3_000
                                        readPacket(s.getInputStream())
                                        writePacket(s.getOutputStream(), A_STLS, 0x01000001, 0, ByteArray(0))
                                        readPacket(s.getInputStream())
                                        val tls = rejectSslCtx.socketFactory.createSocket(
                                            s, "localhost", wrongServer.localPort, false
                                        ) as SSLSocket
                                        tls.useClientMode = false
                                        tls.enabledProtocols = arrayOf("TLSv1.3")
                                        tls.needClientAuth = true
                                        try {
                                            tls.startHandshake()
                                        } catch (_: Exception) {
                                            // Expected: alert 46 sent to client; keep socket open briefly so alert flushes cleanly.
                                        }
                                        runCatching { s.shutdownOutput() }
                                        waitForEof(s.getInputStream(), 1_000L)
                                    }
                                } catch (_: Exception) {
                                }
                            }.apply { isDaemon = true; start() }
                        } catch (_: Exception) {
                            if (!wrongRunning.get()) break
                        }
                    }
                }.apply { isDaemon = true; start() }

                val rightPeerSawEof = CountDownLatch(1)
                val rightThread = Thread {
                    try {
                        rightServer.accept().use { raw ->
                            raw.soTimeout = 5_000
                            readPacket(raw.getInputStream())
                            writePacket(raw.getOutputStream(), A_STLS, 0x01000001, 0, ByteArray(0))
                            readPacket(raw.getInputStream())
                            (acceptSslCtx.socketFactory.createSocket(
                                raw, "localhost", rightServer.localPort, false
                            ) as SSLSocket).use { tls ->
                                tls.useClientMode = false
                                tls.enabledProtocols = arrayOf("TLSv1.3")
                                tls.needClientAuth = true
                                tls.startHandshake()
                                writePacket(tls.getOutputStream(), A_CNXN, 0x01000001, 1_048_576, "device::features=shell_v2\u0000".toByteArray())
                                val openPkt = readPacket(tls.getInputStream())
                                if (openPkt.command == A_OPEN) {
                                    val clientLocalId = openPkt.arg0
                                    val serverRemoteId = 42
                                    writePacket(tls.getOutputStream(), A_OKAY, serverRemoteId, clientLocalId, ByteArray(0))
                                    // Shell v2 STDOUT frame (id=1, length=3 LE, "ok\n") + EXIT frame (id=3, length=1 LE, exit=0)
                                    val stdoutBytes = "ok\n".toByteArray(Charsets.UTF_8)
                                    val v2Payload = ByteBuffer.allocate(5 + stdoutBytes.size + 6)
                                        .order(ByteOrder.LITTLE_ENDIAN)
                                        .put(1.toByte()).putInt(stdoutBytes.size).put(stdoutBytes)
                                        .put(3.toByte()).putInt(1).put(0.toByte())
                                        .array()
                                    writePacket(tls.getOutputStream(), A_WRTE, serverRemoteId, clientLocalId, v2Payload)
                                    readPacket(tls.getInputStream()) // client OKAY for WRTE
                                    writePacket(tls.getOutputStream(), A_CLSE, serverRemoteId, clientLocalId, ByteArray(0))
                                }
                                tls.soTimeout = 200
                                if (waitForEof(tls.getInputStream(), 3_000L)) rightPeerSawEof.countDown()
                            }
                        }
                    } catch (_: Exception) {
                    }
                }.apply { isDaemon = true; start() }

                try {
                    // Step 1: Wrong explicit manual port returns TLS alert 46 -> AdbException.NotPaired
                    val wrongOutcome = AdbConnectSessionController.executeConnectAttempts(
                        endpoints = listOf("127.0.0.1" to wrongServer.localPort),
                        initialPort = wrongServer.localPort,
                        hasExplicitPort = true,
                        excludedPort = null,
                        additionalPorts = emptySet(),
                        singleAttemptPorts = emptySet(),
                        justPairedInCurrentRun = false,
                        remainingBudgetProvider = { 10_000L },
                        candidateReserveBudgetMs = 0L,
                        sleeper = {},
                        connector = { host, port, _, timeoutMs, _ ->
                            AdbSessionConnector.connectTlsBounded(host, port, keyProvider, timeoutMs = timeoutMs ?: 3_000L)
                        }
                    )
                    assertTrue("Wrong explicit port must fail", wrongOutcome.client == null)
                    assertTrue(
                        "Wrong explicit port must classify as AdbException.NotPaired, got ${wrongOutcome.lastException}",
                        AdbConnectSessionController.isNotPairedException(wrongOutcome.lastException ?: AssertionError("missing"))
                    )
                    val classified = AdbConnectSessionController.classifyConnectFailure(
                        appContext = ctx,
                        lastException = wrongOutcome.lastException,
                        usedLoopbackFallbackOnly = false,
                        preserveRecoveryOnTransientError = true,
                        lastExceptionIsFallback = false,
                        justPairedInCurrentRun = false,
                        hasExplicitPort = true,
                        discoveryResolutionReason = ConnectDiscoveryResolutionReason.EXPLICIT_PORT
                    )
                    assertEquals(PromotionFailureReason.CONNECT_PORT_TIMEOUT, classified?.reason)
                    assertEquals(
                        "C11: Wrong explicit port must NEVER allow saved key invalidation",
                        false,
                        classified?.allowKeyInvalidation
                    )
                    assertTrue("Saved key file must still exist intact", keyFile.exists())
                    assertArrayEquals("Saved key bytes must be untouched", savedKeyBytesBefore, keyFile.readBytes())

                    // Step 2: Retry with the right explicit manual port using the EXACT SAME saved key -> succeeds!
                    val rightSession = AdbSessionConnector.connectTlsBounded(
                        host = "127.0.0.1",
                        port = rightServer.localPort,
                        keyProvider = keyProvider,
                        timeoutMs = 5_000L
                    )
                    try {
                        val shellRes = rightSession.shell("echo ok")
                        assertEquals("ok\n", shellRes.stdoutText)
                    } finally {
                        rightSession.close()
                    }
                    assertTrue("Right server must observe EOF on session close", rightPeerSawEof.await(2, TimeUnit.SECONDS))
                    assertTrue(AdbSessionConnector.awaitNoInFlightWorkers(2_000L))
                } finally {
                    wrongRunning.set(false)
                    wrongServer.close()
                    wrongThread.join(2_000L)
                    rightThread.join(2_000L)
                }
            }
        }
    }

    @Test
    fun finalReview_c1_watchdogTimeoutAndConcurrentCancelDuringAdbHandshake_exitsCleanlyWithoutReaderSpin() = runBlocking {
        val (_, keyProvider) = prepareSavedKey()
        val serverIdentity = buildPairingIdentity(keyProvider)
        val serverCtx = buildServerSslContext(serverIdentity, rejectClientCert = false)
        val tlsAccepted = CountDownLatch(1)
        val stopServer = CountDownLatch(1)

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val serverThread = Thread {
                try {
                    server.accept().use { raw ->
                        raw.soTimeout = 3_000
                        val input = raw.getInputStream()
                        val output = raw.getOutputStream()
                        readPacket(input)
                        writePacket(output, A_STLS, 0x01000001, 0, ByteArray(0))
                        readPacket(input)
                        val tls = serverCtx.socketFactory.createSocket(raw, "localhost", server.localPort, false) as SSLSocket
                        tls.useClientMode = false
                        tls.needClientAuth = true
                        tls.enabledProtocols = arrayOf("TLSv1.3")
                        tls.startHandshake()
                        tlsAccepted.countDown()
                        // Stall without sending encrypted CNXN so OwnedSocketGuard watchdog fires during ADB_HANDSHAKE.
                        stopServer.await(5, TimeUnit.SECONDS)
                        tls.close()
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }

            val clientScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
            try {
                val job = clientScope.async {
                    AdbSessionConnector.connectTlsBounded(
                        host = "127.0.0.1",
                        port = server.localPort,
                        keyProvider = keyProvider,
                        timeoutMs = 250L
                    )
                }
                assertTrue("Server must complete TLS handshake before stalling ADB CNXN", tlsAccepted.await(3, TimeUnit.SECONDS))
                delay(240L)
                // Race cancellation right alongside watchdog expiration.
                job.cancel()
                val outcome = runCatching { job.await() }
                assertTrue("Connect must fail with CancellationException or Timeout, got $outcome", outcome.isFailure)
                assertTrue(
                    "All in-flight BoundedTlsPacketTransport readers/workers must unwind cleanly after watchdog+cancel",
                    AdbSessionConnector.awaitNoInFlightWorkers(2_000L)
                )
            } finally {
                clientScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
                stopServer.countDown()
                serverThread.join(2_000L)
            }
        }
    }
}
