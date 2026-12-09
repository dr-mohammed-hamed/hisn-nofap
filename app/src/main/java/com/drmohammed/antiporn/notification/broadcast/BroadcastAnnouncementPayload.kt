package com.drmohammed.antiporn.notification.broadcast

import com.drmohammed.antiporn.notification.model.NotificationActionType
import org.json.JSONObject
import timber.log.Timber
import java.net.URI

/**
 * Validates and sanitizes external URLs attached to broadcast announcements.
 * Strictly permits only well-formed `https://` URLs with a non-blank host.
 */
object BroadcastUrlValidator {

    private const val MAX_URL_LENGTH = 2048
    private const val ALLOWED_SCHEME = "https"

    /**
     * Validates [rawUrl] and returns a normalized HTTPS URL string, or `null` if invalid or unsafe.
     */
    fun sanitizeHttpsUrl(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null

        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (uri.userInfo != null || uri.rawUserInfo != null) return null
        val scheme = uri.scheme ?: return null
        if (!scheme.equals(ALLOWED_SCHEME, ignoreCase = true)) return null

        val host = uri.host?.trim() ?: return null
        if (host.isEmpty() || host.any { it.isWhitespace() || it.isISOControl() }) return null

        return ALLOWED_SCHEME + trimmed.substring(scheme.length)
    }
}

/**
 * Structured payload representing a developer broadcast announcement delivered via FCM.
 */
data class BroadcastAnnouncementPayload(
    val announcementId: String,
    val title: String,
    val message: String,
    val actionType: NotificationActionType,
    val url: String? = null,
    val ctaLabel: String? = null,
    val direct: Boolean = false
) {

    /**
     * Serializes this payload into a compact JSON string for persistence in [InAppNotification.actionPayload].
     */
    fun toJson(): String {
        return JSONObject().apply {
            put(KEY_ANNOUNCEMENT_ID, announcementId)
            put(KEY_TITLE, title)
            put(KEY_MESSAGE, message)
            put(KEY_ACTION_TYPE, actionType.key)
            if (!url.isNullOrBlank()) put(KEY_URL, url)
            if (!ctaLabel.isNullOrBlank()) put(KEY_CTA_LABEL, ctaLabel)
            put(KEY_DIRECT, direct)
        }.toString()
    }

    companion object {
        private const val TAG = "AntiPorn_BroadcastPayload"
        private const val KEY_ANNOUNCEMENT_ID = "announcement_id"
        private const val KEY_TITLE = "title"
        private const val KEY_MESSAGE = "message"
        private const val KEY_ACTION_TYPE = "action_type"
        private const val KEY_URL = "url"
        private const val KEY_CTA_LABEL = "cta_label"
        private const val KEY_DIRECT = "direct"

        /**
         * Safely deserializes a JSON string produced by [toJson], returning `null` on malformed input.
         */
        fun fromJson(json: String?): BroadcastAnnouncementPayload? {
            if (json.isNullOrBlank()) return null
            return runCatching {
                val obj = JSONObject(json)
                val announcementId = obj.optString(KEY_ANNOUNCEMENT_ID, "").trim()
                if (announcementId.isEmpty()) return null

                val title = obj.optString(KEY_TITLE, "").trim()
                val message = obj.optString(KEY_MESSAGE, "").trim()
                val sanitizedUrl = BroadcastUrlValidator.sanitizeHttpsUrl(
                    obj.optString(KEY_URL, "").takeIf { it.isNotBlank() }
                )
                val parsedAction = NotificationActionType.fromKey(
                    obj.optString(KEY_ACTION_TYPE, "").takeIf { it.isNotBlank() }
                )
                val resolvedAction = when {
                    parsedAction == NotificationActionType.OPEN_URL && sanitizedUrl == null ->
                        NotificationActionType.NONE
                    parsedAction == NotificationActionType.NONE && sanitizedUrl != null ->
                        NotificationActionType.OPEN_URL
                    else -> parsedAction
                }
                val ctaLabel = obj.optString(KEY_CTA_LABEL, "").trim().takeIf { it.isNotEmpty() }
                val direct = obj.optBoolean(KEY_DIRECT, false)

                BroadcastAnnouncementPayload(
                    announcementId = announcementId,
                    title = title,
                    message = message,
                    actionType = resolvedAction,
                    url = sanitizedUrl,
                    ctaLabel = ctaLabel,
                    direct = direct
                )
            }.onFailure { error ->
                Timber.tag(TAG).w(error, "Failed parsing BroadcastAnnouncementPayload JSON")
            }.getOrNull()
        }
    }
}
