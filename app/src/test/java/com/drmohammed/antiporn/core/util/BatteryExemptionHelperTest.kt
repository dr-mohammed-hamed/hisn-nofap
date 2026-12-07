package com.drmohammed.antiporn.core.util

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class BatteryExemptionHelperTest {

    private lateinit var prefsMap: ConcurrentHashMap<String, InMemorySharedPreferences>
    private lateinit var fakeAppContext: ContextWrapper

    @Before
    fun setUp() {
        BatteryExemptionHelper.resetForTesting()
        BatteryExemptionHelper.sdkIntOverride = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        prefsMap = ConcurrentHashMap()
        fakeAppContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                return prefsMap.getOrPut(name ?: "default") { InMemorySharedPreferences() }
            }
        }
    }

    @After
    fun tearDown() {
        BatteryExemptionHelper.resetForTesting()
    }

    @Test
    fun markPendingRemotePrompt_setsFlagWhenNotExempt_andClearsWhenExempt() {
        BatteryExemptionHelper.isIgnoringOverride = { false }
        BatteryExemptionHelper.markPendingRemotePrompt(fakeAppContext)
        assertTrue(BatteryExemptionHelper.hasPendingRemotePrompt(fakeAppContext))

        BatteryExemptionHelper.isIgnoringOverride = { true }
        BatteryExemptionHelper.markPendingRemotePrompt(fakeAppContext)
        assertFalse(BatteryExemptionHelper.hasPendingRemotePrompt(fakeAppContext))
    }

    @Test
    fun consumePendingRemotePromptIfNeeded_launchesOnceAndClearsFlag() {
        BatteryExemptionHelper.isIgnoringOverride = { false }
        BatteryExemptionHelper.markPendingRemotePrompt(fakeAppContext)
        assertTrue(BatteryExemptionHelper.hasPendingRemotePrompt(fakeAppContext))

        val activity = RecordingActivity(fakeAppContext)
        var launchCount = 0
        BatteryExemptionHelper.launchExemptionOverride = {
            launchCount++
            true
        }

        val firstLaunch = BatteryExemptionHelper.consumePendingRemotePromptIfNeeded(activity)
        assertTrue(firstLaunch)
        assertEquals(1, launchCount)
        assertFalse(BatteryExemptionHelper.hasPendingRemotePrompt(fakeAppContext))

        val secondLaunch = BatteryExemptionHelper.consumePendingRemotePromptIfNeeded(activity)
        assertFalse(secondLaunch)
        assertEquals(1, launchCount)
    }

    @Test
    fun consumePendingRemotePromptIfNeeded_preservesFlagWhenLaunchFails() {
        BatteryExemptionHelper.isIgnoringOverride = { false }
        BatteryExemptionHelper.markPendingRemotePrompt(fakeAppContext)
        assertTrue(BatteryExemptionHelper.hasPendingRemotePrompt(fakeAppContext))

        val activity = RecordingActivity(fakeAppContext)
        BatteryExemptionHelper.launchExemptionOverride = { false }

        val launched = BatteryExemptionHelper.consumePendingRemotePromptIfNeeded(activity)
        assertFalse(launched)
        assertTrue(BatteryExemptionHelper.hasPendingRemotePrompt(fakeAppContext))
    }

    private class RecordingActivity(private val appCtx: Context) : Activity() {
        val startedIntents = mutableListOf<Intent>()

        override fun getApplicationContext(): Context = appCtx
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun isFinishing(): Boolean = false
        override fun isDestroyed(): Boolean = false
        override fun startActivity(intent: Intent?) {
            if (intent != null) {
                startedIntents.add(intent)
            }
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = ConcurrentHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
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
                if (key != null) removals.add(key)
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                pending.forEach { (k, v) ->
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }

    @Test
    fun isAggressiveOemRom_identifiesXiaomiAndExcludesStockOems() {
        assertTrue(BatteryExemptionHelper.isAggressiveOemRom("Xiaomi"))
        assertTrue(BatteryExemptionHelper.isAggressiveOemRom("Redmi"))
        assertTrue(BatteryExemptionHelper.isAggressiveOemRom("POCO"))
        assertTrue(BatteryExemptionHelper.isAggressiveOemRom("HUAWEI"))
        assertTrue(BatteryExemptionHelper.isAggressiveOemRom("realme"))
        assertFalse(BatteryExemptionHelper.isAggressiveOemRom("Google"))
        assertFalse(BatteryExemptionHelper.isAggressiveOemRom("samsung"))
        assertFalse(BatteryExemptionHelper.isAggressiveOemRom(""))
    }

    @Test
    fun isColorOsFamily_identifiesOppoRealmeOnePlusOnly() {
        assertTrue(BatteryExemptionHelper.isColorOsFamily("OPPO"))
        assertTrue(BatteryExemptionHelper.isColorOsFamily("  realme "))
        assertTrue(BatteryExemptionHelper.isColorOsFamily("OnePlus"))
        assertFalse(BatteryExemptionHelper.isColorOsFamily("Xiaomi"))
        assertFalse(BatteryExemptionHelper.isColorOsFamily("Google"))
        assertFalse(BatteryExemptionHelper.isColorOsFamily("samsung"))
        assertFalse(BatteryExemptionHelper.isColorOsFamily(""))
    }

    @Test
    fun shouldShowColorOsOStopGuidance_requiresColorOsAndOStopAndNotDismissed() {
        BatteryExemptionHelper.manufacturerOverride = "realme"
        BatteryExemptionHelper.recentOStopExitOverride = { true }
        assertTrue(BatteryExemptionHelper.shouldShowColorOsOStopGuidance(fakeAppContext))

        BatteryExemptionHelper.recentOStopExitOverride = { false }
        assertFalse(BatteryExemptionHelper.shouldShowColorOsOStopGuidance(fakeAppContext))

        BatteryExemptionHelper.recentOStopExitOverride = { true }
        BatteryExemptionHelper.manufacturerOverride = "Xiaomi"
        assertFalse(BatteryExemptionHelper.shouldShowColorOsOStopGuidance(fakeAppContext))

        BatteryExemptionHelper.manufacturerOverride = "OnePlus"
        assertTrue(BatteryExemptionHelper.shouldShowColorOsOStopGuidance(fakeAppContext))

        BatteryExemptionHelper.markColorOsOStopGuidanceDismissed(fakeAppContext)
        assertFalse(BatteryExemptionHelper.shouldShowColorOsOStopGuidance(fakeAppContext))
    }

    @Test
    fun hasRecentOStopExit_returnsFalseBelowApi30() {
        BatteryExemptionHelper.sdkIntOverride = Build.VERSION_CODES.Q
        assertFalse(BatteryExemptionHelper.hasRecentOStopExit(fakeAppContext))
    }
}
