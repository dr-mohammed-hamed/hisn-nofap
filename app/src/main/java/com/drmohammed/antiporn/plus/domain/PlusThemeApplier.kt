package com.drmohammed.antiporn.plus.domain

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.annotation.StyleRes
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.model.PlusFontId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import org.koin.core.context.GlobalContext
import timber.log.Timber
import java.util.Collections
import java.util.WeakHashMap

/**
 * Resolves and applies Hisn Plus theme & offline Arabic font overlays across Activities.
 * Free users gracefully resolve to default theme and font unless an explicit live preview
 * override is requested inside the customization studio.
 */
class PlusThemeApplier(
    private val appearanceStore: PlusAppearanceStore,
    private val entitlementManager: PlusEntitlementManager
) {
    private val appliedActivities = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    fun resolveEffectiveTheme(overrideTheme: PlusThemeId? = null): PlusThemeId =
        resolveTheme(
            isPlusActive = entitlementManager.isPlusActiveNow(),
            savedTheme = appearanceStore.currentPrefs().themeId,
            overrideTheme = overrideTheme
        )

    fun resolveEffectiveFont(overrideFont: PlusFontId? = null): PlusFontId =
        resolveFont(
            isPlusActive = entitlementManager.isPlusActiveNow(),
            savedFont = appearanceStore.currentPrefs().fontId,
            overrideFont = overrideFont
        )

    fun applyOverlays(
        activity: Activity,
        overrideTheme: PlusThemeId? = null,
        overrideFont: PlusFontId? = null
    ) {
        if (shouldSkipAllOverlays(activity.javaClass.name)) return
        if (overrideTheme == null && overrideFont == null) {
            val alreadyApplied = synchronized(appliedActivities) {
                !appliedActivities.add(activity)
            }
            if (alreadyApplied) return
        }
        val themeId = resolveEffectiveTheme(overrideTheme)
        val fontId = resolveEffectiveFont(overrideFont)

        val applyThemeOverlay = shouldApplyThemeOverlay(isTranslucentActivity(activity))
        val themeOverlay = if (applyThemeOverlay) themeOverlayRes(themeId) else null
        val fontOverlay = fontOverlayRes(fontId)

        runCatching {
            if (themeOverlay != null) {
                activity.theme.applyStyle(themeOverlay, true)
            }
            activity.theme.applyStyle(fontOverlay, true)
        }.onFailure { throwable ->
            Timber.tag(TAG).w(throwable, "Failed applying Plus theme/font overlays on %s", activity.javaClass.simpleName)
        }
    }

    fun createLifecycleCallbacks(): Application.ActivityLifecycleCallbacks =
        object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                applyOverlays(activity)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                // Fallback for API 24-28 where onActivityPreCreated is not invoked.
                applyOverlays(activity)
            }

            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                synchronized(appliedActivities) {
                    appliedActivities.remove(activity)
                }
            }
        }

    private fun isTranslucentActivity(activity: Activity): Boolean = runCatching {
        val attrs = activity.theme.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsTranslucent))
        try {
            attrs.getBoolean(0, false)
        } finally {
            attrs.recycle()
        }
    }.getOrDefault(false)

    companion object {
        private const val TAG = "Hisn_PlusTheme"

        fun shouldSkipAllOverlays(className: String): Boolean =
            className.contains("CrashRecoveryActivity") ||
                className.contains("Splash") ||
                className.contains("SafeBankingLauncherActivity") ||
                className.contains("TelegramLinkRouterActivity") ||
                className.contains("GalaxyStoreLauncherActivity")

        fun shouldApplyThemeOverlay(isTranslucent: Boolean): Boolean = !isTranslucent

        fun resolveTheme(
            isPlusActive: Boolean,
            savedTheme: PlusThemeId,
            overrideTheme: PlusThemeId? = null
        ): PlusThemeId {
            if (overrideTheme != null) return overrideTheme
            return if (isPlusActive) savedTheme else PlusThemeId.DEFAULT_EMERALD
        }

        fun resolveFont(
            isPlusActive: Boolean,
            savedFont: PlusFontId,
            overrideFont: PlusFontId? = null
        ): PlusFontId {
            if (overrideFont != null) return overrideFont
            return if (isPlusActive) savedFont else PlusFontId.TAJAWAL
        }

        @StyleRes
        fun themeOverlayRes(themeId: PlusThemeId): Int? = when (themeId) {
            PlusThemeId.DEFAULT_EMERALD -> null
            PlusThemeId.MIDNIGHT_AMOLED -> R.style.ThemeOverlay_Hisn_Palette_MidnightAmoled
            PlusThemeId.DEEP_SAPPHIRE -> R.style.ThemeOverlay_Hisn_Palette_DeepSapphire
            PlusThemeId.WARM_PARCHMENT -> R.style.ThemeOverlay_Hisn_Palette_WarmParchment
            PlusThemeId.MINIMAL_SLATE -> R.style.ThemeOverlay_Hisn_Palette_MinimalSlate
        }

        @StyleRes
        fun fontOverlayRes(fontId: PlusFontId): Int = when (fontId) {
            PlusFontId.TAJAWAL -> R.style.ThemeOverlay_Hisn_Font_Tajawal
            PlusFontId.CAIRO -> R.style.ThemeOverlay_Hisn_Font_Cairo
            PlusFontId.IBM_PLEX_ARABIC -> R.style.ThemeOverlay_Hisn_Font_IbmPlex
            PlusFontId.AMIRI -> R.style.ThemeOverlay_Hisn_Font_Amiri
        }

        fun applyAfterSplash(activity: Activity) {
            GlobalContext.getOrNull()
                ?.getOrNull<PlusThemeApplier>()
                ?.applyOverlays(activity)
        }
    }
}
