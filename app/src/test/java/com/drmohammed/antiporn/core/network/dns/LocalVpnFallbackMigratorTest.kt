package com.drmohammed.antiporn.core.network.dns

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVpnFallbackMigratorTest {

    @Test
    fun standaloneUserWithFalse_migratesToTrueOnce_andSubsequentDisableStaysFalse() {
        val existing = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = false,
            guardianUid = null,
            isLocalVpnFallbackEnabled = false
        )

        val firstRun = LocalVpnFallbackMigrator.computeMigration(
            policy = existing,
            hasPersistedPolicy = true,
            alreadyMigrated = false
        )
        assertTrue(firstRun.changed)
        assertTrue(firstRun.markCompleted)
        assertTrue(firstRun.policy.isLocalVpnFallbackEnabled)

        val disabledAfterMigration = firstRun.policy.copy(isLocalVpnFallbackEnabled = false)
        val secondRun = LocalVpnFallbackMigrator.computeMigration(
            policy = disabledAfterMigration,
            hasPersistedPolicy = true,
            alreadyMigrated = true
        )
        assertFalse(secondRun.changed)
        assertFalse(secondRun.markCompleted)
        assertFalse(secondRun.policy.isLocalVpnFallbackEnabled)
        assertEquals(disabledAfterMigration, secondRun.policy)
    }

    @Test
    fun supervisedUserWithFalse_migratesToTrueOnce_andRespectsLaterDisable() {
        val supervised = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-uid-123",
            isLocalVpnFallbackEnabled = false
        )

        val firstRun = LocalVpnFallbackMigrator.computeMigration(
            policy = supervised,
            hasPersistedPolicy = true,
            alreadyMigrated = false
        )
        assertTrue(firstRun.changed)
        assertTrue(firstRun.markCompleted)
        assertTrue(firstRun.policy.isLocalVpnFallbackEnabled)
        assertTrue(firstRun.policy.isSupervised)
        assertEquals("guardian-uid-123", firstRun.policy.guardianUid)

        val disabledByGuardian = firstRun.policy.copy(isLocalVpnFallbackEnabled = false)
        val secondRun = LocalVpnFallbackMigrator.computeMigration(
            policy = disabledByGuardian,
            hasPersistedPolicy = true,
            alreadyMigrated = true
        )
        assertFalse(secondRun.changed)
        assertFalse(secondRun.markCompleted)
        assertFalse(secondRun.policy.isLocalVpnFallbackEnabled)
    }

    @Test
    fun freshInstall_isUntouchedAndMarkedCompleted() {
        val fresh = DevicePolicyBundle.defaultPolicy().copy(
            isLocalVpnFallbackEnabled = false
        )

        val result = LocalVpnFallbackMigrator.computeMigration(
            policy = fresh,
            hasPersistedPolicy = false,
            alreadyMigrated = false
        )
        assertFalse(result.changed)
        assertTrue(result.markCompleted)
        assertFalse(result.policy.isLocalVpnFallbackEnabled)
    }

    @Test
    fun alreadyEnabled_isUnchangedAndMarkedCompleted() {
        val alreadyOn = DevicePolicyBundle.defaultPolicy().copy(
            isLocalVpnFallbackEnabled = true
        )

        val result = LocalVpnFallbackMigrator.computeMigration(
            policy = alreadyOn,
            hasPersistedPolicy = true,
            alreadyMigrated = false
        )
        assertFalse(result.changed)
        assertTrue(result.markCompleted)
        assertTrue(result.policy.isLocalVpnFallbackEnabled)
    }

    @Test
    fun markCompletedIfPending_marksCompleteEvenAfterConcurrentOptOut_andCommitFailureRetainsPending() {
        LocalVpnFallbackMigrator.resetForTesting()
        var commitResult = false
        val prefsMap = mutableMapOf<String, Boolean>()
        val fakePrefs = object : android.content.SharedPreferences {
            override fun getAll(): MutableMap<String, *> = prefsMap.toMutableMap()
            override fun getString(key: String?, defValue: String?): String? = defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
            override fun getInt(key: String?, defValue: Int): Int = defValue
            override fun getLong(key: String?, defValue: Long): Long = defValue
            override fun getFloat(key: String?, defValue: Float): Float = defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = prefsMap[key] ?: defValue
            override fun contains(key: String?): Boolean = prefsMap.containsKey(key)
            override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
                private val pending = mutableMapOf<String, Boolean>()
                override fun putString(key: String?, value: String?) = this
                override fun putStringSet(key: String?, values: MutableSet<String>?) = this
                override fun putInt(key: String?, value: Int) = this
                override fun putLong(key: String?, value: Long) = this
                override fun putFloat(key: String?, value: Float) = this
                override fun putBoolean(key: String?, value: Boolean) = apply {
                    if (key != null) pending[key] = value
                }
                override fun remove(key: String?) = this
                override fun clear() = this
                override fun commit(): Boolean {
                    if (!commitResult) return false
                    prefsMap.putAll(pending)
                    return true
                }
                override fun apply() { commit() }
            }
            override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
        val fakeContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = fakePrefs
        }

        val optOutPolicy = DevicePolicyBundle.defaultPolicy().copy(
            version = 10L,
            isLocalVpnFallbackEnabled = false
        )
        LocalVpnFallbackMigrator.setPendingCompletionVersion(10L)

        // Commit fails -> flag stays false and pending target is retained for retry
        LocalVpnFallbackMigrator.markCompletedIfPending(fakeContext, optOutPolicy)
        assertFalse(prefsMap[LocalVpnFallbackMigrator.KEY_LOCAL_VPN_FALLBACK_MIGRATED_V1] == true)

        // Commit succeeds -> concurrent opt-out at version >= target marks migration complete
        commitResult = true
        LocalVpnFallbackMigrator.markCompletedIfPending(fakeContext, optOutPolicy)
        assertTrue(prefsMap[LocalVpnFallbackMigrator.KEY_LOCAL_VPN_FALLBACK_MIGRATED_V1] == true)
    }
}
