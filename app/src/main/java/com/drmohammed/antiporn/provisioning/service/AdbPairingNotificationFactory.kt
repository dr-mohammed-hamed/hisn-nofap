package com.drmohammed.antiporn.provisioning.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.manager.NotificationPrivacyHelper
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.provisioning.engine.ProvisioningAckStore
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity
import com.drmohammed.antiporn.provisioning.ui.SilentActivationUpgradeActivity

/**
 * Builds notification channels and notifications for [AdbPairingNotificationService].
 */
internal object AdbPairingNotificationFactory {

    private val VIBRATION_PATTERN = longArrayOf(0, 250, 100, 250)

    fun createNotificationChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val guideChannel = NotificationChannel(
            AdbPairingNotificationService.CHANNEL_ID_GUIDE,
            context.getString(R.string.provisioning_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.provisioning_channel_desc)
        }

        val headsUpChannel = NotificationChannel(
            AdbPairingNotificationService.CHANNEL_ID_HEADS_UP,
            context.getString(R.string.provisioning_prompt_title),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.provisioning_channel_desc)
            enableVibration(true)
            vibrationPattern = VIBRATION_PATTERN
        }

        val criticalChannel = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_CRITICAL_ALERTS,
            context.getString(R.string.critical_alerts_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.critical_alerts_channel_desc)
            setShowBadge(true)
            enableVibration(true)
        }

        manager.createNotificationChannel(guideChannel)
        manager.createNotificationChannel(headsUpChannel)
        manager.createNotificationChannel(criticalChannel)
    }

    fun buildGuideNotification(
        context: Context,
        isWirelessAdbOn: Boolean,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
    ): Notification {
        val message = if (isWirelessAdbOn) {
            context.getString(R.string.provisioning_guide_notif_toggle_done)
        } else {
            context.getString(R.string.provisioning_guide_notif_waiting_toggle)
        }
        val titleRes = if (flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE) {
            R.string.silent_upgrade_guide_notif_title
        } else {
            R.string.provisioning_guide_notif_title
        }

        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_GUIDE)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(context.getString(titleRes))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_GUIDE)
    }

    fun buildInProgressNotification(
        context: Context,
        discoveryAttempt: Int? = null,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
    ): Notification {
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        val titleRes = if (isSilentUpgrade) R.string.silent_upgrade_in_progress_title else R.string.provisioning_in_progress_title
        val desc = if (discoveryAttempt != null && discoveryAttempt in 1..2) {
            context.getString(R.string.provisioning_connect_discovery_attempt, discoveryAttempt)
        } else {
            context.getString(if (isSilentUpgrade) R.string.silent_upgrade_in_progress_desc else R.string.provisioning_in_progress_desc)
        }
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(context.getString(titleRes))
            .setContentText(desc)
            .setOngoing(true)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    fun buildBusyNotification(
        context: Context,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false
    ): Notification {
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        val targetActivity = if (isSilentUpgrade) {
            SilentActivationUpgradeActivity::class.java
        } else {
            ProvisioningWizardActivity::class.java
        }
        val targetIntent = Intent(context, targetActivity).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (isSilentUpgrade) {
                putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, allowDirectEnable)
            }
        }
        val requestCode = if (isSilentUpgrade) {
            NotificationRegistry.REQUEST_CODE_BUSY_SILENT_UPGRADE
        } else {
            NotificationRegistry.REQUEST_CODE_BUSY_DEVICE_OWNER
        }
        val contentPending = PendingIntent.getActivity(
            context,
            requestCode,
            targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val desc = context.getString(R.string.provisioning_prompt_busy_desc)
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(
                context.getString(
                    if (isSilentUpgrade) R.string.silent_upgrade_in_progress_title
                    else R.string.provisioning_prompt_busy_title
                )
            )
            .setContentText(desc)
            .setStyle(NotificationCompat.BigTextStyle().bigText(desc))
            .setContentIntent(contentPending)
            .setOnlyAlertOnce(true)
            .setOngoing(false)
            .setAutoCancel(true)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    fun buildSuccessNotification(
        context: Context,
        mainIntent: Intent,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
    ): Notification {
        val successPending = PendingIntent.getActivity(
            context,
            NotificationRegistry.REQUEST_CODE_PROVISIONING_SUCCESS,
            mainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        val titleRes = if (isSilentUpgrade) R.string.silent_upgrade_success_title else R.string.provisioning_success_title
        val descRes = if (isSilentUpgrade) R.string.silent_upgrade_success_desc else R.string.provisioning_success_desc
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(context.getString(titleRes))
            .setContentText(context.getString(descRes))
            .setContentIntent(successPending)
            .setAutoCancel(true)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    fun buildPartialSuccessNotification(
        context: Context,
        targetIntent: Intent,
        message: String
    ): Notification {
        val pending = PendingIntent.getActivity(
            context,
            NotificationRegistry.REQUEST_CODE_PARTIAL_SUCCESS,
            targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val desc = message.ifBlank { context.getString(R.string.provisioning_partial_success_title) }
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(context.getString(R.string.provisioning_partial_success_title))
            .setContentText(desc)
            .setStyle(NotificationCompat.BigTextStyle().bigText(desc))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setOngoing(false)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    fun buildBlockingUsersNotification(context: Context, wizardIntent: Intent): Notification {
        val wizardPending = PendingIntent.getActivity(
            context,
            NotificationRegistry.REQUEST_CODE_BLOCKING_USERS,
            wizardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val blockingTitle = context.getString(R.string.provisioning_blocking_users_notif_title)
        val blockingDesc = context.getString(R.string.provisioning_blocking_users_notif_desc)
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(blockingTitle)
            .setContentText(blockingDesc)
            .setStyle(NotificationCompat.BigTextStyle().bigText(blockingDesc))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVibrate(VIBRATION_PATTERN)
            .setContentIntent(wizardPending)
            .setAutoCancel(true)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    fun buildOemPermissionNotification(
        context: Context,
        wizardIntent: Intent,
        message: String
    ): Notification {
        val wizardPending = PendingIntent.getActivity(
            context,
            NotificationRegistry.REQUEST_CODE_OEM_PERMISSION,
            wizardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(context.getString(R.string.provisioning_oem_notif_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVibrate(VIBRATION_PATTERN)
            .setContentIntent(wizardPending)
            .setAutoCancel(true)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    fun buildAccountsBlockingNotification(
        context: Context,
        wizardIntent: Intent,
        accountLabels: List<String>
    ): Notification {
        val wizardPending = PendingIntent.getActivity(
            context,
            NotificationRegistry.REQUEST_CODE_ACCOUNTS_BLOCKING,
            wizardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val summary = accountLabels
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ")
            ?: context.getString(R.string.provisioning_accounts_fallback_label)
        val desc = context.getString(R.string.provisioning_accounts_notif_desc, summary)
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(context.getString(R.string.provisioning_accounts_notif_title))
            .setContentText(desc)
            .setStyle(NotificationCompat.BigTextStyle().bigText(desc))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVibrate(VIBRATION_PATTERN)
            .setContentIntent(wizardPending)
            .setAutoCancel(true)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    fun buildFreezeRecoveryNotification(
        context: Context,
        affectedCount: Int,
        wizardIntent: Intent
    ): Notification {
        val wizardPending = PendingIntent.getActivity(
            context,
            NotificationRegistry.REQUEST_CODE_FREEZE_RECOVERY,
            wizardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val recoveryDesc = context.getString(R.string.provisioning_recovery_notif_desc, affectedCount)
        return NotificationCompat.Builder(context, NotificationRegistry.CHANNEL_ID_CRITICAL_ALERTS)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(context.getString(R.string.provisioning_recovery_notif_title))
            .setContentText(recoveryDesc)
            .setStyle(NotificationCompat.BigTextStyle().bigText(recoveryDesc))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(wizardPending)
            .setAutoCancel(true)
            .buildPrivate(context, NotificationRegistry.CHANNEL_ID_CRITICAL_ALERTS)
    }

    fun buildFailureNotification(
        context: Context,
        errorMessage: String,
        targetIntent: Intent? = null,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false
    ): Notification {
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        val wizardIntent = targetIntent ?: if (isSilentUpgrade) {
            Intent(context, SilentActivationUpgradeActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, allowDirectEnable)
            }
        } else {
            Intent(context, ProvisioningWizardActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        }
        val wizardPending = PendingIntent.getActivity(
            context,
            NotificationRegistry.REQUEST_CODE_PROVISIONING_FAILURE,
            wizardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val titleRes = if (isSilentUpgrade) R.string.silent_upgrade_failed_title else R.string.provisioning_failed_title
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(context.getString(titleRes))
            .setContentText(errorMessage)
            .setStyle(NotificationCompat.BigTextStyle().bigText(errorMessage))
            .setContentIntent(wizardPending)
            .setAutoCancel(true)
            .setOngoing(false)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    fun buildDevOptionsReviewNotification(
        context: Context,
        targetIntent: Intent
    ): Notification {
        val pending = PendingIntent.getActivity(
            context,
            NotificationRegistry.REQUEST_CODE_DEV_OPTIONS_REVIEW,
            targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val desc = context.getString(R.string.silent_upgrade_dev_opts_notif_desc)
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(context.getString(R.string.silent_upgrade_dev_opts_notif_title))
            .setContentText(desc)
            .setStyle(NotificationCompat.BigTextStyle().bigText(desc))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setOngoing(false)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    fun buildStaleReplyReopenNotification(
        context: Context,
        flowMode: WirelessAdbFlowMode,
        allowDirectEnable: Boolean = false
    ): Notification {
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        val targetActivity = if (isSilentUpgrade) {
            SilentActivationUpgradeActivity::class.java
        } else {
            ProvisioningWizardActivity::class.java
        }
        val reopenIntent = Intent(context, targetActivity).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (isSilentUpgrade) {
                putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, allowDirectEnable)
            }
        }
        val requestCode = if (isSilentUpgrade) {
            NotificationRegistry.REQUEST_CODE_REOPEN_SILENT_UPGRADE
        } else {
            NotificationRegistry.REQUEST_CODE_REOPEN_DEVICE_OWNER
        }
        val pending = PendingIntent.getActivity(
            context,
            requestCode,
            reopenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val titleRes = if (isSilentUpgrade) R.string.silent_upgrade_prompt_title else R.string.provisioning_prompt_title
        val desc = context.getString(R.string.silent_upgrade_prompt_stale_reopen_desc)
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(context.getString(titleRes))
            .setContentText(desc)
            .setStyle(NotificationCompat.BigTextStyle().bigText(desc))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(pending)
            .setOngoing(false)
            .setAutoCancel(true)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    fun buildPairingPromptNotification(
        context: Context,
        capturedPairingPort: Int,
        capturedConnectPort: Int,
        alertOnce: Boolean = false,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false,
        canSubmitFromNotif: Boolean? = null,
        errorHint: String? = null,
        attemptToken: String = ""
    ): Notification {
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        val titleRes = if (isSilentUpgrade) R.string.silent_upgrade_prompt_title else R.string.provisioning_prompt_title

        // N10: Never display "port 0" or attach a broken RemoteInput when no live pairing port exists.
        if (capturedPairingPort !in 1..65535) {
            val targetActivity = if (isSilentUpgrade) {
                SilentActivationUpgradeActivity::class.java
            } else {
                ProvisioningWizardActivity::class.java
            }
            val reopenIntent = Intent(context, targetActivity).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (isSilentUpgrade) {
                    putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, allowDirectEnable)
                }
            }
            val reopenPending = PendingIntent.getActivity(
                context,
                if (isSilentUpgrade) NotificationRegistry.REQUEST_CODE_REOPEN_SILENT_UPGRADE else NotificationRegistry.REQUEST_CODE_REOPEN_DEVICE_OWNER,
                reopenIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val missingDesc = context.getString(R.string.provisioning_prompt_missing_port_desc)
            return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
                .setSmallIcon(R.drawable.ic_shield_device_owner)
                .setContentTitle(context.getString(titleRes))
                .setContentText(missingDesc)
                .setStyle(NotificationCompat.BigTextStyle().bigText(missingDesc))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setOnlyAlertOnce(alertOnce)
                .setColor(ContextCompat.getColor(context, R.color.md_theme_light_primary))
                .setContentIntent(reopenPending)
                .setOngoing(false)
                .setAutoCancel(true)
                .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
        }

        val allowNotificationSubmit = canSubmitFromNotif ?: (
            isSilentUpgrade ||
                !OemProvisioningHelper.requiresPreActivationDangerAck(context) ||
                ProvisioningAckStore.hasValidAck(context)
            )

        if (!allowNotificationSubmit) {
            val ackWizardIntent = Intent(context, ProvisioningWizardActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(ProvisioningWizardActivity.EXTRA_REQUIRE_DANGER_ACK, true)
            }
            val ackPendingIntent = PendingIntent.getActivity(
                context,
                NotificationRegistry.REQUEST_CODE_ACK_WIZARD,
                ackWizardIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val promptDesc = context.getString(R.string.provisioning_prompt_ack_required_desc)
            return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
                .setSmallIcon(R.drawable.ic_shield_device_owner)
                .setContentTitle(context.getString(R.string.provisioning_prompt_ack_required_title))
                .setContentText(promptDesc)
                .setStyle(NotificationCompat.BigTextStyle().bigText(promptDesc))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setVibrate(VIBRATION_PATTERN)
                .setOnlyAlertOnce(alertOnce)
                .setColor(ContextCompat.getColor(context, R.color.md_theme_light_primary))
                .setContentIntent(ackPendingIntent)
                .setOngoing(true)
                .setAutoCancel(false)
                .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
        }

        val remoteInput = RemoteInput.Builder(PairingCodeReceiver.EXTRA_PAIRING_CODE)
            .setLabel(context.getString(R.string.provisioning_input_label))
            .setAllowFreeFormInput(true)
            .build()

        // W02: Explicit component + distinct action & requestCode per mode; NEVER FLAG_CANCEL_CURRENT on benign updates.
        val replyAction = AdbPairingNotificationService.submitActionForMode(flowMode)
        val replyRequestCode = AdbPairingNotificationService.replyRequestCodeForMode(flowMode)
        val replyIntent = Intent(context, AdbPairingNotificationService::class.java).apply {
            action = replyAction
            putExtra(AdbPairingNotificationService.EXTRA_PAIRING_PORT, capturedPairingPort)
            putExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, capturedConnectPort)
            putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, flowMode.name)
            putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, allowDirectEnable)
            if (attemptToken.isNotBlank()) {
                putExtra(WirelessAdbFlowMode.EXTRA_ATTEMPT_TOKEN, attemptToken)
            }
        }

        val replyPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                context,
                replyRequestCode,
                replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
        } else {
            PendingIntent.getService(
                context,
                replyRequestCode,
                replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
        }

        val submitAction = NotificationCompat.Action.Builder(
            R.drawable.ic_shield_device_owner,
            context.getString(R.string.provisioning_action_submit),
            replyPendingIntent
        )
            .addRemoteInput(remoteInput)
            .setShowsUserInterface(false)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setAllowGeneratedReplies(false)
            .build()

        val baseDesc = context.getString(R.string.provisioning_prompt_desc, capturedPairingPort)
        val promptDesc = if (!errorHint.isNullOrBlank()) "$errorHint\n$baseDesc" else baseDesc
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_shield_device_owner)
            .setContentTitle(context.getString(titleRes))
            .setContentText(promptDesc)
            .setStyle(NotificationCompat.BigTextStyle().bigText(promptDesc))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVibrate(VIBRATION_PATTERN)
            .setOnlyAlertOnce(alertOnce)
            .setColor(ContextCompat.getColor(context, R.color.md_theme_light_primary))
            .addAction(submitAction)
            .setOngoing(true)
            .setAutoCancel(false)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    private fun NotificationCompat.Builder.buildPrivate(
        context: Context,
        channelId: String,
        iconRes: Int = R.drawable.ic_shield_device_owner
    ): Notification {
        runCatching {
            NotificationPrivacyHelper.applyLockScreenPrivacy(context, this, channelId, iconRes)
        }
        return build()
    }
}
