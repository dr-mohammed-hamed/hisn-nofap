package com.drmohammed.antiporn.provisioning.engine

import com.drmohammed.antiporn.provisioning.engine.transport.AdbConnectStage
import com.drmohammed.antiporn.provisioning.engine.transport.BoundedTlsPacketTransport
import io.github.rhythmcache.adb.AdbClient
import io.github.rhythmcache.adb.AdbKeyProvider
import io.github.rhythmcache.adb.pairing.buildPairingIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Connects to a local wireless ADB endpoint under a single absolute monotonic deadline with
 * external socket ownership and cancellation-safe resource handoff.
 */
internal object AdbSessionConnector {

    private const val DEFAULT_CONNECT_TIMEOUT_MS = AdbConnectSessionController.DEFAULT_TLS_CONNECT_TIMEOUT_MS

    // Dedicated daemon executor for bounded blocking socket handshakes so coroutine cancellation
    // can close the raw Socket immediately without waiting for the worker thread to unwind.
    private val ioExecutor: ExecutorService by lazy {
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "Hisn-AdbSessionConnect").apply { isDaemon = true }
        }
    }

    suspend fun connectTlsBounded(
        host: String,
        port: Int,
        keyProvider: AdbKeyProvider,
        timeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
        onStage: (AdbConnectStage) -> Unit = {}
    ): AdbClient {
        val effectiveTimeoutMs = timeoutMs.coerceAtLeast(1L)
        val deadline = AdbSocketDeadline(effectiveTimeoutMs)
        val identity = withContext(Dispatchers.IO) {
            buildPairingIdentity(keyProvider)
        }
        val guard = OwnedSocketGuard(Socket(), deadline)
        val transport = openTransportBounded(host, port, identity, guard, onStage)
        return try {
            val remainingForAdb = deadline.remainingMs()
            if (remainingForAdb <= 0L) {
                throw SocketTimeoutException("ADB deadline expired before ADB handshake")
            }
            onStage(AdbConnectStage.ADB_HANDSHAKE)
            val client = AdbClient.connect(transport, keyProvider, remainingForAdb)
            // Atomically transfer socket ownership and disarm the connect deadline watchdog so
            // legitimate post-connect ADB commands longer than the candidate timeout stay alive.
            try {
                guard.handoffToSession()
            } catch (ce: CancellationException) {
                runCatching { client.close() }
                runCatching { transport.close() }
                throw ce
            } catch (te: SocketTimeoutException) {
                runCatching { client.close() }
                runCatching { transport.close() }
                throw te
            }
            onStage(AdbConnectStage.CONNECTED)
            client
        } catch (ce: CancellationException) {
            guard.cancelFromCoroutine()
            runCatching { transport.close() }
            throw ce
        } catch (t: Throwable) {
            runCatching { transport.close() }
            guard.closeOnce()
            throw t
        }
    }

    internal suspend fun openTransportBounded(
        host: String,
        port: Int,
        identity: io.github.rhythmcache.adb.pairing.PairingIdentity,
        guard: OwnedSocketGuard,
        onStage: (AdbConnectStage) -> Unit = {}
    ): BoundedTlsPacketTransport = suspendCancellableCoroutine { cont ->
        guard.armWatchdog()
        cont.invokeOnCancellation {
            guard.cancelFromCoroutine()
        }
        try {
            ioExecutor.execute {
                try {
                    val transport = BoundedTlsPacketTransport.connectWithGuard(
                        host = host,
                        port = port,
                        identity = identity,
                        guard = guard,
                        onStage = onStage
                    )
                    if (cont.isActive) {
                        cont.resume(transport)
                    } else {
                        // Race: coroutine cancelled right after transport opened -> close immediately.
                        runCatching { transport.close() }
                        guard.closeOnce()
                    }
                } catch (t: Throwable) {
                    guard.closeOnce()
                    if (cont.isActive) {
                        if (guard.cancelled) {
                            cont.resumeWithException(CancellationException("ADB connect cancelled", t))
                        } else {
                            cont.resumeWithException(t)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            guard.closeOnce()
            if (cont.isActive) {
                cont.resumeWithException(t)
            }
        }
    }
}
