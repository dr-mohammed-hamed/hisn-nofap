package com.drmohammed.antiporn.banking

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TelecomZeroRatedBypassManagerTest {

    private lateinit var context: TestBypassContext
    private lateinit var prefs: LocalInMemorySharedPreferences
    private var fakeWallMs = 1_700_000_000_000L

    @Before
    fun setUp() {
        fakeWallMs = 1_700_000_000_000L
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.wallTimeProvider = { fakeWallMs }
        TrustedTimeProvider.elapsedRealtimeProvider = { fakeWallMs }
        prefs = LocalInMemorySharedPreferences()
        context = TestBypassContext(prefs)
        TelecomZeroRatedBypassManager.resetForTesting()
    }

    @After
    fun tearDown() {
        TelecomZeroRatedBypassManager.resetForTesting()
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { SystemClock.elapsedRealtime() }
        TrustedTimeProvider.wallTimeProvider = { System.currentTimeMillis() }
    }

    @Test
    fun activateRejectsNonTelecomPackage() {
        var reconcileCount = 0
        var wakeCount = 0
        TelecomZeroRatedBypassManager.vpnReconcileAction = { reconcileCount++ }
        TelecomZeroRatedBypassManager.wakeForegroundWatcherAction = { wakeCount++ }
        TelecomZeroRatedBypassManager.bootCountProvider = { 1 }

        val activated = TelecomZeroRatedBypassManager.activate(context, "com.egyptianbanks.instapay")

        assertFalse(activated)
        assertFalse(TelecomZeroRatedBypassManager.isBypassActive(context))
        assertNull(TelecomZeroRatedBypassManager.getActiveBypassPackage(context))
        assertEquals(0, reconcileCount)
        assertEquals(0, wakeCount)
    }

    @Test
    fun activateAndClearTriggersReconcileAndWakesWatcher() {
        var reconcileCount = 0
        var wakeCount = 0
        TelecomZeroRatedBypassManager.vpnReconcileAction = { reconcileCount++ }
        TelecomZeroRatedBypassManager.wakeForegroundWatcherAction = { wakeCount++ }
        TelecomZeroRatedBypassManager.bootCountProvider = { 1 }

        val activated = TelecomZeroRatedBypassManager.activate(context, "com.emeint.android.myservices")
        assertTrue(activated)
        assertTrue(TelecomZeroRatedBypassManager.isBypassActive(context))
        assertEquals("com.emeint.android.myservices", TelecomZeroRatedBypassManager.getActiveBypassPackage(context))
        assertEquals(setOf("com.emeint.android.myservices"), TelecomZeroRatedBypassManager.getActiveBypassPackagesSet(context))
        assertEquals(1, reconcileCount)
        assertEquals(1, wakeCount)

        TelecomZeroRatedBypassManager.clear(context, reconcileVpn = true)
        assertFalse(TelecomZeroRatedBypassManager.isBypassActive(context))
        assertNull(TelecomZeroRatedBypassManager.getActiveBypassPackage(context))
        assertTrue(TelecomZeroRatedBypassManager.getActiveBypassPackagesSet(context).isEmpty())
        assertEquals(2, reconcileCount)

        // Activate again and clear with reconcileVpn = false
        assertTrue(TelecomZeroRatedBypassManager.activate(context, "com.emeint.android.myservices"))
        assertEquals(3, reconcileCount)
        TelecomZeroRatedBypassManager.clear(context, reconcileVpn = false)
        assertFalse(TelecomZeroRatedBypassManager.isBypassActive(context))
        assertEquals(3, reconcileCount)
    }

    @Test
    fun bypassExpiresAutomaticallyAfterDuration() {
        var reconcileCount = 0
        TelecomZeroRatedBypassManager.vpnReconcileAction = { reconcileCount++ }
        TelecomZeroRatedBypassManager.wakeForegroundWatcherAction = { }
        TelecomZeroRatedBypassManager.bootCountProvider = { 2 }

        assertTrue(TelecomZeroRatedBypassManager.activate(context, "com.emeint.android.myservices"))
        assertTrue(TelecomZeroRatedBypassManager.isBypassActive(context))
        assertEquals(1, reconcileCount)

        fakeWallMs += BankingCloakManager.CLOAK_TIMEOUT_MS + 1_000L

        assertFalse(TelecomZeroRatedBypassManager.isBypassActive(context))
        assertNull(TelecomZeroRatedBypassManager.getActiveBypassPackage(context))
        assertEquals(2, reconcileCount)
    }

    @Test
    fun refreshExpiryExtendsBypassDeadline() {
        TelecomZeroRatedBypassManager.vpnReconcileAction = { }
        TelecomZeroRatedBypassManager.wakeForegroundWatcherAction = { }
        TelecomZeroRatedBypassManager.bootCountProvider = { 3 }

        assertTrue(TelecomZeroRatedBypassManager.activate(context, "com.emeint.android.myservices", 10_000L))
        fakeWallMs += 8_000L
        assertTrue(TelecomZeroRatedBypassManager.isBypassActive(context))

        TelecomZeroRatedBypassManager.refreshExpiry(context, 10_000L)
        fakeWallMs += 5_000L // 13s from initial activate, but only 5s from refresh
        assertTrue(TelecomZeroRatedBypassManager.isBypassActive(context))

        fakeWallMs += 6_000L // 11s from refresh -> expired
        assertFalse(TelecomZeroRatedBypassManager.isBypassActive(context))
    }

    @Test
    fun zeroOrNegativeExpiryFailsClosed() {
        TelecomZeroRatedBypassManager.vpnReconcileAction = { }
        TelecomZeroRatedBypassManager.wakeForegroundWatcherAction = { }
        TelecomZeroRatedBypassManager.bootCountProvider = { 4 }

        assertTrue(TelecomZeroRatedBypassManager.activate(context, "com.emeint.android.myservices"))
        val expField = TelecomZeroRatedBypassManager::class.java.getDeclaredField("bypassExpiresAtMs")
        expField.isAccessible = true
        expField.setLong(TelecomZeroRatedBypassManager, 0L)

        assertFalse(TelecomZeroRatedBypassManager.isBypassActive(context))
        assertNull(TelecomZeroRatedBypassManager.getActiveBypassPackage(context))
    }

    @Test
    fun stalePersistedBypassClearsAfterDeviceReboot() {
        TelecomZeroRatedBypassManager.vpnReconcileAction = { }
        TelecomZeroRatedBypassManager.wakeForegroundWatcherAction = { }
        TelecomZeroRatedBypassManager.bootCountProvider = { 5 }

        assertTrue(TelecomZeroRatedBypassManager.activate(context, "com.emeint.android.myservices"))

        // Simulate process death by clearing in-memory fields without clearing SharedPreferences
        val pkgField = TelecomZeroRatedBypassManager::class.java.getDeclaredField("activeBypassPackage")
        pkgField.isAccessible = true
        pkgField.set(TelecomZeroRatedBypassManager, null)
        val expField = TelecomZeroRatedBypassManager::class.java.getDeclaredField("bypassExpiresAtMs")
        expField.isAccessible = true
        expField.setLong(TelecomZeroRatedBypassManager, 0L)

        // Device rebooted: boot count incremented from 5 to 6
        TelecomZeroRatedBypassManager.bootCountProvider = { 6 }

        assertNull(TelecomZeroRatedBypassManager.getActiveBypassPackage(context))
        assertFalse(TelecomZeroRatedBypassManager.isBypassActive(context))
    }

    private class TestBypassContext(
        private val sharedPrefs: SharedPreferences
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sharedPrefs
    }

    private class LocalInMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                if (key != null) pending[key] = values?.toSet()
                return this
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                if (key != null) removals.add(key)
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                return this
            }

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
}
