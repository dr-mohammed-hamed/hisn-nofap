package com.drmohammed.antiporn.notification.manager

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.drmohammed.antiporn.core.util.SafeAndroidLog as Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.notification.model.InAppNotification
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.preferences.NotificationPreferenceGroup
import com.drmohammed.antiporn.notification.preferences.NotificationPreferencesStore
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.notification.repository.NotificationRepository
import com.drmohammed.antiporn.ui.notification.NotificationCenterActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Unified Central Notification Manager for AntiPorn.
 * Coordinates system status bar alerts and in-app persistent history,
 * strictly enforcing channel creation, cooldown throttling, and dedup invariants.
 */
class AppNotificationManager(
    context: Context,
    private val repository: NotificationRepository,
    private val managerScope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    private val preferencesStore: NotificationPreferencesStore = NotificationPreferencesStore(context)
) {

    private val appContext = context.applicationContext
    private val channelsInitialized = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var lastChannelsLocaleTag: String = ""

    init {
        createNotificationChannels()
    }

    /**
     * Fast-path channel check for hot foreground service notification builders.
     */
    fun ensureChannelsCreated() {
        val currentLocaleTag = appContext.withAppLocale().resources.configuration.locales
            .takeIf { !it.isEmpty }?.get(0)?.toLanguageTag().orEmpty()
        if (channelsInitialized.compareAndSet(false, true) || lastChannelsLocaleTag != currentLocaleTag) {
            createNotificationChannels()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (manager.getNotificationChannel(NotificationRegistry.CHANNEL_ID_PROTECTION_VPN) == null ||
                manager.getNotificationChannel(NotificationRegistry.CHANNEL_ID_WARD_SELF_CONTROL) == null
            ) {
                createNotificationChannels()
            }
        }
    }

    /**
     * Checks if notification posting permission is granted.
     */
    fun canPostNotification(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(appContext).areNotificationsEnabled()
        }
    }

    /**
     * Creates all application notification channels centrally at startup.
     */
    fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val localizedCtx = appContext.withAppLocale()
        lastChannelsLocaleTag = localizedCtx.resources.configuration.locales
            .takeIf { !it.isEmpty }?.get(0)?.toLanguageTag().orEmpty()
        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        // Note: Watchdog Fallback Channel is created LAZILY in DnsWatchdogService strictly
        // if emergency fallback triggers, avoiding persistent notification channel leakage.

        // 1. Curfew / VPN Ongoing Channel (DEFAULT importance, strictly silent so MIUI shows status icon)
        val channelVpn = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_PROTECTION_VPN,
            localizedCtx.getString(R.string.protection_vpn_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = localizedCtx.getString(R.string.protection_vpn_channel_desc)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }
        runCatching {
            manager.deleteNotificationChannel(NotificationRegistry.LEGACY_CHANNEL_ID_PROTECTION_VPN)
        }.onFailure { e ->
            Log.w(TAG, "Failed deleting legacy protection VPN channel", e)
        }
        runCatching {
            manager.deleteNotificationChannel(NotificationRegistry.LEGACY_CHANNEL_ID_WATCHDOG_FALLBACK)
        }.onFailure { e ->
            Log.w(TAG, "Failed deleting legacy watchdog fallback channel", e)
        }

        // 2. Modesty AI Screen Channel (LOW)
        val channelAi = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_AI,
            localizedCtx.getString(R.string.ai_service_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = localizedCtx.getString(R.string.ai_service_channel_desc)
            setShowBadge(false)
        }

        // 3. OTA Update Channel (LOW)
        val channelOta = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_OTA,
            localizedCtx.getString(R.string.ota_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = localizedCtx.getString(R.string.ota_notification_channel_desc)
            setShowBadge(false)
        }

        // 4. Protection Events & Approvals Channel (HIGH)
        val channelEvents = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
            localizedCtx.getString(R.string.protection_events_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = localizedCtx.getString(R.string.protection_events_channel_desc)
            setShowBadge(true)
            enableVibration(true)
        }

        // 5. ADB Pairing Channel (HIGH)
        val channelPairing = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_PAIRING,
            localizedCtx.getString(R.string.provisioning_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = localizedCtx.getString(R.string.provisioning_channel_desc)
            setShowBadge(true)
        }

        // 6. Critical Alerts Channel (HIGH)
        val channelCritical = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_CRITICAL_ALERTS,
            localizedCtx.getString(R.string.critical_alerts_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = localizedCtx.getString(R.string.critical_alerts_channel_desc)
            setShowBadge(true)
            enableVibration(true)
        }

        // 7. Waqfa Ongoing Countdown Channel (LOW)
        val channelWaqfa = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_WAQFA_ONGOING,
            localizedCtx.getString(R.string.waqfa_ongoing_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = localizedCtx.getString(R.string.waqfa_ongoing_channel_desc)
            setShowBadge(false)
        }

        // 8. Quiet Informational Updates Channel (LOW, silent)
        val channelInfoQuiet = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_INFO_QUIET,
            localizedCtx.getString(R.string.info_quiet_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = localizedCtx.getString(R.string.info_quiet_channel_desc)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }

        // 9. Broadcast Announcements Channel (HIGH)
        val channelAnnouncements = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_ANNOUNCEMENTS,
            localizedCtx.getString(R.string.announcements_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = localizedCtx.getString(R.string.announcements_channel_desc)
            setShowBadge(true)
            enableVibration(true)
        }

        // 10. Ward Self-Control Policy Modifications Channel (DEFAULT)
        val channelWardSelfControl = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_WARD_SELF_CONTROL,
            localizedCtx.getString(R.string.ward_self_control_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = localizedCtx.getString(R.string.ward_self_control_channel_desc)
            setShowBadge(true)
        }

        manager.createNotificationChannels(
            listOf(
                channelVpn,
                channelAi,
                channelOta,
                channelEvents,
                channelPairing,
                channelCritical,
                channelWaqfa,
                channelInfoQuiet,
                channelAnnouncements,
                channelWardSelfControl
            )
        )
        channelsInitialized.set(true)
        Log.i(TAG, "All 10 NotificationChannels created/verified centrally via NotificationRegistry")
    }

    /**
     * Posts an event notification: records in persistent SQLite database and optionally
     * displays an Android status bar notification with cooldown throttling and deduplication.
     */
    fun postEventNotification(
        category: NotificationCategory,
        title: String,
        message: String,
        dedupKey: String? = null,
        cooldownMs: Long = 0L,
        actionType: NotificationActionType = NotificationActionType.NONE,
        actionPayload: String? = null,
        systemNotificationId: Int? = null,
        channelId: String = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
        postSystemNotification: Boolean = true,
        importance: Int = 1,
        preferenceGroup: NotificationPreferenceGroup? = null
    ) {
        managerScope.launch {
            postEventNotificationAndAwait(
                category = category,
                title = title,
                message = message,
                dedupKey = dedupKey,
                cooldownMs = cooldownMs,
                actionType = actionType,
                actionPayload = actionPayload,
                systemNotificationId = systemNotificationId,
                channelId = channelId,
                postSystemNotification = postSystemNotification,
                importance = importance,
                preferenceGroup = preferenceGroup
            )
        }
    }

    /**
     * Suspend variant of [postEventNotification] that awaits persistent Room DB write
     * before returning (used by BroadcastReceivers and critical lifecycle paths).
     */
    suspend fun postEventNotificationAndAwait(
        category: NotificationCategory,
        title: String,
        message: String,
        dedupKey: String? = null,
        cooldownMs: Long = 0L,
        actionType: NotificationActionType = NotificationActionType.NONE,
        actionPayload: String? = null,
        systemNotificationId: Int? = null,
        channelId: String = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
        postSystemNotification: Boolean = true,
        importance: Int = 1,
        preferenceGroup: NotificationPreferenceGroup? = null
    ): Boolean {
        try {
            val timestamp = TrustedTimeProvider.currentTimeMillis(appContext)
            val resolvedGroup = NotificationPreferenceGroup.resolve(
                category = category,
                channelId = channelId,
                explicitGroup = preferenceGroup
            )
            val allowedByUserPrefs = resolvedGroup == null || preferencesStore.isEnabled(resolvedGroup)
            val markReadQuietly =
                resolvedGroup == NotificationPreferenceGroup.WARD_SELF_CONTROL && !allowedByUserPrefs

            val notification = InAppNotification(
                dedupKey = dedupKey,
                category = category,
                title = title,
                message = message,
                timestamp = timestamp,
                isRead = markReadQuietly,
                actionType = actionType,
                actionPayload = actionPayload,
                importance = importance
            )

            // 1. Save to local database with cooldown guard
            val rowId = repository.saveNotification(notification, cooldownMs)
            if (rowId <= 0L) {
                if (cooldownMs > 0L) {
                    Log.d(TAG, "Notification throttled by cooldown (dedupKey: $dedupKey)")
                } else {
                    Log.w(TAG, "Failed persisting notification [$title] (rowId=$rowId)")
                }
                return false
            }

            // 2. Dispatch system notification if requested, allowed by user prefs, and permitted
            if (postSystemNotification && allowedByUserPrefs && canPostNotification()) {
                val notifId = systemNotificationId ?: (dedupKey?.hashCode() ?: rowId.toInt())
                displaySystemNotification(
                    id = notifId,
                    channelId = channelId,
                    title = title,
                    message = message,
                    category = category,
                    actionType = actionType,
                    actionPayload = actionPayload,
                    notificationRowId = rowId
                )
            }
            return true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.e(TAG, "Error posting event notification [$title]", e)
            return false
        }
    }

    /**
     * Displays a system status bar notification with appropriate category icon and click intent.
     */
    private fun displaySystemNotification(
        id: Int,
        channelId: String,
        title: String,
        message: String,
        category: NotificationCategory,
        actionType: NotificationActionType,
        actionPayload: String?,
        notificationRowId: Long = -1L
    ) {
        val notificationManager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        // Destination: Open NotificationCenterActivity directly on tap
        val clickIntent = Intent(appContext, NotificationCenterActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_ACTION_TYPE, actionType.key)
            putExtra(EXTRA_ACTION_PAYLOAD, actionPayload)
            if (notificationRowId > 0L) {
                putExtra(EXTRA_NOTIFICATION_ID, notificationRowId)
            }
        }

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentPendingIntent = PendingIntent.getActivity(appContext, id, clickIntent, flags)

        val smallIconRes = resolveCategoryIcon(category)

        val priority = when (channelId) {
            NotificationRegistry.CHANNEL_ID_CRITICAL_ALERTS,
            NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
            NotificationRegistry.CHANNEL_ID_ANNOUNCEMENTS -> NotificationCompat.PRIORITY_HIGH
            NotificationRegistry.CHANNEL_ID_INFO_QUIET -> NotificationCompat.PRIORITY_LOW
            else -> NotificationCompat.PRIORITY_DEFAULT
        }

        val builder = NotificationCompat.Builder(appContext, channelId)
            .setSmallIcon(smallIconRes)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(contentPendingIntent)
            .setAutoCancel(true)
            .setPriority(priority)

        if (channelId == NotificationRegistry.CHANNEL_ID_INFO_QUIET) {
            builder.setSilent(true)
        }

        NotificationPrivacyHelper.applyLockScreenPrivacy(appContext, builder, channelId, smallIconRes)
        notificationManager.notify(id, builder.build())
    }

    /**
     * Resolves the proper shield/category drawable for status bar presentation.
     */
    private fun resolveCategoryIcon(category: NotificationCategory): Int {
        return when (category) {
            NotificationCategory.APPROVALS -> R.drawable.ic_shield_freeze
            NotificationCategory.GUARDIAN -> R.drawable.ic_shield_device_owner
            NotificationCategory.CURFEW -> R.drawable.ic_shield_curfew
            NotificationCategory.SHIELDS -> R.drawable.ic_shield_dns
            NotificationCategory.AI -> R.drawable.ic_ai_shield
            NotificationCategory.OTA -> R.drawable.ic_system_update
            NotificationCategory.ANNOUNCEMENTS -> R.drawable.ic_notification_bell
            NotificationCategory.SYSTEM -> R.drawable.ic_shield_device_owner
        }
    }

    /**
     * Cancels an active system notification by ID.
     */
    fun cancelSystemNotification(id: Int) {
        try {
            val notificationManager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            notificationManager?.cancel(id)
        } catch (e: Exception) {
            Log.w(TAG, "Error cancelling system notification $id", e)
        }
    }

    /**
     * Checks whether an in-app notification with the given dedupKey already exists in history.
     */
    fun hasNotificationWithDedupKey(dedupKey: String): Boolean {
        return repository.hasNotificationWithDedupKey(dedupKey)
    }

    /**
     * Asynchronously removes obsolete in-app notifications matching [dedupKeys]
     * (e.g., clearing prior OTA download/install failure banners once an update succeeds).
     */
    fun dismissNotificationsByDedupKeys(dedupKeys: Collection<String>) {
        if (dedupKeys.isEmpty()) return
        managerScope.launch {
            dismissNotificationsByDedupKeysAndAwait(dedupKeys)
        }
    }

    /**
     * Suspend variant of [dismissNotificationsByDedupKeys] that awaits DB deletion.
     */
    suspend fun dismissNotificationsByDedupKeysAndAwait(dedupKeys: Collection<String>) {
        if (dedupKeys.isEmpty()) return
        try {
            repository.deleteByDedupKeys(dedupKeys)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "Error dismissing notifications by dedupKeys", e)
        }
    }

    /**
     * Asynchronously removes obsolete in-app notifications whose dedupKey starts with [dedupKeyPrefix].
     */
    fun dismissNotificationsByDedupPrefix(dedupKeyPrefix: String) {
        if (dedupKeyPrefix.isBlank()) return
        managerScope.launch {
            dismissNotificationsByDedupPrefixAndAwait(dedupKeyPrefix)
        }
    }

    /**
     * Suspend variant of [dismissNotificationsByDedupPrefix] that awaits DB deletion.
     */
    suspend fun dismissNotificationsByDedupPrefixAndAwait(dedupKeyPrefix: String) {
        if (dedupKeyPrefix.isBlank()) return
        try {
            repository.deleteByDedupKeyPrefix(dedupKeyPrefix)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "Error dismissing notifications by dedupKey prefix", e)
        }
    }

    companion object {
        private const val TAG = "AntiPorn_AppNotifMgr"
        const val EXTRA_ACTION_TYPE = "extra_action_type"
        const val EXTRA_ACTION_PAYLOAD = "extra_action_payload"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"

        @Volatile
        private var instance: AppNotificationManager? = null

        fun getInstance(context: Context): AppNotificationManager {
            return instance ?: synchronized(this) {
                instance ?: try {
                    org.koin.core.context.GlobalContext.getOrNull()?.get<AppNotificationManager>()
                } catch (t: Throwable) {
                    null
                } ?: AppNotificationManager(
                    context.applicationContext,
                    NotificationRepository.getInstance(context.applicationContext)
                ).also { instance = it }
            }
        }

        @androidx.annotation.VisibleForTesting
        fun setInstance(manager: AppNotificationManager?) {
            instance = manager
        }
    }
}
