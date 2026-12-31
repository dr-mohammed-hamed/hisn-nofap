package com.drmohammed.antiporn.provisioning.engine

import com.drmohammed.antiporn.provisioning.engine.transport.BoundedTlsPacketTransport
import io.github.rhythmcache.adb.AdbException
import io.github.rhythmcache.adb.MemoryKeyProvider
import io.github.rhythmcache.adb.pairing.PairingIdentity
import io.github.rhythmcache.adb.pairing.buildPairingIdentity
import kotlinx.coroutines.runBlocking
import org.bouncycastle.asn1.x509.Certificate as X509CertificateAsn1
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.tls.TlsFatalAlert
import org.bouncycastle.tls.TlsFatalAlertReceived
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Permanent JVM regression suite converted from `Hisn-Transport-Interop.jsh`.
 *
 * Calls the real [AdbSessionConnector.connectTlsBounded] against an ephemeral loopback TLS 1.3
 * peer requiring client certificate authentication, verifying:
 * - TLS 1.3 `CertificateEntry` encoding with client auth enabled
 * - Exact `A_STLS` version echo (`0x01000000` and `0x01000001`)
 * - Single `A_CNXN` before TLS and NO duplicate `A_CNXN` after TLS
 * - Real `shell,v2,raw:` exchange and healthy sessions living longer than connect timeout (C07)
 * - Fast EOF observed by peer after `session.close()` and reader exit
 * - Alert classification for `TlsFatalAlertReceived` / `TlsFatalAlert` and STLS magic rejection
 */
class AdbTransportInteropRegressionTest {

    private companion object {
        const val A_CNXN = 0x4E584E43
        const val A_STLS = 0x534C5453
        const val A_OPEN = 0x4E45504F
        const val A_OKAY = 0x59414B4F
        const val A_WRTE = 0x45545257
        const val A_CLSE = 0x45534C43
        const val SHELL_ID_STDOUT: Byte = 1
        const val SHELL_ID_EXIT: Byte = 3

        fun writePacket(out: OutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
            val checksum = payload.fold(0) { acc, b -> acc + (b.toInt() and 0xFF) }
            val buf = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(command)
                .putInt(arg0)
                .putInt(arg1)
                .putInt(payload.size)
                .putInt(checksum)
                .putInt(command.inv())
                .put(payload)
            out.write(buf.array())
            out.flush()
        }

        fun readFully(input: InputStream, count: Int): ByteArray {
            val dst = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val n = input.read(dst, offset, count - offset)
                if (n < 0) throw java.io.EOFException("Unexpected EOF after $offset/$count bytes")
                offset += n
            }
            return dst
        }

        fun readPacket(input: InputStream): Pair<IntArray, ByteArray> {
            val header = ByteBuffer.wrap(readFully(input, 24)).order(ByteOrder.LITTLE_ENDIAN)
            val fields = IntArray(6) { header.getInt(it * 4) }
            val payload = if (fields[3] > 0) readFully(input, fields[3]) else ByteArray(0)
            return fields to payload
        }

