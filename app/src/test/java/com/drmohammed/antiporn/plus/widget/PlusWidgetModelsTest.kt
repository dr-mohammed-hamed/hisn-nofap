package com.drmohammed.antiporn.plus.widget

import com.drmohammed.antiporn.fortress.model.FortressProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlusWidgetModelsTest {

    @Test
    fun emergencyState_freeUser_isLocked() {
        val state = resolveEmergencyWidgetState(
            isPlusActive = false,
            isEmergencyActive = false,
            remainingMs = 0L,
            configuredDurationMinutes = 30
        )
        assertTrue(state is EmergencyWidgetUiState.LockedFree)
    }

    @Test
    fun emergencyState_freeUserEvenWhenActive_isLocked() {
        val state = resolveEmergencyWidgetState(
            isPlusActive = false,
            isEmergencyActive = true,
            remainingMs = 10 * 60_000L,
            configuredDurationMinutes = 30
        )
        assertTrue(state is EmergencyWidgetUiState.LockedFree)
    }

    @Test
    fun emergencyState_plusReady_clampsConfiguredDuration() {
        val ready = resolveEmergencyWidgetState(
            isPlusActive = true,
            isEmergencyActive = false,
            remainingMs = 0L,
            configuredDurationMinutes = 45
        )
        assertEquals(EmergencyWidgetUiState.Ready(45), ready)

        val clampedLow = resolveEmergencyWidgetState(
            isPlusActive = true,
            isEmergencyActive = false,
            remainingMs = 0L,
            configuredDurationMinutes = 0
        )
        assertEquals(EmergencyWidgetUiState.Ready(FortressProfile.MIN_DURATION_MINUTES), clampedLow)

        val clampedHigh = resolveEmergencyWidgetState(
            isPlusActive = true,
            isEmergencyActive = false,
            remainingMs = 0L,
            configuredDurationMinutes = 9999
        )
        assertEquals(EmergencyWidgetUiState.Ready(FortressProfile.MAX_DURATION_MINUTES), clampedHigh)
    }

    @Test
    fun emergencyState_plusActive_roundsUpToAtLeastOneMinute() {
        val oneSecondLeft = resolveEmergencyWidgetState(
            isPlusActive = true,
            isEmergencyActive = true,
            remainingMs = 1_000L,
            configuredDurationMinutes = 30
        )
        assertEquals(EmergencyWidgetUiState.Active(1), oneSecondLeft)

        val twoAndHalfMins = resolveEmergencyWidgetState(
            isPlusActive = true,
            isEmergencyActive = true,
            remainingMs = 150_000L,
            configuredDurationMinutes = 30
        )
        assertEquals(EmergencyWidgetUiState.Active(3), twoAndHalfMins)

        val exactFiveMins = resolveEmergencyWidgetState(
            isPlusActive = true,
            isEmergencyActive = true,
            remainingMs = 300_000L,
            configuredDurationMinutes = 30
        )
        assertEquals(EmergencyWidgetUiState.Active(5), exactFiveMins)
    }

    @Test
    fun dhikrState_freeUser_isLocked() {
        val state = resolveDhikrWidgetState(
            isPlusActive = false,
            todayCount = 42,
            rawPhraseIndex = 2
        )
        assertTrue(state is DhikrWidgetUiState.LockedFree)
    }

    @Test
    fun dhikrState_plusActive_clampsCountAndWrapsPhraseIndex() {
        val normal = resolveDhikrWidgetState(
            isPlusActive = true,
            todayCount = 17,
            rawPhraseIndex = 3
        )
        assertEquals(DhikrWidgetUiState.Active(todayCount = 17, phraseIndex = 3), normal)

        val wrappedOverflow = resolveDhikrWidgetState(
            isPlusActive = true,
            todayCount = -5,
            rawPhraseIndex = 5,
            phraseCount = 4
        )
        assertEquals(DhikrWidgetUiState.Active(todayCount = 0, phraseIndex = 1), wrappedOverflow)

        val wrappedNegative = resolveDhikrWidgetState(
            isPlusActive = true,
            todayCount = 8,
            rawPhraseIndex = -1,
            phraseCount = 4
        )
        assertEquals(DhikrWidgetUiState.Active(todayCount = 8, phraseIndex = 3), wrappedNegative)
    }
}
