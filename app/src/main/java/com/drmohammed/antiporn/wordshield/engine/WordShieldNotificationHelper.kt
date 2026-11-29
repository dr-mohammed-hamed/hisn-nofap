package com.drmohammed.antiporn.wordshield.engine

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import timber.log.Timber

/**
 * Local-only notification helper for Word Shield temporary app freezes.
 * Never mentions blocked words or typed text and never sends guardian alerts.
 */
object WordShieldNotificationHelper {

    private const val TAG = "AntiPorn_WordShieldNotif"

    fun postFreezeStartedNotification(context: Context, appName: String, durationMinutes: Int) {
        try {
            val appContext = context.applicationContext ?: context
            val title = appContext.getString(R.string.word_shield_notif_frozen_title)
            val message = appContext.getString(R.string.word_shield_notif_frozen_msg, appName, durationMinutes)
            AppNotificationManager.getInstance(appContext).postEventNotification(
                category = NotificationCategory.SHIELDS,
                title = title,
                message = message,
                dedupKey = "word_shield_freeze_${appName}_${System.currentTimeMillis() / 60_000}",
                cooldownMs = 5_000L,
                postSystemNotification = true,
                systemNotificationId = NotificationRegistry.EVENT_WORD_SHIELD_FROZEN_ID,
                channelId = NotificationRegistry.CHANNEL_ID_INFO_QUIET,
                importance = 2
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed posting Word Shield freeze notification")
        }
    }

    fun postUnfreezeNotification(context: Context, appName: String) {
        try {
            val appContext = context.applicationContext ?: context
            val title = appContext.getString(R.string.word_shield_notif_unfrozen_title)
            val message = appContext.getString(R.string.word_shield_notif_unfrozen_msg, appName)
            val notifManager = AppNotificationManager.getInstance(appContext)
            notifManager.cancelSystemNotification(NotificationRegistry.EVENT_WORD_SHIELD_FROZEN_ID)
            notifManager.postEventNotification(
                category = NotificationCategory.SHIELDS,
                title = title,
                message = message,
                dedupKey = "word_shield_unfreeze_${appName}_${System.currentTimeMillis() / 60_000}",
                cooldownMs = 5_000L,
                postSystemNotification = false,
                systemNotificationId = NotificationRegistry.EVENT_WORD_SHIELD_UNFROZEN_ID,
                importance = 1
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed posting Word Shield unfreeze notification")
        }
    }
}
