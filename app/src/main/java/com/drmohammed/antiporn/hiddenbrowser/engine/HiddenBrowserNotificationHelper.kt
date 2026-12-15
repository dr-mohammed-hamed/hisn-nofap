package com.drmohammed.antiporn.hiddenbrowser.engine

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import timber.log.Timber

/**
 * Local-only notification helper for Hidden Browser Shield temporary app freezes.
 */
object HiddenBrowserNotificationHelper {

    private const val TAG = "AntiPorn_HiddenBrowserNotif"

    fun postFreezeStartedNotification(context: Context, appName: String, durationMinutes: Int) {
        try {
            val appContext = context.applicationContext ?: context
            val title = appContext.getString(R.string.hidden_browser_notif_frozen_title)
            val message = appContext.getString(R.string.hidden_browser_notif_frozen_msg, appName, durationMinutes)
            AppNotificationManager.getInstance(appContext).postEventNotification(
                category = NotificationCategory.SHIELDS,
                title = title,
                message = message,
                dedupKey = "hidden_browser_freeze_${appName}_${System.currentTimeMillis() / 60_000}",
                cooldownMs = 5_000L,
                postSystemNotification = true,
                systemNotificationId = NotificationRegistry.EVENT_HIDDEN_BROWSER_FROZEN_ID,
                channelId = NotificationRegistry.CHANNEL_ID_INFO_QUIET,
                importance = 2
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed posting Hidden Browser Shield freeze notification")
        }
    }

    fun postUnfreezeNotification(context: Context, appName: String) {
        try {
            val appContext = context.applicationContext ?: context
            val title = appContext.getString(R.string.hidden_browser_notif_unfrozen_title)
            val message = appContext.getString(R.string.hidden_browser_notif_unfrozen_msg, appName)
            val notifManager = AppNotificationManager.getInstance(appContext)
            notifManager.cancelSystemNotification(NotificationRegistry.EVENT_HIDDEN_BROWSER_FROZEN_ID)
            notifManager.postEventNotification(
                category = NotificationCategory.SHIELDS,
                title = title,
                message = message,
                dedupKey = "hidden_browser_unfreeze_${appName}_${System.currentTimeMillis() / 60_000}",
                cooldownMs = 5_000L,
                postSystemNotification = false,
                systemNotificationId = NotificationRegistry.EVENT_HIDDEN_BROWSER_UNFROZEN_ID,
                importance = 1
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed posting Hidden Browser Shield unfreeze notification")
        }
    }
}
