package com.drmohammed.antiporn.accessibility.filter

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class ImePackageCacheTest {

    private val dummyContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
    }

    @Test
    fun isImePackage_respects60sTtlAnd5sEmptyRetry() {
        var now = 10_000L
        var fetchCalls = 0
        var fetchResult: Set<String>? = emptySet()
        val cache = ImePackageCache(
            appContext = dummyContext,
            clockMs = { now },
            isMainThread = { false },
            fetcher = {
                fetchCalls++
                fetchResult
            }
        )

        // Initial empty fetch -> retries after 5s, not within 5s.
        assertFalse(cache.isImePackage("com.google.android.inputmethod.latin"))
        assertEquals(1, fetchCalls)
        now += 4_999L
        assertFalse(cache.isImePackage("com.google.android.inputmethod.latin"))
        assertEquals(1, fetchCalls)

        // After 5s retry succeeds with Gboard -> cached for 60s.
        now += 2L
        fetchResult = setOf("com.google.android.inputmethod.latin")
        assertTrue(cache.isImePackage("com.google.android.inputmethod.latin"))
        assertEquals(2, fetchCalls)

        now += ImePackageCache.IME_CACHE_TTL_MS - 1L
        assertTrue(cache.isImePackage("com.google.android.inputmethod.latin"))
        assertEquals(2, fetchCalls)

        now += 2L
        assertTrue(cache.isImePackage("com.google.android.inputmethod.latin"))
        assertEquals(3, fetchCalls)
    }

    @Test
    fun isImePackage_preservesPreviousCacheOnTransientNullFailureAndUsesShortRetry() {
        var now = 10_000L
        var fetchCalls = 0
        var fetchResult: Set<String>? = setOf("com.google.android.inputmethod.latin")
        val cache = ImePackageCache(
            appContext = dummyContext,
            clockMs = { now },
            isMainThread = { false },
            fetcher = {
                fetchCalls++
                fetchResult
            }
        )

        assertTrue(cache.isImePackage("com.google.android.inputmethod.latin"))
        assertEquals(1, fetchCalls)

        // Expire 60s TTL and simulate transient null error -> previous package preserved, short 5s retry set.
        now += ImePackageCache.IME_CACHE_TTL_MS + 1L
        fetchResult = null
        assertTrue(cache.isImePackage("com.google.android.inputmethod.latin"))
        assertEquals(2, fetchCalls)

        // Within 5s short retry window -> no redundant fetch, previous package still preserved.
        now += ImePackageCache.IME_EMPTY_RETRY_TTL_MS - 1L
        assertTrue(cache.isImePackage("com.google.android.inputmethod.latin"))
        assertEquals(2, fetchCalls)

        // After 5s -> retries and updates cleanly.
        now += 2L
        fetchResult = setOf("com.touchtype.swiftkey")
        assertFalse(cache.isImePackage("com.google.android.inputmethod.latin"))
        assertTrue(cache.isImePackage("com.touchtype.swiftkey"))
        assertEquals(3, fetchCalls)
    }

    @Test
    fun isImePackage_onMainThreadSchedulesAsyncRefreshWithoutBlocking() {
        val pending = mutableListOf<Runnable>()
        var fetchCalls = 0
        val cache = ImePackageCache(
            appContext = dummyContext,
            clockMs = { 10_000L },
            isMainThread = { true },
            fetcher = {
                fetchCalls++
                setOf("com.google.android.inputmethod.latin")
            },
            asyncExecutor = Executor { runnable -> pending.add(runnable) }
        )

        // First call on main thread does not invoke fetcher synchronously.
        assertFalse(cache.isImePackage("com.google.android.inputmethod.latin"))
        assertEquals(0, fetchCalls)
        assertEquals(1, pending.size)

        // Second call while refresh is already in flight does not queue a duplicate task.
        assertFalse(cache.isImePackage("com.google.android.inputmethod.latin"))
        assertEquals(1, pending.size)

        // Running the queued background refresh populates cache for subsequent lookups.
        pending.removeAt(0).run()
        assertEquals(1, fetchCalls)
        assertTrue(cache.isImePackage("com.google.android.inputmethod.latin"))
    }

    @Test
    fun warmUpAsync_prewarmsColdCacheWithoutDuplicateTasks() {
        val pending = mutableListOf<Runnable>()
        var fetchCalls = 0
        val cache = ImePackageCache(
            appContext = dummyContext,
            clockMs = { 10_000L },
            isMainThread = { true },
            fetcher = {
                fetchCalls++
                setOf("com.google.android.inputmethod.latin")
            },
            asyncExecutor = Executor { runnable -> pending.add(runnable) }
        )

        cache.warmUpAsync()
        cache.warmUpAsync()
        assertEquals(0, fetchCalls)
        assertEquals(1, pending.size)

        pending.removeAt(0).run()
        assertEquals(1, fetchCalls)
        assertTrue(cache.isImePackage("com.google.android.inputmethod.latin"))

        // Subsequent warmUpAsync when cache is already populated does nothing
        cache.warmUpAsync()
        assertTrue(pending.isEmpty())
    }
}
