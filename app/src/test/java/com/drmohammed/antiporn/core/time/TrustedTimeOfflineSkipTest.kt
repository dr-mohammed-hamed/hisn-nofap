package com.drmohammed.antiporn.core.time

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TrustedTimeOfflineSkipTest {

    private var fakeElapsed: Long = 20_000L
    private var fakeWall: Long = 1_700_000_000_000L
    private lateinit var prevElapsedProvider: () -> Long
    private lateinit var prevWallProvider: () -> Long

    @Before
    fun setUp() {
        prevElapsedProvider = TrustedTimeProvider.elapsedRealtimeProvider
        prevWallProvider = TrustedTimeProvider.wallTimeProvider
        fakeElapsed = 20_000L
        fakeWall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { fakeElapsed }
        TrustedTimeProvider.wallTimeProvider = { fakeWall }
        BlackBoxRecorder.awaitPendingWritesBlocking()
        TrustedTimeProvider.resetForTesting()
    }

    @After
    fun tearDown() {
        SntpClient.resetForTesting()
        BlackBoxRecorder.awaitPendingWritesBlocking()
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = prevElapsedProvider
        TrustedTimeProvider.wallTimeProvider = prevWallProvider
    }

    @Test
    fun syncNow_whenOfflineAndNotForced_returnsFalseWithoutCallingSntp() {
        val ctx = createInMemoryContext()
        var sntpCalls = 0
        TrustedTimeProvider.offlineChecker = { true }
        TrustedTimeProvider.sntpRequester = {
            sntpCalls++
            validSntpResult()
        }

        val synced = TrustedTimeProvider.syncNow(ctx, force = false)

        assertFalse(synced)
        assertEquals(0, sntpCalls)
    }

    @Test
    fun syncNow_whenOfflineAndForced_invokesSntpAndSucceeds() {
        val ctx = createInMemoryContext()
        var sntpCalls = 0
        TrustedTimeProvider.offlineChecker = { true }
        TrustedTimeProvider.sntpRequester = {
            sntpCalls++
            validSntpResult()
        }

        val synced = TrustedTimeProvider.syncNow(ctx, force = true)

        assertTrue(synced)
        assertEquals(1, sntpCalls)
    }

    @Test
    fun syncNow_whenOnlineAndNotForced_invokesSntp() {
        val ctx = createInMemoryContext()
        var sntpCalls = 0
        TrustedTimeProvider.offlineChecker = { false }
        TrustedTimeProvider.sntpRequester = {
            sntpCalls++
            validSntpResult()
        }

        val synced = TrustedTimeProvider.syncNow(ctx, force = false)

        assertTrue(synced)
        assertEquals(1, sntpCalls)
    }

    @Test
    fun syncNow_defaultOfflineCheckerWithNullConnectivityManager_invokesSntp() {
        val ctx = createInMemoryContext()
        var sntpCalls = 0
        TrustedTimeProvider.sntpRequester = {
            sntpCalls++
            validSntpResult()
        }

        val synced = TrustedTimeProvider.syncNow(ctx, force = false)

        assertTrue(synced)
        assertEquals(1, sntpCalls)
    }

    private fun validSntpResult() = SntpResult(
        timeMs = fakeWall,
        elapsedRealtimeMs = fakeElapsed,
        roundTripLatencyMs = 42L,
        source = "test-sntp",
        isQuorumVerified = true
    )

    private fun createInMemoryContext(): Context {
        val prefsMap = mutableMapOf<String, Any?>()
        val prefs = object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = prefsMap.toMutableMap()
            override fun getString(key: String?, defValue: String?): String? = prefsMap[key] as? String ?: defValue
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                (prefsMap[key] as? Set<String>)?.toMutableSet() ?: defValues
            override fun getInt(key: String?, defValue: Int): Int = prefsMap[key] as? Int ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = prefsMap[key] as? Long ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = prefsMap[key] as? Float ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = prefsMap[key] as? Boolean ?: defValue
            override fun contains(key: String?): Boolean = prefsMap.containsKey(key)
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                private val pending = mutableMapOf<String, Any?>()
                private val removed = mutableSetOf<String>()
                private var cleared = false
                override fun putString(key: String?, value: String?) = apply { if (key != null) { removed.remove(key); pending[key] = value } }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) { removed.remove(key); pending[key] = values?.toSet() } }
                override fun putInt(key: String?, value: Int) = apply { if (key != null) { removed.remove(key); pending[key] = value } }
                override fun putLong(key: String?, value: Long) = apply { if (key != null) { removed.remove(key); pending[key] = value } }
                override fun putFloat(key: String?, value: Float) = apply { if (key != null) { removed.remove(key); pending[key] = value } }
                override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) { removed.remove(key); pending[key] = value } }
                override fun remove(key: String?) = apply { if (key != null) { pending.remove(key); removed.add(key) } }
                override fun clear() = apply { cleared = true }
                override fun commit(): Boolean {
                    if (cleared) prefsMap.clear()
                    removed.forEach { prefsMap.remove(it) }
                    prefsMap.putAll(pending)
                    return true
                }
                override fun apply() { commit() }
            }
        }
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getSystemService(name: String): Any? = null
            override fun getContentResolver(): android.content.ContentResolver? = null
        }
    }
}
