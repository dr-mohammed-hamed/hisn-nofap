package com.drmohammed.antiporn.core.theme

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/**
 * Persists and applies the user-selected [AppThemeMode] via [AppCompatDelegate].
 */
object AppThemeManager {
    private const val PREFS_NAME = "hisn_theme_prefs"
    private const val KEY_THEME_MODE = "app_theme_mode"

    fun getSelectedTheme(context: Context): AppThemeMode {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return AppThemeMode.fromStorageKey(prefs.getString(KEY_THEME_MODE, null))
    }

    fun applySavedTheme(context: Context) {
        val mode = getSelectedTheme(context)
        applyNightMode(mode)
    }

    fun setTheme(context: Context, mode: AppThemeMode) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_THEME_MODE, mode.storageKey).apply()
        applyNightMode(mode)
    }

    private fun applyNightMode(mode: AppThemeMode) {
        if (AppCompatDelegate.getDefaultNightMode() != mode.nightMode) {
            AppCompatDelegate.setDefaultNightMode(mode.nightMode)
        }
    }
}
