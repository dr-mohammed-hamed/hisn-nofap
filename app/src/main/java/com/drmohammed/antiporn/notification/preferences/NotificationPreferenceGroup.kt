package com.drmohammed.antiporn.notification.preferences

import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry

/**
 * User-controllable notification groups.
 * Security-critical, Guardian/Accountability, and Foreground Service notifications
 * intentionally do NOT belong to any controllable group and are always delivered.
 */
enum class NotificationPreferenceGroup(
    val prefKey: String,
    val defaultEnabled: Boolean = true
) {
    CURFEW("notif_pref_curfew"),
    APP_TIMERS("notif_pref_app_timers"),
    WAQFA("notif_pref_waqfa"),
    QUIET_SHIELDS("notif_pref_quiet_shields"),
    OTA("notif_pref_ota"),
    ANNOUNCEMENTS("notif_pref_announcements"),
    WARD_SELF_CONTROL("notif_pref_ward_self_control");

    companion object {
        /**
         * Pure routing function resolving which controllable group (if any) governs
         * a notification. Returns null for mandatory security/guardian/system alerts.
         */
        fun resolve(
            category: NotificationCategory,
            channelId: String,
            explicitGroup: NotificationPreferenceGroup? = null
        ): NotificationPreferenceGroup? {
            if (channelId == NotificationRegistry.CHANNEL_ID_CRITICAL_ALERTS) return null
            if (explicitGroup != null) return explicitGroup

            return when (category) {
                NotificationCategory.CURFEW -> CURFEW
                NotificationCategory.OTA -> OTA
                NotificationCategory.ANNOUNCEMENTS -> ANNOUNCEMENTS
                NotificationCategory.SHIELDS -> {
                    if (channelId == NotificationRegistry.CHANNEL_ID_INFO_QUIET) QUIET_SHIELDS else null
                }
                NotificationCategory.GUARDIAN -> {
                    if (channelId == NotificationRegistry.CHANNEL_ID_WARD_SELF_CONTROL) WARD_SELF_CONTROL else null
                }
                NotificationCategory.APPROVALS,
                NotificationCategory.SYSTEM,
                NotificationCategory.AI -> null
            }
        }
    }
}
