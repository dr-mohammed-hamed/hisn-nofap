package com.drmohammed.antiporn.provisioning.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.manager.NotificationPrivacyHelper
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.coach.data.CoachReplyTextFormatter
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.provisioning.engine.ProvisioningAckStore
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity
import com.drmohammed.antiporn.provisioning.ui.SilentActivationUpgradeActivity
import timber.log.Timber

/**
 * Builds notification channels and notifications for [AdbPairingNotificationService].
 */
internal object AdbPairingNotificationFactory {

    private val VIBRATION_PATTERN = longArrayOf(0, 250, 100, 250)
    const val LEGACY_CHANNEL_ID_HEADS_UP_V2 = "provisioning_pairing_heads_up_v2"
    const val GROUP_PAIRING_SILENT = "hisn_pairing_silent_group"
    const val GROUP_PAIRING_URGENT = "hisn_pairing_urgent_group"
    internal const val PAIRING_CONVERSATION_SHORTCUT_ID = "hisn_adb_pairing_conversation"
    internal const val EXTRA_REMOTE_INPUT_TYPE_SUPPORT = "android.support.remoteinput.EXTRA_INPUT_TYPE"
    internal const val EXTRA_REMOTE_INPUT_TYPE_PLATFORM = "android.content.extra.input_type"
    private const val TEST_HEADS_UP_TIMEOUT_MS = 8_000L
    private const val LOCAL_USER_KEY = "hisn_local_user"
    private val promptTimestampLock = Any()
    private val pushedShortcutKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var lastPromptToken: String? = null
    private var lastPromptTimestampMs: Long = 0L

    internal data class PairingPromptNotificationSpec(
        val senderKey: String,
        val localUserKey: String,
        val shortcutId: String,
        val remoteInputKey: String,
        val remoteInputType: Int,
        val priority: Int,
        val category: String,
        val ongoing: Boolean,
        val autoCancel: Boolean,
        val groupConversation: Boolean,
        val hasDeleteIntent: Boolean
    )

    internal fun pairingPromptNotificationSpec(): PairingPromptNotificationSpec =
        PairingPromptNotificationSpec(
            senderKey = "hisn_adb_pairing_prompt",
            localUserKey = LOCAL_USER_KEY,
            shortcutId = PAIRING_CONVERSATION_SHORTCUT_ID,
            remoteInputKey = PairingCodeReceiver.EXTRA_PAIRING_CODE,
            remoteInputType = InputType.TYPE_CLASS_NUMBER,
            priority = NotificationCompat.PRIORITY_MAX,
            category = NotificationCompat.CATEGORY_MESSAGE,
            ongoing = false,
            autoCancel = false,
            groupConversation = false,
            hasDeleteIntent = true
        )

    internal enum class PairingPromptRenderMode {
        INLINE_REMOTE_INPUT,
        MISSING_PORT_REOPEN,
        DANGER_ACK_REQUIRED
    }

    internal data class PairingPromptRenderPlan(
        val mode: PairingPromptRenderMode,
        val includesRemoteInput: Boolean,
        val remoteInputKey: String?,
        val usesMessagingStyle: Boolean,
        val attachesShortcutId: Boolean,
        val priority: Int,
        val includesManualEntryAction: Boolean = false
    )

    internal data class GuideNotificationPlan(
        val includesManualEntryAction: Boolean,
        val includesReopenPromptAction: Boolean,
        val usesDiscoveryDeniedCopy: Boolean
    )

    @VisibleForTesting
    internal fun resolveGuideNotificationPlan(
        isWirelessAdbOn: Boolean,
        isDiscoveryDeniedOrUnavailable: Boolean,
        showReopenPromptAction: Boolean
    ): GuideNotificationPlan = GuideNotificationPlan(
        includesManualEntryAction = isDiscoveryDeniedOrUnavailable,
        includesReopenPromptAction = showReopenPromptAction && !isDiscoveryDeniedOrUnavailable,
        usesDiscoveryDeniedCopy = isDiscoveryDeniedOrUnavailable
    )

