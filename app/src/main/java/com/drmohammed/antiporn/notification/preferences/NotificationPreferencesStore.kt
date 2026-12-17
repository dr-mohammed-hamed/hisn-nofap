package com.drmohammed.antiporn.notification.preferences

import android.content.Context
import android.content.SharedPreferences

/**
 * Scoped SharedPreferences store for per-group notification toggles.
 * All groups default to enabled (true).
 */
class NotificationPreferencesStore(context: Context) {

    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(group: NotificationPreferenceGroup): Boolean {
        return prefs.getBoolean(group.prefKey, group.defaultEnabled)
    }

    fun setEnabled(group: NotificationPreferenceGroup, enabled: Boolean) {
        prefs.edit().putBoolean(group.prefKey, enabled).apply()
    }

    fun snapshot(): Map<NotificationPreferenceGroup, Boolean> {
        return NotificationPreferenceGroup.entries.associateWith { isEnabled(it) }
    }

    companion object {
        private const val PREFS_NAME = "hisn_notification_prefs"

        fun isEnabled(context: Context, group: NotificationPreferenceGroup): Boolean {
            return context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(group.prefKey, group.defaultEnabled)
        }
    }
}
