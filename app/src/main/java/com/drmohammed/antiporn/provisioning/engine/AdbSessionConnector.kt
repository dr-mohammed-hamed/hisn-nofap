package com.drmohammed.antiporn.provisioning.engine

import com.drmohammed.antiporn.provisioning.engine.transport.AdbConnectStage
import com.drmohammed.antiporn.provisioning.engine.transport.BoundedTlsPacketTransport
import io.github.rhythmcache.adb.AdbConnection
import io.github.rhythmcache.adb.AdbException
import io.github.rhythmcache.adb.AdbKeyProvider
import io.github.rhythmcache.adb.pairing.ConnectionRole
import io.github.rhythmcache.adb.pairing.PairingConnection
import io.github.rhythmcache.adb.pairing.PairingIdentity
import io.github.rhythmcache.adb.pairing.PairingResult
import io.github.rhythmcache.adb.pairing.PeerInfoBuilder
import io.github.rhythmcache.adb.pairing.buildPairingIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Connects and pairs against local wireless ADB endpoints under a single absolute monotonic
 * deadline with external socket ownership, cancellation-safe handoff, and explicit session closing.
 */
internal object AdbSessionConnector {

    private const val DEFAULT_CONNECT_TIMEOUT_MS = AdbConnectSessionController.DEFAULT_TLS_CONNECT_TIMEOUT_MS
    private val inFlightWorkers = AtomicInteger(0)
    @Volatile private var workersIdleLatch = CountDownLatch(0)
    private val workerLatchLock = Any()

