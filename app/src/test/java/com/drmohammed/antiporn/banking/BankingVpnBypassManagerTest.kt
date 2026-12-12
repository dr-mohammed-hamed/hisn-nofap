package com.drmohammed.antiporn.banking

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.curfew.AlwaysOnVpnPolicyBridge
import com.drmohammed.antiporn.fortress.model.ActiveFortressSession
import com.drmohammed.antiporn.fortress.model.EffectiveRestrictionProfile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class BankingVpnBypassManagerTest {

    private lateinit var fakeContext: TestPrefsContext
    private val fakeClock = AtomicLong(10_000L)
    private val fakeBootCount = AtomicInteger(5)
    private val reconcileCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        fakeContext = TestPrefsContext()
        fakeClock.set(10_000L)
        fakeBootCount.set(5)
        reconcileCalls.set(0)
        BankingVpnBypassManager.resetForTesting()
        BankingVpnBypassManager.clockMsProvider = { fakeClock.get() }
        BankingVpnBypassManager.bootCountProvider = { fakeBootCount.get() }
        BankingVpnBypassManager.vpnReconcileAction = { reconcileCalls.incrementAndGet() }
        BankingVpnBypassManager.wakeForegroundWatcherAction = { }
        BankingVpnBypassManager.policyProvider = { DevicePolicyBundle.defaultPolicy() }
        BankingVpnBypassManager.restrictionProfileProvider = { _, _ -> inactiveProfile() }
    }

    @After
    fun tearDown() {
        com.drmohammed.antiporn.telemetry.BlackBoxRecorder.awaitPendingWritesBlocking()
        BankingVpnBypassManager.resetForTesting()
    }

    private fun inactiveProfile() = EffectiveRestrictionProfile(
        isBlockActive = false,
        shouldCutInternet = false,
        effectiveAllowedUserApps = emptySet(),
        effectiveVpnBypassPackages = emptySet(),
        isNightCurfewActive = false,
        activeFortress = null,
        signature = "none"
    )

    @Test
    fun testActivatesAndExpiresAfterTimeout() {
        val bankPkg = BankingCloakManager.INSTAPAY_PACKAGE
        assertTrue(BankingVpnBypassManager.activate(fakeContext, bankPkg, durationMs = 60_000L))
        assertEquals(bankPkg, BankingVpnBypassManager.getActiveBypassPackage(fakeContext))
        assertTrue(BankingVpnBypassManager.isBypassActive(fakeContext))
        assertEquals(1, reconcileCalls.get())

        fakeClock.addAndGet(59_999L)
        assertEquals(bankPkg, BankingVpnBypassManager.getActiveBypassPackage(fakeContext))

        fakeClock.addAndGet(1L)
        assertNull(BankingVpnBypassManager.getActiveBypassPackage(fakeContext))
        assertFalse(BankingVpnBypassManager.isBypassActive(fakeContext))
        assertEquals(2, reconcileCalls.get())
    }

    @Test
    fun testClearsStaleBypassAfterReboot() {
        val bankPkg = BankingCloakManager.INSTAPAY_PACKAGE
        assertTrue(BankingVpnBypassManager.activate(fakeContext, bankPkg, durationMs = 180_000L))

        // Simulate process restart with new boot count while persisted prefs still hold old boot count
        BankingVpnBypassManager.resetForTesting()
        BankingVpnBypassManager.clockMsProvider = { fakeClock.get() }
        BankingVpnBypassManager.bootCountProvider = { 6 } // rebooted!
        BankingVpnBypassManager.vpnReconcileAction = { reconcileCalls.incrementAndGet() }
        BankingVpnBypassManager.wakeForegroundWatcherAction = { }

        assertNull("Stale bypass must clear after reboot", BankingVpnBypassManager.getActiveBypassPackage(fakeContext))
        assertTrue("Reconcile must run when clearing stale reboot bypass", reconcileCalls.get() >= 2)
    }

    @Test
    fun testRejectsNonWhitelistedOrBlacklistedPackage() {
        assertFalse(BankingVpnBypassManager.activate(fakeContext, "com.evil.browser"))
        assertNull(BankingVpnBypassManager.getActiveBypassPackage(fakeContext))

        val bankPkg = BankingCloakManager.INSTAPAY_PACKAGE
        BankingVpnBypassManager.policyProvider = {
            DevicePolicyBundle.defaultPolicy().copy(customBlacklistPackages = setOf(bankPkg))
        }
        assertFalse(BankingVpnBypassManager.activate(fakeContext, bankPkg))
        assertNull(BankingVpnBypassManager.getActiveBypassPackage(fakeContext))

        // Also reject during Emergency Fortress
        BankingVpnBypassManager.policyProvider = { DevicePolicyBundle.defaultPolicy() }
        BankingVpnBypassManager.restrictionProfileProvider = { _, _ ->
            inactiveProfile().copy(
                isBlockActive = true,
                activeFortress = ActiveFortressSession(
                    fortressId = "emergency",
                    fortressName = "Emergency",
                    isEmergency = true,
                    durationMinutes = 30,
                    startElapsedMs = 0L,
                    endElapsedMs = 1_800_000L,
                    endWallMs = 1_800_000L,
                    remainingMs = 1_800_000L
                )
            )
        }
        assertFalse(BankingVpnBypassManager.activate(fakeContext, bankPkg))
    }

    @Test
    fun testSyncLockdownAllowlistIncludesBankingPackageWhenLockdownEnabled() {
        val bankPkg = BankingCloakManager.INSTAPAY_PACKAGE
        val baseBypassed = setOf("com.android.phone")
        assertTrue(BankingVpnBypassManager.activate(fakeContext, bankPkg, durationMs = 180_000L))

        val mergedActive = AlwaysOnVpnPolicyBridge.computeMergedLockdownBypassPackages(
            baseBypassed,
            BankingVpnBypassManager.getActiveBypassPackagesSet(fakeContext)
        )
        assertTrue(mergedActive.contains("com.android.phone"))
        assertTrue(mergedActive.contains(bankPkg))

        BankingVpnBypassManager.clear(fakeContext, reconcileVpn = true)
        val mergedAfterClear = AlwaysOnVpnPolicyBridge.computeMergedLockdownBypassPackages(
            baseBypassed,
            BankingVpnBypassManager.getActiveBypassPackagesSet(fakeContext)
        )
        assertTrue(mergedAfterClear.contains("com.android.phone"))
        assertFalse(mergedAfterClear.contains(bankPkg))
    }

    private class TestPrefsContext : ContextWrapper(null) {
        private val prefsMap = mutableMapOf<String, InMemoryPrefs>()
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            prefsMap.getOrPut(name ?: "default") { InMemoryPrefs() }
    }

    private class InMemoryPrefs : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            data[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }
    }
}
