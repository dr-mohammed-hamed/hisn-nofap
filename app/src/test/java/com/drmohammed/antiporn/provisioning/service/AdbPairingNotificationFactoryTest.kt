package com.drmohammed.antiporn.provisioning.service

import androidx.core.app.NotificationCompat
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [AdbPairingNotificationFactory.pairingPromptNotificationSpec] and
 * [AdbPairingNotificationFactory.resolvePromptTimestampMs].
 * (Robolectric is not configured in this repository; full Notification object rendering and
 * Samsung One UI inline-reply behavior require on-device verification.)
 */
class AdbPairingNotificationFactoryTest {

    @Test
    fun pairingPromptNotificationSpec_usesDistinctNonGroupMessagingStyleWithDeleteIntent() {
        val spec = AdbPairingNotificationFactory.pairingPromptNotificationSpec()

        assertFalse("Pairing prompt must be non-ongoing so One UI keeps inline reply expanded", spec.ongoing)
        assertFalse("Pairing prompt must not auto-cancel on touch", spec.autoCancel)
        assertFalse("Pairing prompt must not be marked as a group conversation", spec.groupConversation)
        assertTrue("Pairing prompt must attach deleteIntent for swipe-dismiss recovery", spec.hasDeleteIntent)
        assertNotEquals(
            "MessagingStyle local user and sender must be distinct Person keys",
            spec.localUserKey,
            spec.senderKey
        )
        assertEquals(NotificationCompat.PRIORITY_MAX, spec.priority)
        assertEquals(NotificationCompat.CATEGORY_MESSAGE, spec.category)
        assertEquals(PairingCodeReceiver.EXTRA_PAIRING_CODE, spec.remoteInputKey)
        assertEquals("hisn_adb_pairing_prompt", spec.senderKey)
    }

    @Test
    fun resolvePromptTimestampMs_reusesTimestampForAlertOnceRefreshOfSameAttempt() {
        val initial = AdbPairingNotificationFactory.resolvePromptTimestampMs(
            attemptToken = "token-1",
            alertOnce = false,
            nowMs = 1_000L
        )
        val refreshedSameAttempt = AdbPairingNotificationFactory.resolvePromptTimestampMs(
            attemptToken = "token-1",
            alertOnce = true,
            nowMs = 5_000L
        )
        val newAttempt = AdbPairingNotificationFactory.resolvePromptTimestampMs(
            attemptToken = "token-2",
            alertOnce = true,
            nowMs = 9_000L
        )
        val realertSameAttempt = AdbPairingNotificationFactory.resolvePromptTimestampMs(
            attemptToken = "token-2",
            alertOnce = false,
            nowMs = 12_000L
        )

        assertEquals(1_000L, initial)
        assertEquals(1_000L, refreshedSameAttempt)
        assertEquals(9_000L, newAttempt)
        assertEquals(12_000L, realertSameAttempt)
    }
}
