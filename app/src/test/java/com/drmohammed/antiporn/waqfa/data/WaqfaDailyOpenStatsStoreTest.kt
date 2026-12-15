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
        val store = WaqfaDailyOpenStatsStore(FakeAppContext())
        val day1Ms = 1_700_000_000_000L

        assertEquals(1, store.recordOpenAttempt("com.example.a", day1Ms))
        assertEquals(2, store.recordOpenAttempt("com.example.a", day1Ms + 60_000L))
        assertEquals(3, store.recordOpenAttempt("com.example.a", day1Ms + 120_000L))
        assertEquals(1, store.recordOpenAttempt("com.example.b", day1Ms + 180_000L))
        assertEquals(3, store.getTodayOpenCount("com.example.a", day1Ms + 180_000L))
        assertEquals(1, store.getTodayOpenCount("com.example.b", day1Ms + 180_000L))
    }

    @Test
    fun `recordOpenAttempt resets counter when local calendar day changes`() = runBlocking {
        val store = WaqfaDailyOpenStatsStore(FakeAppContext())
        val day1Ms = 1_700_000_000_000L
        val day2Ms = day1Ms + 25 * 60 * 60_000L

        assertEquals(1, store.recordOpenAttempt("com.example.a", day1Ms))
        assertEquals(2, store.recordOpenAttempt("com.example.a", day1Ms + 1_000L))
        assertEquals(1, store.recordOpenAttempt("com.example.b", day1Ms + 2_000L))

        assertEquals(0, store.getTodayOpenCount("com.example.b", day2Ms))
        assertEquals(1, store.recordOpenAttempt("com.example.a", day2Ms))
        assertEquals(0, store.getTodayOpenCount("com.example.b", day2Ms))
    }

    @Test
    fun `blank packageName returns 0 without mutating store`() = runBlocking {
        val store = WaqfaDailyOpenStatsStore(FakeAppContext())
        val nowMs = 1_700_000_000_000L

        assertEquals(0, store.recordOpenAttempt("", nowMs))
        assertEquals(0, store.recordOpenAttempt("   ", nowMs))
        assertEquals(0, store.getTodayOpenCount("", nowMs))
    }
}
