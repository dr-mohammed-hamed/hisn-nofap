package com.drmohammed.antiporn.provisioning.engine.transport

import com.drmohammed.antiporn.provisioning.engine.AdbSocketDeadline
import com.drmohammed.antiporn.provisioning.engine.OwnedSocketGuard
import io.github.rhythmcache.adb.AdbException
import io.github.rhythmcache.adb.AdbPacket
import io.github.rhythmcache.adb.PacketTransport
import io.github.rhythmcache.adb.pairing.PairingIdentity
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.buffer
import okio.sink
import okio.source
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.CertificateRequest
import org.bouncycastle.tls.DefaultTlsClient
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsAuthentication
import org.bouncycastle.tls.TlsClientContext
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsFatalAlert
import org.bouncycastle.tls.TlsServerCertificate
import org.bouncycastle.tls.crypto.TlsCryptoParameters
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCertificate
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import org.bouncycastle.crypto.util.PrivateKeyFactory
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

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
 * Unlike upstream `TlsPacketTransport.connect`, this transport owns the [Socket] before TCP
 * connect, enforces an absolute monotonic [AdbSocketDeadline] across connect, partial `A_STLS`
 * header reads, and the TLS 1.3 handshake, and closes the socket from an independent watchdog
 * thread on timeout or coroutine cancellation.
 */
internal class BoundedTlsPacketTransport private constructor(
    private val guard: OwnedSocketGuard,
    private val tlsProtocol: TlsClientProtocol,
    private val source: BufferedSource,
    private val sink: BufferedSink
) : PacketTransport {

    private val closed = AtomicBoolean(false)

    @Synchronized
    override fun send(packet: AdbPacket) {
        try {
            packet.writeTo(sink)
            sink.flush()
        } catch (e: IOException) {
            throw AdbException.Transport("Failed to send ADB packet", e)
        }
    }

    override fun recv(): AdbPacket = AdbPacket.readFrom(source)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            tlsProtocol.close()
        } catch (_: Exception) {
            // Best-effort close.
        }
        guard.closeOnce()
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

        private fun isCertRejectionAlert(alertDescription: Short): Boolean =
            alertDescription == TLS_ALERT_BAD_CERTIFICATE ||
                alertDescription == TLS_ALERT_CERTIFICATE_UNKNOWN ||
                alertDescription == TLS_ALERT_UNKNOWN_CA ||
                alertDescription == TLS_ALERT_ACCESS_DENIED

        private fun parseIdentity(certPem: String, privateKeyPem: String): Pair<Certificate, org.bouncycastle.crypto.params.AsymmetricKeyParameter> {
            val certHolder = PEMParser(StringReader(certPem)).use { it.readObject() as? X509CertificateHolder }
                ?: throw IllegalStateException("Invalid client certificate PEM")
            val cert = BcTlsCertificate(sharedCrypto, certHolder.encoded)
            val chain = Certificate(arrayOf(cert))
            val keyInfo = PEMParser(StringReader(privateKeyPem)).use { it.readObject() as? PrivateKeyInfo }
                ?: throw IllegalStateException("Invalid client private key PEM")
            val privKey = PrivateKeyFactory.createKey(keyInfo)
            return chain to privKey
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
                val command = ByteBuffer.wrap(header, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (command != A_STLS) {
                    throw AdbException.Protocol("Expected A_STLS header")
                }

                stage = AdbConnectStage.SEND_STLS
                onStage(stage)
                output.write(packetBytes(A_STLS, A_VERSION, 0, ByteArray(0)))
                output.flush()

                stage = AdbConnectStage.TLS_HANDSHAKE
                onStage(stage)
                val (certChain, privKey) = parseIdentity(identity.certPem, identity.privateKeyPem)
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
                            // Local Wireless ADB server uses a self-signed ephemeral cert pinned by pairing session.
                        }

                        override fun getClientCredentials(certificateRequest: CertificateRequest): TlsCredentials {
                            val ctx = capturedContext
                                ?: throw IllegalStateException("TLS client context missing")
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
            } catch (e: TlsFatalAlert) {
                runCatching { tlsProtocol?.close() }
                guard.closeOnce()
                if (isCertRejectionAlert(e.alertDescription)) {
                    throw AdbException.NotPaired("Peer rejected TLS certificate", e)
                }
                throw AdbException.Transport("TLS alert during $stage", e)
            } catch (e: SocketTimeoutException) {
                runCatching { tlsProtocol?.close() }
                guard.closeOnce()
                throw AdbException.Timeout("ADB connect timed out during $stage")
            } catch (e: SocketException) {
                runCatching { tlsProtocol?.close() }
                guard.closeOnce()
                if (guard.timedOut) {
                    throw AdbException.Timeout("ADB connect deadline expired during $stage")
                }
                throw AdbException.Transport("Socket error during $stage", e)
            } catch (e: AdbException) {
                runCatching { tlsProtocol?.close() }
                guard.closeOnce()
                throw e
            } catch (e: Exception) {
                runCatching { tlsProtocol?.close() }
                guard.closeOnce()
                throw AdbException.Transport("Failed during $stage", e)
            }
        }
    }
}
