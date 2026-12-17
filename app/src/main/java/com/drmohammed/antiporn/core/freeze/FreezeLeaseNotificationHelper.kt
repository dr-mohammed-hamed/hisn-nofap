package com.drmohammed.antiporn.core.freeze

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.preferences.NotificationPreferenceGroup
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.pageshield.engine.PageShieldNotificationHelper
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.waqfa.engine.WaqfaNotificationHelper
import com.drmohammed.antiporn.wordshield.engine.WordShieldNotificationHelper
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserNotificationHelper
import timber.log.Timber

/**
 * Coordinates user notifications and BlackBox telemetry when freeze leases are released
 * across all shield owners ([FreezeLeaseStore]).
 */
internal object FreezeLeaseNotificationHelper {

    private const val TAG = "AntiPorn_FreezeNotif"

    fun appTimerFrozenNotifId(packageName: String): Int =
        NotificationRegistry.EVENT_APP_TIMER_FROZEN_BASE_ID + ((packageName.hashCode() and 0x7FFF) % 90)

    fun appTimerUnfrozenNotifId(packageName: String): Int =
        NotificationRegistry.EVENT_APP_TIMER_UNFROZEN_BASE_ID + ((packageName.hashCode() and 0x7FFF) % 90)

    fun appScheduleFrozenNotifId(packageName: String): Int =
        NotificationRegistry.EVENT_APP_SCHEDULE_FROZEN_BASE_ID + ((packageName.hashCode() and 0x7FFF) % 90)

    fun appScheduleUnfrozenNotifId(packageName: String): Int =
        NotificationRegistry.EVENT_APP_SCHEDULE_UNFROZEN_BASE_ID + ((packageName.hashCode() and 0x7FFF) % 90)

    fun postDefaultUnfrozenNotification(
        appContext: Context,
        released: FreezeLeaseStore.FreezeLease
    ) {
        when (released.ownerShieldId) {
            FreezeLeaseStore.SHIELD_WAQFA ->
                WaqfaNotificationHelper.postCooldownEndedNotification(
                    appContext,
                    released.appName,
                    packageName = released.packageName
                )
            FreezeLeaseStore.SHIELD_PAGE_SHIELD ->
                PageShieldNotificationHelper.postUnfreezeNotification(appContext, released.appName)
            FreezeLeaseStore.SHIELD_WORD_SHIELD ->
                WordShieldNotificationHelper.postUnfreezeNotification(appContext, released.appName)
            FreezeLeaseStore.SHIELD_HIDDEN_BROWSER ->
                HiddenBrowserNotificationHelper.postUnfreezeNotification(appContext, released.appName)
            FreezeLeaseStore.SHIELD_APP_TIMER,
            FreezeLeaseStore.SHIELD_SESSION_LIMIT ->
                postAppTimerUnfrozenNotification(appContext, released)
            FreezeLeaseStore.SHIELD_APP_SCHEDULE ->
                postAppScheduleUnfrozenNotification(appContext, released)
        }
    }

    private fun postAppTimerUnfrozenNotification(
        appContext: Context,
        released: FreezeLeaseStore.FreezeLease
    ) {
        try {
            val notifManager = AppNotificationManager.getInstance(appContext)
            notifManager.cancelSystemNotification(appTimerFrozenNotifId(released.packageName))
            val title = appContext.getString(R.string.app_timer_notif_unfrozen_title)
            val msg = appContext.getString(R.string.app_timer_notif_unfrozen_msg, released.appName)
            notifManager.postEventNotification(
                category = NotificationCategory.SHIELDS,
                title = title,
                message = msg,
                dedupKey = "app_timer_unfrozen_${released.packageName}_${released.freezeEndEpochMs}",
                cooldownMs = 5_000L,
                actionType = NotificationActionType.LAUNCH_APP,
                actionPayload = released.packageName,
                systemNotificationId = appTimerUnfrozenNotifId(released.packageName),
                channelId = NotificationRegistry.CHANNEL_ID_INFO_QUIET,
                postSystemNotification = false,
                importance = 1,
                preferenceGroup = NotificationPreferenceGroup.APP_TIMERS
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed posting app timer unfreeze notice for %s", released.packageName)
        }
    }

    private fun postAppScheduleUnfrozenNotification(
        appContext: Context,
        released: FreezeLeaseStore.FreezeLease
    ) {
        try {
            val notifManager = AppNotificationManager.getInstance(appContext)
            notifManager.cancelSystemNotification(appScheduleFrozenNotifId(released.packageName))
            val title = appContext.getString(R.string.app_schedule_notif_unfrozen_title)
            val msg = appContext.getString(R.string.app_schedule_notif_unfrozen_msg, released.appName)
            notifManager.postEventNotification(
                category = NotificationCategory.SHIELDS,
                title = title,
                message = msg,
                dedupKey = "app_schedule_unfrozen_${released.packageName}_${released.freezeEndEpochMs}",
                cooldownMs = 5_000L,
                actionType = NotificationActionType.LAUNCH_APP,
                actionPayload = released.packageName,
                systemNotificationId = appScheduleUnfrozenNotifId(released.packageName),
                channelId = NotificationRegistry.CHANNEL_ID_INFO_QUIET,
                postSystemNotification = false,
                importance = 1,
                preferenceGroup = NotificationPreferenceGroup.APP_TIMERS
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed posting app schedule unfreeze notice for %s", released.packageName)
        }
    }

    fun recordReleaseTelemetry(
        appContext: Context,
        lease: FreezeLeaseStore.FreezeLease,
        unsuspended: Boolean
    ) {
        val action = if (unsuspended) "APP_UNFROZEN" else "UNFREEZE_SKIPPED_DUE_TO_OTHER_SHIELD"
        val details = "pkg=${lease.packageName}, app=${lease.appName}"
        when (lease.ownerShieldId) {
            FreezeLeaseStore.SHIELD_PAGE_SHIELD ->
                BlackBoxRecorder.recordPageShield(appContext, action = action, isSuccess = true, details = details)
            FreezeLeaseStore.SHIELD_WORD_SHIELD ->
                BlackBoxRecorder.recordWordShield(appContext, action = action, isSuccess = true, details = details)
            FreezeLeaseStore.SHIELD_HIDDEN_BROWSER ->
                BlackBoxRecorder.recordHiddenBrowser(appContext, action = action, isSuccess = true, details = details)
            FreezeLeaseStore.SHIELD_APP_TIMER ->
                BlackBoxRecorder.record(
                    context = appContext,
                    tag = "APP_TIMER",
                    actionName = action,
                    isSuccess = true,
                    metadata = details
                )
            FreezeLeaseStore.SHIELD_SESSION_LIMIT ->
                BlackBoxRecorder.record(
                    context = appContext,
                    tag = "APP_SESSION_LIMIT",
                    actionName = action,
                    isSuccess = true,
                    metadata = details
                )
            FreezeLeaseStore.SHIELD_APP_SCHEDULE ->
                BlackBoxRecorder.record(
                    context = appContext,
                    tag = "APP_SCHEDULE",
                    actionName = action,
                    isSuccess = true,
                    metadata = details
                )
        }
    }
}
