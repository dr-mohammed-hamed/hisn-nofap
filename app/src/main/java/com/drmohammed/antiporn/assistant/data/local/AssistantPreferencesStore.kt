package com.drmohammed.antiporn.assistant.data.local

import android.content.Context
import android.content.SharedPreferences
import com.drmohammed.antiporn.assistant.domain.AssistantResponsePreferences
import com.drmohammed.antiporn.assistant.domain.AssistantTone
import com.drmohammed.antiporn.assistant.domain.AssistantVerbosity

/**
 * Persists user-selected AI response preferences.
 * Call from background dispatchers to avoid SharedPreferences disk I/O on the main thread.
 */
class AssistantPreferencesStore(context: Context) {

    private val appContext: Context = context.applicationContext

    companion object {
        private const val PREFS_NAME = "hisn_assistant_prefs"
        private const val KEY_VERBOSITY = "response_verbosity"
        private const val KEY_TONE = "response_tone"
    }

    private val prefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun getPreferences(): AssistantResponsePreferences {
        val verbosity = AssistantVerbosity.fromWireName(prefs.getString(KEY_VERBOSITY, null))
        val tone = AssistantTone.fromWireName(prefs.getString(KEY_TONE, null))
        return AssistantResponsePreferences(verbosity = verbosity, tone = tone)
    }

    fun savePreferences(preferences: AssistantResponsePreferences) {
        prefs.edit()
            .putString(KEY_VERBOSITY, preferences.verbosity.wireName)
            .putString(KEY_TONE, preferences.tone.wireName)
            .apply()
    }
}
