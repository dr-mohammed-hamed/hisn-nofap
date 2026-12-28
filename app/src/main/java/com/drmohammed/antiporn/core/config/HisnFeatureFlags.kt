package com.drmohammed.antiporn.core.config

/**
 * Compile-time developer feature flags for intentionally staged or hidden UI surfaces.
 * Keeping backend models, codecs, and tests intact allows one-line re-enablement in future releases.
 */
object HisnFeatureFlags {
    /**
     * Controls visibility and launch access for the Shared App Groups UI ([AppGroupsActivity])
     * across RemoteAppManagerActivity and ScreenTimeAnalyticsActivity.
     */
    const val ENABLE_APP_GROUPS_UI: Boolean = false
}
