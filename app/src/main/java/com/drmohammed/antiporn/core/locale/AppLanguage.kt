package com.drmohammed.antiporn.core.locale

import android.content.Context
import com.drmohammed.antiporn.R

/**
 * Single source of truth for supported in-app languages.
 * To add a new language later:
 * 1. Add res/values-<tag>/strings.xml
 * 2. Add <locale android:name="<tag>" /> in res/xml/locales_config.xml
 * 3. Add "<tag>" to resourceConfigurations in app/build.gradle.kts
 * 4. Add a new enum entry here (UI updates automatically).
 */
enum class AppLanguage(
    val languageTag: String,
    val nativeDisplayName: String?
) {
    SYSTEM(languageTag = "", nativeDisplayName = null),
    ARABIC(languageTag = "ar", nativeDisplayName = "العربية"),
    ENGLISH(languageTag = "en", nativeDisplayName = "English");

    fun getDisplayLabel(context: Context): String {
        return nativeDisplayName ?: context.getString(R.string.settings_language_system)
    }

    companion object {
        fun fromTag(tag: String?): AppLanguage {
            val normalized = tag?.trim()?.lowercase()
                ?.substringBefore('-')
                ?.substringBefore('_')
                .orEmpty()
            if (normalized.isEmpty()) return SYSTEM
            return entries.firstOrNull { it.languageTag.equals(normalized, ignoreCase = true) }
                ?: SYSTEM
        }
    }
}
