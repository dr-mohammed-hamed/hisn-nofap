package com.drmohammed.antiporn.ui.onboarding

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit

/**
 * Tracks completion of the 60-second post-Device-Owner onboarding flow.
 * Injected via Koin; never adds a static singleton.
 */
class PostDoOnboardingStore(
    context: Context? = null
) {
    private val appContext: Context? = context?.applicationContext ?: context

    @VisibleForTesting
    internal var prefsOverride: SharedPreferences? = null

    private val prefs: SharedPreferences
        get() = prefsOverride
            ?: checkNotNull(appContext).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isCompleted(): Boolean =
        prefs.getBoolean(KEY_COMPLETED_V1, false)

    fun markCompleted() {
        prefs.edit { putBoolean(KEY_COMPLETED_V1, true) }
    }

    companion object {
        const val PREFS_NAME = "hisn_post_do_onboarding_prefs"
        const val KEY_COMPLETED_V1 = "has_completed_post_do_onboarding_v1"
    }
}
