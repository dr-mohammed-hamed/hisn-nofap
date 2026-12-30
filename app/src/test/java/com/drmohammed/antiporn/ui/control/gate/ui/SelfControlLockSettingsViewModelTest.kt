package com.drmohammed.antiporn.ui.control.gate.ui

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.engine.ChargerStatusProvider
import com.drmohammed.antiporn.ui.control.gate.engine.CoreProtectionWallSpec.CoreWallConflictPolicy
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import com.drmohammed.antiporn.ui.control.gate.model.EmergencyDelayBounds
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar

class SelfControlLockSettingsViewModelTest {

    private lateinit var store: SelfControlLockStore
    private lateinit var viewModel: SelfControlLockSettingsViewModel
    private var nowTrustedMs = 1_000_000_000L
    private var nowElapsedMs = 10_000L

    @Before
    fun setUp() {
        val prefs = GateTestSharedPreferences()
        prefs.edit()
            .putBoolean(com.drmohammed.antiporn.ui.control.gate.engine.LockV2ToV3Migrator.KEY_MIGRATED_V3, true)
            .putBoolean(com.drmohammed.antiporn.ui.control.gate.engine.LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, false)
            .commit()
        val legacyRaw = GateTestSharedPreferences()
        val legacy = SelfControlLockPrefs(
            prefs = legacyRaw,
            qrLockEnabledProvider = { false },
            elapsedRealtimeProvider = { nowElapsedMs },
            defaultPhraseProvider = { "default phrase long enough for tests" },
            trustedTimeProvider = { nowTrustedMs }
        )
        store = SelfControlLockStore(
            prefs = prefs,
            qrManagerProvider = { null },
            legacyPrefs = legacy,
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { nowTrustedMs },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { nowElapsedMs }
        )
        viewModel = SelfControlLockSettingsViewModel(
            lockStore = store,
            chargerProvider = object : ChargerStatusProvider {
                override fun isCharging(): Boolean = true
            },
            trustedTimeProvider = { nowTrustedMs },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { nowElapsedMs }
        )
    }

    @Test
    fun togglesCombinationModeAndEmergencyDelayUpdateState() {
        viewModel.setSimpleLockEnabled(SelfControlLockType.MOTIVATIONAL_PARAGRAPH, true)
        viewModel.setSimpleLockEnabled(SelfControlLockType.CHARGER, true)
        assertEquals(
            setOf(SelfControlLockType.MOTIVATIONAL_PARAGRAPH, SelfControlLockType.CHARGER),
            viewModel.uiState.value.activeLocks
        )

        viewModel.setCombinationMode(LockCombinationMode.ANY_ONE)
        assertEquals(LockCombinationMode.ANY_ONE, viewModel.uiState.value.combinationMode)

        viewModel.setEmergencyDelayHours(168)
        assertEquals(168, viewModel.uiState.value.emergencyDelayHours)

        viewModel.setEmergencyDelayHours(1)
        assertEquals(EmergencyDelayBounds.MIN_HOURS, viewModel.uiState.value.emergencyDelayHours)

        viewModel.setEmergencyDelayHours(9_999)
        assertEquals(EmergencyDelayBounds.MAX_HOURS, viewModel.uiState.value.emergencyDelayHours)
    }

    @Test
    fun saveWillpowerWindowEnablesLockAndUpdatesConfig() {
        val cfg = WillpowerWindowConfig(
            allowedDays = setOf(Calendar.MONDAY, Calendar.THURSDAY),
            startMinuteOfDay = 9 * 60,
            endMinuteOfDay = 10 * 60
        )
        viewModel.saveWillpowerWindow(cfg)
        assertTrue(SelfControlLockType.WILLPOWER_WINDOW in viewModel.uiState.value.activeLocks)
        assertEquals(cfg, viewModel.uiState.value.willpowerConfig)
    }

    @Test
    fun activeTimeLockVaultCannotBeToggledOffOrShortened() {
        assertTrue(viewModel.activateOrExtendTimeLock(3_600_000L))
        assertTrue(viewModel.uiState.value.timeLockActive)

        assertFalse(viewModel.activateOrExtendTimeLock(1_800_000L))
        viewModel.setSimpleLockEnabled(SelfControlLockType.TIME_LOCK_VAULT, false)
        assertTrue(SelfControlLockType.TIME_LOCK_VAULT in viewModel.uiState.value.activeLocks)
        assertTrue(viewModel.uiState.value.timeLockActive)

        assertTrue(viewModel.activateOrExtendTimeLock(7_200_000L))
        nowTrustedMs += 7_200_000L
        viewModel.refresh()
        assertFalse(viewModel.uiState.value.timeLockActive)
        assertFalse(SelfControlLockType.TIME_LOCK_VAULT in viewModel.uiState.value.activeLocks)
    }

