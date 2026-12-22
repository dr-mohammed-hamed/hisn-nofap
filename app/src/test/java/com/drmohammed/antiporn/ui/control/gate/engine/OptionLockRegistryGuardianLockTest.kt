package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OptionLockRegistryGuardianLockTest {

    private lateinit var registry: OptionLockRegistry
    private var nowTrustedMs = 1_766_400_000_000L
    private var nowElapsedMs = 100_000L

    @Before
    fun setUp() {
        registry = OptionLockRegistry(
            prefs = GateTestSharedPreferences(),
            trustedTimeProvider = { nowTrustedMs },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { nowElapsedMs }
        )
    }

    @Test
    fun wardCannotRemoveGuardianApprovalViaSetRuleOrRemoveRule() {
        val rule = TargetLockRule(activeLocks = setOf(SelfControlLockType.GUARDIAN_APPROVAL))
        assertTrue(registry.setRule(LockTargetIds.WEB_INCOGNITO, rule))

        // Removing via setRule with empty or different locks must fail
        assertFalse(registry.setRule(LockTargetIds.WEB_INCOGNITO, TargetLockRule()))
        assertFalse(
            registry.setRule(
                LockTargetIds.WEB_INCOGNITO,
                TargetLockRule(activeLocks = setOf(SelfControlLockType.CHARGER))
            )
        )
        // Adding companion lock while keeping GUARDIAN_APPROVAL is allowed
        assertTrue(
            registry.setRule(
                LockTargetIds.WEB_INCOGNITO,
                TargetLockRule(activeLocks = setOf(SelfControlLockType.GUARDIAN_APPROVAL, SelfControlLockType.CHARGER))
            )
        )
        // Direct removeRule must fail
        assertFalse(registry.removeRule(LockTargetIds.WEB_INCOGNITO))
        assertTrue(SelfControlLockType.GUARDIAN_APPROVAL in registry.getRule(LockTargetIds.WEB_INCOGNITO).activeLocks)
    }

    @Test
    fun removeGuardianApprovalLockUncheckedStripsOnlyGuardianLock() {
        val timeLock = TimeLockVaultConfig(
            unlockAtTrustedMs = nowTrustedMs + 86_400_000L,
            startedAtElapsedMs = nowElapsedMs,
            durationMs = 86_400_000L
        )
        assertTrue(
            registry.setRule(
                LockTargetIds.WEB_DNS,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.GUARDIAN_APPROVAL, SelfControlLockType.TIME_LOCK_VAULT),
                    timeLockConfig = timeLock
                )
            )
        )

        assertTrue(registry.removeGuardianApprovalLockUnchecked(LockTargetIds.WEB_DNS))
        val updated = registry.getRule(LockTargetIds.WEB_DNS)
        assertEquals(setOf(SelfControlLockType.TIME_LOCK_VAULT), updated.activeLocks)
        assertEquals(timeLock, updated.timeLockConfig)
    }

    @Test
    fun releaseAllGuardianApprovalLocksUncheckedPreservesLocalLocks() {
        val timeLock = TimeLockVaultConfig(
            unlockAtTrustedMs = nowTrustedMs + 86_400_000L,
            startedAtElapsedMs = nowElapsedMs,
            durationMs = 86_400_000L
        )
        assertTrue(
            registry.setRule(
                LockTargetIds.WEB_INCOGNITO,
                TargetLockRule(activeLocks = setOf(SelfControlLockType.GUARDIAN_APPROVAL))
            )
        )
        assertTrue(
            registry.setRule(
                LockTargetIds.WEB_DNS,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.GUARDIAN_APPROVAL, SelfControlLockType.TIME_LOCK_VAULT),
                    timeLockConfig = timeLock
                )
            )
        )
        assertTrue(
            registry.setRule(
                LockTargetIds.CURFEW_MASTER,
                TargetLockRule(activeLocks = setOf(SelfControlLockType.QR_CODE))
            )
        )

        assertTrue(registry.releaseAllGuardianApprovalLocksUnchecked())
        assertFalse(registry.getRule(LockTargetIds.WEB_INCOGNITO).isLocked)
        assertEquals(setOf(SelfControlLockType.TIME_LOCK_VAULT), registry.getRule(LockTargetIds.WEB_DNS).activeLocks)
        assertEquals(setOf(SelfControlLockType.QR_CODE), registry.getRule(LockTargetIds.CURFEW_MASTER).activeLocks)
    }
}
