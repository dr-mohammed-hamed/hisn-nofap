package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.os.SystemClock
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.AdbException
import io.github.rhythmcache.adb.FileKeyProvider
import io.github.rhythmcache.adb.pairing.PairingException
import io.github.rhythmcache.adb.pairing.PairingResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.net.SocketTimeoutException
import java.util.Locale

/**
 * Proof that a wireless ADB TLS pairing handshake succeeded without exposing peer
 * metadata or certificates. Intentionally distinct from [Unit] so callers cannot
 * silently discard a [Result] returned by the underlying ADB client library.
 */
internal sealed interface PairingHandshakeProof {
    data object Verified : PairingHandshakeProof
}

/**
 * Boundary adapter around bounded wireless ADB TLS pairing returning a typed [Result].
 */
internal fun interface PairingTransportCaller {
    suspend fun pair(host: String, port: Int, pairingCode: String): Result<PairingHandshakeProof>
}

/**
 * Extended caller allowing [AdbPairingGateway.pairWithHostFallback] to enforce a shared
 * monotonic socket deadline across host candidates without resetting per host.
 */
internal interface BudgetedPairingTransportCaller : PairingTransportCaller {
    suspend fun pairWithTimeout(
        host: String,
        port: Int,
        pairingCode: String,
        timeoutMs: Long
    ): Result<PairingHandshakeProof>

    override suspend fun pair(host: String, port: Int, pairingCode: String): Result<PairingHandshakeProof> =
        pairWithTimeout(host, port, pairingCode, AdbPairingGateway.PAIR_PER_HOST_TIMEOUT_MS)
}

/**
 * Abstraction over [AdbPairingKeyStore] for deterministic pairing lifecycle testing.
 */
internal interface PairingKeyStorePort {
    fun hasVerifiedKey(): Boolean
    fun hasNonEmptyKeyFile(): Boolean
    fun verifyPersistedKeyMatches(expectedPrivateKeyBytes: ByteArray?): Boolean
    fun markUnverified(): Boolean
    fun markVerified(): Boolean
    fun deleteUnverifiedKey()
}

/**
 * Event sink decoupling pairing telemetry from Android framework storage in unit tests.
 */
internal fun interface PairingEventSink {
    fun record(
        action: String,
        isSuccess: Boolean,
        executionTimeMs: Long,
        error: String?
    )
}

internal sealed interface PairingPhaseOutcome {
    /**
     * Handshake succeeded.
     * - [keyVerified]: unverified marker is cleared and disk key passed verification.
     * - [keyResumable]: safe to persist connect recovery and advertise saved-key retry across restarts.
     */
    data class Paired(
        val keyVerified: Boolean,
        val keyResumable: Boolean,
        val pairDurationMs: Long
    ) : PairingPhaseOutcome

    data class TimedOut(
        val timeoutException: Throwable,
        val pairDurationMs: Long
    ) : PairingPhaseOutcome

    data object StorageUnavailable : PairingPhaseOutcome

    data class WrongPairingCode(
        val cause: Throwable
    ) : PairingPhaseOutcome
}

internal data class PairingPhaseEvents(
    val startEvent: String,
    val successEvent: String,
    val keyMarkerFailedEvent: String = "PAIR_TLS_KEY_MARKER_FAILED",
    val keyPersistFailedEvent: String = "PAIR_TLS_KEY_PERSIST_FAILED",
    val wrongCodeEvent: String = "PAIR_TLS_CODE_FAILED"
)

/**
 * Single authoritative boundary for wireless ADB SPAKE2/TLS pairing.
 *
 * Guarantees that:
 * 1. Value-returned [Result.failure] from `adb-kt` is always unwrapped and propagated.
 * 2. [CancellationException] inside a [Result.failure] or from a parent scope is rethrown.
 * 3. Only confirmed wrong-code errors from `adb-kt` map to [PairingPhaseOutcome.WrongPairingCode].
 * 4. Existing verified keys are never deleted when a new pairing attempt fails.
 * 5. Key persistence/marker failures are separated from handshake success and never advertise
 *    an unpersisted in-memory key as resumable across restarts.
 */
