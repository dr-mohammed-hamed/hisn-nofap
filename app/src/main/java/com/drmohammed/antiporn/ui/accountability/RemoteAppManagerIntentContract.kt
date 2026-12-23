package com.drmohammed.antiporn.ui.accountability

import android.content.Intent

/**
 * Extracted intent contract and draft target authorization helpers for [RemoteAppManagerActivity]
 * to keep the Activity below the project's 1,000-line ceiling.
 */
internal object RemoteAppManagerIntentContract {
    const val EXTRA_WARD_ID = "extra_ward_id"
    const val EXTRA_WARD_NAME = "extra_ward_name"
    const val EXTRA_IS_REMOTE = "extra_is_remote"
    @Deprecated("Use EXTRA_IS_REMOTE")
    const val EXTRA_IS_LOCAL = "extra_is_local"
    const val EXTRA_FOCUS_PACKAGE = "extra_focus_package"
    const val EXTRA_PREFILL_FREEZE_PACKAGE = "extra_prefill_freeze_package"

    fun resolveIsLocalMode(intent: Intent?, defaultLocal: Boolean = false): Boolean {
        if (intent == null) return defaultLocal
        if (intent.hasExtra(EXTRA_IS_REMOTE)) {
            return !intent.getBooleanExtra(EXTRA_IS_REMOTE, !defaultLocal)
        }
        @Suppress("DEPRECATION")
        if (intent.hasExtra(EXTRA_IS_LOCAL)) {
            return intent.getBooleanExtra(EXTRA_IS_LOCAL, defaultLocal)
        }
        return defaultLocal
    }
}
