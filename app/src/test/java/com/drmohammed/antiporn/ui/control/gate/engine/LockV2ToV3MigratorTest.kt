package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockV2ToV3MigratorTest {

    @Test
    fun migratesNonEmptyV2RuleOnceToAllPagesAndCriticalControls() {
        val prefs = GateTestSharedPreferences()
        val registry = OptionLockRegistry(
            prefs = prefs,
            trustedTimeProvider = { 1_000_000L },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { 5_000L }
        )
        val timeLock = TimeLockVaultConfig(unlockAtTrustedMs = 5_000_000L, durationMs = 4_000_000L)

        val migrated = LockV2ToV3Migrator.migrateIfNeeded(
            prefs = prefs,
            registry = registry,
            v2ActiveLocksProvider = { setOf(SelfControlLockType.QR_CODE, SelfControlLockType.TIME_LOCK_VAULT) },
            v2CombinationModeProvider = { LockCombinationMode.ALL_REQUIRED },
            v2TimeLockConfigProvider = { timeLock }
        )
        assertTrue(migrated)
        assertTrue(prefs.getBoolean(LockV2ToV3Migrator.KEY_MIGRATED_V3, false))
        assertTrue(prefs.getBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, false))

        assertEquals(LockTargetIds.ALL_PAGES.size + 3, registry.getAllLockedTargetIds().size)
        for (page in LockTargetIds.ALL_PAGES) {
            val rule = registry.getRule(page)
            assertEquals(setOf(SelfControlLockType.QR_CODE, SelfControlLockType.TIME_LOCK_VAULT), rule.activeLocks)
            assertEquals(LockCombinationMode.ALL_REQUIRED, rule.combinationMode)
            assertEquals(timeLock, rule.timeLockConfig)
        }
        assertTrue(registry.getRule(LockTargetIds.CURFEW_EARLY_UNLOCK).isLocked)
        assertTrue(registry.getRule(LockTargetIds.FORTRESS_EARLY_UNLOCK).isLocked)
        assertTrue(registry.getRule(LockTargetIds.APP_NEW_INSTALLS).isLocked)

        // Running a second time is a no-op
        registry.clearAll()
        val secondRun = LockV2ToV3Migrator.migrateIfNeeded(
            prefs = prefs,
            registry = registry,
            v2ActiveLocksProvider = { setOf(SelfControlLockType.QR_CODE) },
            v2CombinationModeProvider = { LockCombinationMode.ALL_REQUIRED },
            v2TimeLockConfigProvider = { TimeLockVaultConfig() }
        )
        assertFalse(secondRun)
        assertTrue(registry.getAllLockedTargetIds().isEmpty())
    }

    @Test
    fun emptyV2LocksMarksMigratedWithoutLockingAnything() {
        val prefs = GateTestSharedPreferences()
        val registry = OptionLockRegistry(
            prefs = prefs,
            trustedTimeProvider = { 1_000_000L },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { 5_000L }
        )

        val migrated = LockV2ToV3Migrator.migrateIfNeeded(
            prefs = prefs,
            registry = registry,
            v2ActiveLocksProvider = { emptySet() },
            v2CombinationModeProvider = { LockCombinationMode.ALL_REQUIRED },
            v2TimeLockConfigProvider = { TimeLockVaultConfig() }
        )
        assertTrue(migrated)
        assertTrue(prefs.getBoolean(LockV2ToV3Migrator.KEY_MIGRATED_V3, false))
        assertTrue(prefs.getBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, false))
        assertTrue(registry.getAllLockedTargetIds().isEmpty())
    }
}