internal object AdbPairingGateway {

    private const val TAG = "AntiPorn_PairingGw"
    internal const val PAIRING_TIMEOUT_MS = 60_000L
    internal const val PAIR_PER_HOST_TIMEOUT_MS = 20_000L

    /**
     * Converts raw [Result<PairingResult>] returned by `adb-kt` into [Result<PairingHandshakeProof>],
     * discarding peer metadata and certificates at the library boundary.
     */
    internal fun adaptLibraryPairingResult(result: Result<PairingResult>): Result<PairingHandshakeProof> =
        result.map { PairingHandshakeProof.Verified }

    fun productionCaller(
        keyProvider: FileKeyProvider,
        pairTlsFn: suspend (host: String, port: Int, code: String, keyProvider: FileKeyProvider, timeoutMs: Long) -> Result<PairingResult> =
            { host, port, code, kp, timeoutMs ->
                AdbSessionConnector.pairTlsBounded(
                    host = host,
                    port = port,
                    pairingCode = code,
                    keyProvider = kp,
                    timeoutMs = timeoutMs
                )
            }
    ): PairingTransportCaller = object : BudgetedPairingTransportCaller {
        override suspend fun pairWithTimeout(
            host: String,
            port: Int,
            pairingCode: String,
            timeoutMs: Long
        ): Result<PairingHandshakeProof> =
            adaptLibraryPairingResult(pairTlsFn(host, port, pairingCode, keyProvider, timeoutMs))
    }

    fun productionKeyStore(appContext: Context): PairingKeyStorePort = object : PairingKeyStorePort {
        override fun hasVerifiedKey(): Boolean = AdbPairingKeyStore.hasVerifiedPairingKey(appContext)
        override fun hasNonEmptyKeyFile(): Boolean = AdbPairingKeyStore.hasNonEmptyKeyFile(appContext)
        override fun verifyPersistedKeyMatches(expectedPrivateKeyBytes: ByteArray?): Boolean =
            AdbPairingKeyStore.verifyPersistedKeyMatches(appContext, expectedPrivateKeyBytes)
        override fun markUnverified(): Boolean = AdbPairingKeyStore.markPairingKeyUnverified(appContext)
        override fun markVerified(): Boolean = AdbPairingKeyStore.markPairingKeyVerified(appContext)
        override fun deleteUnverifiedKey() {
            AdbPairingKeyStore.deleteAdbPairingKey(appContext, forceEvenIfPendingLedger = false)
        }
    }

    fun productionEventSink(appContext: Context): PairingEventSink =
        PairingEventSink { action, isSuccess, executionTimeMs, error ->
            BlackBoxRecorder.recordPairing(
                appContext,
                action,
                isSuccess = isSuccess,
                executionTimeMs = executionTimeMs,
                error = error
            )
        }

    internal fun sanitizeFailureEventError(t: Throwable): String = t.javaClass.simpleName

    /**
     * Strictly unwraps a pairing [Result], rethrowing its original failure (including
     * [CancellationException]) so no failure returned as a value can pass as success.
     */
    internal fun unwrapPairingResult(result: Result<PairingHandshakeProof>): PairingHandshakeProof {
        val failure = result.exceptionOrNull()
        if (failure != null) {
            throw failure
        }
        return result.getOrThrow()
    }

