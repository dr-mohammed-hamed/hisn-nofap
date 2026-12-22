package com.drmohammed.antiporn.data.repository

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.core.util.SafeAndroidLog as Log
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry

/**
 * Coordinates user-facing and system notifications for Zero-Trust app freeze
 * and Guardian/Self-Control approval decisions.
 */
internal class ApprovalNotificationCoordinator(
    private val appContext: Context,
    private val appLabelResolver: (String) -> String
) {

    fun postFreezeNotification(
        packageName: String,
        appName: String,
        isHighRisk: Boolean
    ) {
        try {
            val localizedCtx = appContext.withAppLocale()
            val notifTitle = if (isHighRisk) {
                localizedCtx.getString(R.string.notification_high_risk_app_frozen_title)
            } else {
                localizedCtx.getString(R.string.notif_app_pending_review_title)
            }
            val notifMessage = if (isHighRisk) {
                localizedCtx.getString(R.string.notification_high_risk_app_frozen_msg, appName)
            } else {
                localizedCtx.getString(R.string.notif_app_pending_review_msg, appName)
            }
            AppNotificationManager.getInstance(appContext).postEventNotification(
                category = NotificationCategory.APPROVALS,
                title = notifTitle,
                message = notifMessage,
                dedupKey = "zero_trust_freeze_$packageName",
                cooldownMs = 10 * 60 * 1000L,
                actionType = NotificationActionType.OPEN_SELF_APPROVALS,
                actionPayload = packageName,
                postSystemNotification = true,
                importance = 2
            )
        } catch (e: Exception) {
            Log.w(TAG, "Error posting freeze notification for $packageName", e)
        }
    }

    fun cancelFreezeNotification(packageName: String) {
        try {
            AppNotificationManager.getInstance(appContext)
                .cancelSystemNotification("zero_trust_freeze_$packageName".hashCode())
        } catch (e: Exception) {
            Log.w(TAG, "Error cancelling freeze notification for $packageName", e)
        }
    }

    fun postApprovalNotification(
        packageName: String,
        approved: Boolean,
        isCurfewDeferred: Boolean,
        decidedBy: String?
    ) {
        try {
            val localizedCtx = appContext.withAppLocale()
            val appLabel = appLabelResolver(packageName)
            val isSelf = decidedBy?.equals("SELF", ignoreCase = true) == true

            val title: String
            val desc: String
            val actionType: NotificationActionType

            if (approved) {
                title = localizedCtx.getString(R.string.notif_approval_granted_title)
                if (isCurfewDeferred) {
                    desc = if (isSelf) {
                        localizedCtx.getString(R.string.notif_self_qr_approval_deferred_curfew_desc, appLabel)
                    } else {
                        localizedCtx.getString(R.string.notif_approval_deferred_curfew_desc, appLabel)
                    }
                    actionType = NotificationActionType.OPEN_CURFEW
                } else {
                    desc = if (isSelf) {
                        localizedCtx.getString(R.string.notif_self_qr_approval_granted_desc, appLabel)
                    } else {
                        localizedCtx.getString(R.string.notif_approval_granted_desc, appLabel)
                    }
                    actionType = NotificationActionType.LAUNCH_APP
                }
            } else {
                title = localizedCtx.getString(R.string.notif_approval_rejected_title)
                desc = if (isSelf) {
                    localizedCtx.getString(R.string.notif_self_qr_approval_rejected_desc, appLabel)
                } else {
                    localizedCtx.getString(R.string.notif_approval_rejected_desc, appLabel)
                }
                actionType = NotificationActionType.NONE
            }

            val dedupKey = if (approved) "approval_${packageName}_APPROVED" else "approval_${packageName}_REJECTED"
            val notifManager = AppNotificationManager.getInstance(appContext)
            notifManager.cancelSystemNotification("zero_trust_freeze_$packageName".hashCode())
            notifManager.postEventNotification(
                category = NotificationCategory.APPROVALS,
                title = title,
                message = desc,
                dedupKey = dedupKey,
                cooldownMs = 10 * 60 * 1000L,
                actionType = actionType,
                actionPayload = packageName,
                systemNotificationId = packageName.hashCode(),
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                postSystemNotification = true,
                importance = 2
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error posting approval notification for $packageName", e)
        }
    }

    companion object {
        private const val TAG = "AntiPorn_ApprovalNotif"
    }
}
