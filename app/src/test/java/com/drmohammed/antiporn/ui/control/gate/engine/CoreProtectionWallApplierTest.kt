package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CoreProtectionWallApplierTest {

    private lateinit var store: SelfControlLockStore

    @Before
    fun setUp() {
        val prefs = GateTestSharedPreferences()
        prefs.edit()
            .putBoolean(LockV2ToV3Migrator.KEY_MIGRATED_V3, true)
            .putBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, true)
            .commit()
        val legacyRaw = GateTestSharedPreferences()
        val legacy = SelfControlLockPrefs(
            prefs = legacyRaw,
            qrLockEnabledProvider = { false },
            elapsedRealtimeProvider = { 10_000L },
            defaultPhraseProvider = { "default phrase long enough for tests" },
            trustedTimeProvider = { 1_000_000_000L }
        )
        store = SelfControlLockStore(
            prefs = prefs,
            qrManagerProvider = { null },
            legacyPrefs = legacy,
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { 1_000_000_000L },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { 10_000L },
            isDeviceOwnerProvider = { true }
        )
    }

    @Test
    fun coreWallTargets_containsExactlyTheApprovedOptionTargets_andExcludesPageCurfewWaqfaDatetime() {
        val expected = listOf(
            LockTargetIds.WEB_DNS,
            LockTargetIds.WEB_SITE_RULES,
            LockTargetIds.WEB_SITE_MODE,
            LockTargetIds.WEB_FORCE_GOOGLE,
            LockTargetIds.WEB_EXTERNAL_VPN,
            LockTargetIds.WEB_INCOGNITO,
            LockTargetIds.WEB_LOCAL_VPN_FALLBACK,
            LockTargetIds.APP_NEW_INSTALLS,
            LockTargetIds.APP_UNFREEZE_GLOBAL,
            LockTargetIds.FORTRESS_EARLY_UNLOCK,
            LockTargetIds.FORTRESS_EMERGENCY,
            LockTargetIds.WS_MASTER,
            LockTargetIds.WS_WORDS,
            LockTargetIds.OTHER_TIMEZONE
        )
        assertEquals(expected, CoreProtectionWallSpec.CORE_WALL_TARGETS)
        assertEquals(14, CoreProtectionWallSpec.CORE_WALL_TARGETS.size)
        assertTrue(CoreProtectionWallSpec.CORE_WALL_TARGETS.none { it.startsWith("page:") })
        assertTrue(CoreProtectionWallSpec.CORE_WALL_TARGETS.none { it.startsWith("opt:curfew_") })
        assertTrue(CoreProtectionWallSpec.CORE_WALL_TARGETS.none { it.startsWith("opt:waqfa_") })
        assertTrue(CoreProtectionWallSpec.CORE_WALL_TARGETS.none { it.startsWith("opt:hb_") })
        assertFalse(LockTargetIds.OTHER_DATETIME in CoreProtectionWallSpec.CORE_WALL_TARGETS)
        assertFalse(LockTargetIds.PAGE_PAGE_SHIELD in CoreProtectionWallSpec.CORE_WALL_TARGETS)
    }

    @Test
    fun applyKeyToCoreWall_addsLockToAllTargets_andIsIdempotent() {
        assertFalse(CoreProtectionWallSpec.isCoreWallProtected(store))

        val first = CoreProtectionWallSpec.applyKeyToCoreWall(store, SelfControlLockType.QR_CODE)
        assertEquals(14, first.appliedCount)
        assertEquals(0, first.skippedAlreadyProtectedCount)
        assertTrue(CoreProtectionWallSpec.isCoreWallProtected(store))
        for (target in CoreProtectionWallSpec.CORE_WALL_TARGETS) {
            assertEquals(setOf(SelfControlLockType.QR_CODE), store.getRuleFor(target).activeLocks)
            assertEquals(LockCombinationMode.ALL_REQUIRED, store.getRuleFor(target).combinationMode)
        }

        val second = CoreProtectionWallSpec.applyKeyToCoreWall(store, SelfControlLockType.QR_CODE)
        assertEquals(0, second.appliedCount)
        assertEquals(14, second.skippedAlreadyProtectedCount)
    }

    @Test
    fun applyKeyToCoreWall_preservesExistingCompanionLocksWithoutWeakening() {
        val existingRule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.TIME_LOCK_VAULT),
            combinationMode = LockCombinationMode.ANY_ONE
        )
        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, existingRule))

        val result = CoreProtectionWallSpec.applyKeyToCoreWall(store, SelfControlLockType.NFC_TAG)
        assertEquals(14, result.appliedCount)
        val dnsRule = store.getRuleFor(LockTargetIds.WEB_DNS)
        assertEquals(
            setOf(SelfControlLockType.TIME_LOCK_VAULT, SelfControlLockType.NFC_TAG),
            dnsRule.activeLocks
        )
        assertEquals(LockCombinationMode.ANY_ONE, dnsRule.combinationMode)
    }

    @Test
    fun applyKeyToCoreWall_escalatesNonOverrideAnyOneRuleToAllRequired() {
        val existingRule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
            combinationMode = LockCombinationMode.ANY_ONE
        )
        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, existingRule))

        val result = CoreProtectionWallSpec.applyKeyToCoreWall(store, SelfControlLockType.QR_CODE)
        assertEquals(14, result.appliedCount)
        assertEquals(0, result.failedCount)
        val dnsRule = store.getRuleFor(LockTargetIds.WEB_DNS)
        assertEquals(setOf(SelfControlLockType.DELAYED_UNLOCK, SelfControlLockType.QR_CODE), dnsRule.activeLocks)
        assertEquals(LockCombinationMode.ALL_REQUIRED, dnsRule.combinationMode)
    }

    @Test
    fun applyKeyToCoreWall_whenNotDeviceOwner_reportsFailedCountInsteadOfSkipped() {
        val prefs = GateTestSharedPreferences().apply {
            edit()
                .putBoolean(LockV2ToV3Migrator.KEY_MIGRATED_V3, true)
                .putBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, true)
                .commit()
        }
        val legacyRaw = GateTestSharedPreferences()
        val nonDoStore = SelfControlLockStore(
            prefs = prefs,
            qrManagerProvider = { null },
            legacyPrefs = SelfControlLockPrefs(
                prefs = legacyRaw,
                qrLockEnabledProvider = { false },
                elapsedRealtimeProvider = { 10_000L },
                defaultPhraseProvider = { "default phrase long enough for tests" },
                trustedTimeProvider = { 1_000_000_000L }
            ),
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { 1_000_000_000L },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { 10_000L },
            isDeviceOwnerProvider = { false }
        )

        val result = CoreProtectionWallSpec.applyKeyToCoreWall(nonDoStore, SelfControlLockType.QR_CODE)
        assertEquals(0, result.appliedCount)
        assertEquals(0, result.skippedAlreadyProtectedCount)
        assertEquals(14, result.failedCount)
        assertFalse(CoreProtectionWallSpec.isCoreWallProtected(nonDoStore))
    }

    @Test
    fun applyKeyToCoreWall_skipAlreadyLocked_leavesExistingRulesUntouchedAndLocksUnlockedTargets() {
        val anyOneRule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
            combinationMode = LockCombinationMode.ANY_ONE
        )
        val companionRule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.NFC_TAG),
            combinationMode = LockCombinationMode.ALL_REQUIRED
        )
        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, anyOneRule))
        assertTrue(store.setRuleFor(LockTargetIds.WS_MASTER, companionRule))
        val savedAnyOne = store.getRuleFor(LockTargetIds.WEB_DNS)
        val savedCompanion = store.getRuleFor(LockTargetIds.WS_MASTER)

        val result = CoreProtectionWallSpec.applyKeyToCoreWall(
            store,
            SelfControlLockType.QR_CODE,
            CoreProtectionWallSpec.CoreWallConflictPolicy.SKIP_ALREADY_LOCKED
        )

        assertEquals(12, result.appliedCount)
        assertEquals(2, result.skippedAlreadyProtectedCount)
        assertEquals(0, result.failedCount)
        assertTrue(CoreProtectionWallSpec.isCoreWallProtected(store))
        assertEquals(savedAnyOne, store.getRuleFor(LockTargetIds.WEB_DNS))
        assertEquals(savedCompanion, store.getRuleFor(LockTargetIds.WS_MASTER))
        assertEquals(
            setOf(SelfControlLockType.QR_CODE),
            store.getRuleFor(LockTargetIds.WEB_SITE_RULES).activeLocks
        )
    }

    @Test
    fun inspectCoreWall_reportsExactCountsAndExcludesHardOverridesAndSameCandidate() {
        // 1. Non-override ANY_ONE without candidate -> counts toward escalation
        assertTrue(
            store.setRuleFor(
                LockTargetIds.WEB_DNS,
                TargetLockRule(setOf(SelfControlLockType.DELAYED_UNLOCK), LockCombinationMode.ANY_ONE)
            )
        )
        // 2. Hard override (TIME_LOCK_VAULT) ANY_ONE -> excluded from escalation
        assertTrue(
            store.setRuleFor(
                LockTargetIds.WEB_SITE_RULES,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.TIME_LOCK_VAULT),
                    combinationMode = LockCombinationMode.ANY_ONE,
                    timeLockConfig = TimeLockVaultConfig(
                        unlockAtTrustedMs = 1_003_600_000L,
                        startedAtElapsedMs = 10_000L,
                        durationMs = 3_600_000L
                    )
                )
            )
        )
        // 3. Hard override (GUARDIAN_APPROVAL) ANY_ONE -> excluded from escalation
        assertTrue(
            store.setRuleFor(
                LockTargetIds.WEB_SITE_MODE,
                TargetLockRule(setOf(SelfControlLockType.GUARDIAN_APPROVAL), LockCombinationMode.ANY_ONE)
            )
        )
        // 4. ANY_ONE that already contains candidateLockType -> excluded from escalation
        assertTrue(
            store.setRuleFor(
                LockTargetIds.WS_MASTER,
                TargetLockRule(
                    setOf(SelfControlLockType.DELAYED_UNLOCK, SelfControlLockType.QR_CODE),
                    LockCombinationMode.ANY_ONE
                )
            )
        )
        // 5. ALL_REQUIRED without candidate -> locked, not escalated
        assertTrue(
            store.setRuleFor(
                LockTargetIds.OTHER_TIMEZONE,
                TargetLockRule(setOf(SelfControlLockType.NFC_TAG), LockCombinationMode.ALL_REQUIRED)
            )
        )

        val inspection = CoreProtectionWallSpec.inspectCoreWall(store, SelfControlLockType.QR_CODE)
        assertEquals(14, inspection.totalTargets)
        assertEquals(5, inspection.alreadyLockedCount)
        assertEquals(9, inspection.unlockedCount)
        assertEquals(1, inspection.anyOneEscalationCount)

        val withoutCandidate = CoreProtectionWallSpec.inspectCoreWall(store, candidateLockType = null)
        assertEquals(14, withoutCandidate.totalTargets)
        assertEquals(5, withoutCandidate.alreadyLockedCount)
        assertEquals(9, withoutCandidate.unlockedCount)
        assertEquals(0, withoutCandidate.anyOneEscalationCount)
    }

    @Test
    fun coreWallConflictPolicy_fromKey_fallsBackToSkipAlreadyLocked() {
        assertEquals(
            CoreProtectionWallSpec.CoreWallConflictPolicy.SKIP_ALREADY_LOCKED,
            CoreProtectionWallSpec.CoreWallConflictPolicy.fromKey("skip_already_locked")
        )
        assertEquals(
            CoreProtectionWallSpec.CoreWallConflictPolicy.COMBINE_ALL_REQUIRED,
            CoreProtectionWallSpec.CoreWallConflictPolicy.fromKey("combine_all_required")
        )
        assertEquals(
            CoreProtectionWallSpec.CoreWallConflictPolicy.SKIP_ALREADY_LOCKED,
            CoreProtectionWallSpec.CoreWallConflictPolicy.fromKey(null)
        )
        assertEquals(
            CoreProtectionWallSpec.CoreWallConflictPolicy.SKIP_ALREADY_LOCKED,
            CoreProtectionWallSpec.CoreWallConflictPolicy.fromKey("unknown_policy")
        )
    }
}
