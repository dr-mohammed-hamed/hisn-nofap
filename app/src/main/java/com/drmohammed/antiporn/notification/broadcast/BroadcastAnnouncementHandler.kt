package com.drmohammed.antiporn.notification.broadcast

import android.content.Context
import android.content.Intent
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.google.firebase.messaging.RemoteMessage
import timber.log.Timber

/**
 * Parses, validates, persists, and dispatches FCM developer broadcast announcements
 * across foreground messages, data-only messages, and background notification launch intents.
 */
object BroadcastAnnouncementHandler {

    private const val TAG = "AntiPorn_BroadcastHdlr"
    private const val DEDUP_COOLDOWN_MS = 3_600_000L

    const val KEY_ACTION = "action"
    const val ACTION_BROADCAST_ANNOUNCEMENT = "BROADCAST_ANNOUNCEMENT"
    const val KEY_TITLE = "title"
    const val KEY_BODY = "body"
    const val KEY_MESSAGE = "message"
    const val KEY_URL = "url"
    const val KEY_ACTION_TYPE = "action_type"
    const val KEY_CTA_LABEL = "cta_label"
    const val KEY_DIRECT = "direct"
    const val KEY_ANNOUNCEMENT_ID = "announcement_id"
    const val KEY_GOOGLE_MESSAGE_ID = "google.message_id"

    private val SYSTEM_ACTIONS = setOf(
        "POLICY_UPDATE",
        "APPROVAL_RESPONSE",
        "OTA_CHECK_UPDATE",
        "TRIGGER_OTA_UPDATE"
    )

    private val INTENT_EXTRA_KEYS = arrayOf(
        KEY_GOOGLE_MESSAGE_ID,
        KEY_ACTION,
        KEY_TITLE,
        KEY_BODY,
        KEY_MESSAGE,
        KEY_URL,
        KEY_ACTION_TYPE,
        KEY_CTA_LABEL,
        KEY_DIRECT,
        KEY_ANNOUNCEMENT_ID
    )

    /**
     * Returns `true` if [remoteMessage] represents a developer broadcast announcement rather than
     * an internal system control command (such as policy sync, approval, or OTA).
     */
    fun isBroadcastMessage(remoteMessage: RemoteMessage): Boolean =
        isBroadcastMessage(
            data = remoteMessage.data,
            hasNotification = remoteMessage.notification != null
        )

    internal fun isBroadcastMessage(
        data: Map<String, String>,
        hasNotification: Boolean
    ): Boolean {
        val action = data[KEY_ACTION]?.trim()
        if (action == ACTION_BROADCAST_ANNOUNCEMENT) return true
        if (!action.isNullOrBlank()) {
            // Never treat system actions or unknown explicit actions as broadcasts
            if (action in SYSTEM_ACTIONS) return false
            return false
        }
        return hasNotification
    }

    /**
     * Extracts a [BroadcastAnnouncementPayload] from an incoming [RemoteMessage],
     * or returns `null` if the message is not a valid broadcast announcement.
     */
    fun parseFromRemoteMessage(remoteMessage: RemoteMessage): BroadcastAnnouncementPayload? =
        parseFromRemoteMessage(
            data = remoteMessage.data,
            notificationTitle = remoteMessage.notification?.title,
            notificationBody = remoteMessage.notification?.body,
            messageId = remoteMessage.messageId
        )

