package com.drmohammed.antiporn.apptimer.engine

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.freeze.FreezeLeaseNotificationHelper
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.preferences.NotificationPreferenceGroup
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import timber.log.Timber

/**
 * Posts pre-cutoff warnings (5m / 1m), daily limit freeze alerts, and tracking-paused prompts
 * through [AppNotificationManager].
 */
object AppTimerNotificationHelper {

    private const val TAG = "AntiPorn_AppTimerNotif"

    private fun warningNotifId(packageName: String): Int =
        NotificationRegistry.NOTIF_APP_TIMER_WARN_BASE_ID + ((packageName.hashCode() and 0x7FFF) % 90)

    fun postWarningNotification(
        context: Context,
        packageName: String,
        appName: String,
        remainingMinutes: Int,
        dayKey: String
    ) {
        try {
            val appCtx = context.applicationContext ?: context
            val localizedCtx = appCtx.withAppLocale()
            val title = localizedCtx.getString(R.string.app_timer_notif_warn_title, appName)
            val msg = if (remainingMinutes <= 1) {
                localizedCtx.getString(R.string.app_timer_notif_warn_one_min_msg, appName)
            } else {
                localizedCtx.resources.getQuantityString(
                    R.plurals.app_timer_notif_warn_msg,
                    remainingMinutes,
                    remainingMinutes,
                    appName
                )
            }
            AppNotificationManager.getInstance(appCtx).postEventNotification(
                category = NotificationCategory.SHIELDS,
                title = title,
                message = msg,
                dedupKey = "app_timer_warn_${dayKey}_${packageName}_$remainingMinutes",
                cooldownMs = 30_000L,
                actionType = NotificationActionType.OPEN_APP_MANAGER,
                actionPayload = packageName,
                systemNotificationId = warningNotifId(packageName),
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                postSystemNotification = true,
                importance = 2,
                preferenceGroup = NotificationPreferenceGroup.APP_TIMERS
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed posting app timer warning notification for %s", packageName)
        }
    }

    fun postQuotaFrozenNotification(
        context: Context,
        packageName: String,
        appName: String,
        limitMinutes: Int,
        dayKey: String,
        customBlockMessage: String = ""
    ) {
        try {
            val appCtx = context.applicationContext ?: context
            val localizedCtx = appCtx.withAppLocale()
            val notifManager = AppNotificationManager.getInstance(appCtx)
            notifManager.cancelSystemNotification(warningNotifId(packageName))
            val title = localizedCtx.getString(R.string.app_timer_notif_frozen_title)
            val baseMsg = localizedCtx.getString(R.string.app_timer_notif_frozen_msg, appName, limitMinutes)
            val msg = if (customBlockMessage.isNotBlank()) "$baseMsg\n\n${customBlockMessage.trim()}" else baseMsg
            notifManager.postEventNotification(
                category = NotificationCategory.SHIELDS,
                title = title,
                message = msg,
                dedupKey = "app_timer_frozen_${dayKey}_$packageName",
                cooldownMs = 5_000L,
                actionType = NotificationActionType.OPEN_APP_MANAGER,
                actionPayload = packageName,
                systemNotificationId = FreezeLeaseNotificationHelper.appTimerFrozenNotifId(packageName),
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                postSystemNotification = true,
                importance = 3,
                preferenceGroup = NotificationPreferenceGroup.APP_TIMERS
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed posting app timer frozen notification for %s", packageName)
        }
    }

    fun postSessionLimitFrozenNotification(
        context: Context,
        packageName: String,
        appName: String,
        cooldownMinutes: Int,
        dayKey: String,
        customBlockMessage: String = ""
    ) {
        try {
            val appCtx = context.applicationContext ?: context
            val localizedCtx = appCtx.withAppLocale()
            val notifManager = AppNotificationManager.getInstance(appCtx)
            val title = localizedCtx.getString(R.string.app_timer_notif_session_frozen_title)
            val baseMsg = localizedCtx.getString(R.string.app_timer_notif_session_frozen_msg, appName, cooldownMinutes)
            val msg = if (customBlockMessage.isNotBlank()) "$baseMsg\n\n${customBlockMessage.trim()}" else baseMsg
            notifManager.postEventNotification(
                category = NotificationCategory.SHIELDS,
                title = title,
                message = msg,
                dedupKey = "app_session_frozen_${dayKey}_$packageName",
                cooldownMs = 5_000L,
                actionType = NotificationActionType.OPEN_APP_MANAGER,
                actionPayload = packageName,
                systemNotificationId = FreezeLeaseNotificationHelper.appTimerFrozenNotifId(packageName),
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                postSystemNotification = true,
                importance = 3,
                preferenceGroup = NotificationPreferenceGroup.APP_TIMERS
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed posting session cooldown notification for %s", packageName)
        }
    }

    fun postTrackingPausedNotice(context: Context) {
        try {
            val appCtx = context.applicationContext ?: context
            val localizedCtx = appCtx.withAppLocale()
            val title = localizedCtx.getString(R.string.app_timer_notif_paused_title)
            val msg = localizedCtx.getString(R.string.app_timer_notif_paused_msg)
            AppNotificationManager.getInstance(appCtx).postEventNotification(
                category = NotificationCategory.SHIELDS,
                title = title,
                message = msg,
                dedupKey = "app_timer_tracking_paused",
                cooldownMs = 12L * 60 * 60 * 1000L,
                actionType = NotificationActionType.OPEN_APP_MANAGER,
                systemNotificationId = NotificationRegistry.EVENT_APP_TIMER_PAUSED_ID,
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                postSystemNotification = true,
                importance = 2
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed posting app timer tracking paused notification")
        }
    }
}
