package com.drmohammed.antiporn.ui.control

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.model.ActiveModesSnapshot

/**
 * Pre-formatted, concise live status subtitles for the Self-Control Hub tiles.
 * Computed off the main thread inside [SelfControlViewModel].
 */
data class SelfControlHubSummaries(
    val webFilterSummary: String = "",
    val appManagerSummary: String = "",
    val screenTimeSummary: String = "",
    val fortressesSummary: String = "",
    val curfewSummary: String = "",
    val waqfaSummary: String = "",
    val pageShieldSummary: String = "",
    val wordShieldSummary: String = "",
    val aiShieldSummary: String = "",
    val otherSettingsSummary: String = ""
)

/**
 * Immutable UI State for SelfControlFragment.
 * Encapsulates the active policy bundle, lock/tamper status, active restriction modes,
 * pre-computed hub summaries, and save state.
 */
data class SelfControlUiState(
    val policy: DevicePolicyBundle = DevicePolicyBundle.defaultPolicy(),
    val initialSnapshot: DevicePolicyBundle? = null,
    val activeModesSnapshot: ActiveModesSnapshot = ActiveModesSnapshot(
        isNightCurfewActive = false,
        isNightCurfewWindowActiveNow = false,
        isNightCurfewOverriddenForWindow = false,
        nightCurfewWindowEndWallMs = 0L,
        activeFortress = null
    ),
    val hubSummaries: SelfControlHubSummaries = SelfControlHubSummaries(),
    val isLocked: Boolean = false,
    val isSaving: Boolean = false,
    val hasUnsavedChanges: Boolean = false,
    val isQrLoading: Boolean = false,
    val isModeUnlockInFlight: Boolean = false,
    val inFlightApprovalPackages: Set<String> = emptySet(),
    val pendingRejectedPackages: Set<String> = emptySet(),
    val pendingApprovalsCount: Int = 0,
    val errorMessage: String? = null
)
