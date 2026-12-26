package com.drmohammed.antiporn.plus.domain

import androidx.annotation.StyleRes
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.plus.model.PlusAppearancePrefs
import com.drmohammed.antiporn.plus.model.PlusHeroStyleId
import com.drmohammed.antiporn.plus.model.PlusWaqfaStyleId

/**
 * Resolved Home screen visual presentation for the current Plus entitlement and saved prefs.
 */
data class PlusHomePresentation(
    val showRibbon: Boolean = false,
    val heroStyle: PlusHeroStyleId = PlusHeroStyleId.CLASSIC,
    val customPledge: String? = null
)

/**
 * Pure domain helpers resolving Hisn Plus Home screen branding and Waqfa calm visual themes.
 * Strictly visual-only (no audio or media logic).
 */
object PlusHomeAndWaqfaResolver {

    const val MAX_CUSTOM_PLEDGE_CHARS = 120

    fun resolveHomePresentation(
        isPlusActive: Boolean,
        prefs: PlusAppearancePrefs
    ): PlusHomePresentation {
        if (!isPlusActive) {
            return PlusHomePresentation(
                showRibbon = false,
                heroStyle = PlusHeroStyleId.CLASSIC,
                customPledge = null
            )
        }
        val cleanPledge = prefs.heroCustomPledge
            ?.trim()
            ?.take(MAX_CUSTOM_PLEDGE_CHARS)
            ?.takeIf { it.isNotEmpty() }
        return PlusHomePresentation(
            showRibbon = prefs.showHomeRibbon,
            heroStyle = prefs.heroStyleId,
            customPledge = cleanPledge
        )
    }

    @StyleRes
    fun resolveWaqfaThemeOverlayRes(
        isPlusActive: Boolean,
        prefs: PlusAppearancePrefs,
        previewOverride: PlusWaqfaStyleId? = null
    ): Int? {
        val effectiveStyle = when {
            previewOverride != null -> previewOverride
            isPlusActive -> prefs.waqfaStyleId
            else -> PlusWaqfaStyleId.CLASSIC
        }
        return waqfaOverlayResForStyle(effectiveStyle)
    }

    @StyleRes
    fun waqfaOverlayResForStyle(styleId: PlusWaqfaStyleId): Int? = when (styleId) {
        PlusWaqfaStyleId.CLASSIC -> null
        PlusWaqfaStyleId.DAWN_CALM -> R.style.ThemeOverlay_Hisn_Waqfa_DawnCalm
        PlusWaqfaStyleId.NIGHT_SERENITY -> R.style.ThemeOverlay_Hisn_Waqfa_NightSerenity
        PlusWaqfaStyleId.WARM_PAPER -> R.style.ThemeOverlay_Hisn_Waqfa_WarmPaper
        PlusWaqfaStyleId.PURE_MINIMAL -> R.style.ThemeOverlay_Hisn_Waqfa_PureMinimal
    }
}