    // Dedicated daemon executor for bounded blocking socket handshakes/pairing so coroutine
    // cancellation can close the raw Socket immediately without waiting for the worker to unwind.
    private val ioExecutor: ExecutorService by lazy {
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "Hisn-AdbSessionConnect").apply { isDaemon = true }
        }
    }

    internal fun activeWorkerCount(): Int = inFlightWorkers.get()

    internal fun awaitNoInFlightWorkers(timeoutMs: Long = 2_000L): Boolean {
        val latch = synchronized(workerLatchLock) { workersIdleLatch }
        return latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS) && inFlightWorkers.get() == 0
    }

    private fun runTracked(block: () -> Unit) {
        synchronized(workerLatchLock) {
            if (inFlightWorkers.getAndIncrement() == 0) {
                workersIdleLatch = CountDownLatch(1)
            }
        }
        try {
            ioExecutor.execute {
                try {
                    block()
                } finally {
                    synchronized(workerLatchLock) {
                        if (inFlightWorkers.decrementAndGet() == 0) {
                            workersIdleLatch.countDown()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            synchronized(workerLatchLock) {
                if (inFlightWorkers.decrementAndGet() == 0) {
                    workersIdleLatch.countDown()
                }
            }
            throw t
        }
    }

    /**
     * Connects over Wireless ADB TLS 1.3 and completes the ADB handshake under [timeoutMs].
     *
     * Uses public [AdbConnection.Companion.connect] with `skipInitialCnxn = true` because
     * [BoundedTlsPacketTransport] already exchanged `A_CNXN` before `A_STLS`.
     */
    suspend fun connectTlsBounded(
        host: String,
        port: Int,
        keyProvider: AdbKeyProvider,
        timeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
        onStage: (AdbConnectStage) -> Unit = {},
        deadlineOverride: AdbSocketDeadline? = null
    ): OwnedAdbSession {
        val deadline = deadlineOverride ?: AdbSocketDeadline(timeoutMs.coerceAtLeast(1L))
        if (deadline.isExpired()) {
            throw AdbException.Timeout("ADB connect deadline expired before identity prep")
        }
        val identity = withContext(Dispatchers.IO) {
            buildPairingIdentity(keyProvider)
        }
        currentCoroutineContext().ensureActive()
        val guard = OwnedSocketGuard(Socket(), deadline)
        val transport = openTransportBounded(host, port, identity, guard, onStage)
        var connection: AdbConnection? = null
        return try {
            currentCoroutineContext().ensureActive()
            val remainingForAdb = deadline.remainingMs()
            if (remainingForAdb <= 0L) {
                throw AdbException.Timeout("ADB deadline expired before ADB handshake")
            }
            onStage(AdbConnectStage.ADB_HANDSHAKE)
            // Clear SO_TIMEOUT before AdbConnection launches its background reader coroutine so a
            // post-handshake read() cannot inherit the short connect SO_TIMEOUT and kill a healthy
            // session after handoff. The independent guard watchdog still enforces the deadline
            // by closing the socket until handoffToSession() succeeds.
            guard.socket.soTimeout = 0
            val conn = AdbConnection.connect(
                transport = transport,
                keyProvider = keyProvider,
                handshakeTimeoutMs = remainingForAdb,
                skipInitialCnxn = true
            )
            connection = conn
            currentCoroutineContext().ensureActive()
            // Atomically transfer socket ownership and disarm the connect watchdog so legitimate
            // post-connect ADB commands longer than the candidate timeout stay alive.
            guard.handoffToSession()
            onStage(AdbConnectStage.CONNECTED)
            OwnedAdbSession(connection = conn, transport = transport, guard = guard)
        } catch (ce: CancellationException) {
            cleanupSessionFailure(guard, connection, transport, isCancellation = true)
            throw ce
        } catch (t: Throwable) {
            val terminalState = guard.arbitrateCompletion()
            val wasCancelled = terminalState == OwnedSocketGuard.GuardState.CANCELLED
            val wasTimedOut = terminalState == OwnedSocketGuard.GuardState.TIMED_OUT
            cleanupSessionFailure(guard, connection, transport, isCancellation = wasCancelled)
            when {
                wasCancelled -> throw CancellationException("ADB connect cancelled during ADB_HANDSHAKE", t)
                t is SocketTimeoutException -> throw AdbException.Timeout("ADB connect deadline expired during ADB_HANDSHAKE")
                wasTimedOut && t !is AdbException.Timeout -> throw AdbException.Timeout("ADB connect deadline expired during ADB_HANDSHAKE")
                else -> throw t
            }
        }
    }

    private fun cleanupSessionFailure(
        guard: OwnedSocketGuard,
        connection: AdbConnection?,
        transport: BoundedTlsPacketTransport,
        isCancellation: Boolean
    ) {
        if (isCancellation) {
            guard.cancelFromCoroutine()
        }
        guard.closeSession()
        runCatching { connection?.close() }
        runCatching { transport.close() }
    }

    /**
     * Executes SPAKE2/TLS wireless pairing under an absolute monotonic [AdbSocketDeadline] with
     * external socket ownership so silent pairing peers cannot block past the deadline or cancel.
     */
    suspend fun pairTlsBounded(
        host: String,
        port: Int,
        pairingCode: String,
        keyProvider: AdbKeyProvider,
        timeoutMs: Long = AdbPairingGateway.PAIR_PER_HOST_TIMEOUT_MS,
        deadlineOverride: AdbSocketDeadline? = null
    ): Result<PairingResult> {
        val deadline = deadlineOverride ?: AdbSocketDeadline(timeoutMs.coerceAtLeast(1L))
        if (deadline.isExpired()) {
            return Result.failure(SocketTimeoutException("SPAKE2 pairing deadline expired before start"))
        }
        val (identity, peerInfo) = withContext(Dispatchers.IO) {
            val id = buildPairingIdentity(keyProvider)
            val info = PeerInfoBuilder.forOurKeyProvider(keyProvider)
            id to info
        }
        currentCoroutineContext().ensureActive()
        val guard = OwnedSocketGuard(Socket(), deadline)
        val password = pairingCode.toByteArray(Charsets.UTF_8)
        return suspendCancellableCoroutine { cont ->
            guard.armWatchdog()
            cont.invokeOnCancellation {
                guard.cancelFromCoroutine()
            }
            try {
                runTracked {
                    try {
                        guard.socket.tcpNoDelay = true
                        guard.socket.connect(
                            InetSocketAddress(host, port),
                            guard.deadline.requireRemainingIntMs("PAIR_SOCKET_CONNECT")
                        )
                        guard.socket.soTimeout = guard.deadline.requireRemainingIntMs("PAIR_TLS_SPAKE2")
                        val result = PairingConnection.run(
                            socket = guard.socket,
                            role = ConnectionRole.CLIENT,
                            password = password,
                            ourPeerInfo = peerInfo,
                            identity = identity
                        )
                        val terminalState = guard.arbitrateCompletion()
                        if (cont.isActive) {
                            when (terminalState) {
                                OwnedSocketGuard.GuardState.CANCELLED ->
                                    cont.resumeWithException(CancellationException("SPAKE2 pairing cancelled"))
                                OwnedSocketGuard.GuardState.TIMED_OUT ->
                                    cont.resume(Result.failure(SocketTimeoutException("SPAKE2 pairing deadline expired")))
                                else -> cont.resume(result)
                            }
                        }
                    } catch (t: Throwable) {
                        val terminalState = guard.arbitrateCompletion()
                        if (cont.isActive) {
                            when {
                                terminalState == OwnedSocketGuard.GuardState.CANCELLED || t is CancellationException ->
                                    cont.resumeWithException(CancellationException("SPAKE2 pairing cancelled", t))
                                terminalState == OwnedSocketGuard.GuardState.TIMED_OUT ->
                                    cont.resume(Result.failure(SocketTimeoutException("SPAKE2 pairing deadline expired")))
                                t is SocketTimeoutException -> cont.resume(Result.failure(t))
                                else -> cont.resume(Result.failure(t))
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                guard.closeSession()
                if (cont.isActive) {
                    cont.resume(Result.failure(t))
                }
            }
        }
    }

    internal suspend fun openTransportBounded(
        host: String,
        port: Int,
        identity: PairingIdentity,
        guard: OwnedSocketGuard,
        onStage: (AdbConnectStage) -> Unit = {}
    ): BoundedTlsPacketTransport = suspendCancellableCoroutine { cont ->
        guard.armWatchdog()
        cont.invokeOnCancellation {
            guard.cancelFromCoroutine()
        }
        try {
            runTracked {
                try {
                    val transport = BoundedTlsPacketTransport.connectWithGuard(
                        host = host,
                        port = port,
                        identity = identity,
                        guard = guard,
                        onStage = onStage
                    )
                    if (cont.isActive && !guard.cancelled && !guard.timedOut && !guard.deadline.isExpired()) {
                        cont.resume(value = transport, onCancellation = { _, value, _ ->
                            runCatching { value.close() }
                            guard.closeSession()
                        })
                    } else {
                        // Race: coroutine cancelled or deadline/watchdog expired right after transport opened.
                        val terminalState = guard.arbitrateCompletion()
                        runCatching { transport.close() }
                        if (cont.isActive) {
                            if (terminalState == OwnedSocketGuard.GuardState.CANCELLED) {
                                cont.resumeWithException(CancellationException("ADB connect cancelled"))
                            } else {
                                cont.resumeWithException(AdbException.Timeout("ADB connect deadline expired"))
                            }
                        }
                    }
                } catch (t: Throwable) {
                    val terminalState = guard.arbitrateCompletion()
                    if (cont.isActive) {
                        when {
                            terminalState == OwnedSocketGuard.GuardState.CANCELLED || t is CancellationException ->
                                cont.resumeWithException(CancellationException("ADB connect cancelled", t))
                            terminalState == OwnedSocketGuard.GuardState.TIMED_OUT && t !is AdbException.Timeout ->
                                cont.resumeWithException(AdbException.Timeout("ADB connect deadline expired"))
                            else -> cont.resumeWithException(t)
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