    @VisibleForTesting
    internal fun resolvePairingPromptRenderPlan(
        capturedPairingPort: Int,
        allowNotificationSubmit: Boolean,
        shortcutReady: Boolean,
        discoveryDeniedOrUnavailable: Boolean = false
    ): PairingPromptRenderPlan {
        if (capturedPairingPort !in 1..65535 || discoveryDeniedOrUnavailable) {
            return PairingPromptRenderPlan(
                mode = PairingPromptRenderMode.MISSING_PORT_REOPEN,
                includesRemoteInput = false,
                remoteInputKey = null,
                usesMessagingStyle = false,
                attachesShortcutId = false,
                priority = NotificationCompat.PRIORITY_HIGH,
                includesManualEntryAction = true
            )
        }
        if (!allowNotificationSubmit) {
            return PairingPromptRenderPlan(
                mode = PairingPromptRenderMode.DANGER_ACK_REQUIRED,
                includesRemoteInput = false,
                remoteInputKey = null,
                usesMessagingStyle = false,
                attachesShortcutId = false,
                priority = NotificationCompat.PRIORITY_MAX,
                includesManualEntryAction = false
            )
        }
        val spec = pairingPromptNotificationSpec()
        return PairingPromptRenderPlan(
            mode = PairingPromptRenderMode.INLINE_REMOTE_INPUT,
            includesRemoteInput = true,
            remoteInputKey = spec.remoteInputKey,
            usesMessagingStyle = true,
            attachesShortcutId = shortcutReady,
            priority = spec.priority,
            includesManualEntryAction = false
        )
    }

    @VisibleForTesting
    internal fun clearShortcutCacheForTest() {
        pushedShortcutKeys.clear()
    }

    @VisibleForTesting
    internal fun isShortcutCachedForTest(cacheKey: String): Boolean =
        pushedShortcutKeys.contains(cacheKey)

    @VisibleForTesting
    internal fun ensurePairingConversationShortcutWithPusher(
        cacheKey: String,
        pushAction: () -> Boolean
    ): Boolean {
        if (pushedShortcutKeys.contains(cacheKey)) return true
        return try {
            val pushed = pushAction()
            if (pushed) {
                pushedShortcutKeys.add(cacheKey)
                true
            } else {
                Timber.tag("Hisn_PairingNotif").w("pushDynamicShortcut returned false for pairing conversation shortcut")
                false
            }
        } catch (e: Exception) {
            Timber.tag("Hisn_PairingNotif").w(e, "Failed pushing pairing conversation shortcut")
            false
        }
    }

    private fun ensurePairingConversationShortcut(context: Context, sender: Person, shortcutId: String): Boolean {
        val label = sender.name?.toString()?.takeIf { it.isNotBlank() } ?: "Hisn"
        val cacheKey = "$shortcutId|$label"
        return ensurePairingConversationShortcutWithPusher(cacheKey) {
            val shortcutIntent = Intent(context, ProvisioningWizardActivity::class.java).apply {
                action = Intent.ACTION_VIEW
            }
            val shortcut = ShortcutInfoCompat.Builder(context, shortcutId)
                .setShortLabel(label)
                .setPerson(sender)
                .setLongLived(true)
                .setIntent(shortcutIntent)
                .apply {
                    sender.icon?.let { setIcon(it) }
                }
                .build()
            ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
        }
    }

    internal fun resolvePromptTimestampMs(
        attemptToken: String,
        alertOnce: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Long = synchronized(promptTimestampLock) {
        if (alertOnce && lastPromptTimestampMs > 0L && lastPromptToken == attemptToken) {
            return@synchronized lastPromptTimestampMs
        }
        lastPromptToken = attemptToken
        lastPromptTimestampMs = nowMs
        nowMs
    }

    fun createNotificationChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        try {
            manager.deleteNotificationChannel(LEGACY_CHANNEL_ID_HEADS_UP_V2)
        } catch (e: Exception) {
            Timber.tag("Hisn_PairingNotif").w(e, "Failed deleting legacy notification channel")
        }

        val guideChannel = NotificationChannel(
            AdbPairingNotificationService.CHANNEL_ID_GUIDE,
            context.getString(R.string.provisioning_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.provisioning_channel_desc)
        }

        val defaultSoundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT)
            .build()

