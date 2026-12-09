package com.drmohammed.antiporn.provisioning.engine

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationFactory
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import timber.log.Timber

enum class NotificationBlockReason {
    POST_PERMISSION_DENIED,
    APP_NOTIFICATIONS_DISABLED,
    CHANNEL_BLOCKED,
    CHANNEL_GROUP_BLOCKED,
    HEADS_UP_DOWNGRADED
}

sealed interface NotificationReadiness {
    data object Ready : NotificationReadiness
    data class Blocked(val reason: NotificationBlockReason) : NotificationReadiness
}

data class NotificationDiagnosticSnapshot(
    val areNotificationsEnabled: Boolean,
    val isPostNotificationsGranted: Boolean,
    val channelImportance: Int?,
    val isChannelGroupBlocked: Boolean,
    val readiness: NotificationReadiness
) {
    fun readinessTag(): String = when (val current = readiness) {
        NotificationReadiness.Ready -> "READY"
        is NotificationReadiness.Blocked -> current.reason.name
    }
}

/**
 * Inspects Android notification permission, app-level toggle, channel importance, and channel
 * group state for [AdbPairingNotificationService.CHANNEL_ID_HEADS_UP].
 */
object ProvisioningNotificationHealthChecker {

    private const val TAG = "AntiPorn_NotifHealth"

    fun inspect(context: Context): NotificationDiagnosticSnapshot {
        val appCtx = context.applicationContext ?: context
        try {
            AdbPairingNotificationFactory.createNotificationChannels(appCtx)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed ensuring notification channels exist before health check")
        }

        val isPostGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                ContextCompat.checkSelfPermission(
                    appCtx,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed checking POST_NOTIFICATIONS permission")
                false
            }
        } else {
            true
        }

        val areNotificationsEnabled = try {
            NotificationManagerCompat.from(appCtx).areNotificationsEnabled()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking NotificationManagerCompat.areNotificationsEnabled")
            false
        }

        var channelImportance: Int? = null
        var isChannelGroupBlocked = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val manager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                val channel = manager?.getNotificationChannel(AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
                channelImportance = channel?.importance
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val groupId = channel?.group
                    isChannelGroupBlocked = if (groupId != null) {
                        manager.getNotificationChannelGroup(groupId)?.isBlocked == true
                    } else {
                        false
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed inspecting notification channel health")
            }
        }

        val readiness = evaluate(
            sdkInt = Build.VERSION.SDK_INT,
            isPostGranted = isPostGranted,
            areNotificationsEnabled = areNotificationsEnabled,
            channelImportance = channelImportance,
            isChannelGroupBlocked = isChannelGroupBlocked
        )

        return NotificationDiagnosticSnapshot(
            areNotificationsEnabled = areNotificationsEnabled,
            isPostNotificationsGranted = isPostGranted,
            channelImportance = channelImportance,
            isChannelGroupBlocked = isChannelGroupBlocked,
            readiness = readiness
        )
    }

    @VisibleForTesting
    internal fun evaluate(
        sdkInt: Int,
        isPostGranted: Boolean,
        areNotificationsEnabled: Boolean,
        channelImportance: Int?,
        isChannelGroupBlocked: Boolean
    ): NotificationReadiness {
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU && !isPostGranted) {
            return NotificationReadiness.Blocked(NotificationBlockReason.POST_PERMISSION_DENIED)
        }
        if (!areNotificationsEnabled) {
            return NotificationReadiness.Blocked(NotificationBlockReason.APP_NOTIFICATIONS_DISABLED)
        }
        if (sdkInt >= Build.VERSION_CODES.O) {
            if (channelImportance == null || channelImportance == NotificationManager.IMPORTANCE_NONE) {
                return NotificationReadiness.Blocked(NotificationBlockReason.CHANNEL_BLOCKED)
            }
            if (isChannelGroupBlocked) {
                return NotificationReadiness.Blocked(NotificationBlockReason.CHANNEL_GROUP_BLOCKED)
            }
            if (channelImportance < NotificationManager.IMPORTANCE_HIGH) {
                return NotificationReadiness.Blocked(NotificationBlockReason.HEADS_UP_DOWNGRADED)
            }
        }
        return NotificationReadiness.Ready
    }

    fun buildFixSettingsIntent(context: Context, reason: NotificationBlockReason): Intent {
        val useChannelSettings = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && (
            reason == NotificationBlockReason.CHANNEL_BLOCKED ||
                reason == NotificationBlockReason.HEADS_UP_DOWNGRADED
            )

        val intent = if (useChannelSettings) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                putExtra(Settings.EXTRA_CHANNEL_ID, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        } else {
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            )
        }

        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return intent
    }
}
