package com.drmohammed.antiporn.provisioning.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.engine.ActivationFailureRouter
import com.drmohammed.antiporn.provisioning.engine.ActivationNextStep
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation
import com.drmohammed.antiporn.provisioning.engine.BlockingSecondaryUser
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.provisioning.engine.PromotionResult
import com.drmohammed.antiporn.provisioning.engine.PromotionFailureReason
import com.drmohammed.antiporn.provisioning.engine.ProvisioningAckStore
import com.drmohammed.antiporn.provisioning.engine.ProvisioningFreezeRecoveryStore
import com.drmohammed.antiporn.provisioning.engine.ProvisioningNotificationHealthChecker
import com.drmohammed.antiporn.provisioning.engine.SilentUpgradePostProcessor
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.drmohammed.antiporn.provisioning.ui.BlockingAccountsPayload
import com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity
import com.drmohammed.antiporn.provisioning.ui.SilentActivationUpgradeActivity
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class OutcomeDispatchContext(
    val context: Context,
    val promptState: AdbPairingPromptState,
    val pairingPort: Int,
    val connectPort: Int,
    val onStopService: () -> Unit,
    val flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
    val allowDirectEnable: Boolean = false,
    val attemptToken: String = ""
)

/**
 * Dispatches promotion outcomes, mDNS port notifications/broadcasts, and error fallbacks
 * for [AdbPairingNotificationService].
 */
internal object AdbPairingOutcomeDispatcher {

    private const val TAG = "AntiPorn_OutcomeDisp"
    private val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val promptGeneration = AtomicLong(0L)
    private val promptNotifyLock = Any()
    private val lastSilentPostResult = AtomicReference<com.drmohammed.antiporn.provisioning.engine.SilentUpgradePostResult?>(null)

    const val EXTRA_POST_UPGRADE_OUTCOME = "extra_post_upgrade_outcome"
    const val EXTRA_FREEZE_LEDGER_PENDING = "extra_freeze_ledger_pending"
    const val EXTRA_PROMPT_DISABLE_DEV_OPTIONS = "extra_prompt_disable_dev_options"
    const val EXTRA_PARTIAL_SUCCESS_MESSAGE = "extra_partial_success_message"
    const val EXTRA_MISSING_WSS = "extra_missing_wss"

    internal fun recordCompletedSilentPostResult(
        result: com.drmohammed.antiporn.provisioning.engine.SilentUpgradePostResult
    ) {
        lastSilentPostResult.set(result)
    }

    internal fun consumeCompletedSilentPostResult(): com.drmohammed.antiporn.provisioning.engine.SilentUpgradePostResult? =
        lastSilentPostResult.getAndSet(null)

    internal fun invalidatePendingPrompt() = synchronized(promptNotifyLock) {
        promptGeneration.incrementAndGet()
    }

