package com.drmohammed.antiporn.core.locale

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import timber.log.Timber

/**
 * Standard Android Per-App Language controller backed by AppCompatDelegate.
 * Handles both Activity locale switching (API 24+) and background Context localization (API 24–32).
 */
object AppLocaleManager {

    private const val PREFS_NAME = "app_locale_mirror"
    private const val KEY_LANGUAGE_TAG = "selected_language_tag"

    fun getSelectedLanguage(context: Context? = null): AppLanguage {
        val locales = AppCompatDelegate.getApplicationLocales()
        if (!locales.isEmpty) {
            val primaryTag = locales.get(0)?.toLanguageTag()
            return AppLanguage.fromTag(primaryTag)
        }
        if (context != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val fallbackTag = getPersistedTagFallback(context)
            if (fallbackTag.isNotBlank()) {
                return AppLanguage.fromTag(fallbackTag)
            }
        }
        return AppLanguage.SYSTEM
    }

    fun applyLanguage(context: Context, language: AppLanguage) {
        val targetLocales = if (language == AppLanguage.SYSTEM) {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(language.languageTag)
        }

        if (AppCompatDelegate.getApplicationLocales().toLanguageTags() == targetLocales.toLanguageTags()) {
            return
        }

        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE_TAG, language.languageTag)
            .apply()

        AppCompatDelegate.setApplicationLocales(targetLocales)

        // Refresh NotificationChannel names to reflect the newly selected language.
        AppNotificationManager.getInstance(context.applicationContext).createNotificationChannels()

        // Re-sync FCM language topic to match the newly applied language.
        com.drmohammed.antiporn.cloud.fcm.FcmTopicSubscriptionManager.syncTopicsAsync(
            context.applicationContext,
            force = true
        )
    }

    internal fun getPersistedTagFallback(context: Context): String {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE_TAG, "")
            .orEmpty()
    }
}

/**
 * Returns a Context localized to the user's selected in-app language.
 * Uses [AppCompatDelegate.getApplicationLocales] when populated, falling back to the
 * persisted mirror on API 24–32 cold background starts before an Activity attaches.
 */
fun Context.withAppLocale(): Context {
    val appLocales = AppCompatDelegate.getApplicationLocales()
    val tags = if (!appLocales.isEmpty) {
        appLocales.toLanguageTags()
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching {
            getSystemService(android.app.LocaleManager::class.java)
                ?.applicationLocales
                ?.toLanguageTags()
                .orEmpty()
        }.onFailure {
            Timber.w(it, "Failed reading LocaleManager applicationLocales")
        }.getOrDefault("")
    } else {
        AppLocaleManager.getPersistedTagFallback(this)
    }
    if (tags.isBlank()) return this

    val config = Configuration(resources.configuration)
    config.setLocales(LocaleList.forLanguageTags(tags))
    return createConfigurationContext(config)
}
