package com.drmohammed.antiporn.ota.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker.formatVersionLtr
import com.drmohammed.antiporn.ota.model.OtaVersionInfo
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.manager.NotificationPrivacyHelper
import com.drmohammed.antiporn.notification.preferences.NotificationPreferenceGroup
import com.drmohammed.antiporn.notification.preferences.NotificationPreferencesStore
import com.drmohammed.antiporn.notification.registry.NotificationRegistry

/**
 * Manages subtle, low-importance system notifications for OTA auto-update workflows.
 * Adheres to silent installation requirements with discreet status indicators.
 */
object OtaNotificationManager {

    private const val TAG = "AntiPorn_OtaNotif"
    const val CHANNEL_ID = NotificationRegistry.CHANNEL_ID_OTA
    const val NOTIFICATION_ID = NotificationRegistry.OTA_PROGRESS_ID

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val localizedCtx = context.withAppLocale()
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val channelName = localizedCtx.getString(R.string.ota_notification_channel_name)
            val channel = NotificationChannel(
                CHANNEL_ID,
                channelName,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = localizedCtx.getString(R.string.ota_notification_channel_desc)
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun canPostNotification(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    /**
     * Displays or updates a subtle progress notification while the update is downloading.
     */
    fun showProgressNotification(context: Context, percent: Int, info: OtaVersionInfo) {
        if (!canPostNotification(context)) {
            Log.d(TAG, "POST_NOTIFICATIONS permission not granted, skipping progress notification")
            return
        }

        try {
            ensureChannel(context)
            val localizedCtx = context.withAppLocale()
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return

            val progressText = if (percent >= 0) {
                localizedCtx.getString(R.string.ota_downloading, percent)
            } else {
                localizedCtx.getString(R.string.ota_notification_downloading_indeterminate)
            }

            val isIndeterminate = percent < 0
            val currentProgress = percent.coerceIn(0, 100)

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_system_update)
                .setContentTitle(localizedCtx.getString(R.string.ota_notification_title, formatVersionLtr(info.versionName)))
                .setContentText(progressText)
                .setProgress(100, currentProgress, isIndeterminate)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)

            NotificationPrivacyHelper.applyLockScreenPrivacy(
                localizedCtx,
                builder,
                CHANNEL_ID,
                R.drawable.ic_system_update,
                alreadyLocalized = true
            )
            notificationManager.notify(NOTIFICATION_ID, builder.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException while posting progress notification: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Error posting progress notification", e)
        }
    }

    /**
     * Displays a discreet notification indicating package installation is in progress.
     */
    fun showInstallingNotification(context: Context, info: OtaVersionInfo) {
        if (!canPostNotification(context)) {
            Log.d(TAG, "POST_NOTIFICATIONS permission not granted, skipping installing notification")
            return
        }

        try {
            ensureChannel(context)
            val localizedCtx = context.withAppLocale()
            val safeVersion = formatVersionLtr(info.versionName)
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_system_update)
                .setContentTitle(localizedCtx.getString(R.string.ota_notification_title, safeVersion))
                .setContentText(localizedCtx.getString(R.string.ota_notification_installing, safeVersion))
                .setProgress(0, 0, true)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)

            NotificationPrivacyHelper.applyLockScreenPrivacy(
                localizedCtx,
                builder,
                CHANNEL_ID,
                R.drawable.ic_system_update,
                alreadyLocalized = true
            )
            notificationManager.notify(NOTIFICATION_ID, builder.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException while posting installing notification: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Error posting installing notification", e)
        }
    }

    /**
     * Displays a notification confirming successful update completion.
     */
    fun showSuccessNotification(context: Context, versionName: String) {
        if (!NotificationPreferencesStore.isEnabled(context, NotificationPreferenceGroup.OTA)) {
            Log.d(TAG, "OTA notifications muted by user preference, skipping success notification")
            return
        }
        if (!canPostNotification(context)) {
            Log.d(TAG, "POST_NOTIFICATIONS permission not granted, skipping success notification")
            return
        }

        try {
            ensureChannel(context)
            val localizedCtx = context.withAppLocale()
            val safeVersion = formatVersionLtr(versionName)
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_system_update)
                .setContentTitle(localizedCtx.getString(R.string.card_ota_title))
                .setContentText(localizedCtx.getString(R.string.ota_notification_success, safeVersion))
                .setOngoing(false)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)

            NotificationPrivacyHelper.applyLockScreenPrivacy(
                localizedCtx,
                builder,
                CHANNEL_ID,
                R.drawable.ic_system_update,
                alreadyLocalized = true
            )
            notificationManager.notify(NOTIFICATION_ID, builder.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException while posting success notification: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Error posting success notification", e)
        }
    }

    fun showActionRequiredNotification(
        context: Context,
        actionIntent: Intent,
        requestCode: Int,
        versionName: String?,
        isFallbackAfterFailure: Boolean
    ) {
        if (!canPostNotification(context)) {
            Log.d(TAG, "POST_NOTIFICATIONS permission not granted, skipping OTA action notification")
            return
        }
        try {
            val localizedCtx = context.withAppLocale()
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            AppNotificationManager.getInstance(context)
            val pendingIntent = PendingIntent.getActivity(context, requestCode, actionIntent, flags)
            val versionLabel = versionName?.takeIf { it.isNotBlank() }?.let { formatVersionLtr(it) }
            val title = if (isFallbackAfterFailure) {
                localizedCtx.getString(R.string.ota_notification_manual_fallback_title)
            } else {
                localizedCtx.getString(R.string.ota_notification_confirm_title)
            }
            val rawBody = if (isFallbackAfterFailure) {
                localizedCtx.getString(R.string.ota_notification_manual_fallback_body, versionLabel ?: "")
            } else {
                localizedCtx.getString(R.string.ota_notification_confirm_body, versionLabel ?: "")
            }
            val body = if (versionLabel == null) rawBody.replace(" .", ".") else rawBody
            val builder = NotificationCompat.Builder(context, NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS)
                .setSmallIcon(R.drawable.ic_system_update)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
            NotificationPrivacyHelper.applyLockScreenPrivacy(
                localizedCtx,
                builder,
                NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                R.drawable.ic_system_update,
                alreadyLocalized = true
            )
            notificationManager.notify(NotificationRegistry.EVENT_OTA_ACTION_REQUIRED_ID, builder.build())
        } catch (e: Exception) {
            Log.e(TAG, "Error posting OTA action-required notification", e)
        }
    }

    fun cancelActionRequiredNotification(context: Context) {
        try {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            notificationManager?.cancel(NotificationRegistry.EVENT_OTA_ACTION_REQUIRED_ID)
        } catch (e: Exception) {
            Log.w(TAG, "Error cancelling OTA action notification: ${e.message}")
        }
    }

    /**
     * Cancels any active OTA update notification.
     */
    fun cancelNotification(context: Context) {
        try {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            notificationManager?.cancel(NOTIFICATION_ID)
        } catch (e: Exception) {
            Log.w(TAG, "Error cancelling OTA notification: ${e.message}")
        }
    }
}
