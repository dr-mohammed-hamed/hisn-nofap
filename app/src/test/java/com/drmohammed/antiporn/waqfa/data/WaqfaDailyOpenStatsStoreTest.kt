package com.drmohammed.antiporn.waqfa.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class WaqfaDailyOpenStatsStoreTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = null
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }

    private class FakeAppContext : ContextWrapper(null) {
        private val prefs = InMemorySharedPreferences()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    @Test
    fun `recordOpenAttempt increments sequentially per package on same day`() = runBlocking {
        var elapsedMs = 1_000L
        val store = WaqfaDailyOpenStatsStore(FakeAppContext()) { elapsedMs }
        val day1Ms = 1_700_000_000_000L

        assertEquals(1, store.recordOpenAttempt("com.example.a", day1Ms))
        elapsedMs += 60_000L
        assertEquals(2, store.recordOpenAttempt("com.example.a", day1Ms + 60_000L))
        elapsedMs += 60_000L
        assertEquals(3, store.recordOpenAttempt("com.example.a", day1Ms + 120_000L))
        elapsedMs += 60_000L
        assertEquals(1, store.recordOpenAttempt("com.example.b", day1Ms + 180_000L))
        assertEquals(3, store.getTodayOpenCount("com.example.a", day1Ms + 180_000L))
        assertEquals(1, store.getTodayOpenCount("com.example.b", day1Ms + 180_000L))
    }

    @Test
    fun `recordOpenAttempt resets counter when local calendar day changes`() = runBlocking {
        var elapsedMs = 1_000L
        val store = WaqfaDailyOpenStatsStore(FakeAppContext()) { elapsedMs }
        val day1Ms = 1_700_000_000_000L
        val day2Ms = day1Ms + 25 * 60 * 60_000L

        assertEquals(1, store.recordOpenAttempt("com.example.a", day1Ms))
        elapsedMs += 6_000L
        assertEquals(2, store.recordOpenAttempt("com.example.a", day1Ms + 6_000L))
        elapsedMs += 2_000L
        assertEquals(1, store.recordOpenAttempt("com.example.b", day1Ms + 8_000L))

        assertEquals(0, store.getTodayOpenCount("com.example.b", day2Ms))
        elapsedMs += 1_000L
        assertEquals(1, store.recordOpenAttempt("com.example.a", day2Ms))
        assertEquals(0, store.getTodayOpenCount("com.example.b", day2Ms))
    }

    @Test
    fun `blank packageName returns 0 without mutating store`() = runBlocking {
        var elapsedMs = 1_000L
        val store = WaqfaDailyOpenStatsStore(FakeAppContext()) { elapsedMs }
        val nowMs = 1_700_000_000_000L

        assertEquals(0, store.recordOpenAttempt("", nowMs))
        assertEquals(0, store.recordOpenAttempt("   ", nowMs))
        assertEquals(0, store.getTodayOpenCount("", nowMs))
    }

    @Test
    fun `recordOpenAttempt deduplicates same package within 5s window and increments after window`() = runBlocking {
        var elapsedMs = 10_000L
        val store = WaqfaDailyOpenStatsStore(FakeAppContext()) { elapsedMs }
        val nowMs = 1_700_000_000_000L

        assertEquals(1, store.recordOpenAttempt("com.example.a", nowMs))

        // Within 5s window: returns existing count without incrementing
        elapsedMs += 4_999L
        assertEquals(1, store.recordOpenAttempt("com.example.a", nowMs + 4_999L))
        assertEquals(1, store.getTodayOpenCount("com.example.a", nowMs + 4_999L))

        // Different package within same 5s window is NOT deduplicated
        assertEquals(1, store.recordOpenAttempt("com.example.b", nowMs + 4_999L))

        // Exactly at 5s boundary from initial record (10_000 + 5_000 = 15_000): increments again
        elapsedMs = 15_000L
        assertEquals(2, store.recordOpenAttempt("com.example.a", nowMs + 5_000L))
    }
}
