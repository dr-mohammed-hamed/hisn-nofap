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
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationFactory
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import timber.log.Timber

enum class NotificationBlockReason {
    POST_PERMISSION_DENIED,
    APP_NOTIFICATIONS_DISABLED,
    CHANNEL_BLOCKED,
    CHANNEL_GROUP_BLOCKED,
    HEADS_UP_DOWNGRADED,
    DND_ACTIVE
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
    val readiness: NotificationReadiness,
    val isMobileDataAlwaysOn: Boolean = false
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
        var interruptionFilter = NotificationManager.INTERRUPTION_FILTER_ALL

        try {
            val manager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (manager != null) {
                interruptionFilter = manager.currentInterruptionFilter
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val channel = manager.getNotificationChannel(AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
                    channelImportance = channel?.importance
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val groupId = channel?.group
                        isChannelGroupBlocked = if (groupId != null) {
                            manager.getNotificationChannelGroup(groupId)?.isBlocked == true
                        } else {
                            false
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed inspecting notification channel/DND health")
        }

        val readiness = evaluate(
            sdkInt = Build.VERSION.SDK_INT,
            isPostGranted = isPostGranted,
            areNotificationsEnabled = areNotificationsEnabled,
            channelImportance = channelImportance,
            isChannelGroupBlocked = isChannelGroupBlocked,
            interruptionFilter = interruptionFilter
        )

        return NotificationDiagnosticSnapshot(
            areNotificationsEnabled = areNotificationsEnabled,
            isPostNotificationsGranted = isPostGranted,
            channelImportance = channelImportance,
            isChannelGroupBlocked = isChannelGroupBlocked,
            readiness = readiness,
            isMobileDataAlwaysOn = isMobileDataAlwaysOnEnabled(appCtx)
        )
    }

    fun isMobileDataAlwaysOnEnabled(context: Context): Boolean = try {
        Settings.Global.getInt(context.contentResolver, "mobile_data_always_on", 0) == 1
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "Failed reading mobile_data_always_on setting")
        false
    }

    @VisibleForTesting
    internal fun evaluate(
        sdkInt: Int,
        isPostGranted: Boolean,
        areNotificationsEnabled: Boolean,
        channelImportance: Int?,
        isChannelGroupBlocked: Boolean,
        interruptionFilter: Int = NotificationManager.INTERRUPTION_FILTER_ALL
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
        if (sdkInt >= Build.VERSION_CODES.M &&
            interruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            interruptionFilter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        ) {
            return NotificationReadiness.Blocked(NotificationBlockReason.DND_ACTIVE)
        }
        return NotificationReadiness.Ready
    }

    fun sendTestHeadsUpNotification(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return try {
            AdbPairingNotificationFactory.createNotificationChannels(appCtx)
            val manager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return false
            manager.notify(
                NotificationRegistry.EVENT_PAIRING_TEST_HEADS_UP_ID,
                AdbPairingNotificationFactory.buildTestHeadsUpNotification(appCtx)
            )
            true
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed sending test heads-up notification")
            false
        }
    }

    fun buildFixSettingsIntent(context: Context, reason: NotificationBlockReason): Intent {
        val pm = context.packageManager
        val intent = if (reason == NotificationBlockReason.DND_ACTIVE) {
            val zenIntent = Intent("android.settings.ZEN_MODE_SETTINGS")
            val policyIntent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            when {
                pm != null && zenIntent.resolveActivity(pm) != null -> zenIntent
                pm != null && policyIntent.resolveActivity(pm) != null -> policyIntent
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
                else -> Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null)
                )
            }
        } else {
            val useChannelSettings = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && (
                reason == NotificationBlockReason.CHANNEL_BLOCKED ||
                    reason == NotificationBlockReason.HEADS_UP_DOWNGRADED
                )

            if (useChannelSettings) {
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
        }

        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return intent
    }
}