    internal fun parseFromRemoteMessage(
        data: Map<String, String>,
        notificationTitle: String?,
        notificationBody: String?,
        messageId: String?
    ): BroadcastAnnouncementPayload? {
        if (!isBroadcastMessage(data, hasNotification = notificationTitle != null || notificationBody != null)) {
            return null
        }

        val title = (notificationTitle ?: data[KEY_TITLE])?.trim().orEmpty()
        val message = (notificationBody ?: data[KEY_BODY] ?: data[KEY_MESSAGE])?.trim().orEmpty()
        if (title.isBlank() && message.isBlank()) return null

        val announcementId = data[KEY_ANNOUNCEMENT_ID]?.trim()?.ifEmpty { null }
            ?: messageId?.trim()?.ifEmpty { null }
            ?: "fcm_${(title + "|" + message).hashCode()}"

        val sanitizedUrl = BroadcastUrlValidator.sanitizeHttpsUrl(data[KEY_URL])
        val actionType = resolveActionType(data[KEY_ACTION_TYPE], sanitizedUrl)
        val direct = data[KEY_DIRECT]?.trim()?.equals("true", ignoreCase = true) == true
        val ctaLabel = data[KEY_CTA_LABEL]?.trim()?.takeIf { it.isNotEmpty() }

        return BroadcastAnnouncementPayload(
            announcementId = announcementId,
            title = title,
            message = message,
            actionType = actionType,
            url = sanitizedUrl,
            ctaLabel = ctaLabel,
            direct = direct
        )
    }

    /**
     * Extracts a [BroadcastAnnouncementPayload] from a launcher [Intent] populated by FCM
     * when the user taps a background notification. Returns `null` for history relaunches or
     * non-broadcast intents.
     */
    fun parseFromIntent(intent: Intent?): BroadcastAnnouncementPayload? {
        if (intent == null) return null
        val extras = intent.extras ?: return null
        val extrasMap = buildMap<String, String?> {
            for (key in INTENT_EXTRA_KEYS) {
                if (extras.containsKey(key)) {
                    put(key, extras.getString(key))
                }
            }
        }
        return parseFromIntentExtras(intent.flags, extrasMap)
    }

