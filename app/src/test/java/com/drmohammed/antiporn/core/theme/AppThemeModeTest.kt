package com.drmohammed.antiporn.core.theme

import androidx.appcompat.app.AppCompatDelegate
import org.junit.Assert.assertEquals
import org.junit.Test

class AppThemeModeTest {

    @Test
    fun fromStorageKey_returnsSystemForNullBlankOrUnknown() {
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStorageKey(null))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStorageKey(""))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStorageKey("   "))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStorageKey("unknown_mode"))
    }

    @Test
    fun fromStorageKey_parsesLightDarkAndSystemCaseInsensitively() {
        assertEquals(AppThemeMode.LIGHT, AppThemeMode.fromStorageKey("light"))
        assertEquals(AppThemeMode.LIGHT, AppThemeMode.fromStorageKey("LIGHT"))
        assertEquals(AppThemeMode.DARK, AppThemeMode.fromStorageKey("dark"))
        assertEquals(AppThemeMode.DARK, AppThemeMode.fromStorageKey("Dark"))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStorageKey("system"))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStorageKey("SYSTEM"))
    }

    @Test
    fun nightModeMappings_matchAppCompatDelegateConstants() {
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppThemeMode.SYSTEM.nightMode)
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppThemeMode.LIGHT.nightMode)
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppThemeMode.DARK.nightMode)
    }
}