    @Test
    fun v3LockedTargetSortingCountsAndLockTypeUsageAggregation() {
        assertTrue(
            store.setRuleFor(
                LockTargetIds.WEB_SITE_RULES,
                TargetLockRule(setOf(SelfControlLockType.QR_CODE))
            )
        )
        assertTrue(
            store.setRuleFor(
                LockTargetIds.PAGE_WEB_FILTER,
                TargetLockRule(setOf(SelfControlLockType.QR_CODE, SelfControlLockType.CHARGER))
            )
        )
        assertTrue(
            store.setRuleFor(
                LockTargetIds.CURFEW_MASTER,
                TargetLockRule(setOf(SelfControlLockType.CHARGER, SelfControlLockType.NFC_TAG))
            )
        )
        assertTrue(
            store.setRuleFor(
                LockTargetIds.PAGE_CURFEW,
                TargetLockRule(setOf(SelfControlLockType.QR_CODE))
            )
        )
        assertTrue(
            store.setRuleFor(
                LockTargetIds.WEB_DNS,
                TargetLockRule(setOf(SelfControlLockType.RANDOM_SECRET_CODE))
            )
        )

        viewModel.refresh()
        val state = viewModel.uiState.value

        // Pages (`page:*`) sorted lexicographically first, followed by options (`opt:*`) sorted lexicographically
        assertEquals(
            listOf(
                LockTargetIds.PAGE_CURFEW,
                LockTargetIds.PAGE_WEB_FILTER,
                LockTargetIds.CURFEW_MASTER,
                LockTargetIds.WEB_DNS,
                LockTargetIds.WEB_SITE_RULES
            ),
            state.lockedTargetIds
        )
        assertEquals(2, state.lockedPagesCount)
        assertEquals(3, state.lockedOptionsCount)
        assertEquals(
            mapOf(
                SelfControlLockType.QR_CODE to 3,
                SelfControlLockType.CHARGER to 2,
                SelfControlLockType.NFC_TAG to 1,
                SelfControlLockType.RANDOM_SECRET_CODE to 1
            ),
            state.lockTypeUsageCounts
        )
    }

