package com.drmohammed.antiporn.provisioning.service

import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessAdbRequestRoutingTest {

    @Test
    fun distinctActionsAndRequestCodesPerMode() {
        val doAction = AdbPairingNotificationService.submitActionForMode(WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
        val silentAction = AdbPairingNotificationService.submitActionForMode(WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
        assertNotEquals(doAction, silentAction)

        val doCode = AdbPairingNotificationService.replyRequestCodeForMode(WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
        val silentCode = AdbPairingNotificationService.replyRequestCodeForMode(WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
        assertEquals(NotificationRegistry.REQUEST_CODE_PAIRING_REPLY, doCode)
        assertEquals(NotificationRegistry.REQUEST_CODE_PAIRING_REPLY_SILENT_UPGRADE, silentCode)
        assertNotEquals(doCode, silentCode)
    }

    @Test
    fun validateReply_acceptsExactMatchingModeActionAndToken() {
        val doDecision = WirelessAdbRequestRouter.validateReply(
            action = AdbPairingNotificationService.ACTION_SUBMIT_PAIRING_CODE,
            intentFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            intentAttemptToken = "do-tok-1",
            liveFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            liveAttemptToken = "do-tok-1"
        )
        assertEquals(
            WirelessAdbRequestRouter.ReplyDecision.Accept(WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING),
            doDecision
        )

        val silentDecision = WirelessAdbRequestRouter.validateReply(
            action = AdbPairingNotificationService.ACTION_SUBMIT_SILENT_UPGRADE_CODE,
            intentFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            intentAttemptToken = "sil-tok-2",
            liveFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            liveAttemptToken = "sil-tok-2"
        )
        assertEquals(
            WirelessAdbRequestRouter.ReplyDecision.Accept(WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE),
            silentDecision
        )
    }

    @Test
    fun validateReply_rejectsMissingOrUnknownModeNeverFallingBackToDeviceOwner() {
        val missing = WirelessAdbRequestRouter.validateReply(
            action = AdbPairingNotificationService.ACTION_SUBMIT_PAIRING_CODE,
            intentFlowMode = null,
            intentAttemptToken = "tok-1",
            liveFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            liveAttemptToken = "tok-1"
        )
        assertEquals(
            WirelessAdbRequestRouter.ReplyDecision.Reject(WirelessAdbRequestRouter.RejectReason.MISSING_OR_UNKNOWN_MODE),
            missing
        )
        assertNull(WirelessAdbFlowMode.fromIntentOrNull(null))
    }

    @Test
    fun validateReply_rejectsModeSwitchBothDirectionsAndStaleTokens() {
        // DO reply arriving while Silent Upgrade is live
        val doIntoSilent = WirelessAdbRequestRouter.validateReply(
            action = AdbPairingNotificationService.ACTION_SUBMIT_PAIRING_CODE,
            intentFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            intentAttemptToken = "do-tok-1",
            liveFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            liveAttemptToken = "sil-tok-2"
        )
        assertEquals(
            WirelessAdbRequestRouter.ReplyDecision.Reject(WirelessAdbRequestRouter.RejectReason.MODE_MISMATCH),
            doIntoSilent
        )

        // Silent Upgrade reply arriving while DO is live
        val silentIntoDo = WirelessAdbRequestRouter.validateReply(
            action = AdbPairingNotificationService.ACTION_SUBMIT_SILENT_UPGRADE_CODE,
            intentFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            intentAttemptToken = "sil-tok-2",
            liveFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            liveAttemptToken = "do-tok-3"
        )
        assertEquals(
            WirelessAdbRequestRouter.ReplyDecision.Reject(WirelessAdbRequestRouter.RejectReason.MODE_MISMATCH),
            silentIntoDo
        )

        // Action / mode mismatch
        val actionMismatch = WirelessAdbRequestRouter.validateReply(
            action = AdbPairingNotificationService.ACTION_SUBMIT_PAIRING_CODE,
            intentFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            intentAttemptToken = "sil-tok-2",
            liveFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            liveAttemptToken = "sil-tok-2"
        )
        assertEquals(
            WirelessAdbRequestRouter.ReplyDecision.Reject(WirelessAdbRequestRouter.RejectReason.ACTION_MODE_MISMATCH),
            actionMismatch
        )

        // Stale or blank token in same mode
        val staleToken = WirelessAdbRequestRouter.validateReply(
            action = AdbPairingNotificationService.ACTION_SUBMIT_SILENT_UPGRADE_CODE,
            intentFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            intentAttemptToken = "old-token",
            liveFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            liveAttemptToken = "new-token"
        )
        assertEquals(
            WirelessAdbRequestRouter.ReplyDecision.Reject(WirelessAdbRequestRouter.RejectReason.MISSING_OR_STALE_TOKEN),
            staleToken
        )

        val blankLiveToken = WirelessAdbRequestRouter.validateReply(
            action = AdbPairingNotificationService.ACTION_SUBMIT_PAIRING_CODE,
            intentFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            intentAttemptToken = "tok-1",
            liveFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            liveAttemptToken = ""
        )
        assertTrue(blankLiveToken is WirelessAdbRequestRouter.ReplyDecision.Reject)
    }

    @Test
    fun resolveRejectedReplyTargetMode_preservesSilentModeWhenNoLiveSession() {
        assertEquals(
            WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            WirelessAdbRequestRouter.resolveRejectedReplyTargetMode(
                intentFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                liveFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                liveAttemptToken = ""
            )
        )
        // When a live session exists, keep routing to liveFlowMode.
        assertEquals(
            WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            WirelessAdbRequestRouter.resolveRejectedReplyTargetMode(
                intentFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                liveFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                liveAttemptToken = "active-do-token"
            )
        )
        // Unknown intent mode falls back safely to liveFlowMode.
        assertEquals(
            WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            WirelessAdbRequestRouter.resolveRejectedReplyTargetMode(
                intentFlowMode = null,
                liveFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                liveAttemptToken = ""
            )
        )
    }

    @Test
    fun shouldStopServiceForOwner_allowsStoppingSilentUpgradeWhileDeviceOwnerIsActive() {
        assertTrue(
            AdbPairingNotificationService.shouldStopServiceForOwner(
                isDeviceOwner = true,
                activeFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                expectedMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                isServicePromoting = false,
                isExternalPromotionActive = false
            )
        )
        // Device Owner provisioning mode still refuses stop once DO is active.
        assertEquals(
            false,
            AdbPairingNotificationService.shouldStopServiceForOwner(
                isDeviceOwner = true,
                activeFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                expectedMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                isServicePromoting = false,
                isExternalPromotionActive = false
            )
        )
        // Cannot stop the other mode or while a promotion is active.
        assertEquals(
            false,
            AdbPairingNotificationService.shouldStopServiceForOwner(
                isDeviceOwner = true,
                activeFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                expectedMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                isServicePromoting = false,
                isExternalPromotionActive = false
            )
        )
        assertEquals(
            false,
            AdbPairingNotificationService.shouldStopServiceForOwner(
                isDeviceOwner = true,
                activeFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                expectedMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                isServicePromoting = true,
                isExternalPromotionActive = false
            )
        )
    }

    @Test
    fun staleReplyReopenNotificationId_isDistinctFromPairingPromptAndFgsIds() {
        assertNotEquals(
            NotificationRegistry.EVENT_STALE_PAIRING_REPLY_ID,
            AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID
        )
        assertNotEquals(
            NotificationRegistry.EVENT_STALE_PAIRING_REPLY_ID,
            NotificationRegistry.ADB_PAIRING_ID
        )
        assertNotEquals(
            NotificationRegistry.EVENT_STALE_PAIRING_REPLY_ID,
            NotificationRegistry.EVENT_DEV_OPTIONS_REVIEW_ID
        )
        assertNotEquals(
            NotificationRegistry.REQUEST_CODE_REOPEN_DEVICE_OWNER,
            NotificationRegistry.REQUEST_CODE_PROVISIONING_FAILURE
        )
        assertNotEquals(
            NotificationRegistry.REQUEST_CODE_BUSY_DEVICE_OWNER,
            NotificationRegistry.REQUEST_CODE_PAIRING_REPLY
        )
        assertNotEquals(
            NotificationRegistry.REQUEST_CODE_PARTIAL_SUCCESS,
            NotificationRegistry.REQUEST_CODE_PROVISIONING_SUCCESS
        )
    }

    @Test
    fun stopIfOwnedBy_cancelsPendingUnboundStartOnlyForMatchingOwnerMode() {
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun getSystemService(name: String): Any? = null
        }
        val prevInstance = AdbPairingServiceController.activeInstance
        val prevCount = AdbPairingServiceController.pendingStartCount.get()
        val prevStopFlag = AdbPairingServiceController.pendingStopBeforeBind
        val prevMode = AdbPairingServiceController.pendingStartFlowMode
        try {
            AdbPairingServiceController.activeInstance = null
            AdbPairingServiceController.pendingStartCount.set(1)
            AdbPairingServiceController.pendingStopBeforeBind = false
            AdbPairingServiceController.pendingStartFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE

            // Other mode must NOT cancel pending Silent Upgrade start.
            assertEquals(
                false,
                AdbPairingServiceController.stopIfOwnedBy(ctx, WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING)
            )
            assertEquals(false, AdbPairingServiceController.pendingStopBeforeBind)

            // Matching owner mode MUST arm pendingStopBeforeBind so onCreate/onStartCommand self-stops.
            assertTrue(
                AdbPairingServiceController.stopIfOwnedBy(ctx, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
            )
            assertTrue(AdbPairingServiceController.pendingStopBeforeBind)
        } finally {
            AdbPairingServiceController.activeInstance = prevInstance
            AdbPairingServiceController.pendingStartCount.set(prevCount)
            AdbPairingServiceController.pendingStopBeforeBind = prevStopFlag
            AdbPairingServiceController.pendingStartFlowMode = prevMode
        }
    }

    @Test
    fun u08_u09_validateLivePairingSubmission_rejectsLostOrChangedPortAndAcceptsMatchingLivePort() {
        // 1. Live pairing port disappeared before submit (even if Intent still carries old port and token)
        val lostPort = WirelessAdbRequestRouter.validateLivePairingSubmission(
            action = AdbPairingNotificationService.ACTION_SUBMIT_PAIRING_CODE,
            intentFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            intentAttemptToken = "tok-live-1",
            intentPairingPort = 37123,
            liveFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            liveAttemptToken = "tok-live-1",
            livePairingPort = 0
        )
        assertEquals(
            WirelessAdbRequestRouter.ReplyDecision.Reject(WirelessAdbRequestRouter.RejectReason.MISSING_LIVE_PAIRING_PORT),
            lostPort
        )

        // 2. Old reply arrives after a new pairing dialog opened with a different live port
        val changedPort = WirelessAdbRequestRouter.validateLivePairingSubmission(
            action = AdbPairingNotificationService.ACTION_SUBMIT_PAIRING_CODE,
            intentFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            intentAttemptToken = "tok-live-1",
            intentPairingPort = 37123,
            liveFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            liveAttemptToken = "tok-live-1",
            livePairingPort = 37999
        )
        assertEquals(
            WirelessAdbRequestRouter.ReplyDecision.Reject(WirelessAdbRequestRouter.RejectReason.PAIRING_PORT_MISMATCH),
            changedPort
        )

        // 3. Port lost during async danger-ack check (token invalidated on service lost)
        val invalidatedDuringAck = WirelessAdbRequestRouter.validateLivePairingSubmission(
            action = AdbPairingNotificationService.ACTION_SUBMIT_PAIRING_CODE,
            intentFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            intentAttemptToken = "tok-live-1",
            intentPairingPort = 37123,
            liveFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            liveAttemptToken = "",
            livePairingPort = 0
        )
        assertEquals(
            WirelessAdbRequestRouter.ReplyDecision.Reject(WirelessAdbRequestRouter.RejectReason.MISSING_OR_STALE_TOKEN),
            invalidatedDuringAck
        )

        // 4. Exact matching live pairing port, mode, action, and token succeeds
        val valid = WirelessAdbRequestRouter.validateLivePairingSubmission(
            action = AdbPairingNotificationService.ACTION_SUBMIT_SILENT_UPGRADE_CODE,
            intentFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            intentAttemptToken = "sil-live-2",
            intentPairingPort = 37555,
            liveFlowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            liveAttemptToken = "sil-live-2",
            livePairingPort = 37555
        )
        assertEquals(
            WirelessAdbRequestRouter.ReplyDecision.Accept(WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE),
            valid
        )
    }

    @Test
    fun finalReview_c3_idleServiceManualFallbackUsesSurvivingNotificationIdDistinctFrom9902() {
        val activeId = AdbPairingOutcomeDispatcher.resolveManualFallbackNotificationId(surviveServiceStop = false)
        val survivingId = AdbPairingOutcomeDispatcher.resolveManualFallbackNotificationId(surviveServiceStop = true)
        assertEquals(AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID, activeId)
        assertEquals(NotificationRegistry.EVENT_STALE_PAIRING_REPLY_ID, survivingId)
        assertNotEquals(
            "Manual fallback posted before stopping an idle service must survive cancelling 9902",
            AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
            survivingId
        )
    }
}