    private fun safeNotify(context: Context, notificationId: Int, notification: Notification) {
        try {
            notificationManager(context)?.notify(notificationId, notification)
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "Missing notification permission for id=%d", notificationId)
        }
    }

    fun dispatchPortSnapshot(
        context: Context,
        snapshot: PortPromptSnapshot,
        ports: Pair<Int, Int>,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false,
        attemptToken: String = "",
        discoveryGeneration: Long? = null
    ) {
        Timber.tag(TAG).i("Port state updated: pairingAvailable=${ports.first > 0}, connectAvailable=${ports.second > 0}")
        GlobalContext.getOrNull()?.getOrNull<ActivationCoachStateStore>()?.updateAdbPorts(
            pairingPort = ports.first,
            connectPort = ports.second,
            attemptToken = attemptToken,
            flowMode = flowMode
        )
        broadcastPorts(
            context,
            ports.first,
            ports.second,
            snapshot.unsubmittedPortCaptureCount,
            flowMode = flowMode,
            discoveryGeneration = discoveryGeneration
        )
        if (snapshot.shouldPrompt) {
            notifyPairingPrompt(
                context,
                snapshot.pairingPort,
                snapshot.connectPort,
                alertOnce = false,
                flowMode = flowMode,
                allowDirectEnable = allowDirectEnable,
                attemptToken = attemptToken
            )
            val appCtx = context.applicationContext ?: context
            telemetryScope.launch {
                val diag = ProvisioningNotificationHealthChecker.inspect(appCtx)
                BlackBoxRecorder.recordPairing(
                    context = appCtx,
                    action = "PAIRING_PORT_CAPTURED",
                    isSuccess = true,
                    details = "portAvailable=${snapshot.pairingPort > 0}, notif=${diag.readinessTag()}, postPerm=${diag.isPostNotificationsGranted}, chImp=${diag.channelImportance ?: -1}, attempt=${snapshot.unsubmittedPortCaptureCount}"
                )
            }
        }
    }

    fun dispatchServiceLost(
        context: Context,
        snapshot: ServiceLostSnapshot,
        ports: Pair<Int, Int>,
        connectServiceLost: Boolean = false,
        flowMode: WirelessAdbFlowMode? = null,
        discoveryGeneration: Long? = null
    ) {
        if (snapshot.shouldBroadcast) {
            val coachStore = GlobalContext.getOrNull()?.getOrNull<ActivationCoachStateStore>()
            val preservedToken = if (ports.first > 0) coachStore?.state?.value?.attemptToken.orEmpty() else ""
            coachStore?.updateAdbPorts(
                pairingPort = ports.first,
                connectPort = ports.second,
                attemptToken = preservedToken,
                flowMode = flowMode ?: WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
            )
            broadcastPorts(
                context,
                ports.first,
                ports.second,
                connectServiceLost = connectServiceLost,
                flowMode = flowMode,
                discoveryGeneration = discoveryGeneration
            )
        }
        if (snapshot.shouldCancelPrompt) {
            cancelPairingPromptNotification(context)
        }
    }

    fun dispatchClearSticky(
        context: Context,
        snapshot: ClearStickySnapshot,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false,
        isServicePromoting: Boolean = false,
        attemptToken: String = ""
    ) {
        if (!snapshot.cleared || isServicePromoting || DeviceOwnerPromoter.isPromotionActive) return
        invalidatePendingPrompt()
        if (snapshot.shouldRefreshPrompt) {
            notifyPairingPrompt(
                context = context,
                pairingPort = snapshot.pairingPort,
                connectPort = snapshot.connectPort,
                alertOnce = false,
                flowMode = flowMode,
                allowDirectEnable = allowDirectEnable,
                attemptToken = attemptToken
            )
        } else {
            notificationManager(context)?.cancel(AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID)
        }
    }

    fun notifyGuideStatus(
        context: Context,
        isWirelessAdbOn: Boolean,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        showReopenPromptAction: Boolean = false,
        isDiscoveryDeniedOrUnavailable: Boolean = false,
        allowDirectEnable: Boolean = false
    ) {
        safeNotify(
            context,
            AdbPairingNotificationService.NOTIFICATION_ID,
            AdbPairingNotificationFactory.buildGuideNotification(
                context = context,
                isWirelessAdbOn = isWirelessAdbOn,
                flowMode = flowMode,
                showReopenPromptAction = showReopenPromptAction,
                isDiscoveryDeniedOrUnavailable = isDiscoveryDeniedOrUnavailable,
                allowDirectEnable = allowDirectEnable
            )
        )
    }

    fun notifyDiscoveryDeniedFallback(
        context: Context,
        isWirelessAdbOn: Boolean,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false
    ) {
        invalidatePendingPrompt()
        notifyGuideStatus(
            context = context,
            isWirelessAdbOn = isWirelessAdbOn,
            flowMode = flowMode,
            showReopenPromptAction = false,
            isDiscoveryDeniedOrUnavailable = true,
            allowDirectEnable = allowDirectEnable
        )
        notifyMissingLivePortManualFallback(
            context = context,
            flowMode = flowMode,
            allowDirectEnable = allowDirectEnable,
            discoveryDeniedOrUnavailable = true
        )
    }

    internal fun resolveManualFallbackNotificationId(surviveServiceStop: Boolean): Int =
        if (surviveServiceStop) {
            NotificationRegistry.EVENT_STALE_PAIRING_REPLY_ID
        } else {
            AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID
        }

    fun notifyMissingLivePortManualFallback(
        context: Context,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false,
        discoveryDeniedOrUnavailable: Boolean = false,
        surviveServiceStop: Boolean = false
    ) {
        invalidatePendingPrompt()
        val notificationId = resolveManualFallbackNotificationId(surviveServiceStop)
        safeNotify(
            context,
            notificationId,
            AdbPairingNotificationFactory.buildPairingPromptNotification(
                context = context,
                capturedPairingPort = 0,
                capturedConnectPort = 0,
                alertOnce = false,
                flowMode = flowMode,
                allowDirectEnable = allowDirectEnable,
                canSubmitFromNotif = false,
                discoveryDeniedOrUnavailable = discoveryDeniedOrUnavailable
            )
        )
    }

    fun notifyPairingPrompt(
        context: Context,
        pairingPort: Int,
        connectPort: Int,
        alertOnce: Boolean = false,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false,
        precomputedCanSubmit: Boolean? = null,
        errorHint: String? = null,
        attemptToken: String = ""
    ) {
        val appCtx = context.applicationContext ?: context
        val token = synchronized(promptNotifyLock) { promptGeneration.incrementAndGet() }
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        val resolvedCanSubmit = precomputedCanSubmit ?: when {
            pairingPort !in 1..65535 -> false
            isSilentUpgrade -> true
            ProvisioningAckStore.hasValidAck(appCtx) -> true
            else -> null
        }
        if (resolvedCanSubmit != null) {
            postPairingPromptLocked(
                appCtx = appCtx,
                token = token,
                pairingPort = pairingPort,
                connectPort = connectPort,
                alertOnce = alertOnce,
                flowMode = flowMode,
                allowDirectEnable = allowDirectEnable,
                canSubmit = resolvedCanSubmit,
                errorHint = errorHint,
                attemptToken = attemptToken
            )
            return
        }
        telemetryScope.launch {
            val canSubmit = try {
                !OemProvisioningHelper.requiresPreActivationDangerAck(appCtx) ||
                    ProvisioningAckStore.hasValidAck(appCtx)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed checking pre-activation danger ack for pairing prompt; failing closed")
                false
            }
            withContext(Dispatchers.Main) {
                postPairingPromptLocked(
                    appCtx = appCtx,
                    token = token,
                    pairingPort = pairingPort,
                    connectPort = connectPort,
                    alertOnce = alertOnce,
                    flowMode = flowMode,
                    allowDirectEnable = allowDirectEnable,
                    canSubmit = canSubmit,
                    errorHint = errorHint,
                    attemptToken = attemptToken
                )
            }
        }
    }

    private fun postPairingPromptLocked(
        appCtx: Context,
        token: Long,
        pairingPort: Int,
        connectPort: Int,
        alertOnce: Boolean,
        flowMode: WirelessAdbFlowMode,
        allowDirectEnable: Boolean,
        canSubmit: Boolean,
        errorHint: String?,
        attemptToken: String
    ) = synchronized(promptNotifyLock) {
        if (promptGeneration.get() != token) return@synchronized
        if (DeviceOwnerPromoter.isPromotionActive) return@synchronized
        cancelStaleReplyReopenNotification(appCtx)
        // Do NOT call nm.cancel(PAIRING_PROMPT_NOTIFICATION_ID) before notify():
        // cancel-then-notify causes One UI and HyperOS to swallow the Heads-Up banner.
        // Rely on setOnlyAlertOnce(alertOnce) + fresh timestamp for new ports/attempts.
        safeNotify(
            appCtx,
            AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
            AdbPairingNotificationFactory.buildPairingPromptNotification(
                context = appCtx,
                capturedPairingPort = pairingPort,
                capturedConnectPort = connectPort,
                alertOnce = alertOnce,
                flowMode = flowMode,
                allowDirectEnable = allowDirectEnable,
                canSubmitFromNotif = canSubmit,
                errorHint = errorHint,
                attemptToken = attemptToken
            )
        )
    }

    fun dispatchStaleOrInvalidReply(
        context: Context,
        flowMode: WirelessAdbFlowMode,
        allowDirectEnable: Boolean = false
    ) {
        invalidatePendingPrompt()
        // W02: Post under a dedicated ID so stopping an idle FGS cancels 9902 without wiping this reopen prompt.
        safeNotify(
            context,
            NotificationRegistry.EVENT_STALE_PAIRING_REPLY_ID,
            AdbPairingNotificationFactory.buildStaleReplyReopenNotification(
                context = context,
                flowMode = flowMode,
                allowDirectEnable = allowDirectEnable
            )
        )
    }

    fun cancelStaleReplyReopenNotification(context: Context) {
        notificationManager(context)?.cancel(NotificationRegistry.EVENT_STALE_PAIRING_REPLY_ID)
    }

    fun cancelPairingPromptNotification(context: Context) = synchronized(promptNotifyLock) {
        promptGeneration.incrementAndGet()
        notificationManager(context)?.cancel(AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID)
    }

    fun dispatchBusy(
        context: Context,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false
    ) {
        invalidatePendingPrompt()
        safeNotify(
            context,
            AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
            AdbPairingNotificationFactory.buildBusyNotification(context, flowMode, allowDirectEnable)
        )
    }

    fun dispatchInvalidPairingInput(
        context: Context,
        rawCodeNull: Boolean,
        codeLength: Int,
        port: Int,
        ports: Pair<Int, Int>,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false,
        attemptToken: String = ""
    ) {
        Timber.tag(TAG).w("ACTION_SUBMIT_PAIRING_CODE invalid code: len=$codeLength, portAvailable=${port > 0}")
        BlackBoxRecorder.recordPairing(context, "REMOTE_INPUT_EMPTY_OR_INVALID", isSuccess = false, details = "rawCodeNull=$rawCodeNull, portAvailable=${port > 0}")
        // N10 (MINOR): When live pairing port is 0, never fall back to a stale Intent EXTRA_PAIRING_PORT.
        val validPairingPort = ports.first.takeIf { it in 1..65535 } ?: 0
        notifyPairingPrompt(
            context,
            validPairingPort,
            ports.second,
            alertOnce = true,
            flowMode = flowMode,
            allowDirectEnable = allowDirectEnable,
            attemptToken = attemptToken
        )
    }

    fun dispatchAckRequiredBlocked(context: Context, port: Int, ports: Pair<Int, Int>) {
        Timber.tag(TAG).w("Submission blocked: Danger acknowledgment required but missing or expired")
        BlackBoxRecorder.recordPairing(context, "SUBMISSION_BLOCKED_NO_ACK", isSuccess = false, details = "portAvailable=${port > 0}")
        sendResultBroadcast(context, success = false, errorMessage = context.getString(R.string.provisioning_error_ack_required))
        notifyPairingPrompt(context, ports.first, ports.second, alertOnce = true, precomputedCanSubmit = false)
    }

    suspend fun dispatchResult(dispatchCtx: OutcomeDispatchContext, result: PromotionResult) {
        invalidatePendingPrompt()
        when (result) {
            is PromotionResult.Success -> dispatchSuccess(dispatchCtx)
            is PromotionResult.PartialSuccess -> dispatchPartialSuccess(dispatchCtx, result)
            is PromotionResult.SecondaryUsersBlocking -> dispatchSecondaryUsersBlocking(dispatchCtx, result.users)
            is PromotionResult.OemPermissionRequired -> dispatchOemPermissionRequired(dispatchCtx, result.oemType, result.message)
            is PromotionResult.AccountsBlocking -> dispatchAccountsBlocking(dispatchCtx, result)
            is PromotionResult.Failure -> {
                if (ActivationFailureRouter.isBusyFailure(result)) {
                    dispatchCtx.promptState.cancelPromotionWithoutStickyOutcome()
                    dispatchBusy(dispatchCtx.context, dispatchCtx.flowMode, dispatchCtx.allowDirectEnable)
                    Timber.tag(TAG).i("Ignoring concurrent lock rejection (BUSY) because another promotion is active")
                    return
                }
                val nextStep = ActivationFailureRouter.resolveNextStep(result.reason)
                dispatchFailure(
                    dispatchCtx = dispatchCtx,
                    message = result.message,
                    connectRecovery = nextStep == ActivationNextStep.ENTER_CONNECT_PORT,
                    recoverableOnSamePort = nextStep == ActivationNextStep.RETRY_PAIRING_SAME_PORT
                )
            }
        }
    }

    suspend fun dispatchUnexpectedError(dispatchCtx: OutcomeDispatchContext, error: Throwable) {
        if (error is CancellationException) throw error
        Timber.tag(TAG).e(error, "Unexpected exception during pairing code submission")
        val fallback = dispatchCtx.context.getString(R.string.provisioning_error_unknown)
        dispatchFailure(dispatchCtx, fallback)
    }

    private suspend fun dispatchSuccess(dispatchCtx: OutcomeDispatchContext) {
        val context = dispatchCtx.context
        AdbPairingNotificationService.pendingStickyOutcome = null
        val mainIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }

        if (dispatchCtx.flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE) {
            Timber.tag(TAG).i("Silent permission upgrade succeeded via service submission")
            val postResult = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                SilentUpgradePostProcessor.applyPostUpgradeActions(context, dispatchCtx.allowDirectEnable)
            }
            recordCompletedSilentPostResult(postResult)
            dispatchCtx.promptState.markPromotionSuccess()
            sendResultBroadcast(
                context = context,
                success = true,
                flowMode = dispatchCtx.flowMode,
                allowDirectEnable = dispatchCtx.allowDirectEnable,
                postUpgradeOutcome = postResult.activationOutcome.name,
                freezeLedgerPending = postResult.freezeLedgerPending,
                promptDisableDevOptions = postResult.shouldPromptDisableDevOptions
            )
            safeNotify(
                context,
                AdbPairingNotificationService.SUCCESS_NOTIFICATION_ID,
                AdbPairingNotificationFactory.buildSuccessNotification(context, mainIntent, dispatchCtx.flowMode)
            )
            // W07: On background notification-reply path, alert user to review optional dev-options disable.
            if (postResult.shouldPromptDisableDevOptions && !SilentActivationUpgradeActivity.isForegroundActive) {
                val reviewIntent = SilentActivationUpgradeActivity.createDevOptionsReviewIntent(
                    context = context,
                    allowDirectEnable = dispatchCtx.allowDirectEnable,
                    postUpgradeOutcome = postResult.activationOutcome.name
                )
                safeNotify(
                    context,
                    NotificationRegistry.EVENT_DEV_OPTIONS_REVIEW_ID,
                    AdbPairingNotificationFactory.buildDevOptionsReviewNotification(context, reviewIntent)
                )
            }
            dispatchCtx.onStopService()
            return
        }

        dispatchCtx.promptState.markPromotionSuccess()
        Timber.tag(TAG).i("Promotion succeeded via service submission")
        ProvisioningAckStore.clearAck(context)
        AdbShellValidation.cancelFreezeRecoveryNotification(context)

        // N12: Broadcast first; only launch MainActivity when the wizard is NOT foreground so the
        // foreground wizard can run showPostProvisionDisableDevDialog() without MainActivity racing over it.
        sendResultBroadcast(context, success = true, flowMode = dispatchCtx.flowMode)
        if (!ProvisioningWizardActivity.isForegroundActive) {
            try {
                context.startActivity(mainIntent)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Direct launch of MainActivity failed")
            }
        }

        safeNotify(
            context,
            AdbPairingNotificationService.SUCCESS_NOTIFICATION_ID,
            AdbPairingNotificationFactory.buildSuccessNotification(context, mainIntent, dispatchCtx.flowMode)
        )
        dispatchCtx.onStopService()
    }

    private fun dispatchPartialSuccess(
        dispatchCtx: OutcomeDispatchContext,
        result: PromotionResult.PartialSuccess
    ) {
        val context = dispatchCtx.context
        AdbPairingNotificationService.pendingStickyOutcome = null
        dispatchCtx.promptState.markPromotionSuccess()
        ProvisioningAckStore.clearAck(context)
        AdbShellValidation.cancelFreezeRecoveryNotification(context)

        val targetIntent = if (result.missingWriteSecureSettings &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
        ) {
            Intent(context, SilentActivationUpgradeActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_PARTIAL_SUCCESS_MESSAGE, result.message)
                putExtra(EXTRA_MISSING_WSS, true)
            }
        } else {
            Intent(context, ProvisioningWizardActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_PARTIAL_SUCCESS_MESSAGE, result.message)
                putExtra(EXTRA_MISSING_WSS, false)
            }
        }

        context.sendBroadcast(Intent(PairingCodeReceiver.ACTION_PROVISIONING_RESULT).apply {
            setPackage(context.packageName)
            putExtra(PairingCodeReceiver.EXTRA_SUCCESS, true)
            putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, dispatchCtx.flowMode.name)
            putExtra(EXTRA_PARTIAL_SUCCESS_MESSAGE, result.message)
            putExtra(EXTRA_MISSING_WSS, result.missingWriteSecureSettings)
        })

        if (!ProvisioningWizardActivity.isForegroundActive) {
            try {
                context.startActivity(targetIntent)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Direct launch after partial success failed")
            }
        }

        safeNotify(
            context,
            AdbPairingNotificationService.SUCCESS_NOTIFICATION_ID,
            AdbPairingNotificationFactory.buildPartialSuccessNotification(context, targetIntent, result.message)
        )
        dispatchCtx.onStopService()
    }

    private fun dispatchSecondaryUsersBlocking(dispatchCtx: OutcomeDispatchContext, users: List<BlockingSecondaryUser>) {
        val context = dispatchCtx.context
        dispatchCtx.promptState.markStickyOutcome(dispatchCtx.pairingPort)
        val effectiveConnectPort = dispatchCtx.connectPort.takeIf { it > 0 } ?: dispatchCtx.promptState.capturedConnectPort
        val usersJson = BlockingSecondaryUser.listToIpcSummaryJson(users)
        AdbPairingNotificationService.pendingStickyOutcome =
            AdbPairingNotificationService.StickyOutcomePayload.BlockingUsers(usersJson, effectiveConnectPort)
        Timber.tag(TAG).w("Promotion paused: ${users.size} blocking secondary user(s) detected")

        context.sendBroadcast(
            Intent(PairingCodeReceiver.ACTION_PROVISIONING_RESULT).apply {
                setPackage(context.packageName)
                putExtra(PairingCodeReceiver.EXTRA_SUCCESS, false)
                putExtra(PairingCodeReceiver.EXTRA_BLOCKING_USERS_JSON, usersJson)
                putExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, effectiveConnectPort)
                putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, dispatchCtx.flowMode.name)
            }
        )

        val wizardIntent = Intent(context, ProvisioningWizardActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ProvisioningWizardActivity.EXTRA_BLOCKING_USERS_JSON, usersJson)
            putExtra(ProvisioningWizardActivity.EXTRA_CONNECT_PORT, effectiveConnectPort)
        }
        try {
            context.startActivity(wizardIntent)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Direct launch of ProvisioningWizardActivity for blocking users failed")
        }

        safeNotify(
            context,
            AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
            AdbPairingNotificationFactory.buildBlockingUsersNotification(context, wizardIntent)
        )
    }

    private fun dispatchOemPermissionRequired(
        dispatchCtx: OutcomeDispatchContext,
        oemType: OemPermissionType,
        message: String
    ) {
        val context = dispatchCtx.context
        dispatchCtx.promptState.markStickyOutcome(dispatchCtx.pairingPort)
        val effectiveConnectPort = dispatchCtx.connectPort.takeIf { it > 0 } ?: dispatchCtx.promptState.capturedConnectPort
        AdbPairingNotificationService.pendingStickyOutcome =
            AdbPairingNotificationService.StickyOutcomePayload.OemPermission(
                oemTypeName = oemType.name,
                connectPort = effectiveConnectPort,
                flowMode = dispatchCtx.flowMode,
                allowDirectEnable = dispatchCtx.allowDirectEnable
            )
        Timber.tag(TAG).w("Promotion paused: OEM permission toggle required (${oemType.name})")

        context.sendBroadcast(
            Intent(PairingCodeReceiver.ACTION_PROVISIONING_RESULT).apply {
                setPackage(context.packageName)
                putExtra(PairingCodeReceiver.EXTRA_SUCCESS, false)
                putExtra(PairingCodeReceiver.EXTRA_ERROR_MESSAGE, message)
                putExtra(PairingCodeReceiver.EXTRA_OEM_PERMISSION_TYPE, oemType.name)
                putExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, effectiveConnectPort)
                putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, dispatchCtx.flowMode.name)
                putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, dispatchCtx.allowDirectEnable)
            }
        )

        val targetIntent = if (dispatchCtx.flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE) {
            Intent(context, SilentActivationUpgradeActivity::class.java).apply {
                putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, dispatchCtx.allowDirectEnable)
            }
        } else {
            Intent(context, ProvisioningWizardActivity::class.java)
        }.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ProvisioningWizardActivity.EXTRA_OEM_PERMISSION_TYPE, oemType.name)
            putExtra(ProvisioningWizardActivity.EXTRA_CONNECT_PORT, effectiveConnectPort)
        }
        try {
            context.startActivity(targetIntent)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Direct launch for OEM permission failed (flowMode=${dispatchCtx.flowMode})")
        }

        safeNotify(
            context,
            AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
            AdbPairingNotificationFactory.buildOemPermissionNotification(context, targetIntent, message)
        )
    }

    private suspend fun dispatchAccountsBlocking(
        dispatchCtx: OutcomeDispatchContext,
        result: PromotionResult.AccountsBlocking
    ) {
        val context = dispatchCtx.context
        dispatchCtx.promptState.markStickyOutcome(dispatchCtx.pairingPort)
        val effectiveConnectPort = dispatchCtx.connectPort.takeIf { it > 0 } ?: dispatchCtx.promptState.capturedConnectPort
        val accountsJson = BlockingAccountsPayload(
            accountLabels = result.accountLabels,
            accountTypes = result.accountTypes,
            message = result.message
        ).toJson()
        AdbPairingNotificationService.pendingStickyOutcome =
            AdbPairingNotificationService.StickyOutcomePayload.AccountsBlocking(accountsJson, effectiveConnectPort)
        Timber.tag(TAG).w("Promotion paused: ${result.accountLabels.size} blocking account label(s) detected")

        context.sendBroadcast(
            Intent(PairingCodeReceiver.ACTION_PROVISIONING_RESULT).apply {
                setPackage(context.packageName)
                putExtra(PairingCodeReceiver.EXTRA_SUCCESS, false)
                putExtra(PairingCodeReceiver.EXTRA_ERROR_MESSAGE, result.message)
                putExtra(PairingCodeReceiver.EXTRA_BLOCKING_ACCOUNTS_JSON, accountsJson)
                putExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, effectiveConnectPort)
                putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, dispatchCtx.flowMode.name)
            }
        )

        val wizardIntent = Intent(context, ProvisioningWizardActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ProvisioningWizardActivity.EXTRA_BLOCKING_ACCOUNTS_JSON, accountsJson)
            putExtra(ProvisioningWizardActivity.EXTRA_CONNECT_PORT, effectiveConnectPort)
        }
        try {
            context.startActivity(wizardIntent)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Direct launch of ProvisioningWizardActivity for blocking accounts failed")
        }

        safeNotify(
            context,
            AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
            AdbPairingNotificationFactory.buildAccountsBlockingNotification(
                context,
                wizardIntent,
                result.accountLabels
            )
        )

        val appContext = context.applicationContext ?: context
        val stranded = try {
            withContext(Dispatchers.IO) {
                ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(appContext)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed checking stranded packages during accounts-blocking dispatch")
            emptyList()
        }
        if (stranded.isNotEmpty()) {
            val recoveryIntent = Intent(context, ProvisioningWizardActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(ProvisioningWizardActivity.EXTRA_SHOW_RECOVERY_DIALOG, true)
                putExtra(ProvisioningWizardActivity.EXTRA_CONNECT_PORT, effectiveConnectPort)
            }
            safeNotify(
                context,
                NotificationRegistry.EVENT_FREEZE_RECOVERY_ID,
                AdbPairingNotificationFactory.buildFreezeRecoveryNotification(context, stranded.size, recoveryIntent)
            )
        }
    }

    private suspend fun dispatchFailure(
        dispatchCtx: OutcomeDispatchContext,
        message: String,
        connectRecovery: Boolean = false,
        recoverableOnSamePort: Boolean = false
    ) {
        val context = dispatchCtx.context
        val effectiveConnectPort = dispatchCtx.connectPort.takeIf { it > 0 } ?: dispatchCtx.promptState.capturedConnectPort
        Timber.tag(TAG).e("Promotion failed (flowMode=${dispatchCtx.flowMode}, recoverable=$recoverableOnSamePort): $message")

        // N10: Keep wrong-code / recoverable pairing failures retryable on the same live pairing port.
        if (recoverableOnSamePort &&
            dispatchCtx.pairingPort in 1..65535 &&
            dispatchCtx.promptState.capturedPairingPort == dispatchCtx.pairingPort
        ) {
            dispatchCtx.promptState.markRecoverableFailure()
            sendResultBroadcast(
                context,
                success = false,
                errorMessage = message,
                connectPort = effectiveConnectPort,
                flowMode = dispatchCtx.flowMode
            )
            notifyPairingPrompt(
                context = context,
                pairingPort = dispatchCtx.pairingPort,
                connectPort = effectiveConnectPort,
                alertOnce = false,
                flowMode = dispatchCtx.flowMode,
                allowDirectEnable = dispatchCtx.allowDirectEnable,
                errorHint = message,
                attemptToken = dispatchCtx.attemptToken
            )
            return
        }

        dispatchCtx.promptState.markStickyOutcome(dispatchCtx.pairingPort)
        sendResultBroadcast(
            context,
            success = false,
            errorMessage = message,
            connectPort = if (connectRecovery) 0 else effectiveConnectPort,
            connectRecovery = connectRecovery,
            flowMode = dispatchCtx.flowMode,
            allowDirectEnable = dispatchCtx.allowDirectEnable
        )

        if (dispatchCtx.flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE) {
            val retryIntent = Intent(context, SilentActivationUpgradeActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, dispatchCtx.allowDirectEnable)
                if (connectRecovery) {
                    putExtra(PairingCodeReceiver.EXTRA_CONNECT_PORT_RECOVERY, true)
                    putExtra(ProvisioningWizardActivity.EXTRA_OPEN_CONNECT_PORT, true)
                }
            }
            val notif = if (connectRecovery) {
                AdbPairingNotificationFactory.buildConnectRecoveryNotification(
                    context = context,
                    targetIntent = retryIntent,
                    flowMode = dispatchCtx.flowMode
                )
            } else {
                AdbPairingNotificationFactory.buildFailureNotification(
                    context = context,
                    errorMessage = message,
                    targetIntent = retryIntent,
                    flowMode = dispatchCtx.flowMode,
                    allowDirectEnable = dispatchCtx.allowDirectEnable
                )
            }
            safeNotify(
                context,
                AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
                notif
            )
            return
        }

        val appContext = context.applicationContext ?: context
        val stranded = try {
            withContext(Dispatchers.IO) {
                ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(appContext)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed checking stranded packages during failure dispatch")
            emptyList()
        }
        if (stranded.isNotEmpty()) {
            val recoveryIntent = Intent(context, ProvisioningWizardActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(ProvisioningWizardActivity.EXTRA_SHOW_RECOVERY_DIALOG, true)
                putExtra(ProvisioningWizardActivity.EXTRA_CONNECT_PORT, effectiveConnectPort)
            }
            try {
                context.startActivity(recoveryIntent)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Direct launch of ProvisioningWizardActivity for freeze recovery failed")
            }
            safeNotify(
                context,
                AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
                AdbPairingNotificationFactory.buildFailureNotification(context, message, recoveryIntent)
            )
            safeNotify(
                context,
                NotificationRegistry.EVENT_FREEZE_RECOVERY_ID,
                AdbPairingNotificationFactory.buildFreezeRecoveryNotification(context, stranded.size, recoveryIntent)
            )
        } else if (connectRecovery) {
            val connectIntent = Intent(context, ProvisioningWizardActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(PairingCodeReceiver.EXTRA_CONNECT_PORT_RECOVERY, true)
                putExtra(ProvisioningWizardActivity.EXTRA_OPEN_CONNECT_PORT, true)
            }
            safeNotify(
                context,
                AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
                AdbPairingNotificationFactory.buildConnectRecoveryNotification(
                    context = context,
                    targetIntent = connectIntent,
                    flowMode = dispatchCtx.flowMode
                )
            )
        } else {
            safeNotify(
                context,
                AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
                AdbPairingNotificationFactory.buildFailureNotification(context, message)
            )
        }
    }

    private fun broadcastPorts(
        context: Context,
        pairingPort: Int,
        connectPort: Int,
        unsubmittedCaptureCount: Int? = null,
        connectServiceLost: Boolean = false,
        flowMode: WirelessAdbFlowMode? = null,
        discoveryGeneration: Long? = null
    ) {
        context.sendBroadcast(Intent(AdbPairingNotificationService.ACTION_PORTS_DISCOVERED).apply {
            setPackage(context.packageName)
            putExtra(AdbPairingNotificationService.EXTRA_PAIRING_PORT, pairingPort)
            putExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, connectPort)
            putExtra(AdbPairingNotificationService.EXTRA_CONNECT_SERVICE_LOST, connectServiceLost)
            if (flowMode != null) {
                putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, flowMode.name)
            }
            if (discoveryGeneration != null) {
                putExtra(AdbPairingNotificationService.EXTRA_DISCOVERY_GENERATION, discoveryGeneration)
            }
            if (unsubmittedCaptureCount != null) {
                putExtra(AdbPairingNotificationService.EXTRA_UNSUBMITTED_CAPTURE_COUNT, unsubmittedCaptureCount)
            }
        })
    }

    private fun sendResultBroadcast(
        context: Context,
        success: Boolean,
        errorMessage: String? = null,
        connectPort: Int = 0,
        connectRecovery: Boolean = false,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false,
        postUpgradeOutcome: String? = null,
        freezeLedgerPending: Boolean = false,
        promptDisableDevOptions: Boolean = false
    ) {
        context.sendBroadcast(Intent(PairingCodeReceiver.ACTION_PROVISIONING_RESULT).apply {
            setPackage(context.packageName)
            putExtra(PairingCodeReceiver.EXTRA_SUCCESS, success)
            putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, flowMode.name)
            putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, allowDirectEnable)
            if (errorMessage != null) putExtra(PairingCodeReceiver.EXTRA_ERROR_MESSAGE, errorMessage)
            if (connectRecovery) putExtra(PairingCodeReceiver.EXTRA_CONNECT_PORT_RECOVERY, true)
            if (connectPort > 0) putExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, connectPort)
            if (postUpgradeOutcome != null) putExtra(EXTRA_POST_UPGRADE_OUTCOME, postUpgradeOutcome)
            if (freezeLedgerPending) putExtra(EXTRA_FREEZE_LEDGER_PENDING, true)
            if (promptDisableDevOptions) putExtra(EXTRA_PROMPT_DISABLE_DEV_OPTIONS, true)
        })
    }

    private fun notificationManager(context: Context): NotificationManager? =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
}
