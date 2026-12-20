package com.drmohammed.antiporn.waqfa.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class WaqfaDhikrStatsStoreTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        var failCommit: Boolean = false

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
                if (failCommit) return false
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
        val prefs = InMemorySharedPreferences()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    @Test
    fun `consecutive addCount increments accumulate today and total`() = runBlocking {
        val store = WaqfaDhikrStatsStore(FakeAppContext())
        val day1Ms = 1_700_000_000_000L

        assertEquals(WaqfaDhikrStats(0, 0), store.getStats(day1Ms))
        assertEquals(WaqfaDhikrStats(10, 10), store.addCount(10, day1Ms))
        assertEquals(WaqfaDhikrStats(43, 43), store.addCount(33, day1Ms + 60_000L))
        assertEquals(WaqfaDhikrStats(43, 43), store.getStats(day1Ms + 120_000L))
    }

    @Test
    fun `date rollover resets todayCount while preserving totalCount`() = runBlocking {
        val store = WaqfaDhikrStatsStore(FakeAppContext())
        val day1Ms = 1_700_000_000_000L
        val day2Ms = day1Ms + 25 * 60 * 60_000L

        assertEquals(WaqfaDhikrStats(33, 33), store.addCount(33, day1Ms))
        assertEquals(WaqfaDhikrStats(0, 33), store.getStats(day2Ms))
        assertEquals(WaqfaDhikrStats(20, 53), store.addCount(20, day2Ms))
        assertEquals(WaqfaDhikrStats(20, 53), store.getStats(day2Ms + 30_000L))
    }

    @Test
    fun `non-positive delta is ignored without changing stored stats`() = runBlocking {
        val store = WaqfaDhikrStatsStore(FakeAppContext())
        val day1Ms = 1_700_000_000_000L

        assertEquals(WaqfaDhikrStats(15, 15), store.addCount(15, day1Ms))
        assertEquals(WaqfaDhikrStats(15, 15), store.addCount(0, day1Ms))
        assertEquals(WaqfaDhikrStats(15, 15), store.addCount(-5, day1Ms))
        assertEquals(WaqfaDhikrStats(15, 15), store.getStats(day1Ms))
    }

    @Test
    fun `computeUpdatedStats saturates cleanly at Int MAX_VALUE`() {
        val current = WaqfaDhikrStats(todayCount = Int.MAX_VALUE - 5, totalCount = Int.MAX_VALUE - 2)
        val updated = WaqfaDhikrStatsStore.computeUpdatedStats(current, 10)
        assertEquals(Int.MAX_VALUE, updated.todayCount)
        assertEquals(Int.MAX_VALUE, updated.totalCount)
    }

    @Test
    fun `failed commit returns previous persisted snapshot`() = runBlocking {
        val ctx = FakeAppContext()
        val store = WaqfaDhikrStatsStore(ctx)
        val day1Ms = 1_700_000_000_000L

        assertEquals(WaqfaDhikrStats(10, 10), store.addCount(10, day1Ms))
        ctx.prefs.failCommit = true
        assertEquals(WaqfaDhikrStats(10, 10), store.addCount(5, day1Ms))
        assertEquals(WaqfaDhikrStats(10, 10), store.getStats(day1Ms))
    }

    @Test
    fun `backward clock skew preserves todayCount and resolveStats enforces total ge today`() = runBlocking {
        val store = WaqfaDhikrStatsStore(FakeAppContext())
        val day2Ms = 1_700_100_000_000L
        val day1Ms = day2Ms - 30 * 60 * 60_000L

        assertEquals(WaqfaDhikrStats(20, 20), store.addCount(20, day2Ms))
        assertEquals(WaqfaDhikrStats(20, 20), store.getStats(day1Ms))
        assertEquals(WaqfaDhikrStats(25, 25), store.addCount(5, day1Ms))

        val repaired = WaqfaDhikrStatsStore.resolveStats("2026-12-20", 15, 5, "2026-12-20")
        assertEquals(WaqfaDhikrStats(15, 15), repaired)
    }
}