        fun buildShellV2Frame(id: Byte, data: ByteArray): ByteArray =
            ByteBuffer.allocate(5 + data.size).order(ByteOrder.LITTLE_ENDIAN)
                .put(id)
                .putInt(data.size)
                .put(data)
                .array()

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
                        throw java.security.cert.CertificateException("Client key mismatch")
                    }
                }
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    throw java.security.cert.CertificateException("Server trust unused")
                }
            }
            return SSLContext.getInstance("TLSv1.3").apply {
                init(kmf.keyManagers, arrayOf<TrustManager>(tm), null)
            }
        }
    }

    private fun runInteropCase(
        requestedStlsVersion: Int,
        connectTimeoutMs: Long = 5_000L,
        dwellAfterConnectMs: Long = 0L,
        verifyShellExchange: Boolean = true
    ) = runBlocking {
        val kp = MemoryKeyProvider()
        val identity = buildPairingIdentity(kp)
        val sslCtx = buildServerSslContext(identity)
        val echoedVersion = AtomicInteger(-1)
        val preTlsCommand = AtomicInteger(-1)
        val extraPostTlsCommand = AtomicReference<Int?>(null)
        val shellOpenDest = AtomicReference<String?>(null)
        val peerSawEof = CountDownLatch(1)
        val peerEofMs = AtomicReference(-1L)
        val closeIssuedNs = AtomicReference(0L)
        val serverError = AtomicReference<Throwable?>(null)

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10_000
            val peer = Thread {
                try {
                    server.accept().use { raw ->
                        raw.soTimeout = 8_000
                        val rawIn = raw.getInputStream()
                        val rawOut = raw.getOutputStream()
                        val (cnxnHeader, _) = readPacket(rawIn)
                        preTlsCommand.set(cnxnHeader[0])
                        writePacket(rawOut, A_STLS, requestedStlsVersion, 0, ByteArray(0))
                        val (stlsReply, _) = readPacket(rawIn)
                        assertEquals(A_STLS, stlsReply[0])
                        echoedVersion.set(stlsReply[1])

                        (sslCtx.socketFactory.createSocket(raw, "localhost", server.localPort, false) as SSLSocket).use { tls ->
                            tls.useClientMode = false
                            tls.enabledProtocols = arrayOf("TLSv1.3")
                            tls.needClientAuth = true
                            tls.soTimeout = 8_000
                            tls.startHandshake()

                            val tlsIn = tls.getInputStream()
                            val tlsOut = tls.getOutputStream()
                            // Prove client sends NO duplicate CNXN (or any unsolicited command) after TLS.
                            tls.soTimeout = 400
                            try {
                                val (unexpected, _) = readPacket(tlsIn)
                                extraPostTlsCommand.set(unexpected[0])
                            } catch (_: SocketTimeoutException) {
                                // expected: client waits for server A_CNXN
                            }

                            val banner = "device::features=shell_v2\u0000".toByteArray(Charsets.US_ASCII)
                            writePacket(tlsOut, A_CNXN, 0x01000001, 1_048_576, banner)

                            if (verifyShellExchange) {
                                tls.soTimeout = (dwellAfterConnectMs + 4_000L).toInt()
                                val (openHeader, openPayload) = readPacket(tlsIn)
                                assertEquals(A_OPEN, openHeader[0])
                                shellOpenDest.set(String(openPayload, Charsets.UTF_8).trimEnd('\u0000'))
                                val remoteId = openHeader[1]
                                val serverId = 99
                                writePacket(tlsOut, A_OKAY, serverId, remoteId, ByteArray(0))
                                writePacket(tlsOut, A_WRTE, serverId, remoteId, buildShellV2Frame(SHELL_ID_STDOUT, "ok\n".toByteArray(Charsets.UTF_8)))
                                writePacket(tlsOut, A_WRTE, serverId, remoteId, buildShellV2Frame(SHELL_ID_EXIT, byteArrayOf(0)))
                                writePacket(tlsOut, A_CLSE, serverId, remoteId, ByteArray(0))
                            }

                            tls.soTimeout = 3_000
                            while (tlsIn.read() != -1) {
                                // drain until client closes
                            }
                            val issued = closeIssuedNs.get()
                            if (issued > 0L) {
                                peerEofMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - issued))
                            }
                            peerSawEof.countDown()
                        }
                    }
                } catch (e: java.io.EOFException) {
                    val issued = closeIssuedNs.get()
                    if (issued > 0L) {
                        peerEofMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - issued))
                    }
                    peerSawEof.countDown()
                } catch (t: Throwable) {
                    if (closeIssuedNs.get() > 0L && (t is java.net.SocketException || t is javax.net.ssl.SSLException)) {
                        peerEofMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeIssuedNs.get()))
                        peerSawEof.countDown()
                    } else {
                        serverError.set(t)
                    }
                }
            }.apply { isDaemon = true; start() }

            val session = AdbSessionConnector.connectTlsBounded(
                host = "127.0.0.1",
                port = server.localPort,
                keyProvider = kp,
                timeoutMs = connectTimeoutMs
            )
            try {
                if (dwellAfterConnectMs > 0L) {
                    kotlinx.coroutines.delay(dwellAfterConnectMs)
                    assertFalse("Healthy session must stay open past connect timeout", session.isClosed)
                }
                if (verifyShellExchange) {
                    val res = session.shell("echo ok")
                    assertTrue("shell must succeed", res.isSuccess)
                    assertEquals(0, res.exitCode)
                    assertEquals("ok\n", res.stdoutText)
                }
            } finally {
                closeIssuedNs.set(System.nanoTime())
                session.close()
            }

            assertTrue("Session must await reader and transport exit cleanly", session.awaitClosedAndReadersExited(2_000L))
            assertTrue("Peer must observe EOF/close promptly after session.close()", peerSawEof.await(2, TimeUnit.SECONDS))
            assertTrue("Expected peer EOF well under 1500ms, saw ${peerEofMs.get()}ms", peerEofMs.get() in 0..1_500L)
            peer.join(3_000L)
            assertNull("Server encountered unexpected error: ${serverError.get()}", serverError.get())
            assertEquals(A_CNXN, preTlsCommand.get())
            assertEquals(requestedStlsVersion, echoedVersion.get())
            assertNull("Client must NEVER send an extra command (such as duplicate CNXN) after TLS", extraPostTlsCommand.get())
            if (verifyShellExchange) {
                assertEquals("shell,v2,raw:echo ok", shellOpenDest.get())
            }
        }
    }

    @Test
    fun interop_clientCertRequested_stls01000000_succeedsWithoutDuplicateCnxnAndClosesFast() =
        runInteropCase(requestedStlsVersion = 0x01000000)

    @Test
    fun interop_clientCertRequested_stls01000001_succeedsWithoutDuplicateCnxnAndClosesFast() =
        runInteropCase(requestedStlsVersion = 0x01000001)

    @Test
    fun c07_healthySession_survivesLongerThanConnectTimeout_thenCompletesShellAndClosesFast() =
        runInteropCase(
            requestedStlsVersion = 0x01000001,
            connectTimeoutMs = 1_500L,
            dwellAfterConnectMs = 2_700L,
            verifyShellExchange = true
        )

    @Test
    fun interop_buildTls13ClientCertificate_echoesRequestContextAndWrapsCertificateEntry() = runBlocking {
        val kp = MemoryKeyProvider()
        val identity = buildPairingIdentity(kp)
        val crypto = BcTlsCrypto(SecureRandom())
        val holder = PEMParser(StringReader(identity.certPem)).use { it.readObject() as X509CertificateHolder }
        val tlsCert = crypto.createCertificate(X509CertificateAsn1.getInstance(holder.encoded).encoded)
        val context = byteArrayOf(0x01, 0x02, 0x03)

        val certMsg = BoundedTlsPacketTransport.buildTls13ClientCertificate(context, tlsCert)
        assertArrayEquals(context, certMsg.certificateRequestContext)
        assertEquals(1, certMsg.certificateEntryList.size)

        val emptyCtxMsg = BoundedTlsPacketTransport.buildTls13ClientCertificate(null, tlsCert)
        assertEquals(0, emptyCtxMsg.certificateRequestContext.size)
        assertEquals(1, emptyCtxMsg.certificateEntryList.size)
    }

    @Test
    fun interop_tlsAlertClassification_handlesBothSentAndReceivedWithoutMisclassifyingInternalError() {
        val receivedUnknownCa = RuntimeException("wrap", TlsFatalAlertReceived(48))
        val sentBadCert = RuntimeException("wrap", TlsFatalAlert(42))
        val internalErr = RuntimeException("wrap", TlsFatalAlert(80, IllegalStateException("encode")))

        assertEquals(48.toShort(), BoundedTlsPacketTransport.findTlsFatalAlert(receivedUnknownCa))
        assertEquals(42.toShort(), BoundedTlsPacketTransport.findTlsFatalAlert(sentBadCert))
        assertEquals(80.toShort(), BoundedTlsPacketTransport.findTlsFatalAlert(internalErr))
        assertTrue(BoundedTlsPacketTransport.isCertRejectionAlert(42))
        assertTrue(BoundedTlsPacketTransport.isCertRejectionAlert(46))
        assertTrue(BoundedTlsPacketTransport.isCertRejectionAlert(48))
        assertTrue(BoundedTlsPacketTransport.isCertRejectionAlert(49))
        assertFalse(BoundedTlsPacketTransport.isCertRejectionAlert(80))
    }

    @Test
    fun interop_invalidStlsMagic_rejectedAsProtocolError() = runBlocking {
        val kp = MemoryKeyProvider()
        val identity = buildPairingIdentity(kp)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val peer = Thread {
                try {
                    server.accept().use { raw ->
                        raw.soTimeout = 2_000
                        readPacket(raw.getInputStream())
                        val badHeader = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                            .putInt(A_STLS).putInt(0x01000001).putInt(0).putInt(0).putInt(0).putInt(0x12345678)
                        raw.getOutputStream().write(badHeader.array())
                        raw.getOutputStream().flush()
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }

            val guard = OwnedSocketGuard(Socket(), AdbSocketDeadline(2_000L))
            try {
                BoundedTlsPacketTransport.connectWithGuard("127.0.0.1", server.localPort, identity, guard)
                fail("Expected AdbException.Protocol for invalid A_STLS magic")
            } catch (_: AdbException.Protocol) {
                assertTrue(guard.socket.isClosed)
            } finally {
                guard.closeSession()
                peer.join(2_000L)
            }
        }
    }

    private fun runServerAlertInteropTest(alertDescription: Short): Throwable? = runBlocking {
        val serverIdentity = buildPairingIdentity(MemoryKeyProvider())
        val clientKp = MemoryKeyProvider()
        val crypto = BcTlsCrypto(SecureRandom())
        val serverCertHolder = PEMParser(StringReader(serverIdentity.certPem)).use { it.readObject() as X509CertificateHolder }
        val serverTlsCert = crypto.createCertificate(X509CertificateAsn1.getInstance(serverCertHolder.encoded).encoded)
        val serverKeyInfo = PEMParser(StringReader(serverIdentity.privateKeyPem)).use {
            it.readObject() as org.bouncycastle.asn1.pkcs.PrivateKeyInfo
        }
        val serverPrivKey = org.bouncycastle.crypto.util.PrivateKeyFactory.createKey(serverKeyInfo)

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val peer = Thread {
                try {
                    server.accept().use { raw ->
                        raw.soTimeout = 4_000
                        readPacket(raw.getInputStream())
                        writePacket(raw.getOutputStream(), A_STLS, 0x01000001, 0, ByteArray(0))
                        readPacket(raw.getInputStream())
                        // Keep raw socket open until client finishes writing its flight so Windows
                        // loopback does not send TCP RST and wipe out the TLS fatal alert record.
                        val noCloseIn = object : java.io.FilterInputStream(raw.getInputStream()) {
                            override fun close() = Unit
                        }
                        val noCloseOut = object : java.io.FilterOutputStream(raw.getOutputStream()) {
                            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                            override fun close() = out.flush()
                        }
                        val protocol = org.bouncycastle.tls.TlsServerProtocol(noCloseIn, noCloseOut)
                        val tlsServer = object : org.bouncycastle.tls.DefaultTlsServer(crypto) {
                            override fun getSupportedVersions() = arrayOf(org.bouncycastle.tls.ProtocolVersion.TLSv13)
                            override fun getCertificateRequest() = org.bouncycastle.tls.CertificateRequest(
                                ByteArray(0),
                                java.util.Vector(listOf(org.bouncycastle.tls.SignatureAndHashAlgorithm.rsa_pss_rsae_sha256)),
                                null,
                                null
                            )
                            override fun getCredentials(): org.bouncycastle.tls.TlsCredentials =
                                org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner(
                                    org.bouncycastle.tls.crypto.TlsCryptoParameters(context),
                                    crypto,
                                    serverPrivKey,
                                    BoundedTlsPacketTransport.buildTls13ClientCertificate(ByteArray(0), serverTlsCert),
                                    org.bouncycastle.tls.SignatureAndHashAlgorithm.rsa_pss_rsae_sha256
                                )
                            override fun notifyClientCertificate(clientCertificate: org.bouncycastle.tls.Certificate) {
                                throw TlsFatalAlert(alertDescription)
                            }
                        }
                        try {
                            protocol.accept(tlsServer)
                        } catch (_: Exception) {
                            // Fatal alert was flushed above; gracefully wait for client close.
                        }
                        raw.shutdownOutput()
                        raw.soTimeout = 1_000
                        runCatching {
                            val drain = ByteArray(1024)
                            while (raw.getInputStream().read(drain) != -1) {
                                // Drain remaining client flight so Winsock sends FIN instead of RST.
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Expected alert teardown
                }
            }.apply { isDaemon = true; start() }

            return@runBlocking try {
                AdbSessionConnector.connectTlsBounded("127.0.0.1", server.localPort, clientKp, timeoutMs = 4_000L).close()
                null
            } catch (t: Throwable) {
                t
            } finally {
                peer.join(3_000L)
            }
        }
    }

    @Test
    fun interop_serverRejectsClientCert_mapsToNotPairedInsteadOfGenericTransport() {
        val failure = runServerAlertInteropTest(alertDescription = 46)
        assertTrue("Expected AdbException.NotPaired for certificate_unknown(46), got $failure", failure is AdbException.NotPaired)

        val internalFailure = runServerAlertInteropTest(alertDescription = 80)
        assertTrue("Expected AdbException.Transport (NOT NotPaired) for internal_error(80), got $internalFailure", internalFailure is AdbException.Transport)
    }
}