    /**
     * Matches only genuine wrong-pairing-code errors emitted by `adb-kt:v1.0.13`
     * (`PairingConnection`). Protocol framing, cipher initialization, encryption,
     * decrypted payload-size, and generic authentication errors are excluded so they
     * are not blamed on the user's 6-digit code.
     */
    internal fun isRecoverableWrongPairingCode(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is PairingException) {
                val msg = cur.message?.lowercase(Locale.ROOT).orEmpty()
                val isDecryptPeerInfoFailure =
                    msg.contains("failed to decrypt") &&
                        (msg.contains("peerinfo") || msg.contains("peer info") || msg.contains("peer's peerinfo"))
                val isExplicitWrongCode =
                    msg.contains("wrong pairing code") ||
                        msg.contains("incorrect pairing code")
                if (isDecryptPeerInfoFailure || isExplicitWrongCode) {
                    return true
                }
            }
            cur = cur.cause
        }
        return false
    }

    internal suspend fun pairWithHostFallback(
        pairingPort: Int,
        pairingCode: String,
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses,
        pairingHost: String? = AdbMdnsDiscovery.lastDiscoveredPairingHost,
        legacyHost: String? = AdbMdnsDiscovery.lastDiscoveredHost,
        perHostTimeoutMs: Long = PAIR_PER_HOST_TIMEOUT_MS,
        totalTimeoutMs: Long = PAIRING_TIMEOUT_MS,
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
        caller: PairingTransportCaller
    ): PairingHandshakeProof {
        require(pairingPort in 1..65535) { "Invalid pairingPort: $pairingPort" }
        val candidateHosts = AdbConnectSessionController.pairingCandidateHosts(
            pairingHost = pairingHost,
            legacyHost = legacyHost,
            localAddressesProvider = localAddressesProvider
        )
        val totalDeadline = AdbSocketDeadline(totalTimeoutMs.coerceAtLeast(1L), nowMs)
        var lastError: Exception? = null
        for (host in candidateHosts) {
            currentCoroutineContext().ensureActive()
            val remainingTotalMs = totalDeadline.remainingMs()
            if (remainingTotalMs <= 0L) {
                lastError = SocketTimeoutException("SPAKE2 pairing total budget expired after ${totalTimeoutMs}ms")
                break
            }
            val effectiveHostTimeoutMs = if (candidateHosts.size > 1) {
                minOf(perHostTimeoutMs.coerceAtLeast(1L), remainingTotalMs)
            } else {
                remainingTotalMs
            }
            try {
                Timber.tag(TAG).i("Starting SPAKE2 pairing")
                val proof = withTimeoutOrNull(effectiveHostTimeoutMs) {
                    val result = if (caller is BudgetedPairingTransportCaller) {
                        caller.pairWithTimeout(host, pairingPort, pairingCode, effectiveHostTimeoutMs)
                    } else {
                        caller.pair(host, pairingPort, pairingCode)
                    }
                    unwrapPairingResult(result)
                }
                if (proof != null) {
                    currentCoroutineContext().ensureActive()
                    return proof
                }
                lastError = SocketTimeoutException("SPAKE2 pairing timed out after ${effectiveHostTimeoutMs}ms")
                Timber.tag(TAG).w("SPAKE2 pairing timed out on host candidate after ${effectiveHostTimeoutMs}ms")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Timber.tag(TAG).w("SPAKE2 pairing failed: ${sanitizeFailureEventError(e)}")
                if (!AdbConnectSessionController.isTransportConnectFailure(e)) throw e
            }
        }
        throw (lastError ?: IllegalStateException("Failed to pair over TLS"))
    }

    internal suspend fun executePairingPhase(
        pairingPort: Int,
        pairingCode: String,
        keyStore: PairingKeyStorePort,
        caller: PairingTransportCaller,
        events: PairingPhaseEvents,
        eventSink: PairingEventSink,
        startTimeMs: Long = SystemClock.elapsedRealtime(),
        nowMs: () -> Long = { SystemClock.elapsedRealtime() },
        pairingTimeoutMs: Long = PAIRING_TIMEOUT_MS,
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses,
        livePrivateKeyBytesProvider: suspend () -> ByteArray? = { null },
        onPairingSucceeded: (keyResumable: Boolean) -> Unit = {}
    ): PairingPhaseOutcome {
        val hadVerifiedKey = keyStore.hasVerifiedKey()
        if (!hadVerifiedKey && !keyStore.markUnverified()) {
            return PairingPhaseOutcome.StorageUnavailable
        }
        var pairCompleted = false
        eventSink.record(events.startEvent, true, 0L, null)
        try {
            withTimeout(pairingTimeoutMs) {
                pairWithHostFallback(
                    pairingPort = pairingPort,
                    pairingCode = pairingCode.trim(),
                    localAddressesProvider = localAddressesProvider,
                    totalTimeoutMs = pairingTimeoutMs,
                    caller = caller
                )
            }
            currentCoroutineContext().ensureActive()
            pairCompleted = true
        } catch (te: TimeoutCancellationException) {
            // Re-throw if the parent coroutine/timeout was cancelled rather than our local pairing timeout.
            currentCoroutineContext().ensureActive()
            return PairingPhaseOutcome.TimedOut(te, (nowMs() - startTimeMs).coerceAtLeast(0L))
        } catch (ste: SocketTimeoutException) {
            currentCoroutineContext().ensureActive()
            return PairingPhaseOutcome.TimedOut(ste, (nowMs() - startTimeMs).coerceAtLeast(0L))
        } catch (ate: AdbException.Timeout) {
            currentCoroutineContext().ensureActive()
            return PairingPhaseOutcome.TimedOut(ate, (nowMs() - startTimeMs).coerceAtLeast(0L))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isRecoverableWrongPairingCode(e)) {
                Timber.tag(TAG).w("Pairing code rejected: ${sanitizeFailureEventError(e)}")
                eventSink.record(
                    events.wrongCodeEvent,
                    false,
                    (nowMs() - startTimeMs).coerceAtLeast(0L),
                    sanitizeFailureEventError(e)
                )
                return PairingPhaseOutcome.WrongPairingCode(e)
            }
            throw e
        } finally {
            if (!pairCompleted && !hadVerifiedKey) {
                keyStore.deleteUnverifiedKey()
            }
        }

        // Only reachable after confirmed handshake success and active coroutine check.
        currentCoroutineContext().ensureActive()
        val persistedFileReady = keyStore.hasNonEmptyKeyFile()
        // Never call livePrivateKeyBytesProvider when the file is missing/empty to avoid generating a key.
        val expectedBytes = if (persistedFileReady) livePrivateKeyBytesProvider() else null
        val persistedMatches = persistedFileReady && keyStore.verifyPersistedKeyMatches(expectedBytes)

        val keyVerified: Boolean
        val keyResumable: Boolean
        if (!persistedMatches) {
            keyVerified = false
            keyResumable = false
            if (!hadVerifiedKey) {
                keyStore.markUnverified()
            }
            Timber.tag(TAG).e("Pairing handshake succeeded, but persisted key verification failed")
            eventSink.record(
                events.keyPersistFailedEvent,
                false,
                (nowMs() - startTimeMs).coerceAtLeast(0L),
                "persisted_key_unverified"
            )
        } else {
            keyVerified = keyStore.markVerified()
            keyResumable = keyVerified
            if (!keyVerified) {
                Timber.tag(TAG).e("Pairing succeeded but could not clear unverified key marker")
                eventSink.record(
                    events.keyMarkerFailedEvent,
                    false,
                    (nowMs() - startTimeMs).coerceAtLeast(0L),
                    "mark_verified_failed"
                )
            }
        }

        // Check cancellation again after key persistence verification and before reporting success.
        currentCoroutineContext().ensureActive()
        onPairingSucceeded(keyResumable)
        val pairDurationMs = (nowMs() - startTimeMs).coerceAtLeast(0L)
        eventSink.record(events.successEvent, true, pairDurationMs, null)
        return PairingPhaseOutcome.Paired(
            keyVerified = keyVerified,
            keyResumable = keyResumable,
            pairDurationMs = pairDurationMs
        )
    }
}