    internal fun parseFromIntentExtras(
        flags: Int,
        extras: Map<String, String?>?
    ): BroadcastAnnouncementPayload? {
        if ((flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
        if (extras == null) return null

        val action = extras[KEY_ACTION]?.trim()
        if (!action.isNullOrBlank() && action != ACTION_BROADCAST_ANNOUNCEMENT) {
            return null
        }

        val isFcmLaunchIntent = extras.containsKey(KEY_GOOGLE_MESSAGE_ID) ||
            action == ACTION_BROADCAST_ANNOUNCEMENT ||
            extras.containsKey(KEY_ANNOUNCEMENT_ID) ||
            extras.containsKey(KEY_URL) ||
            extras.containsKey(KEY_ACTION_TYPE)
        if (!isFcmLaunchIntent) return null

        val title = extras[KEY_TITLE]?.trim().orEmpty()
        val message = (extras[KEY_BODY] ?: extras[KEY_MESSAGE])?.trim().orEmpty()
        val sanitizedUrl = BroadcastUrlValidator.sanitizeHttpsUrl(extras[KEY_URL])
        val actionType = resolveActionType(extras[KEY_ACTION_TYPE], sanitizedUrl)

        if (title.isBlank() && message.isBlank() && actionType == NotificationActionType.NONE) {
            return null
        }

        val ctaLabel = extras[KEY_CTA_LABEL]?.trim()?.takeIf { it.isNotEmpty() }
        val direct = extras[KEY_DIRECT]?.trim()?.equals("true", ignoreCase = true) == true
        val announcementId = extras[KEY_ANNOUNCEMENT_ID]?.trim()?.ifEmpty { null }
            ?: extras[KEY_GOOGLE_MESSAGE_ID]?.trim()?.ifEmpty { null }
            ?: "fcm_${(title + "|" + message + "|" + (sanitizedUrl ?: "")).hashCode()}"

        return BroadcastAnnouncementPayload(
            announcementId = announcementId,
            title = title,
            message = message,
            actionType = actionType,
            url = sanitizedUrl,
            ctaLabel = ctaLabel,
            direct = direct
        )
    }

    /**
     * Removes consumed FCM broadcast extras from [intent] so configuration changes or
     * subsequent `onNewIntent` calls do not re-trigger the announcement.
     */
    fun clearIntentExtras(intent: Intent?) {
        if (intent == null) return
        for (key in INTENT_EXTRA_KEYS) {
            intent.removeExtra(key)
        }
    }

    /**
     * Persists a foreground or data-only broadcast [remoteMessage] into the Notification Center
     * and posts a high-priority system notification on [NotificationRegistry.CHANNEL_ID_ANNOUNCEMENTS].
     */
    fun handleForegroundOrDataMessage(context: Context, remoteMessage: RemoteMessage): Boolean {
        val payload = parseFromRemoteMessage(remoteMessage) ?: return false
        val (routeActionType, routeActionPayload) = resolveNotificationRoute(payload)

        Timber.tag(TAG).i(
            "Posting broadcast announcement id=${payload.announcementId}, action=${routeActionType.key}"
        )
        AppNotificationManager.getInstance(context).postEventNotification(
            category = NotificationCategory.ANNOUNCEMENTS,
            title = payload.title,
            message = payload.message,
            dedupKey = "broadcast:${payload.announcementId}",
            cooldownMs = DEDUP_COOLDOWN_MS,
            actionType = routeActionType,
            actionPayload = routeActionPayload,
            systemNotificationId = NotificationRegistry.EVENT_BROADCAST_ANNOUNCEMENT_BASE_ID +
                ((payload.announcementId.hashCode() and 0x7FFFFFFF) % 100),
            channelId = NotificationRegistry.CHANNEL_ID_ANNOUNCEMENTS,
            postSystemNotification = true
        )
        return true
    }

    /**
     * Persists a tapped background FCM announcement into Notification Center history without
     * posting a duplicate system tray notification.
     */
    fun persistTappedBackgroundAnnouncement(context: Context, payload: BroadcastAnnouncementPayload) {
        if (payload.title.isBlank() && payload.message.isBlank()) return
        val (routeActionType, routeActionPayload) = resolveNotificationRoute(payload)

        AppNotificationManager.getInstance(context).postEventNotification(
            category = NotificationCategory.ANNOUNCEMENTS,
            title = payload.title,
            message = payload.message,
            dedupKey = "broadcast:${payload.announcementId}",
            cooldownMs = DEDUP_COOLDOWN_MS,
            actionType = routeActionType,
            actionPayload = routeActionPayload,
            channelId = NotificationRegistry.CHANNEL_ID_ANNOUNCEMENTS,
            postSystemNotification = false
        )
    }

    private fun resolveActionType(rawActionType: String?, sanitizedUrl: String?): NotificationActionType {
        if (rawActionType.isNullOrBlank()) {
            return if (sanitizedUrl != null) NotificationActionType.OPEN_URL else NotificationActionType.NONE
        }
        val trimmed = rawActionType.trim()
        val parsed = NotificationActionType.fromKey(trimmed)
        return when (parsed) {
            NotificationActionType.OPEN_HISN_PLUS -> NotificationActionType.OPEN_HISN_PLUS
            NotificationActionType.OPEN_OTA -> NotificationActionType.OPEN_OTA
            NotificationActionType.OPEN_URL -> {
                if (sanitizedUrl != null) NotificationActionType.OPEN_URL else NotificationActionType.NONE
            }
            NotificationActionType.NONE -> {
                if (trimmed.equals(NotificationActionType.NONE.key, ignoreCase = true) && sanitizedUrl != null) {
                    NotificationActionType.OPEN_URL
                } else {
                    NotificationActionType.NONE
                }
            }
            else -> NotificationActionType.NONE
        }
    }

    private fun resolveNotificationRoute(
        payload: BroadcastAnnouncementPayload
    ): Pair<NotificationActionType, String?> {
        return if (payload.direct && payload.actionType != NotificationActionType.NONE) {
            payload.actionType to payload.url
        } else {
            NotificationActionType.OPEN_ANNOUNCEMENT to payload.toJson()
        }
    }
}
