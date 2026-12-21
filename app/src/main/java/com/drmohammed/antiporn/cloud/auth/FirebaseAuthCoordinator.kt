package com.drmohammed.antiporn.cloud.auth

import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * Single serialized gateway for Firebase anonymous authentication.
 * Prevents concurrent callers (e.g. AccountabilityRepository and PolicyCloudSyncBridge)
 * from racing to call signInAnonymously() and minting multiple orphaned anonymous UIDs,
 * even when a waiter times out while the underlying Firebase Task is still in flight.
 */
object FirebaseAuthCoordinator {

    private const val TAG = "AntiPorn_AuthCoord"
    const val ANONYMOUS_SIGN_IN_TIMEOUT_MS = 12_000L

    private val signInMutex = Mutex()
    private val authScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightSignIn = AtomicReference<Deferred<String?>?>(null)

    suspend fun ensureSignedInUid(
        auth: FirebaseAuth = FirebaseAuth.getInstance(),
        timeoutMs: Long = ANONYMOUS_SIGN_IN_TIMEOUT_MS
    ): String? {
        return ensureSignedInUid(
            currentUidProvider = {
                try {
                    auth.currentUser?.uid
                } catch (e: Exception) {
                    safeLog(Log.WARN, "Failed reading current Firebase user UID: ${e.message}")
                    null
                }
            },
            anonymousSignInExecutor = {
                auth.signInAnonymously().await().user?.uid
            },
            timeoutMs = timeoutMs
        )
    }

    internal suspend fun ensureSignedInUid(
        currentUidProvider: () -> String?,
        anonymousSignInExecutor: suspend () -> String?,
        timeoutMs: Long = ANONYMOUS_SIGN_IN_TIMEOUT_MS
    ): String? {
        val existingUid = currentUidProvider()?.takeIf { it.isNotBlank() }
        if (existingUid != null) {
            return existingUid
        }

        val deferred = signInMutex.withLock {
            val doubleCheckedUid = currentUidProvider()?.takeIf { it.isNotBlank() }
            if (doubleCheckedUid != null) {
                return@withLock null to doubleCheckedUid
            }

            val active = inFlightSignIn.get()?.takeIf { it.isActive }
            val createdOrActive = active ?: run {
                lateinit var created: Deferred<String?>
                created = authScope.async(start = CoroutineStart.LAZY) {
                    try {
                        anonymousSignInExecutor()?.takeIf { it.isNotBlank() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        safeLog(Log.WARN, "Anonymous sign-in failed: ${e.message}")
                        null
                    } finally {
                        inFlightSignIn.compareAndSet(created, null)
                    }
                }
                inFlightSignIn.set(created)
                created.start()
                created
            }
            createdOrActive to null
        }

        val immediateUid = deferred.second
        if (immediateUid != null) return immediateUid

        val pending = deferred.first ?: return null
        val signedInUid = withTimeoutOrNull(timeoutMs) {
            pending.await()
        }
        if (signedInUid == null) {
            safeLog(Log.WARN, "Anonymous sign-in timed out after ${timeoutMs}ms or returned empty UID")
        }
        return signedInUid
    }

    private fun safeLog(priority: Int, message: String) {
        try {
            when (priority) {
                Log.DEBUG -> Log.d(TAG, message)
                Log.INFO -> Log.i(TAG, message)
                Log.WARN -> Log.w(TAG, message)
                else -> Log.e(TAG, message)
            }
        } catch (_: Throwable) {
            // JVM unit test fallback when android.util.Log is not mocked
        }
    }
}
