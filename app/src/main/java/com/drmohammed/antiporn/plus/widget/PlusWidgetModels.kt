package com.drmohammed.antiporn.plus.widget

import com.drmohammed.antiporn.fortress.model.FortressProfile

/**
 * Pure UI state model for the Emergency Fortress home screen widget.
 */
sealed class EmergencyWidgetUiState {
    object LockedFree : EmergencyWidgetUiState()
    data class Ready(val durationMinutes: Int) : EmergencyWidgetUiState()
    data class Active(val remainingMinutes: Int) : EmergencyWidgetUiState()
}

/**
 * Pure UI state model for the Daily Dhikr Counter home screen widget.
 */
sealed class DhikrWidgetUiState {
    object LockedFree : DhikrWidgetUiState()
    data class Active(val todayCount: Int, val phraseIndex: Int) : DhikrWidgetUiState()
}

const val DEFAULT_DHIKR_PHRASE_COUNT = 4

/**
 * Maps entitlement and fortress session snapshots into an [EmergencyWidgetUiState].
 * Rounds positive remaining milliseconds up to at least 1 minute for display clarity.
 */
fun resolveEmergencyWidgetState(
    isPlusActive: Boolean,
    isEmergencyActive: Boolean,
    remainingMs: Long,
    configuredDurationMinutes: Int
): EmergencyWidgetUiState {
    if (!isPlusActive) return EmergencyWidgetUiState.LockedFree
    if (isEmergencyActive && remainingMs > 0L) {
        val remainingMinutes = ((remainingMs + 59_999L) / 60_000L)
            .toInt()
            .coerceAtLeast(1)
        return EmergencyWidgetUiState.Active(remainingMinutes = remainingMinutes)
    }
    val safeDuration = configuredDurationMinutes.coerceIn(
        FortressProfile.MIN_DURATION_MINUTES,
        FortressProfile.MAX_DURATION_MINUTES
    )
    return EmergencyWidgetUiState.Ready(durationMinutes = safeDuration)
}

/**
 * Maps entitlement, today's dhikr count, and raw phrase index into a [DhikrWidgetUiState].
 * Wraps negative or out-of-bounds [rawPhraseIndex] safely into `0 until phraseCount`.
 */
fun resolveDhikrWidgetState(
    isPlusActive: Boolean,
    todayCount: Int,
    rawPhraseIndex: Int,
    phraseCount: Int = DEFAULT_DHIKR_PHRASE_COUNT
): DhikrWidgetUiState {
    if (!isPlusActive) return DhikrWidgetUiState.LockedFree
    val safePhraseCount = phraseCount.coerceAtLeast(1)
    val wrappedIndex = ((rawPhraseIndex % safePhraseCount) + safePhraseCount) % safePhraseCount
    return DhikrWidgetUiState.Active(
        todayCount = todayCount.coerceAtLeast(0),
        phraseIndex = wrappedIndex
    )
}
