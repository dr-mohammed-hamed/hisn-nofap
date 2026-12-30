package com.drmohammed.antiporn.plus.ui

import androidx.annotation.StringRes
import com.drmohammed.antiporn.plus.model.PlusAppearancePrefs
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusFontId
import com.drmohammed.antiporn.plus.model.PlusHeroStyleId
import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import com.drmohammed.antiporn.plus.model.PlusWaqfaStyleId

data class PlusCustomizationUiState(
    val isPlusActive: Boolean = false,
    val trialEligible: Boolean = false,
    val savedPrefs: PlusAppearancePrefs = PlusAppearancePrefs(),
    val previewThemeId: PlusThemeId = PlusThemeId.DEFAULT_EMERALD,
    val previewFontId: PlusFontId = PlusFontId.TAJAWAL,
    val previewBackdropStyleId: PlusBackdropStyleId = PlusBackdropStyleId.SOFT_BLUR,
    val previewHeroCustomPledge: String? = null,
    val selectedIconId: PlusIconId = PlusIconId.DEFAULT,
    val selectedHeroStyleId: PlusHeroStyleId = PlusHeroStyleId.CLASSIC,
    val selectedWaqfaStyleId: PlusWaqfaStyleId = PlusWaqfaStyleId.CLASSIC
) {
    val hasPendingPreviewChanges: Boolean
        get() = previewThemeId != savedPrefs.themeId ||
            previewFontId != savedPrefs.fontId ||
            previewBackdropStyleId != savedPrefs.backdropStyleId
}

sealed interface PlusCustomizationEvent {
    data class RecreateForAppearance(@StringRes val pendingFeedbackRes: Int? = null) : PlusCustomizationEvent
    data object OpenPaywall : PlusCustomizationEvent
    data class ShowFeedback(val messageRes: Int, val isError: Boolean = false) : PlusCustomizationEvent
    data object ResetTogglesFromSaved : PlusCustomizationEvent
}
