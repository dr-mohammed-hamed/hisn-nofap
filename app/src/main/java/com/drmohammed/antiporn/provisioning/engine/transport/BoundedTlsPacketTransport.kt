package com.drmohammed.antiporn.provisioning.engine.transport

import com.drmohammed.antiporn.provisioning.engine.AdbSocketDeadline
import com.drmohammed.antiporn.provisioning.engine.OwnedSocketGuard
import io.github.rhythmcache.adb.AdbException
import io.github.rhythmcache.adb.AdbPacket
import io.github.rhythmcache.adb.PacketTransport
import io.github.rhythmcache.adb.pairing.PairingIdentity
import kotlinx.coroutines.CancellationException
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.buffer
import okio.sink
import okio.source
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.x509.Certificate as X509CertificateAsn1
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.crypto.params.AsymmetricKeyParameter
import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.CertificateEntry
import org.bouncycastle.tls.CertificateRequest
import org.bouncycastle.tls.DefaultTlsClient
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsAuthentication
import org.bouncycastle.tls.TlsClientContext
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsFatalAlert
import org.bouncycastle.tls.TlsFatalAlertReceived
import org.bouncycastle.tls.TlsServerCertificate
import org.bouncycastle.tls.TlsUtils
import org.bouncycastle.tls.crypto.TlsCertificate
import org.bouncycastle.tls.crypto.TlsCryptoParameters
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import java.io.EOFException
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.io.StringReader
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Connect stage reached during a bounded wireless ADB TLS session attempt.
 * Used for safe diagnostics without exposing endpoints or key material.
 */
enum class AdbConnectStage {
    SOCKET_CONNECT,
    SEND_CNXN,
    READ_STLS_HEADER,
    SEND_STLS,
    TLS_HANDSHAKE,
    ADB_HANDSHAKE,
    CONNECTED
}

/**
 * Bounded [PacketTransport] implementation modeled on `adb-kt:v1.0.13` `TlsPacketTransport`
 * (Apache License 2.0, upstream commit `394dea235b4bfb2ebbfba5a821bbe4f6cd59e460`).
 *
 * Key guarantees:
 * 1. Owns the [Socket] before TCP connect and enforces an absolute monotonic [AdbSocketDeadline]
 *    across connect, partial `A_STLS` header reads, and the TLS 1.3 handshake.
 * 2. Builds TLS 1.3 client [Certificate] messages with [CertificateEntry] and echoes the server's
 *    `certificate_request_context` (RFC 8446 §4.4.2).
 * 3. Validates `A_STLS` header magic and echoes the peer's requested `A_STLS` version unchanged.
 * 4. Classifies both [TlsFatalAlertReceived] and [TlsFatalAlert] certificate-rejection alerts
 *    (42, 46, 48, 49) as [AdbException.NotPaired] during both handshake and [recv].
 * 5. Closes the raw socket BEFORE [TlsClientProtocol.close] on teardown so blocked readers unblock
 *    immediately and peers observe EOF without waiting on internal TLS locks.
 */
