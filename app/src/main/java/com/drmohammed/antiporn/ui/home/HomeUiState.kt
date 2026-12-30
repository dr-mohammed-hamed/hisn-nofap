package com.drmohammed.antiporn.ui.home

import com.drmohammed.antiporn.fortress.model.ActiveFortressSession
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.plus.domain.HomePlusPromptState
import com.drmohammed.antiporn.plus.domain.PlusHomePresentation
import com.drmohammed.antiporn.ui.ProtectionUiState

data class HomeDhikrSummaryUiState(
    val todayCount: Int = 0,
    val totalCount: Int = 0,
    val isVisible: Boolean = false
)

/**
 * Immutable UI State for HomeFragment dashboard.
 * Encapsulates hero shield state, Fortresses config/active session timers, and enforcement progress.
 */
data class HomeUiState(
    val protectionState: ProtectionUiState = ProtectionUiState.Loading(),
    val fortressesConfig: FortressesConfig = FortressesConfig.default(),
    val activeFortress: ActiveFortressSession? = null,
    val napRemainingMs: Long = 0L,
    val isNapActive: Boolean = false,
    val isCurfewActive: Boolean = false,
    val isCurfewWindowNow: Boolean = false,
    val curfewRemainingMs: Long = 0L,
    val isApplying: Boolean = false,
    val hasUsageAccess: Boolean = true,
    val dhikrSummary: HomeDhikrSummaryUiState = HomeDhikrSummaryUiState(),
    val plusHomePresentation: PlusHomePresentation = PlusHomePresentation(),
    val homePlusPromptState: HomePlusPromptState = HomePlusPromptState.HIDDEN,
    val isPlusTrialEligible: Boolean = false
)
