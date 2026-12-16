package com.drmohammed.antiporn.ui.control.gate.ui

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.engine.ChargerStatusProvider
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.EmergencyDelayBounds
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
