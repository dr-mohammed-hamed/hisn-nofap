package com.drmohammed.antiporn.provisioning

import android.app.NotificationManager
import android.os.Build
import com.drmohammed.antiporn.provisioning.engine.NotificationBlockReason
import com.drmohammed.antiporn.provisioning.engine.NotificationDiagnosticSnapshot
import com.drmohammed.antiporn.provisioning.engine.NotificationReadiness
import com.drmohammed.antiporn.provisioning.engine.ProvisioningNotificationHealthChecker
import org.junit.Assert.assertEquals
import org.junit.Test

class ProvisioningNotificationHealthCheckerTest {

    @Test
    fun `evaluate returns POST_PERMISSION_DENIED on API 33 plus when permission is denied even if channel importance is HIGH`() {
        val result = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.TIRAMISU,
            isPostGranted = false,
            areNotificationsEnabled = true,
            channelImportance = NotificationManager.IMPORTANCE_HIGH,
            isChannelGroupBlocked = false
        )

        assertEquals(
            NotificationReadiness.Blocked(NotificationBlockReason.POST_PERMISSION_DENIED),
            result
        )
    }

    @Test
    fun `evaluate returns Ready below API 33 when isPostGranted is false and notifications are enabled with HIGH importance`() {
        val result = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.S_V2,
            isPostGranted = false,
            areNotificationsEnabled = true,
            channelImportance = NotificationManager.IMPORTANCE_HIGH,
            isChannelGroupBlocked = false
        )

        assertEquals(NotificationReadiness.Ready, result)
    }

    @Test
    fun `evaluate returns APP_NOTIFICATIONS_DISABLED when app notifications are disabled`() {
        val result = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.TIRAMISU,
            isPostGranted = true,
            areNotificationsEnabled = false,
            channelImportance = NotificationManager.IMPORTANCE_HIGH,
            isChannelGroupBlocked = false
        )

        assertEquals(
            NotificationReadiness.Blocked(NotificationBlockReason.APP_NOTIFICATIONS_DISABLED),
            result
        )
    }

    @Test
    fun `evaluate returns CHANNEL_BLOCKED on API 26 plus when channel importance is null or IMPORTANCE_NONE`() {
        val nullChannelResult = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.O,
            isPostGranted = true,
            areNotificationsEnabled = true,
            channelImportance = null,
            isChannelGroupBlocked = false
        )
        assertEquals(
            NotificationReadiness.Blocked(NotificationBlockReason.CHANNEL_BLOCKED),
            nullChannelResult
        )

        val noneImportanceResult = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.O,
            isPostGranted = true,
            areNotificationsEnabled = true,
            channelImportance = NotificationManager.IMPORTANCE_NONE,
            isChannelGroupBlocked = false
        )
        assertEquals(
            NotificationReadiness.Blocked(NotificationBlockReason.CHANNEL_BLOCKED),
            noneImportanceResult
        )
    }

    @Test
    fun `evaluate returns CHANNEL_GROUP_BLOCKED on API 26 plus when channel group is blocked`() {
        val result = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.O,
            isPostGranted = true,
            areNotificationsEnabled = true,
            channelImportance = NotificationManager.IMPORTANCE_HIGH,
            isChannelGroupBlocked = true
        )

        assertEquals(
            NotificationReadiness.Blocked(NotificationBlockReason.CHANNEL_GROUP_BLOCKED),
            result
        )
    }

    @Test
    fun `evaluate returns HEADS_UP_DOWNGRADED on API 26 plus when importance is DEFAULT or LOW`() {
        val defaultResult = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.O,
            isPostGranted = true,
            areNotificationsEnabled = true,
            channelImportance = NotificationManager.IMPORTANCE_DEFAULT,
            isChannelGroupBlocked = false
        )
        assertEquals(
            NotificationReadiness.Blocked(NotificationBlockReason.HEADS_UP_DOWNGRADED),
            defaultResult
        )

        val lowResult = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.O,
            isPostGranted = true,
            areNotificationsEnabled = true,
            channelImportance = NotificationManager.IMPORTANCE_LOW,
            isChannelGroupBlocked = false
        )
        assertEquals(
            NotificationReadiness.Blocked(NotificationBlockReason.HEADS_UP_DOWNGRADED),
            lowResult
        )
    }

    @Test
    fun `evaluate returns Ready on API 26 plus when all notification checks pass`() {
        val result = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.O,
            isPostGranted = true,
            areNotificationsEnabled = true,
            channelImportance = NotificationManager.IMPORTANCE_HIGH,
            isChannelGroupBlocked = false
        )

        assertEquals(NotificationReadiness.Ready, result)
    }

    @Test
    fun `evaluate returns DND_ACTIVE on API 23 plus when interruption filter restricts notifications`() {
        val priorityResult = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.M,
            isPostGranted = true,
            areNotificationsEnabled = true,
            channelImportance = NotificationManager.IMPORTANCE_HIGH,
            isChannelGroupBlocked = false,
            interruptionFilter = NotificationManager.INTERRUPTION_FILTER_PRIORITY
        )
        assertEquals(
            NotificationReadiness.Blocked(NotificationBlockReason.DND_ACTIVE),
            priorityResult
        )

        val noneResult = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.TIRAMISU,
            isPostGranted = true,
            areNotificationsEnabled = true,
            channelImportance = NotificationManager.IMPORTANCE_HIGH,
            isChannelGroupBlocked = false,
            interruptionFilter = NotificationManager.INTERRUPTION_FILTER_NONE
        )
        assertEquals(
            NotificationReadiness.Blocked(NotificationBlockReason.DND_ACTIVE),
            noneResult
        )
    }

    @Test
    fun `evaluate returns Ready below API 23 even if interruption filter is non-all`() {
        val result = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.LOLLIPOP_MR1,
            isPostGranted = true,
            areNotificationsEnabled = true,
            channelImportance = NotificationManager.IMPORTANCE_HIGH,
            isChannelGroupBlocked = false,
            interruptionFilter = NotificationManager.INTERRUPTION_FILTER_NONE
        )
        assertEquals(NotificationReadiness.Ready, result)
    }

    @Test
    fun `evaluate returns Ready when interruption filter is UNKNOWN`() {
        val result = ProvisioningNotificationHealthChecker.evaluate(
            sdkInt = Build.VERSION_CODES.TIRAMISU,
            isPostGranted = true,
            areNotificationsEnabled = true,
            channelImportance = NotificationManager.IMPORTANCE_HIGH,
            isChannelGroupBlocked = false,
            interruptionFilter = NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        )
        assertEquals(NotificationReadiness.Ready, result)
    }

    @Test
    fun `readinessTag returns READY for Ready and reason name for Blocked`() {
        val readySnapshot = NotificationDiagnosticSnapshot(
            areNotificationsEnabled = true,
            isPostNotificationsGranted = true,
            channelImportance = NotificationManager.IMPORTANCE_HIGH,
            isChannelGroupBlocked = false,
            readiness = NotificationReadiness.Ready
        )
        assertEquals("READY", readySnapshot.readinessTag())

        for (reason in NotificationBlockReason.entries) {
            val blockedSnapshot = NotificationDiagnosticSnapshot(
                areNotificationsEnabled = false,
                isPostNotificationsGranted = false,
                channelImportance = NotificationManager.IMPORTANCE_DEFAULT,
                isChannelGroupBlocked = false,
                readiness = NotificationReadiness.Blocked(reason)
            )
            assertEquals(reason.name, blockedSnapshot.readinessTag())
        }
    }

    @Test
    fun `snapshot default isMobileDataAlwaysOn false preserves backward compatibility`() {
        val snapshot = NotificationDiagnosticSnapshot(
            areNotificationsEnabled = true,
            isPostNotificationsGranted = true,
            channelImportance = NotificationManager.IMPORTANCE_HIGH,
            isChannelGroupBlocked = false,
            readiness = NotificationReadiness.Ready
        )
        assertEquals(false, snapshot.isMobileDataAlwaysOn)
    }
}
