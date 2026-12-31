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
        assertEquals(AdbPairingNotificationFactory.PAIRING_CONVERSATION_SHORTCUT_ID, spec.shortcutId)
        assertEquals(android.text.InputType.TYPE_CLASS_NUMBER, spec.remoteInputType)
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

    @Test
    fun resolvePairingPromptRenderPlan_includesRemoteInputOnlyForValidPortAndAllowedSubmit() {
        val readyWithShortcut = AdbPairingNotificationFactory.resolvePairingPromptRenderPlan(
            capturedPairingPort = 37123,
            allowNotificationSubmit = true,
            shortcutReady = true
        )
        assertEquals(AdbPairingNotificationFactory.PairingPromptRenderMode.INLINE_REMOTE_INPUT, readyWithShortcut.mode)
        assertTrue(readyWithShortcut.includesRemoteInput)
        assertEquals(PairingCodeReceiver.EXTRA_PAIRING_CODE, readyWithShortcut.remoteInputKey)
        assertTrue(readyWithShortcut.usesMessagingStyle)
        assertTrue(readyWithShortcut.attachesShortcutId)
        assertEquals(NotificationCompat.PRIORITY_MAX, readyWithShortcut.priority)

        val readyWithoutShortcut = AdbPairingNotificationFactory.resolvePairingPromptRenderPlan(
            capturedPairingPort = 37123,
            allowNotificationSubmit = true,
            shortcutReady = false
        )
        assertEquals(AdbPairingNotificationFactory.PairingPromptRenderMode.INLINE_REMOTE_INPUT, readyWithoutShortcut.mode)
        assertTrue(readyWithoutShortcut.includesRemoteInput)
        assertEquals(PairingCodeReceiver.EXTRA_PAIRING_CODE, readyWithoutShortcut.remoteInputKey)
        assertTrue(readyWithoutShortcut.usesMessagingStyle)
        assertFalse(readyWithoutShortcut.attachesShortcutId)
        assertEquals(NotificationCompat.PRIORITY_MAX, readyWithoutShortcut.priority)

        val missingPort = AdbPairingNotificationFactory.resolvePairingPromptRenderPlan(
            capturedPairingPort = 0,
            allowNotificationSubmit = true,
            shortcutReady = true
        )
        assertEquals(AdbPairingNotificationFactory.PairingPromptRenderMode.MISSING_PORT_REOPEN, missingPort.mode)
        assertFalse(missingPort.includesRemoteInput)
        assertEquals(null, missingPort.remoteInputKey)
        assertFalse(missingPort.attachesShortcutId)

        val ackRequired = AdbPairingNotificationFactory.resolvePairingPromptRenderPlan(
            capturedPairingPort = 37123,
            allowNotificationSubmit = false,
            shortcutReady = true
        )
        assertEquals(AdbPairingNotificationFactory.PairingPromptRenderMode.DANGER_ACK_REQUIRED, ackRequired.mode)
        assertFalse(ackRequired.includesRemoteInput)
        assertEquals(null, ackRequired.remoteInputKey)
        assertFalse(ackRequired.attachesShortcutId)
    }

    @Test
    fun ensurePairingConversationShortcutWithPusher_doesNotCacheWhenPushReturnsFalse() {
        AdbPairingNotificationFactory.clearShortcutCacheForTest()
        val key = "test_shortcut|Hisn"

        var pushAttempts = 0
        val firstResult = AdbPairingNotificationFactory.ensurePairingConversationShortcutWithPusher(key) {
            pushAttempts++
            false
        }
        assertFalse(firstResult)
        assertFalse(AdbPairingNotificationFactory.isShortcutCachedForTest(key))
        assertEquals(1, pushAttempts)

        val secondResult = AdbPairingNotificationFactory.ensurePairingConversationShortcutWithPusher(key) {
            pushAttempts++
            true
        }
        assertTrue(secondResult)
        assertTrue(AdbPairingNotificationFactory.isShortcutCachedForTest(key))
        assertEquals(2, pushAttempts)

        val thirdResult = AdbPairingNotificationFactory.ensurePairingConversationShortcutWithPusher(key) {
            pushAttempts++
            false
        }
        assertTrue("Cached shortcut must return true without re-pushing", thirdResult)
        assertEquals(2, pushAttempts)
        AdbPairingNotificationFactory.clearShortcutCacheForTest()
    }

    @Test
    fun u09_discoveryDeniedOrMissingPort_usesManualEntryActionAndDropsRemoteInput() {
        val deniedPromptPlan = AdbPairingNotificationFactory.resolvePairingPromptRenderPlan(
            capturedPairingPort = 37123,
            allowNotificationSubmit = true,
            shortcutReady = true,
            discoveryDeniedOrUnavailable = true
        )
        assertEquals(AdbPairingNotificationFactory.PairingPromptRenderMode.MISSING_PORT_REOPEN, deniedPromptPlan.mode)
        assertFalse(deniedPromptPlan.includesRemoteInput)
        assertTrue(deniedPromptPlan.includesManualEntryAction)

        val guideDeniedPlan = AdbPairingNotificationFactory.resolveGuideNotificationPlan(
            isWirelessAdbOn = true,
            isDiscoveryDeniedOrUnavailable = true,
            showReopenPromptAction = true
        )
        assertTrue(guideDeniedPlan.includesManualEntryAction)
        assertTrue(guideDeniedPlan.usesDiscoveryDeniedCopy)
        assertFalse(guideDeniedPlan.includesReopenPromptAction)

        val guideNormalPlan = AdbPairingNotificationFactory.resolveGuideNotificationPlan(
            isWirelessAdbOn = true,
            isDiscoveryDeniedOrUnavailable = false,
            showReopenPromptAction = true
        )
        assertFalse(guideNormalPlan.includesManualEntryAction)
        assertFalse(guideNormalPlan.usesDiscoveryDeniedCopy)
        assertTrue(guideNormalPlan.includesReopenPromptAction)
    }
}
