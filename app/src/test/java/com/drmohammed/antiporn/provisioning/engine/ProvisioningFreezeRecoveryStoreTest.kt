package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProvisioningFreezeRecoveryStoreTest {

    private lateinit var context: FakeProvisioningContext

    @Before
    fun setUp() {
        context = FakeProvisioningContext()
        ProvisioningFreezeRecoveryStore.resetForTesting()
        ProvisioningFreezeRecoveryStore.clearLedger(context)
    }

    @After
    fun tearDown() {
        ProvisioningFreezeRecoveryStore.clearLedger(context)
        ProvisioningFreezeRecoveryStore.resetForTesting()
    }

    @Test
    fun recordPendingFreeze_persistsValidPackagesAndFiltersInvalidOrDuplicateNames() {
        ProvisioningFreezeRecoveryStore.recordPendingFreeze(
            context = context,
            userId = 0,
            packages = listOf(
                "com.google.android.gms",
                "com.whatsapp",
                "com.google.android.gms",
                "com.bad; rm -rf /",
                "singleword",
                ""
            )
        )

        val ledger = ProvisioningFreezeRecoveryStore.getPendingLedger(context)
        assertNotNull(ledger)
        assertEquals(0, ledger!!.userId)
        assertEquals(listOf("com.google.android.gms", "com.whatsapp"), ledger.packages)
        assertTrue(ledger.recordedAtMs > 0L)
    }

    @Test
    fun mergePendingFreeze_preservesPriorSameUserPackages() {
        ProvisioningFreezeRecoveryStore.recordPendingFreeze(context, 0, listOf("com.whatsapp"))
        ProvisioningFreezeRecoveryStore.mergePendingFreeze(context, 0, listOf("com.google.android.gms", "com.whatsapp"))

        val ledger = ProvisioningFreezeRecoveryStore.getPendingLedger(context)
        assertNotNull(ledger)
        assertEquals(listOf("com.whatsapp", "com.google.android.gms"), ledger!!.packages)
    }

    @Test
    fun recordPendingFreeze_clearsLedgerWhenUserIdInvalidOrNoValidPackagesRemain() {
        ProvisioningFreezeRecoveryStore.recordPendingFreeze(context, 0, listOf("com.google.android.gms"))
        assertNotNull(ProvisioningFreezeRecoveryStore.getPendingLedger(context))

        ProvisioningFreezeRecoveryStore.recordPendingFreeze(context, -1, listOf("com.google.android.gms"))
        assertNull("Negative userId must clear existing ledger", ProvisioningFreezeRecoveryStore.getPendingLedger(context))

        ProvisioningFreezeRecoveryStore.recordPendingFreeze(context, 0, listOf("com.google.android.gms"))
        ProvisioningFreezeRecoveryStore.recordPendingFreeze(context, 0, listOf("bad; id", "singleword", "  "))
        assertNull("Empty valid package set must clear existing ledger", ProvisioningFreezeRecoveryStore.getPendingLedger(context))
    }

    @Test
    fun getPendingLedger_handlesMalformedJsonAndFiltersPersistedInvalidEntries() {
        val prefs = context.getSharedPreferences(ProvisioningFreezeRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE)

        prefs.edit().putString("freeze_recovery_ledger_json", "{not-valid-json").commit()
        assertNull(ProvisioningFreezeRecoveryStore.getPendingLedger(context))

        prefs.edit().putString(
            "freeze_recovery_ledger_json",
            """{"userId":0,"recordedAtMs":12345,"packages":["com.whatsapp","bad; id",null,"singleword","com.whatsapp"]}"""
        ).commit()
        val parsed = ProvisioningFreezeRecoveryStore.getPendingLedger(context)
        assertNotNull(parsed)
        assertEquals(listOf("com.whatsapp"), parsed!!.packages)
        assertEquals(12345L, parsed.recordedAtMs)

        prefs.edit().putString(
            "freeze_recovery_ledger_json",
            """{"userId":-1,"recordedAtMs":12345,"packages":["com.whatsapp"]}"""
        ).commit()
        assertNull(ProvisioningFreezeRecoveryStore.getPendingLedger(context))
    }

    @Test
    fun findStillDisabledTrackedPackages_returnsResolvedLabelsAndPrunesEnabledSubset() {
        ProvisioningFreezeRecoveryStore.recordPendingFreeze(
            context = context,
            userId = 10,
            packages = listOf("com.google.android.gms", "com.whatsapp", "org.telegram.messenger")
        )
        val initialTimestamp = ProvisioningFreezeRecoveryStore.getPendingLedger(context)!!.recordedAtMs

        ProvisioningFreezeRecoveryStore.disabledStateCheckerOverride = { _, pkg ->
            pkg != "com.google.android.gms"
        }
        ProvisioningFreezeRecoveryStore.appLabelResolverOverride = { _, pkg ->
            when (pkg) {
                "com.whatsapp" -> "WhatsApp"
                "org.telegram.messenger" -> "Telegram"
                else -> pkg
            }
        }

        val stillDisabled = ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(context)

        assertEquals(
            listOf(
                RecoveryPackageInfo("com.whatsapp", "WhatsApp"),
                RecoveryPackageInfo("org.telegram.messenger", "Telegram")
            ),
            stillDisabled
        )

        val prunedLedger = ProvisioningFreezeRecoveryStore.getPendingLedger(context)
        assertNotNull(prunedLedger)
        assertEquals(10, prunedLedger!!.userId)
        assertEquals(initialTimestamp, prunedLedger.recordedAtMs)
        assertEquals(listOf("com.whatsapp", "org.telegram.messenger"), prunedLedger.packages)
    }

    @Test
    fun findStillDisabledTrackedPackages_preservesCrossUserLedgerWithoutLocalPackageManagerPruning() {
        ProvisioningFreezeRecoveryStore.processUserIdOverride = { 0 }
        ProvisioningFreezeRecoveryStore.recordPendingFreeze(
            context = context,
            userId = 999,
            packages = listOf("com.whatsapp", "com.google.android.gms")
        )

        val stillDisabled = ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(context)
        assertEquals(
            listOf(
                RecoveryPackageInfo("com.whatsapp", "com.whatsapp"),
                RecoveryPackageInfo("com.google.android.gms", "com.google.android.gms")
            ),
            stillDisabled
        )
        assertNotNull(ProvisioningFreezeRecoveryStore.getPendingLedger(context))

        // Also preserve userId=0 ledger when the calling process runs in secondary userId=10
        ProvisioningFreezeRecoveryStore.processUserIdOverride = { 10 }
        ProvisioningFreezeRecoveryStore.recordPendingFreeze(context, 0, listOf("com.whatsapp"))
        assertEquals(listOf(RecoveryPackageInfo("com.whatsapp", "com.whatsapp")), ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(context))
        assertNotNull(ProvisioningFreezeRecoveryStore.getPendingLedger(context))
    }

    @Test
    fun findStillDisabledTrackedPackages_clearsLedgerWhenAllTrackedPackagesAreEnabled() {
        ProvisioningFreezeRecoveryStore.recordPendingFreeze(
            context = context,
            userId = 0,
            packages = listOf("com.google.android.gms", "com.whatsapp")
        )
        ProvisioningFreezeRecoveryStore.disabledStateCheckerOverride = { _, _ -> false }

        val stillDisabled = ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(context)

        assertTrue(stillDisabled.isEmpty())
        assertNull("Ledger must be cleared once all tracked packages are enabled", ProvisioningFreezeRecoveryStore.getPendingLedger(context))
    }

    @Test
    fun findStillDisabledTrackedPackages_fallsBackToPackageNameWhenPackageManagerUnavailable() {
        ProvisioningFreezeRecoveryStore.recordPendingFreeze(context, 0, listOf("com.whatsapp"))
        ProvisioningFreezeRecoveryStore.disabledStateCheckerOverride = { _, _ -> true }

        val stillDisabled = ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(context)
        assertEquals(listOf(RecoveryPackageInfo("com.whatsapp", "com.whatsapp")), stillDisabled)
    }

    @Test
    fun readPendingLedgerResult_distinguishesEmptyLoadedAndCorrupt() {
        assertTrue(ProvisioningFreezeRecoveryStore.readPendingLedgerResult(context) is LedgerReadResult.Empty)

        assertTrue(ProvisioningFreezeRecoveryStore.recordPendingFreeze(context, 0, listOf("com.whatsapp")))
        val loaded = ProvisioningFreezeRecoveryStore.readPendingLedgerResult(context)
        assertTrue(loaded is LedgerReadResult.Loaded)
        assertEquals(listOf("com.whatsapp"), (loaded as LedgerReadResult.Loaded).ledger.packages)

        val prefs = context.getSharedPreferences(ProvisioningFreezeRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("freeze_recovery_ledger_json", "{corrupt").commit()
        assertTrue(ProvisioningFreezeRecoveryStore.readPendingLedgerResult(context) is LedgerReadResult.Corrupt)
        org.junit.Assert.assertFalse(
            "mergePendingFreeze must fail closed on corrupt ledger",
            ProvisioningFreezeRecoveryStore.mergePendingFreeze(context, 0, listOf("com.google.android.gms"))
        )
    }

    @Test
    fun recordPendingFreeze_returnsFalseWhenCommitFailsOrReadBackMismatches() {
        val failingCommitPrefs = object : android.content.SharedPreferences by FakeSharedPreferences() {
            override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
                override fun putString(key: String?, value: String?) = this
                override fun putStringSet(key: String?, values: MutableSet<String>?) = this
                override fun putInt(key: String?, value: Int) = this
                override fun putLong(key: String?, value: Long) = this
                override fun putFloat(key: String?, value: Float) = this
                override fun putBoolean(key: String?, value: Boolean) = this
                override fun remove(key: String?) = this
                override fun clear() = this
                override fun commit(): Boolean = false
                override fun apply() {}
            }
        }
        val failingCtx = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = failingCommitPrefs
        }
        org.junit.Assert.assertFalse(
            ProvisioningFreezeRecoveryStore.recordPendingFreeze(failingCtx, 0, listOf("com.whatsapp"))
        )

        // Commit returns true but silently drops write -> read-back verification must catch it
        val silentDropPrefs = object : android.content.SharedPreferences by FakeSharedPreferences() {
            override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
                override fun putString(key: String?, value: String?) = this
                override fun putStringSet(key: String?, values: MutableSet<String>?) = this
                override fun putInt(key: String?, value: Int) = this
                override fun putLong(key: String?, value: Long) = this
                override fun putFloat(key: String?, value: Float) = this
                override fun putBoolean(key: String?, value: Boolean) = this
                override fun remove(key: String?) = this
                override fun clear() = this
                override fun commit(): Boolean = true
                override fun apply() {}
            }
        }
        val silentDropCtx = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = silentDropPrefs
        }
        org.junit.Assert.assertFalse(
            ProvisioningFreezeRecoveryStore.recordPendingFreeze(silentDropCtx, 0, listOf("com.whatsapp"))
        )
    }

    @Test
    fun findStillDisabledTrackedPackages_neverPrunesOrClearsUnknownEntries() {
        assertTrue(
            ProvisioningFreezeRecoveryStore.recordPendingFreeze(
                context = context,
                userId = 0,
                packages = listOf("com.google.android.gms", "com.whatsapp", "org.telegram.messenger")
            )
        )
        ProvisioningFreezeRecoveryStore.packageStateCheckerOverride = { _, pkg ->
            when (pkg) {
                "com.google.android.gms" -> PackageDisabledState.ENABLED
                "com.whatsapp" -> PackageDisabledState.UNKNOWN
                else -> PackageDisabledState.DISABLED
            }
        }

        val retained = ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(context)
        assertEquals(
            listOf("com.whatsapp", "org.telegram.messenger"),
            retained.map { it.packageName }
        )
        val persisted = ProvisioningFreezeRecoveryStore.getPendingLedger(context)
        assertNotNull(persisted)
        assertEquals(listOf("com.whatsapp", "org.telegram.messenger"), persisted!!.packages)

        // When ALL remaining entries are UNKNOWN, ledger MUST NOT be cleared
        ProvisioningFreezeRecoveryStore.packageStateCheckerOverride = { _, _ -> PackageDisabledState.UNKNOWN }
        val allUnknown = ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(context)
        assertEquals(listOf("com.whatsapp", "org.telegram.messenger"), allUnknown.map { it.packageName })
        assertNotNull("Ledger must never be cleared when package state is UNKNOWN", ProvisioningFreezeRecoveryStore.getPendingLedger(context))
    }
}