    @Test
    fun reactiveLockStoreStateVersionTriggersAutomaticRefresh() {
        val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val reactiveVm = SelfControlLockSettingsViewModel(
                lockStore = store,
                chargerProvider = object : ChargerStatusProvider {
                    override fun isCharging(): Boolean = false
                },
                trustedTimeProvider = { nowTrustedMs },
                isTrustedTimeProvider = { true },
                elapsedRealtimeProvider = { nowElapsedMs },
                observerScope = observerScope
            )
            assertTrue(reactiveVm.uiState.value.lockedTargetIds.isEmpty())
            assertEquals(0, reactiveVm.uiState.value.lockedPagesCount)
            assertEquals(0, reactiveVm.uiState.value.lockedOptionsCount)

            // Mutate store externally WITHOUT calling reactiveVm.refresh()
            assertTrue(
                store.setRuleFor(
                    LockTargetIds.PAGE_WEB_FILTER,
                    TargetLockRule(setOf(SelfControlLockType.QR_CODE))
                )
            )
            assertEquals(listOf(LockTargetIds.PAGE_WEB_FILTER), reactiveVm.uiState.value.lockedTargetIds)
            assertEquals(1, reactiveVm.uiState.value.lockedPagesCount)
            assertEquals(0, reactiveVm.uiState.value.lockedOptionsCount)
            assertEquals(mapOf(SelfControlLockType.QR_CODE to 1), reactiveVm.uiState.value.lockTypeUsageCounts)

            assertTrue(
                store.setRuleFor(
                    LockTargetIds.WEB_DNS,
                    TargetLockRule(setOf(SelfControlLockType.QR_CODE, SelfControlLockType.CHARGER))
                )
            )
            assertEquals(
                listOf(LockTargetIds.PAGE_WEB_FILTER, LockTargetIds.WEB_DNS),
                reactiveVm.uiState.value.lockedTargetIds
            )
            assertEquals(1, reactiveVm.uiState.value.lockedPagesCount)
            assertEquals(1, reactiveVm.uiState.value.lockedOptionsCount)
            assertEquals(
                mapOf(SelfControlLockType.QR_CODE to 2, SelfControlLockType.CHARGER to 1),
                reactiveVm.uiState.value.lockTypeUsageCounts
            )

            // Removing rule reactively updates state as well
            assertTrue(store.removeRuleFor(LockTargetIds.PAGE_WEB_FILTER))
            assertEquals(listOf(LockTargetIds.WEB_DNS), reactiveVm.uiState.value.lockedTargetIds)
            assertEquals(0, reactiveVm.uiState.value.lockedPagesCount)
            assertEquals(1, reactiveVm.uiState.value.lockedOptionsCount)
        } finally {
            observerScope.cancel()
        }
    }

    @Test
    fun regeneratePendingSecretCodeReplacesCodeAndResetsConfirmStep() {
        val initial = viewModel.getOrCreatePendingSecretCode { "OLD12CHARCODE" }
        assertEquals("OLD12CHARCODE", initial)
        viewModel.setPendingSecretConfirmStep(true)
        assertTrue(viewModel.pendingSecretConfirmStep)

        val regenerated = viewModel.regeneratePendingSecretCode { "NEW12CHARCODE" }
        assertEquals("NEW12CHARCODE", regenerated)
        assertEquals("NEW12CHARCODE", viewModel.pendingSecretCode)
        assertFalse(viewModel.pendingSecretConfirmStep)
    }

    @Test
    fun zeroStateDefaultsToKeysTab_andExposesCoreWallProtectionState() {
        viewModel.refresh()
        val initial = viewModel.uiState.value
        assertEquals(1, initial.defaultTabIndex)
        assertFalse(initial.isCoreWallProtected)
        assertFalse(initial.hasAnyEmergencyKey)

        val result = viewModel.applyKeyToCoreWall(SelfControlLockType.QR_CODE)
        assertEquals(14, result.appliedCount)
        val after = viewModel.uiState.value
        assertTrue(after.isCoreWallProtected)
        assertEquals(0, after.defaultTabIndex)
    }

    @Test
    fun availableCoreWallKeys_returnsConfiguredKeysInPriorityOrder() {
        val none = LockSettingsUiState()
        assertTrue(none.availableCoreWallKeys.isEmpty())
        assertNull(none.preferredCoreWallKey)

        val secretOnly = LockSettingsUiState(hasSecretCode = true)
        assertEquals(listOf(SelfControlLockType.RANDOM_SECRET_CODE), secretOnly.availableCoreWallKeys)
        assertEquals(SelfControlLockType.RANDOM_SECRET_CODE, secretOnly.preferredCoreWallKey)

        val allThree = LockSettingsUiState(
            qrSetupState = SelfControlQrManager.QrSetupState.READY,
            hasNfcTag = true,
            hasSecretCode = true
        )
        assertEquals(
            listOf(
                SelfControlLockType.QR_CODE,
                SelfControlLockType.NFC_TAG,
                SelfControlLockType.RANDOM_SECRET_CODE
            ),
            allThree.availableCoreWallKeys
        )
        assertEquals(SelfControlLockType.QR_CODE, allThree.preferredCoreWallKey)
    }

    @Test
    fun applyKeyToCoreWallAsync_skipAlreadyLocked_skipsPreLockedRefreshesAndResetsFlag() = runBlocking {
        val existingRule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
            combinationMode = LockCombinationMode.ANY_ONE
        )
        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, existingRule))
        val savedRule = store.getRuleFor(LockTargetIds.WEB_DNS)
        viewModel.refresh()
        assertFalse(viewModel.uiState.value.isCoreWallProtected)
        assertFalse(viewModel.isApplyingCoreWall.value)

        val result = viewModel.applyKeyToCoreWallAsync(
            lockType = SelfControlLockType.QR_CODE,
            conflictPolicy = CoreWallConflictPolicy.SKIP_ALREADY_LOCKED
        )

        assertNotNull(result)
        assertEquals(13, result?.appliedCount)
        assertEquals(1, result?.skippedAlreadyProtectedCount)
        assertEquals(0, result?.failedCount)
        assertEquals(savedRule, store.getRuleFor(LockTargetIds.WEB_DNS))
        assertTrue(viewModel.uiState.value.isCoreWallProtected)
        assertFalse(viewModel.isApplyingCoreWall.value)
    }
}