internal class BoundedTlsPacketTransport private constructor(
    private val guard: OwnedSocketGuard,
    private val tlsProtocol: TlsClientProtocol,
    private val source: BufferedSource,
    private val sink: BufferedSink
) : PacketTransport {

    private val closed = AtomicBoolean(false)
    private val closeLatch = CountDownLatch(1)
    private val activeReaders = AtomicInteger(0)
    @Volatile private var readerIdleLatch = CountDownLatch(0)
    private val readerStateLock = Any()

    @Synchronized
    override fun send(pkt: AdbPacket) {
        try {
            pkt.writeTo(sink)
            sink.flush()
        } catch (e: IOException) {
            throw AdbException.Transport("Failed to send ADB packet", e)
        }
    }

    override fun recv(): AdbPacket {
        synchronized(readerStateLock) {
            if (activeReaders.getAndIncrement() == 0) {
                readerIdleLatch = CountDownLatch(1)
            }
        }
        return try {
            AdbPacket.readFrom(source)
        } catch (e: AdbException.Transport) {
            rethrowClassifiedRecvFailure(e)
        } catch (e: IOException) {
            rethrowClassifiedRecvFailure(AdbException.Transport("Failed reading ADB packet", e))
        } finally {
            synchronized(readerStateLock) {
                if (activeReaders.decrementAndGet() == 0) {
                    readerIdleLatch.countDown()
                }
            }
        }
    }

    private fun rethrowClassifiedRecvFailure(error: AdbException.Transport): Nothing {
        // Never map a watchdog-closed socket to AdbException.Timeout here: AdbConnection.ioLoop
        // treats Timeout as a retryable poll timeout and would spin on the closed socket.
        // AdbSessionConnector arbitrates guard.arbitrateCompletion() == TIMED_OUT into Timeout.
        val alert = findTlsFatalAlert(error)
        if (alert != null && isCertRejectionAlert(alert)) {
            throw AdbException.NotPaired("Peer rejected TLS certificate", error)
        }
        throw error
    }

    override fun close() {
        val firstClose = closed.compareAndSet(false, true)
        // Always close raw socket first so any blocked recv() unwinds immediately without
        // deadlocking on BouncyCastle internal record-stream locks.
        guard.closeSession()
        if (firstClose) {
            try {
                tlsProtocol.close()
            } catch (_: Exception) {
                // Best-effort close after raw socket shutdown.
            } finally {
                closeLatch.countDown()
            }
        }
    }

    internal fun isClosed(): Boolean = closed.get()

    internal fun hasActiveReaders(): Boolean = activeReaders.get() > 0

    internal fun awaitClosedAndReadersExited(timeoutMs: Long): Boolean {
        val safeTimeout = timeoutMs.coerceAtLeast(1L)
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(safeTimeout)
        if (!closeLatch.await(safeTimeout, TimeUnit.MILLISECONDS)) return false
        val latch = synchronized(readerStateLock) { readerIdleLatch }
        val remainingNs = (deadlineNs - System.nanoTime()).coerceAtLeast(1L)
        return latch.await(remainingNs, TimeUnit.NANOSECONDS) && activeReaders.get() == 0
    }

    companion object {
        private const val A_CNXN = 0x4E584E43 // "CNXN" LE
        private const val A_STLS = 0x534C5453 // "STLS" LE
        private const val A_VERSION = 0x01000001
        private const val MAX_PAYLOAD = 1024 * 1024
        private const val STLS_HEADER_BYTES = 24
        private const val TLS_ALERT_BAD_CERTIFICATE: Short = 42
        private const val TLS_ALERT_CERTIFICATE_UNKNOWN: Short = 46
        private const val TLS_ALERT_UNKNOWN_CA: Short = 48
        private const val TLS_ALERT_ACCESS_DENIED: Short = 49

        // Upstream adb-kt v1.0.13 ConstantsKt.HOST_FEATURES_BYTES (Apache 2.0).
        private val HOST_FEATURES_BYTES: ByteArray = (
            "host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir,apex,abb," +
                "fixed_push_symlink_timestamp,abb_exec,remount_shell,track_app," +
                "sendrecv_v2,sendrecv_v2_brotli,sendrecv_v2_lz4,sendrecv_v2_zstd," +
                "sendrecv_v2_dry_run_send,openscreen_mdns\u0000"
            ).toByteArray(Charsets.US_ASCII)

        private val sharedCrypto: BcTlsCrypto by lazy { BcTlsCrypto(SecureRandom()) }

        internal fun isCertRejectionAlert(alertDescription: Short): Boolean =
            alertDescription == TLS_ALERT_BAD_CERTIFICATE ||
                alertDescription == TLS_ALERT_CERTIFICATE_UNKNOWN ||
                alertDescription == TLS_ALERT_UNKNOWN_CA ||
                alertDescription == TLS_ALERT_ACCESS_DENIED

        internal fun findTlsFatalAlert(t: Throwable?): Short? {
            var cur: Throwable? = t
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            while (cur != null && seen.add(cur)) {
                when (cur) {
                    is TlsFatalAlertReceived -> return cur.alertDescription
                    is TlsFatalAlert -> return cur.alertDescription
                }
                cur = cur.cause
            }
            return null
        }

        internal fun buildTls13ClientCertificate(
            requestContext: ByteArray?,
            clientCert: TlsCertificate
        ): Certificate = Certificate(
            requestContext ?: TlsUtils.EMPTY_BYTES,
            arrayOf(CertificateEntry(clientCert, null))
        )

        internal fun parseIdentity(certPem: String, privateKeyPem: String): Pair<TlsCertificate, AsymmetricKeyParameter> {
            val certHolder = PEMParser(StringReader(certPem)).use { it.readObject() as? X509CertificateHolder }
                ?: throw IllegalStateException("Invalid client certificate PEM")
            val x509Cert = X509CertificateAsn1.getInstance(certHolder.encoded)
            val tlsCert = sharedCrypto.createCertificate(x509Cert.encoded)
                ?: throw IllegalStateException("Failed creating TLS client certificate")
            val keyObj = PEMParser(StringReader(privateKeyPem)).use { it.readObject() }
            val keyInfo: PrivateKeyInfo = when (keyObj) {
                is PrivateKeyInfo -> keyObj
                is PEMKeyPair -> keyObj.privateKeyInfo
                else -> throw IllegalStateException("Unsupported client private key PEM type: ${keyObj?.javaClass?.simpleName}")
            }
            val privKey = PrivateKeyFactory.createKey(keyInfo)
            return tlsCert to privKey
        }

        private fun packetBytes(command: Int, arg0: Int, arg1: Int, payload: ByteArray): ByteArray {
            val buffer = Buffer()
            AdbPacket(command, arg0, arg1, payload).writeTo(buffer)
            return buffer.readByteArray()
        }

        private fun readFullyBounded(
            socket: Socket,
            input: InputStream,
            target: ByteArray,
            deadline: AdbSocketDeadline
        ) {
            var offset = 0
            while (offset < target.size) {
                socket.soTimeout = deadline.requireRemainingIntMs(AdbConnectStage.READ_STLS_HEADER.name)
                val read = input.read(target, offset, target.size - offset)
                if (read == -1) {
                    throw EOFException("EOF reached while reading A_STLS header")
                }
                offset += read
            }
        }

        /**
         * Opens a socket guarded by [guard], performs the `A_CNXN` / `A_STLS` upgrade and TLS 1.3
         * handshake strictly within [guard.deadline], and returns a ready [BoundedTlsPacketTransport].
         *
         * On any failure, closes TLS and socket resources before rethrowing.
         */
        fun connectWithGuard(
            host: String,
            port: Int,
            identity: PairingIdentity,
            guard: OwnedSocketGuard,
            onStage: (AdbConnectStage) -> Unit = {}
        ): BoundedTlsPacketTransport {
            var tlsProtocol: TlsClientProtocol? = null
            var stage = AdbConnectStage.SOCKET_CONNECT
            try {
                onStage(stage)
                guard.socket.tcpNoDelay = true
                guard.socket.connect(
                    InetSocketAddress(host, port),
                    guard.deadline.requireRemainingIntMs(stage.name)
                )
                guard.socket.soTimeout = guard.deadline.requireRemainingIntMs(stage.name)

                val input = guard.socket.getInputStream()
                val output: OutputStream = guard.socket.getOutputStream()

                stage = AdbConnectStage.SEND_CNXN
                onStage(stage)
                output.write(packetBytes(A_CNXN, A_VERSION, MAX_PAYLOAD, HOST_FEATURES_BYTES))
                output.flush()

                stage = AdbConnectStage.READ_STLS_HEADER
                onStage(stage)
                val header = ByteArray(STLS_HEADER_BYTES)
                readFullyBounded(guard.socket, input, header, guard.deadline)
                val headerBuf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val command = headerBuf.getInt(0)
                val serverStlsVersion = headerBuf.getInt(4)
                val magic = headerBuf.getInt(20)
                if (command != A_STLS || (command xor magic) != -1) {
                    throw AdbException.Protocol("Expected valid A_STLS header")
                }

                stage = AdbConnectStage.SEND_STLS
                onStage(stage)
                output.write(packetBytes(A_STLS, serverStlsVersion, 0, ByteArray(0)))
                output.flush()

                stage = AdbConnectStage.TLS_HANDSHAKE
                onStage(stage)
                val (clientCert, privKey) = parseIdentity(identity.certPem, identity.privateKeyPem)
                var capturedContext: TlsClientContext? = null
                val tlsClient = object : DefaultTlsClient(sharedCrypto) {
                    override fun getSupportedVersions(): Array<ProtocolVersion> =
                        arrayOf(ProtocolVersion.TLSv13)

                    override fun init(context: TlsClientContext) {
                        capturedContext = context
                        super.init(context)
                    }

                    override fun getAuthentication(): TlsAuthentication = object : TlsAuthentication {
                        override fun notifyServerCertificate(serverCertificate: TlsServerCertificate) {
                            // Local Wireless ADB presents an ephemeral self-signed server certificate
                            // without TLS-level pinning; trust is established by mutual TLS client
                            // authentication against the adb_keys entry registered during SPAKE2 pairing.
                        }

                        override fun getClientCredentials(certificateRequest: CertificateRequest): TlsCredentials {
                            val ctx = capturedContext
                                ?: throw IllegalStateException("TLS client context missing")
                            val certChain = buildTls13ClientCertificate(
                                requestContext = certificateRequest.certificateRequestContext,
                                clientCert = clientCert
                            )
                            return BcDefaultTlsCredentialedSigner(
                                TlsCryptoParameters(ctx),
                                sharedCrypto,
                                privKey,
                                certChain,
                                SignatureAndHashAlgorithm.rsa_pss_rsae_sha256
                            )
                        }
                    }
                }
                guard.socket.soTimeout = guard.deadline.requireRemainingIntMs(stage.name)
                val protocol = TlsClientProtocol(input, output)
                tlsProtocol = protocol
                protocol.connect(tlsClient)

                val bufferedSource = protocol.inputStream.source().buffer()
                val bufferedSink = protocol.outputStream.sink().buffer()
                return BoundedTlsPacketTransport(guard, protocol, bufferedSource, bufferedSink)
            } catch (e: CancellationException) {
                cleanupFailedConnect(guard, tlsProtocol)
                throw e
            } catch (e: SocketTimeoutException) {
                cleanupFailedConnect(guard, tlsProtocol)
                if (guard.cancelled) throw CancellationException("ADB connect cancelled during $stage", e)
                throw AdbException.Timeout("ADB connect timed out during $stage")
            } catch (e: SocketException) {
                cleanupFailedConnect(guard, tlsProtocol)
                if (guard.cancelled) throw CancellationException("ADB connect cancelled during $stage", e)
                if (guard.timedOut) throw AdbException.Timeout("ADB connect deadline expired during $stage")
                throw AdbException.Transport("Socket error during $stage", e)
            } catch (e: AdbException) {
                cleanupFailedConnect(guard, tlsProtocol)
                if (guard.cancelled) throw CancellationException("ADB connect cancelled during $stage", e)
                if (guard.timedOut && e !is AdbException.Timeout) {
                    throw AdbException.Timeout("ADB connect deadline expired during $stage")
                }
                throw e
            } catch (e: Exception) {
                cleanupFailedConnect(guard, tlsProtocol)
                if (guard.cancelled) throw CancellationException("ADB connect cancelled during $stage", e)
                if (guard.timedOut) throw AdbException.Timeout("ADB connect deadline expired during $stage")
                val alert = findTlsFatalAlert(e)
                if (alert != null && isCertRejectionAlert(alert)) {
                    throw AdbException.NotPaired("Peer rejected TLS certificate", e)
                }
                if (alert != null) {
                    throw AdbException.Transport("TLS alert ($alert) during $stage", e)
                }
                throw AdbException.Transport("Failed during $stage", e)
            }
        }

        private fun cleanupFailedConnect(guard: OwnedSocketGuard, tlsProtocol: TlsClientProtocol?) {
            // Close raw socket first so interrupted I/O unwinds without waiting on BC record locks.
            guard.closeOnce()
            runCatching { tlsProtocol?.close() }
        }
    }
}
