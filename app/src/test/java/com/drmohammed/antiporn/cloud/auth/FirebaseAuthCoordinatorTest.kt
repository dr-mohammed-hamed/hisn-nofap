package com.drmohammed.antiporn.cloud.auth

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class FirebaseAuthCoordinatorTest {

    @Test
    fun ensureSignedInUid_fiveConcurrentCallers_invokesSignInExecutorExactlyOnce() = runBlocking {
        val currentUid = AtomicReference<String?>(null)
        val signInCalls = AtomicInteger(0)

        val results = (1..5).map {
            async {
                FirebaseAuthCoordinator.ensureSignedInUid(
                    currentUidProvider = { currentUid.get() },
                    anonymousSignInExecutor = {
                        signInCalls.incrementAndGet()
                        delay(80L)
                        val minted = "anon-uid-single"
                        currentUid.set(minted)
                        minted
                    },
                    timeoutMs = 5_000L
                )
            }
        }.awaitAll()

        assertEquals(1, signInCalls.get())
        assertEquals(List(5) { "anon-uid-single" }, results)
    }

    @Test
    fun ensureSignedInUid_whenAlreadySignedIn_skipsSignInExecutor() = runBlocking {
        val signInCalls = AtomicInteger(0)

        val result = FirebaseAuthCoordinator.ensureSignedInUid(
            currentUidProvider = { "existing-uid" },
            anonymousSignInExecutor = {
                signInCalls.incrementAndGet()
                "should-not-be-used"
            }
        )

        assertEquals("existing-uid", result)
        assertEquals(0, signInCalls.get())
    }

    @Test
    fun ensureSignedInUid_timeoutReturnsNull_andDoesNotDeadlockNextCaller() = runBlocking {
        val currentUid = AtomicReference<String?>(null)
        val signInCalls = AtomicInteger(0)

        val first = FirebaseAuthCoordinator.ensureSignedInUid(
            currentUidProvider = { currentUid.get() },
            anonymousSignInExecutor = {
                signInCalls.incrementAndGet()
                delay(200L)
                val minted = "in-flight-uid"
                currentUid.set(minted)
                minted
            },
            timeoutMs = 50L
        )
        assertNull(first)

        val second = FirebaseAuthCoordinator.ensureSignedInUid(
            currentUidProvider = { currentUid.get() },
            anonymousSignInExecutor = {
                signInCalls.incrementAndGet()
                val recovered = "should-not-mint-second"
                currentUid.set(recovered)
                recovered
            },
            timeoutMs = 1_000L
        )
        assertEquals("in-flight-uid", second)
        assertEquals(1, signInCalls.get())
    }

    @Test
    fun ensureSignedInUid_exceptionReturnsNull_andReleasesMutex() = runBlocking {
        val currentUid = AtomicReference<String?>(null)
        val signInCalls = AtomicInteger(0)

        val first = FirebaseAuthCoordinator.ensureSignedInUid(
            currentUidProvider = { currentUid.get() },
            anonymousSignInExecutor = {
                signInCalls.incrementAndGet()
                throw IllegalStateException("network offline")
            },
            timeoutMs = 1_000L
        )
        assertNull(first)

        val second = FirebaseAuthCoordinator.ensureSignedInUid(
            currentUidProvider = { currentUid.get() },
            anonymousSignInExecutor = {
                signInCalls.incrementAndGet()
                val minted = "after-failure-uid"
                currentUid.set(minted)
                minted
            },
            timeoutMs = 1_000L
        )
        assertEquals("after-failure-uid", second)
        assertEquals(2, signInCalls.get())
    }
}
