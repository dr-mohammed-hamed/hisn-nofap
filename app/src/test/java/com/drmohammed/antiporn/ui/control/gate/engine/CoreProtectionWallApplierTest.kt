package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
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
}
