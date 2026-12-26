package com.drmohammed.antiporn.plus.data

import android.content.Context
import android.content.SharedPreferences
import com.drmohammed.antiporn.plus.model.PlusAppearancePrefs
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusFontId
import com.drmohammed.antiporn.plus.model.PlusHeroStyleId
import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import com.drmohammed.antiporn.plus.model.PlusWaqfaStyleId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Persists [PlusAppearancePrefs] in `SharedPreferences` and exposes a fast synchronous read
 * backed by a volatile in-memory cache for Activity theme/font application and branding hooks.
 */
class PlusAppearanceStore(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val writeLock = Any()

    private val _prefsFlow = MutableStateFlow(loadFromDisk())
    val prefsFlow: StateFlow<PlusAppearancePrefs> = _prefsFlow.asStateFlow()

    @Volatile
    private var cached: PlusAppearancePrefs = _prefsFlow.value

    fun currentPrefs(): PlusAppearancePrefs = cached

    suspend fun update(transform: (PlusAppearancePrefs) -> PlusAppearancePrefs): Boolean =
        withContext(Dispatchers.IO) {
            synchronized(writeLock) {
                coroutineContext.ensureActive()
                val next = transform(cached)
                val ok = persistToDisk(next)
                if (ok) {
                    cached = next
                    _prefsFlow.value = next
                }
                ok
            }
        }

    suspend fun save(next: PlusAppearancePrefs): Boolean =
        withContext(Dispatchers.IO) {
            synchronized(writeLock) {
                coroutineContext.ensureActive()
                val ok = persistToDisk(next)
                if (ok) {
                    cached = next
                    _prefsFlow.value = next
                }
                ok
            }
        }

    private fun loadFromDisk(): PlusAppearancePrefs = PlusAppearancePrefs(
        themeId = PlusThemeId.fromWire(prefs.getString(KEY_THEME_ID, null)),
        fontId = PlusFontId.fromWire(prefs.getString(KEY_FONT_ID, null)),
        iconId = PlusIconId.fromWire(prefs.getString(KEY_ICON_ID, null)),
        heroStyleId = PlusHeroStyleId.fromWire(prefs.getString(KEY_HERO_STYLE_ID, null)),
        heroCustomPledge = prefs.getString(KEY_HERO_CUSTOM_PLEDGE, null)?.takeIf { it.isNotBlank() },
        showHomeRibbon = prefs.getBoolean(KEY_SHOW_HOME_RIBBON, true),
        showAccountabilityStar = prefs.getBoolean(KEY_SHOW_ACCOUNTABILITY_STAR, true),
        customDoOrgName = prefs.getString(KEY_CUSTOM_DO_ORG_NAME, null)?.takeIf { it.isNotBlank() },
        customDoLockScreenInfo = prefs.getString(KEY_CUSTOM_DO_LOCK_INFO, null)?.takeIf { it.isNotBlank() },
        hideDoLockScreenInfo = prefs.getBoolean(KEY_HIDE_DO_LOCK_INFO, false),
        waqfaStyleId = PlusWaqfaStyleId.fromWire(prefs.getString(KEY_WAQFA_STYLE_ID, null)),
        backdropStyleId = PlusBackdropStyleId.fromWire(prefs.getString(KEY_BACKDROP_STYLE_ID, null))
    )

    private fun persistToDisk(value: PlusAppearancePrefs): Boolean =
        prefs.edit()
            .putString(KEY_THEME_ID, value.themeId.wireName)
            .putString(KEY_FONT_ID, value.fontId.wireName)
            .putString(KEY_ICON_ID, value.iconId.wireName)
            .putString(KEY_HERO_STYLE_ID, value.heroStyleId.wireName)
            .putString(KEY_HERO_CUSTOM_PLEDGE, value.heroCustomPledge)
            .putBoolean(KEY_SHOW_HOME_RIBBON, value.showHomeRibbon)
            .putBoolean(KEY_SHOW_ACCOUNTABILITY_STAR, value.showAccountabilityStar)
            .putString(KEY_CUSTOM_DO_ORG_NAME, value.customDoOrgName)
            .putString(KEY_CUSTOM_DO_LOCK_INFO, value.customDoLockScreenInfo)
            .putBoolean(KEY_HIDE_DO_LOCK_INFO, value.hideDoLockScreenInfo)
            .putString(KEY_WAQFA_STYLE_ID, value.waqfaStyleId.wireName)
            .putString(KEY_BACKDROP_STYLE_ID, value.backdropStyleId.wireName)
            .commit()

    companion object {
        const val PREFS_NAME = "hisn_plus_appearance_prefs"
        private const val KEY_THEME_ID = "theme_id"
        private const val KEY_FONT_ID = "font_id"
        private const val KEY_ICON_ID = "icon_id"
        private const val KEY_HERO_STYLE_ID = "hero_style_id"
        private const val KEY_HERO_CUSTOM_PLEDGE = "hero_custom_pledge"
        private const val KEY_SHOW_HOME_RIBBON = "show_home_ribbon"
        private const val KEY_SHOW_ACCOUNTABILITY_STAR = "show_accountability_star"
        private const val KEY_CUSTOM_DO_ORG_NAME = "custom_do_org_name"
        private const val KEY_CUSTOM_DO_LOCK_INFO = "custom_do_lock_info"
        private const val KEY_HIDE_DO_LOCK_INFO = "hide_do_lock_info"
        private const val KEY_WAQFA_STYLE_ID = "waqfa_style_id"
        private const val KEY_BACKDROP_STYLE_ID = "backdrop_style_id"
    }
}