        val headsUpChannel = NotificationChannel(
            AdbPairingNotificationService.CHANNEL_ID_HEADS_UP,
            context.getString(R.string.provisioning_prompt_title),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.provisioning_channel_desc)
            enableVibration(true)
            vibrationPattern = VIBRATION_PATTERN
            setSound(defaultSoundUri, audioAttrs)
            setShowBadge(true)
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
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        showReopenPromptAction: Boolean = false,
        isDiscoveryDeniedOrUnavailable: Boolean = false,
        allowDirectEnable: Boolean = false
    ): Notification {
        val guidePlan = resolveGuideNotificationPlan(
            isWirelessAdbOn = isWirelessAdbOn,
            isDiscoveryDeniedOrUnavailable = isDiscoveryDeniedOrUnavailable,
            showReopenPromptAction = showReopenPromptAction
        )
        val message = when {
            guidePlan.usesDiscoveryDeniedCopy -> context.getString(R.string.provisioning_notif_discovery_denied_desc)
            isWirelessAdbOn -> context.getString(R.string.provisioning_guide_notif_toggle_done)
            else -> context.getString(R.string.provisioning_guide_notif_waiting_toggle)
        }
        val titleRes = if (flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE) {
            R.string.silent_upgrade_guide_notif_title
        } else {
            R.string.provisioning_guide_notif_title
        }

        val askInput = RemoteInput.Builder(AdbPairingNotificationService.EXTRA_COACH_QUESTION)
            .setLabel(context.getString(R.string.coach_notif_ask_hint))
            .setAllowFreeFormInput(true)
            .build()
        val askIntent = Intent(context, AdbPairingNotificationService::class.java).apply {
            action = AdbPairingNotificationService.ACTION_ASK_COACH_TEXT
        }
        val askPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                context,
                NotificationRegistry.REQUEST_CODE_COACH_ASK_TEXT,
                askIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
        } else {
            PendingIntent.getService(
                context,
                NotificationRegistry.REQUEST_CODE_COACH_ASK_TEXT,
                askIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
        }
        val askAction = NotificationCompat.Action.Builder(
            R.drawable.ic_shield_device_owner,
            context.getString(R.string.coach_notif_ask_action),
            askPendingIntent
        )
            .addRemoteInput(askInput)
            .setShowsUserInterface(false)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setAllowGeneratedReplies(false)
            .build()

        val builder = NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_GUIDE)
            .setSmallIcon(R.drawable.ic_stat_hisn)
            .setContentTitle(context.getString(titleRes))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setGroup(GROUP_PAIRING_SILENT)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(askAction)
            .setOngoing(true)
        if (guidePlan.includesManualEntryAction) {
            val manualPending = createManualEntryPendingIntent(context, flowMode, allowDirectEnable)
            builder.setContentIntent(manualPending)
            builder.addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.ic_shield_device_owner,
                    context.getString(R.string.provisioning_notif_action_manual_entry),
                    manualPending
                )
                    .setShowsUserInterface(true)
                    .build()
            )
        } else if (guidePlan.includesReopenPromptAction) {
            val reopenIntent = Intent(context, AdbPairingNotificationService::class.java).apply {
                action = AdbPairingNotificationService.ACTION_REOPEN_PAIRING_PROMPT
                putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, flowMode.name)
            }
            val reopenFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val reopenPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(
                    context,
                    NotificationRegistry.REQUEST_CODE_REOPEN_PAIRING_PROMPT,
                    reopenIntent,
                    reopenFlags
                )
            } else {
                PendingIntent.getService(
                    context,
                    NotificationRegistry.REQUEST_CODE_REOPEN_PAIRING_PROMPT,
                    reopenIntent,
                    reopenFlags
                )
            }
            builder.addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.ic_shield_device_owner,
                    context.getString(R.string.provisioning_guide_notif_reopen_prompt),
                    reopenPendingIntent
                )
                    .setShowsUserInterface(false)
                    .build()
            )
        }
        return builder.buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_GUIDE)
    }

    private fun createManualEntryPendingIntent(
        context: Context,
        flowMode: WirelessAdbFlowMode,
        allowDirectEnable: Boolean
    ): PendingIntent {
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        val targetActivity = if (isSilentUpgrade) {
            SilentActivationUpgradeActivity::class.java
        } else {
            ProvisioningWizardActivity::class.java
        }
        val manualIntent = Intent(context, targetActivity).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ProvisioningWizardActivity.EXTRA_OPEN_MANUAL_ENTRY, true)
            if (isSilentUpgrade) {
                putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, allowDirectEnable)
            }
        }
        val requestCode = if (isSilentUpgrade) {
            NotificationRegistry.REQUEST_CODE_MANUAL_ENTRY_SILENT_UPGRADE
        } else {
            NotificationRegistry.REQUEST_CODE_MANUAL_ENTRY_DEVICE_OWNER
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            manualIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun buildConnectRecoveryNotification(
        context: Context,
        targetIntent: Intent,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
    ): Notification {
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        val requestCode = if (isSilentUpgrade) {
            NotificationRegistry.REQUEST_CODE_CONNECT_RECOVERY_SILENT_UPGRADE
        } else {
            NotificationRegistry.REQUEST_CODE_CONNECT_RECOVERY_DEVICE_OWNER
        }
        val pending = PendingIntent.getActivity(
            context,
            requestCode,
            targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val titleRes = if (isSilentUpgrade) {
            R.string.silent_upgrade_connect_recovery_title
        } else {
            R.string.provisioning_connect_recovery_title
        }
        val desc = context.getString(R.string.provisioning_connect_recovery_notification)
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_stat_hisn)
            .setContentTitle(context.getString(titleRes))
            .setContentText(desc)
            .setStyle(NotificationCompat.BigTextStyle().bigText(desc))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(pending)
            .addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.ic_shield_device_owner,
                    context.getString(R.string.provisioning_notif_action_complete_connect),
                    pending
                )
                    .setShowsUserInterface(true)
                    .build()
            )
            .setAutoCancel(true)
            .setOngoing(false)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    fun buildTestHeadsUpNotification(context: Context): Notification {
        val desc = context.getString(R.string.provisioning_test_heads_up_desc)
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_stat_hisn)
            .setContentTitle(context.getString(R.string.provisioning_test_heads_up_title))
            .setContentText(desc)
            .setStyle(NotificationCompat.BigTextStyle().bigText(desc))
            .setGroup(GROUP_PAIRING_URGENT)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_ALL)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVibrate(VIBRATION_PATTERN)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setAutoCancel(true)
            .setTimeoutAfter(TEST_HEADS_UP_TIMEOUT_MS)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    fun buildCoachAiReplyNotification(context: Context, replyText: String): Notification {
        val cleanText = CoachReplyTextFormatter.formatForDisplay(replyText)
            .ifBlank { context.getString(R.string.coach_notif_reply_error) }
        return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_stat_hisn)
            .setContentTitle(context.getString(R.string.coach_notif_reply_title))
            .setContentText(cleanText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(cleanText))
            .setGroup(GROUP_PAIRING_URGENT)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_ALL)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVibrate(VIBRATION_PATTERN)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setAutoCancel(true)
            .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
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
            .setSmallIcon(R.drawable.ic_stat_hisn)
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
            .setSmallIcon(R.drawable.ic_stat_hisn)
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
            .setSmallIcon(R.drawable.ic_stat_hisn)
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
            .setSmallIcon(R.drawable.ic_stat_hisn)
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
            .setSmallIcon(R.drawable.ic_stat_hisn)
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
            .setSmallIcon(R.drawable.ic_stat_hisn)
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
            .setSmallIcon(R.drawable.ic_stat_hisn)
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
            .setSmallIcon(R.drawable.ic_stat_hisn)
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
            .setSmallIcon(R.drawable.ic_stat_hisn)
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
            .setSmallIcon(R.drawable.ic_stat_hisn)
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
            .setSmallIcon(R.drawable.ic_stat_hisn)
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
        attemptToken: String = "",
        discoveryDeniedOrUnavailable: Boolean = false
    ): Notification {
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        val titleRes = if (isSilentUpgrade) R.string.silent_upgrade_prompt_title else R.string.provisioning_prompt_title

        val preliminaryPlan = resolvePairingPromptRenderPlan(
            capturedPairingPort = capturedPairingPort,
            allowNotificationSubmit = true,
            shortcutReady = false,
            discoveryDeniedOrUnavailable = discoveryDeniedOrUnavailable
        )

        // N10 / U09: Never display "port 0" or attach a broken RemoteInput when no live pairing port exists
        // or discovery was denied; offer an explicit manual-entry action opening the right screen.
        if (preliminaryPlan.mode == PairingPromptRenderMode.MISSING_PORT_REOPEN) {
            val manualPending = createManualEntryPendingIntent(context, flowMode, allowDirectEnable)
            val missingDesc = context.getString(
                if (discoveryDeniedOrUnavailable) R.string.provisioning_notif_discovery_denied_desc
                else R.string.provisioning_prompt_missing_port_desc
            )
            return NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
                .setSmallIcon(R.drawable.ic_stat_hisn)
                .setContentTitle(context.getString(titleRes))
                .setContentText(missingDesc)
                .setStyle(NotificationCompat.BigTextStyle().bigText(missingDesc))
                .setPriority(preliminaryPlan.priority)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setOnlyAlertOnce(alertOnce)
                .setColor(ContextCompat.getColor(context, R.color.md_theme_light_primary))
                .setContentIntent(manualPending)
                .addAction(
                    NotificationCompat.Action.Builder(
                        R.drawable.ic_shield_device_owner,
                        context.getString(R.string.provisioning_notif_action_manual_entry),
                        manualPending
                    )
                        .setShowsUserInterface(true)
                        .build()
                )
                .setOngoing(false)
                .setAutoCancel(true)
                .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
        }

        val allowNotificationSubmit = canSubmitFromNotif ?: (
            isSilentUpgrade ||
                !OemProvisioningHelper.requiresPreActivationDangerAck(context) ||
                ProvisioningAckStore.hasValidAck(context)
            )

        val ackCheckPlan = resolvePairingPromptRenderPlan(
            capturedPairingPort = capturedPairingPort,
            allowNotificationSubmit = allowNotificationSubmit,
            shortcutReady = false
        )

        if (ackCheckPlan.mode == PairingPromptRenderMode.DANGER_ACK_REQUIRED) {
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
                .setSmallIcon(R.drawable.ic_stat_hisn)
                .setContentTitle(context.getString(R.string.provisioning_prompt_ack_required_title))
                .setContentText(promptDesc)
                .setStyle(NotificationCompat.BigTextStyle().bigText(promptDesc))
                .setPriority(ackCheckPlan.priority)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setVibrate(VIBRATION_PATTERN)
                .setOnlyAlertOnce(alertOnce)
                .setColor(ContextCompat.getColor(context, R.color.md_theme_light_primary))
                .setContentIntent(ackPendingIntent)
                .setOngoing(true)
                .setAutoCancel(false)
                .buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
        }

        val spec = pairingPromptNotificationSpec()
        // Non-mandatory hint only: SystemUI may ignore numeric input-type extras, so pairing must not rely on auto-opening a numeric keypad.
        val numericExtras = Bundle().apply {
            putInt(EXTRA_REMOTE_INPUT_TYPE_SUPPORT, spec.remoteInputType)
            putInt(EXTRA_REMOTE_INPUT_TYPE_PLATFORM, spec.remoteInputType)
        }
        val remoteInput = RemoteInput.Builder(spec.remoteInputKey)
            .setLabel(context.getString(R.string.provisioning_input_label))
            .setAllowFreeFormInput(true)
            .addExtras(numericExtras)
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

        val fallbackAppName = context.getString(R.string.app_name).ifBlank { "Hisn" }
        val title = context.getString(titleRes).ifBlank { fallbackAppName }
        val baseDesc = context.getString(R.string.provisioning_prompt_desc, capturedPairingPort)
        val promptDesc = if (!errorHint.isNullOrBlank()) "$errorHint\n$baseDesc" else baseDesc
        val messageTimeMs = resolvePromptTimestampMs(attemptToken, alertOnce)
        val localUserName = context.getString(R.string.provisioning_notif_local_user).ifBlank { "You" }
        val localUser = Person.Builder()
            .setName(localUserName)
            .setKey(spec.localUserKey)
            .build()
        val senderIcon = try {
            IconCompat.createWithResource(context, R.mipmap.ic_launcher)
        } catch (e: Exception) {
            Timber.tag("Hisn_PairingNotif").w(e, "Failed loading launcher icon for pairing sender")
            null
        }
        val sender = Person.Builder()
            .setName(fallbackAppName)
            .setKey(spec.senderKey)
            .setImportant(true)
            .apply { senderIcon?.let { setIcon(it) } }
            .build()
        val shortcutReady = ensurePairingConversationShortcut(context, sender, spec.shortcutId)
        val renderPlan = resolvePairingPromptRenderPlan(
            capturedPairingPort = capturedPairingPort,
            allowNotificationSubmit = allowNotificationSubmit,
            shortcutReady = shortcutReady
        )
        val messagingStyle = NotificationCompat.MessagingStyle(localUser)
        messagingStyle.setGroupConversation(spec.groupConversation)
        if (!errorHint.isNullOrBlank()) {
            messagingStyle.addMessage(baseDesc, (messageTimeMs - 1L).coerceAtLeast(0L), sender)
            messagingStyle.addMessage(errorHint, messageTimeMs, sender)
        } else {
            messagingStyle.addMessage(baseDesc, messageTimeMs, sender)
        }

        // IMPORTANT:
        // 1. Do NOT set setContentIntent() here: launching any Activity (even translucent) triggers
        //    AOSP WirelessDebuggingFragment.onPause(), which immediately dismisses the pairing dialog
        //    and calls mAdbManager.disablePairing().
        // 2. Keep setOngoing(false) and omit setGroup(...) so Samsung One UI / HyperOS render this
        //    MessagingStyle + RemoteInput notification expanded with the inline reply button visible.
        //    The foreground service's separate buildGuideNotification() remains ongoing and offers
        //    a one-tap reopen action if this prompt is swiped away.
        val builder = NotificationCompat.Builder(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
            .setSmallIcon(R.drawable.ic_stat_hisn)
            .setContentTitle(title)
            .setContentText(promptDesc)
            .setStyle(messagingStyle)
            .setPriority(renderPlan.priority)
            .setCategory(spec.category)
            .setWhen(messageTimeMs)
            .setShowWhen(true)
            .setVibrate(VIBRATION_PATTERN)
            .setOnlyAlertOnce(alertOnce)
            .setColor(ContextCompat.getColor(context, R.color.md_theme_light_primary))
            .addAction(submitAction)
            .setOngoing(spec.ongoing)
            .setAutoCancel(spec.autoCancel)
        if (renderPlan.attachesShortcutId) {
            builder.setShortcutId(spec.shortcutId)
        }
        if (spec.hasDeleteIntent) {
            val dismissIntent = Intent(context, AdbPairingNotificationService::class.java).apply {
                action = AdbPairingNotificationService.ACTION_PAIRING_PROMPT_DISMISSED
                putExtra(AdbPairingNotificationService.EXTRA_PAIRING_PORT, capturedPairingPort)
                putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, flowMode.name)
            }
            val dismissFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            builder.setDeleteIntent(
                PendingIntent.getService(
                    context,
                    NotificationRegistry.REQUEST_CODE_PAIRING_PROMPT_DISMISSED,
                    dismissIntent,
                    dismissFlags
                )
            )
        }
        return builder.buildPrivate(context, AdbPairingNotificationService.CHANNEL_ID_HEADS_UP)
    }

    private fun NotificationCompat.Builder.buildPrivate(
        context: Context,
        channelId: String,
        iconRes: Int = R.drawable.ic_stat_hisn
    ): Notification {
        try {
            NotificationPrivacyHelper.applyLockScreenPrivacy(context, this, channelId, iconRes)
        } catch (e: Exception) {
            Timber.tag("Hisn_PairingNotif").w(e, "Failed applying lock-screen privacy; forcing VISIBILITY_PRIVATE")
            setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        }
        return build()
    }
}
