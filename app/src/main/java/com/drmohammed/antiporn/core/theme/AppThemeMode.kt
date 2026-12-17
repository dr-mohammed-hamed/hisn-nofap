package com.drmohammed.antiporn.core.theme

import android.content.Context
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import com.drmohammed.antiporn.R

/**
 * Supported application theme modes persisted in local SharedPreferences.
 */
enum class AppThemeMode(
    val storageKey: String,
    val nightMode: Int,
    @StringRes val labelRes: Int
) {
    SYSTEM("system", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, R.string.settings_theme_system),
    LIGHT("light", AppCompatDelegate.MODE_NIGHT_NO, R.string.settings_theme_light),
    DARK("dark", AppCompatDelegate.MODE_NIGHT_YES, R.string.settings_theme_dark);

    fun getDisplayLabel(context: Context): String = context.getString(labelRes)

    companion object {
        fun fromStorageKey(key: String?): AppThemeMode {
            return entries.firstOrNull { it.storageKey.equals(key, ignoreCase = true) } ?: SYSTEM
        }
    }
}
