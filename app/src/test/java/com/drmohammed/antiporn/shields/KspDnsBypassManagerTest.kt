package com.drmohammed.antiporn.shields

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KspDnsBypassManagerTest {

    private lateinit var context: TestBypassContext
    private lateinit var prefs: LocalInMemorySharedPreferences
    private var fakeWallMs = 1_700_000_000_000L
    private var fakeElapsedMs = 500_000L

    @Before
    fun setUp() {
        fakeWallMs = 1_700_000_000_000L
        fakeElapsedMs = 500_000L
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.wallTimeProvider = { fakeWallMs }
        TrustedTimeProvider.elapsedRealtimeProvider = { fakeElapsedMs }
        prefs = LocalInMemorySharedPreferences()
        context = TestBypassContext(prefs)
        KspDnsBypassManager.resetForTesting()
        KspDnsBypassManager.scheduleAutoExpiry = false
    }

    @After
    fun tearDown() {
        KspDnsBypassManager.resetForTesting()
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { SystemClock.elapsedRealtime() }
        TrustedTimeProvider.wallTimeProvider = { System.currentTimeMillis() }
    }

    @Test
    fun activate_returnsBothKspAndKlmsAgentPackages() {
        var reconcileCount = 0
        KspDnsBypassManager.vpnReconcileAction = { reconcileCount++ }
        KspDnsBypassManager.bootCountProvider = { 1 }

        val activated = KspDnsBypassManager.activate(context)

        assertTrue(activated)
        assertTrue(KspDnsBypassManager.isBypassActive(context))
        assertEquals(
            setOf(SamsungGalaxyStoreHelper.KSP_PACKAGE, KspDnsBypassManager.KLMS_AGENT_PACKAGE),
            KspDnsBypassManager.getActiveBypassPackagesSet(context)
        )
        assertEquals(1, reconcileCount)
    }

    @Test
    fun clear_removesBypassPackagesAndTriggersReconcile() {
        var reconcileCount = 0
        KspDnsBypassManager.vpnReconcileAction = { reconcileCount++ }
        KspDnsBypassManager.bootCountProvider = { 1 }

        assertTrue(KspDnsBypassManager.activate(context))
        assertEquals(1, reconcileCount)

        KspDnsBypassManager.clear(context, reconcileVpn = true)

        assertFalse(KspDnsBypassManager.isBypassActive(context))
        assertTrue(KspDnsBypassManager.getActiveBypassPackagesSet(context).isEmpty())
        assertEquals(2, reconcileCount)
    }

    @Test
    fun isBypassActive_returnsFalseAfterExpiry_evenIfWallClockRollsBack() {
        var reconcileCount = 0
        KspDnsBypassManager.vpnReconcileAction = { reconcileCount++ }
        KspDnsBypassManager.bootCountProvider = { 2 }

        assertTrue(KspDnsBypassManager.activate(context, durationMs = 15_000L))
        assertTrue(KspDnsBypassManager.isBypassActive(context))
        assertEquals(1, reconcileCount)

        fakeWallMs -= 86_400_000L
        fakeElapsedMs += 15_001L

        assertFalse(KspDnsBypassManager.isBypassActive(context))
        assertTrue(KspDnsBypassManager.getActiveBypassPackagesSet(context).isEmpty())
        assertEquals(2, reconcileCount)
    }

    @Test
    fun clearForTeardown_clearsWithoutVpnReconcile() {
        var reconcileCount = 0
        KspDnsBypassManager.vpnReconcileAction = { reconcileCount++ }
        KspDnsBypassManager.bootCountProvider = { 1 }

        assertTrue(KspDnsBypassManager.activate(context))
        assertEquals(1, reconcileCount)

        KspDnsBypassManager.clearForTeardown(context)

        assertFalse(KspDnsBypassManager.isBypassActive(context))
        assertTrue(KspDnsBypassManager.getActiveBypassPackagesSet(context).isEmpty())
        assertEquals(1, reconcileCount)
    }

    @Test
    fun isBypassActive_clearsPersistedStateOnBootCountMismatch() {
        var reconcileCount = 0
        KspDnsBypassManager.vpnReconcileAction = { reconcileCount++ }
        KspDnsBypassManager.bootCountProvider = { 2 }
        prefs.edit()
            .putLong("ksp_dns_bypass_expires_at_ms", fakeElapsedMs + 60_000L)
            .putInt("ksp_dns_bypass_boot_count", 1)
            .apply()

        assertFalse(KspDnsBypassManager.isBypassActive(context))
        assertEquals(0L, prefs.getLong("ksp_dns_bypass_expires_at_ms", 0L))
        assertEquals(1, reconcileCount)
    }

    @Test
    fun isBypassActive_failsClosedWhenBootCountUnavailable() {
        var reconcileCount = 0
        KspDnsBypassManager.vpnReconcileAction = { reconcileCount++ }
        KspDnsBypassManager.bootCountProvider = { -1 }
        prefs.edit()
            .putLong("ksp_dns_bypass_expires_at_ms", fakeElapsedMs + 60_000L)
            .putInt("ksp_dns_bypass_boot_count", 1)
            .apply()

        assertFalse(KspDnsBypassManager.isBypassActive(context))
        assertEquals(0L, prefs.getLong("ksp_dns_bypass_expires_at_ms", 0L))
        assertEquals(1, reconcileCount)
    }

    @Test
    fun activate_clampsDurationToMinAndMax() {
        KspDnsBypassManager.vpnReconcileAction = {}
        KspDnsBypassManager.bootCountProvider = { 1 }

        assertTrue(KspDnsBypassManager.activate(context, durationMs = 1_000L))
        assertEquals(fakeElapsedMs + 10_000L, prefs.getLong("ksp_dns_bypass_expires_at_ms", 0L))

        assertTrue(KspDnsBypassManager.activate(context, durationMs = 999_000L))
        assertEquals(fakeElapsedMs + 180_000L, prefs.getLong("ksp_dns_bypass_expires_at_ms", 0L))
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
