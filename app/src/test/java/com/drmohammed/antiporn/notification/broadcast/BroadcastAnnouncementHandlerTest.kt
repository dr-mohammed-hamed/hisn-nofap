package com.drmohammed.antiporn.notification.broadcast

import android.content.Intent
import com.drmohammed.antiporn.notification.model.NotificationActionType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BroadcastAnnouncementHandlerTest {

    // -------------------------------------------------------------------------
    // BroadcastUrlValidator.sanitizeHttpsUrl
    // -------------------------------------------------------------------------

    @Test
    fun sanitizeHttpsUrl_acceptsValidHttpsUrlWithQuery() {
        val url = "https://example.com/support?ref=hisn"
        assertEquals(url, BroadcastUrlValidator.sanitizeHttpsUrl(url))
    }

    @Test
    fun sanitizeHttpsUrl_normalizesUppercaseScheme() {
        assertEquals(
            "https://Example.COM/path",
            BroadcastUrlValidator.sanitizeHttpsUrl("HTTPS://Example.COM/path")
        )
        assertEquals(
            "https://example.com/trimmed",
            BroadcastUrlValidator.sanitizeHttpsUrl("  HtTpS://example.com/trimmed  ")
        )
    }

    @Test
    fun sanitizeHttpsUrl_rejectsUnsafeSchemesBlankControlCharsAndOverlongUrls() {
        assertNull(BroadcastUrlValidator.sanitizeHttpsUrl("http://example.com/support"))
        assertNull(BroadcastUrlValidator.sanitizeHttpsUrl("javascript:alert(1)"))
        assertNull(BroadcastUrlValidator.sanitizeHttpsUrl("file:///etc/passwd"))
        assertNull(
            BroadcastUrlValidator.sanitizeHttpsUrl(
                "intent://scan/#Intent;scheme=zxing;package=com.google.zxing.client.android;end"
            )
        )
        assertNull(BroadcastUrlValidator.sanitizeHttpsUrl(null))
        assertNull(BroadcastUrlValidator.sanitizeHttpsUrl(""))
        assertNull(BroadcastUrlValidator.sanitizeHttpsUrl("   \t\n  "))
        assertNull(BroadcastUrlValidator.sanitizeHttpsUrl("https://example.com/a b"))
        assertNull(BroadcastUrlValidator.sanitizeHttpsUrl("https://example.com/\u0007bell"))
        assertNull(BroadcastUrlValidator.sanitizeHttpsUrl("https:///no-host"))

        val overlong = "https://example.com/" + "a".repeat(2040)
        assertTrue(overlong.length > 2048)
        assertNull(BroadcastUrlValidator.sanitizeHttpsUrl(overlong))
    }

    // -------------------------------------------------------------------------
    // BroadcastAnnouncementPayload JSON round-trip & sanitization
    // -------------------------------------------------------------------------

    @Test
    fun payload_toJsonAndFromJson_roundTripPreservesAllFields() {
        val original = BroadcastAnnouncementPayload(
            announcementId = "ann_2026_01",
            title = "Important Update",
            message = "Please review the new protection guide.",
            actionType = NotificationActionType.OPEN_URL,
            url = "https://example.com/guide?lang=ar",
            ctaLabel = "Read Guide",
            direct = true
        )

        val restored = BroadcastAnnouncementPayload.fromJson(original.toJson())
        assertEquals(original, restored)
    }

    @Test
    fun payload_fromJson_stripsInvalidUrlsAndDowngradesOpenUrlAction() {
        val rawJson = JSONObject().apply {
            put("announcement_id", "ann_bad_url")
            put("title", "Notice")
            put("message", "Tap for details")
            put("action_type", NotificationActionType.OPEN_URL.key)
            put("url", "javascript:alert(1)")
            put("cta_label", "Open")
            put("direct", false)
        }.toString()

        val parsed = BroadcastAnnouncementPayload.fromJson(rawJson)
        assertNotNull(parsed)
        assertNull(parsed!!.url)
        assertEquals(NotificationActionType.NONE, parsed.actionType)

        val httpJson = JSONObject().apply {
            put("announcement_id", "ann_http_url")
            put("title", "Waqf")
            put("message", "Support")
            put("action_type", NotificationActionType.OPEN_WAQF_SUPPORT.key)
            put("url", "http://insecure.example.com")
        }.toString()

        val waqfParsed = BroadcastAnnouncementPayload.fromJson(httpJson)
        assertNotNull(waqfParsed)
        assertNull(waqfParsed!!.url)
        assertEquals(NotificationActionType.OPEN_WAQF_SUPPORT, waqfParsed.actionType)
    }

    // -------------------------------------------------------------------------
    // BroadcastAnnouncementHandler.isBroadcastMessage
    // -------------------------------------------------------------------------

    @Test
    fun isBroadcastMessage_returnsFalseForSystemActionsEvenWithNotificationPayload() {
        val systemActions = listOf(
            "POLICY_UPDATE",
            "APPROVAL_RESPONSE",
            "OTA_CHECK_UPDATE",
            "TRIGGER_OTA_UPDATE"
        )

        for (action in systemActions) {
            assertFalse(
                "Expected false for system action $action without notification",
                BroadcastAnnouncementHandler.isBroadcastMessage(
                    data = mapOf(BroadcastAnnouncementHandler.KEY_ACTION to action),
                    hasNotification = false
                )
            )
            assertFalse(
                "Expected false for system action $action even with notification payload",
                BroadcastAnnouncementHandler.isBroadcastMessage(
                    data = mapOf(BroadcastAnnouncementHandler.KEY_ACTION to action),
                    hasNotification = true
                )
            )
        }
    }

    @Test
    fun isBroadcastMessage_returnsTrueForBroadcastActionAndNotificationOnlyMessages() {
        assertTrue(
            BroadcastAnnouncementHandler.isBroadcastMessage(
                data = mapOf(
                    BroadcastAnnouncementHandler.KEY_ACTION to
                        BroadcastAnnouncementHandler.ACTION_BROADCAST_ANNOUNCEMENT
                ),
                hasNotification = false
            )
        )
        assertTrue(
            BroadcastAnnouncementHandler.isBroadcastMessage(
                data = emptyMap(),
                hasNotification = true
            )
        )
        assertFalse(
            BroadcastAnnouncementHandler.isBroadcastMessage(
                data = emptyMap(),
                hasNotification = false
            )
        )
    }

    // -------------------------------------------------------------------------
    // parseFromRemoteMessage, parseFromIntent, clearIntentExtras
    // -------------------------------------------------------------------------

    @Test
    fun parseFromRemoteMessage_parsesOpenWaqfSupportAndOpenUrlFields() {
        val waqfPayload = BroadcastAnnouncementHandler.parseFromRemoteMessage(
            data = mapOf(
                BroadcastAnnouncementHandler.KEY_ACTION to
                    BroadcastAnnouncementHandler.ACTION_BROADCAST_ANNOUNCEMENT,
                BroadcastAnnouncementHandler.KEY_TITLE to "Support Hisn",
                BroadcastAnnouncementHandler.KEY_MESSAGE to "Contribute to the Waqf fund.",
                BroadcastAnnouncementHandler.KEY_ACTION_TYPE to NotificationActionType.OPEN_WAQF_SUPPORT.key,
                BroadcastAnnouncementHandler.KEY_CTA_LABEL to "Support Now",
                BroadcastAnnouncementHandler.KEY_DIRECT to "true",
                BroadcastAnnouncementHandler.KEY_ANNOUNCEMENT_ID to "waqf_001"
            ),
            notificationTitle = null,
            notificationBody = null,
            messageId = "msg_fallback"
        )

        assertNotNull(waqfPayload)
        assertEquals("waqf_001", waqfPayload!!.announcementId)
        assertEquals("Support Hisn", waqfPayload.title)
        assertEquals("Contribute to the Waqf fund.", waqfPayload.message)
        assertEquals(NotificationActionType.OPEN_WAQF_SUPPORT, waqfPayload.actionType)
        assertNull(waqfPayload.url)
        assertEquals("Support Now", waqfPayload.ctaLabel)
        assertTrue(waqfPayload.direct)

        val urlPayload = BroadcastAnnouncementHandler.parseFromRemoteMessage(
            data = mapOf(
                BroadcastAnnouncementHandler.KEY_ACTION to
                    BroadcastAnnouncementHandler.ACTION_BROADCAST_ANNOUNCEMENT,
                BroadcastAnnouncementHandler.KEY_ACTION_TYPE to NotificationActionType.OPEN_URL.key,
                BroadcastAnnouncementHandler.KEY_URL to "HTTPS://Example.COM/news",
                BroadcastAnnouncementHandler.KEY_CTA_LABEL to "Learn More",
                BroadcastAnnouncementHandler.KEY_DIRECT to "false",
                BroadcastAnnouncementHandler.KEY_ANNOUNCEMENT_ID to "url_002"
            ),
            notificationTitle = "News Title",
            notificationBody = "News Body",
            messageId = null
        )

        assertNotNull(urlPayload)
        assertEquals("url_002", urlPayload!!.announcementId)
        assertEquals("News Title", urlPayload.title)
        assertEquals("News Body", urlPayload.message)
        assertEquals(NotificationActionType.OPEN_URL, urlPayload.actionType)
        assertEquals("https://Example.COM/news", urlPayload.url)
        assertEquals("Learn More", urlPayload.ctaLabel)
        assertFalse(urlPayload.direct)
    }

    @Test
    fun parseFromIntent_ignoresHistoryLaunchFlag() {
        val extras = mapOf(
            BroadcastAnnouncementHandler.KEY_ACTION to
                BroadcastAnnouncementHandler.ACTION_BROADCAST_ANNOUNCEMENT,
            BroadcastAnnouncementHandler.KEY_TITLE to "Old Announcement",
            BroadcastAnnouncementHandler.KEY_BODY to "Should not replay from recents",
            BroadcastAnnouncementHandler.KEY_ANNOUNCEMENT_ID to "ann_history"
        )

        val parsedNormal = BroadcastAnnouncementHandler.parseFromIntentExtras(
            flags = 0,
            extras = extras
        )
        assertNotNull(parsedNormal)

        val parsedFromHistory = BroadcastAnnouncementHandler.parseFromIntentExtras(
            flags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY,
            extras = extras
        )
        assertNull(parsedFromHistory)
    }

    @Test
    fun parseFromIntent_and_clearIntentExtras_removesAllBroadcastExtras() {
        val backingExtras = mutableMapOf<String, String?>(
            BroadcastAnnouncementHandler.KEY_GOOGLE_MESSAGE_ID to "g_123",
            BroadcastAnnouncementHandler.KEY_ACTION to
                BroadcastAnnouncementHandler.ACTION_BROADCAST_ANNOUNCEMENT,
            BroadcastAnnouncementHandler.KEY_TITLE to "Launch Title",
            BroadcastAnnouncementHandler.KEY_BODY to "Launch Body",
            BroadcastAnnouncementHandler.KEY_URL to "https://example.com/support?ref=hisn",
            BroadcastAnnouncementHandler.KEY_ACTION_TYPE to NotificationActionType.OPEN_URL.key,
            BroadcastAnnouncementHandler.KEY_CTA_LABEL to "Open Support",
            BroadcastAnnouncementHandler.KEY_DIRECT to "true",
            BroadcastAnnouncementHandler.KEY_ANNOUNCEMENT_ID to "ann_intent_1"
        )

        val intent = TrackingExtrasIntent(backingExtras)

        val initialParsed = BroadcastAnnouncementHandler.parseFromIntentExtras(
            flags = intent.flags,
            extras = backingExtras
        )
        assertNotNull(initialParsed)
        assertEquals("ann_intent_1", initialParsed!!.announcementId)
        assertEquals(NotificationActionType.OPEN_URL, initialParsed.actionType)
        assertEquals("https://example.com/support?ref=hisn", initialParsed.url)
        assertEquals("Open Support", initialParsed.ctaLabel)
        assertTrue(initialParsed.direct)

        BroadcastAnnouncementHandler.clearIntentExtras(intent)

        assertTrue(
            "Expected all broadcast extras to be cleared",
            backingExtras.isEmpty()
        )
        assertNull(
            BroadcastAnnouncementHandler.parseFromIntentExtras(
                flags = intent.flags,
                extras = backingExtras
            )
        )
    }

    @Test
    fun parseFromRemoteMessage_blocksConfusedDeputyActionsAndAllowsSafeBroadcastActions() {
        val disallowedActions = listOf(
            NotificationActionType.OPEN_GUARDIAN_PANEL,
            NotificationActionType.OPEN_APPROVALS_HUB,
            NotificationActionType.APPROVE_LOCAL_DNS_FALLBACK,
            NotificationActionType.LAUNCH_APP,
            NotificationActionType.OPEN_APP_MANAGER,
            NotificationActionType.OPEN_CURFEW
        )

        for (disallowed in disallowedActions) {
            val payload = BroadcastAnnouncementHandler.parseFromRemoteMessage(
                data = mapOf(
                    BroadcastAnnouncementHandler.KEY_ACTION to
                        BroadcastAnnouncementHandler.ACTION_BROADCAST_ANNOUNCEMENT,
                    BroadcastAnnouncementHandler.KEY_TITLE to "Test",
                    BroadcastAnnouncementHandler.KEY_MESSAGE to "Body",
                    BroadcastAnnouncementHandler.KEY_ACTION_TYPE to disallowed.key,
                    BroadcastAnnouncementHandler.KEY_URL to "https://example.com/should-not-override",
                    BroadcastAnnouncementHandler.KEY_DIRECT to "true"
                ),
                notificationTitle = null,
                notificationBody = null,
                messageId = "msg_${disallowed.key}"
            )
            assertNotNull(payload)
            assertEquals(
                "Disallowed broadcast action ${disallowed.key} must map to NONE",
                NotificationActionType.NONE,
                payload!!.actionType
            )
        }

        val otaPayload = BroadcastAnnouncementHandler.parseFromRemoteMessage(
            data = mapOf(
                BroadcastAnnouncementHandler.KEY_ACTION to
                    BroadcastAnnouncementHandler.ACTION_BROADCAST_ANNOUNCEMENT,
                BroadcastAnnouncementHandler.KEY_TITLE to "Update",
                BroadcastAnnouncementHandler.KEY_MESSAGE to "New version available",
                BroadcastAnnouncementHandler.KEY_ACTION_TYPE to NotificationActionType.OPEN_OTA.key
            ),
            notificationTitle = null,
            notificationBody = null,
            messageId = "msg_ota"
        )
        assertNotNull(otaPayload)
        assertEquals(NotificationActionType.OPEN_OTA, otaPayload!!.actionType)
    }

    private class TrackingExtrasIntent(
        private val backingExtras: MutableMap<String, String?>
    ) : Intent() {
        override fun getFlags(): Int = 0

        override fun removeExtra(name: String?) {
            if (name != null) {
                backingExtras.remove(name)
            }
        }
    }
}
