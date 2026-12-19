package com.drmohammed.antiporn.provisioning.service

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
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
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

internal data class OutcomeDispatchContext(
    val context: Context,
    val promptState: AdbPairingPromptState,
    val pairingPort: Int,
    val connectPort: Int,
    val onStopService: () -> Unit,
    val flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
    val allowDirectEnable: Boolean = false
)

/**
 * Dispatches promotion outcomes, mDNS port notifications/broadcasts, and error fallbacks
 * for [AdbPairingNotificationService].
 */
internal object AdbPairingOutcomeDispatcher {

    private const val TAG = "AntiPorn_OutcomeDisp"
    private val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val promptGeneration = AtomicLong(0L)

    private fun invalidatePendingPrompt() {
        promptGeneration.incrementAndGet()
    }

    fun dispatchPortSnapshot(
        context: Context,
        snapshot: PortPromptSnapshot,
        ports: Pair<Int, Int>,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false
    ) {
        Timber.tag(TAG).i("Port state updated: pairingAvailable=${ports.first > 0}, connectAvailable=${ports.second > 0}")
        broadcastPorts(context, ports.first, ports.second, snapshot.unsubmittedPortCaptureCount)
        if (snapshot.shouldPrompt) {
            notifyPairingPrompt(context, snapshot.pairingPort, snapshot.connectPort, alertOnce = false, flowMode = flowMode, allowDirectEnable = allowDirectEnable)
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

    fun dispatchServiceLost(context: Context, snapshot: ServiceLostSnapshot, ports: Pair<Int, Int>, connectServiceLost: Boolean = false) {
        if (snapshot.shouldBroadcast) {
            broadcastPorts(context, ports.first, ports.second, connectServiceLost = connectServiceLost)
        }
        if (snapshot.shouldCancelPrompt) {
            cancelPairingPromptNotification(context)
        }
    }

    fun dispatchClearSticky(
        context: Context,
        snapshot: ClearStickySnapshot,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false
    ) {
        if (!snapshot.cleared) return
        val nm = notificationManager(context) ?: return
        invalidatePendingPrompt()
        nm.cancel(AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID)
        if (snapshot.shouldRefreshPrompt) {
            notifyPairingPrompt(
                context = context,
                pairingPort = snapshot.pairingPort,
                connectPort = snapshot.connectPort,
                alertOnce = false,
                flowMode = flowMode,
                allowDirectEnable = allowDirectEnable
            )
        }
    }

    fun notifyGuideStatus(
        context: Context,
        isWirelessAdbOn: Boolean,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
    ) {
        notificationManager(context)?.notify(
            AdbPairingNotificationService.NOTIFICATION_ID,
            AdbPairingNotificationFactory.buildGuideNotification(context, isWirelessAdbOn, flowMode)
        )
    }

    fun notifyPairingPrompt(
        context: Context,
        pairingPort: Int,
        connectPort: Int,
        alertOnce: Boolean = false,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false,
        precomputedCanSubmit: Boolean? = null
    ) {
        val appCtx = context.applicationContext ?: context
        val token = promptGeneration.incrementAndGet()
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        val resolvedCanSubmit = precomputedCanSubmit ?: when {
            isSilentUpgrade -> true
            ProvisioningAckStore.hasValidAck(appCtx) -> true
            else -> null
        }
        if (resolvedCanSubmit != null) {
            notificationManager(appCtx)?.notify(
                AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
                AdbPairingNotificationFactory.buildPairingPromptNotification(
                    context = appCtx,
                    capturedPairingPort = pairingPort,
                    capturedConnectPort = connectPort,
                    alertOnce = alertOnce,
                    flowMode = flowMode,
                    allowDirectEnable = allowDirectEnable,
                    canSubmitFromNotif = resolvedCanSubmit
                )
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
            if (promptGeneration.get() != token) return@launch
            notificationManager(appCtx)?.notify(
                AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
                AdbPairingNotificationFactory.buildPairingPromptNotification(
                    context = appCtx,
                    capturedPairingPort = pairingPort,
                    capturedConnectPort = connectPort,
                    alertOnce = alertOnce,
                    flowMode = flowMode,
                    allowDirectEnable = allowDirectEnable,
                    canSubmitFromNotif = canSubmit
                )
            )
        }
    }

    fun cancelPairingPromptNotification(context: Context) {
        invalidatePendingPrompt()
        notificationManager(context)?.cancel(AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID)
    }

    fun dispatchInvalidPairingInput(
        context: Context,
        rawCodeNull: Boolean,
        codeLength: Int,
        port: Int,
        ports: Pair<Int, Int>,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false
    ) {
        Timber.tag(TAG).w("ACTION_SUBMIT_PAIRING_CODE invalid code: len=$codeLength, portAvailable=${port > 0}")
        BlackBoxRecorder.recordPairing(context, "REMOTE_INPUT_EMPTY_OR_INVALID", isSuccess = false, details = "rawCodeNull=$rawCodeNull, portAvailable=${port > 0}")
        notifyPairingPrompt(context, ports.first, ports.second, alertOnce = true, flowMode = flowMode, allowDirectEnable = allowDirectEnable)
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
            is PromotionResult.SecondaryUsersBlocking -> dispatchSecondaryUsersBlocking(dispatchCtx, result.users)
            is PromotionResult.OemPermissionRequired -> dispatchOemPermissionRequired(dispatchCtx, result.oemType, result.message)
            is PromotionResult.AccountsBlocking -> dispatchAccountsBlocking(dispatchCtx, result)
            is PromotionResult.Failure -> {
                val alreadyInProgressMsg = dispatchCtx.context.getString(R.string.provisioning_error_already_in_progress)
                if (DeviceOwnerPromoter.isPromotionActive && result.message == alreadyInProgressMsg) {
                    dispatchCtx.promptState.cancelPromotionWithoutStickyOutcome()
                    Timber.tag(TAG).i("Ignoring concurrent lock rejection because another promotion is active")
                    return
                }
                dispatchFailure(dispatchCtx, result.message, result.reason == PromotionFailureReason.CONNECT_PORT_TIMEOUT)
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
        dispatchCtx.promptState.markPromotionSuccess()
        val mainIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }

        if (dispatchCtx.flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE) {
            Timber.tag(TAG).i("Silent permission upgrade succeeded via service submission")
            withContext(Dispatchers.IO) {
                SilentUpgradePostProcessor.applyPostUpgradeActions(context, dispatchCtx.allowDirectEnable)
            }
            sendResultBroadcast(context, success = true, flowMode = dispatchCtx.flowMode)
            notificationManager(context)?.notify(
                AdbPairingNotificationService.SUCCESS_NOTIFICATION_ID,
                AdbPairingNotificationFactory.buildSuccessNotification(context, mainIntent, dispatchCtx.flowMode)
            )
            dispatchCtx.onStopService()
            return
        }

        Timber.tag(TAG).i("Promotion succeeded via service submission")
        ProvisioningAckStore.clearAck(context)
        AdbShellValidation.cancelFreezeRecoveryNotification(context)

        try {
            context.startActivity(mainIntent)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Direct launch of MainActivity failed")
        }

        sendResultBroadcast(context, success = true, flowMode = dispatchCtx.flowMode)
        notificationManager(context)?.notify(
            AdbPairingNotificationService.SUCCESS_NOTIFICATION_ID,
            AdbPairingNotificationFactory.buildSuccessNotification(context, mainIntent, dispatchCtx.flowMode)
        )
        dispatchCtx.onStopService()
    }

    private fun dispatchSecondaryUsersBlocking(dispatchCtx: OutcomeDispatchContext, users: List<BlockingSecondaryUser>) {
        val context = dispatchCtx.context
        dispatchCtx.promptState.markStickyOutcome(dispatchCtx.pairingPort)
        val effectiveConnectPort = dispatchCtx.connectPort.takeIf { it > 0 } ?: dispatchCtx.promptState.capturedConnectPort
        val usersJson = BlockingSecondaryUser.listToJson(users)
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

        notificationManager(context)?.notify(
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
                flowMode = dispatchCtx.flowMode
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

        notificationManager(context)?.notify(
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

        notificationManager(context)?.notify(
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
            notificationManager(context)?.notify(
                NotificationRegistry.EVENT_FREEZE_RECOVERY_ID,
                AdbPairingNotificationFactory.buildFreezeRecoveryNotification(context, stranded.size, recoveryIntent)
            )
        }
    }

    private suspend fun dispatchFailure(dispatchCtx: OutcomeDispatchContext, message: String, connectRecovery: Boolean = false) {
        val context = dispatchCtx.context
        dispatchCtx.promptState.markStickyOutcome(dispatchCtx.pairingPort)
        val effectiveConnectPort = dispatchCtx.connectPort.takeIf { it > 0 } ?: dispatchCtx.promptState.capturedConnectPort
        Timber.tag(TAG).e("Promotion failed (flowMode=${dispatchCtx.flowMode}): $message")
        sendResultBroadcast(
            context,
            success = false,
            errorMessage = message,
            connectPort = if (connectRecovery) 0 else effectiveConnectPort,
            connectRecovery = connectRecovery,
            flowMode = dispatchCtx.flowMode
        )

        if (dispatchCtx.flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE) {
            notificationManager(context)?.notify(
                AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
                AdbPairingNotificationFactory.buildFailureNotification(
                    context,
                    if (connectRecovery) context.getString(R.string.provisioning_connect_recovery_notification) else message,
                    flowMode = dispatchCtx.flowMode
                )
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
            val nm = notificationManager(context)
            nm?.notify(
                AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
                AdbPairingNotificationFactory.buildFailureNotification(context, message, recoveryIntent)
            )
            nm?.notify(
                NotificationRegistry.EVENT_FREEZE_RECOVERY_ID,
                AdbPairingNotificationFactory.buildFreezeRecoveryNotification(context, stranded.size, recoveryIntent)
            )
        } else {
            notificationManager(context)?.notify(
                AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
                AdbPairingNotificationFactory.buildFailureNotification(
                    context,
                    if (connectRecovery) context.getString(R.string.provisioning_connect_recovery_notification) else message
                )
            )
        }
    }

    private fun broadcastPorts(
        context: Context,
        pairingPort: Int,
        connectPort: Int,
        unsubmittedCaptureCount: Int? = null,
        connectServiceLost: Boolean = false
    ) {
        context.sendBroadcast(Intent(AdbPairingNotificationService.ACTION_PORTS_DISCOVERED).apply {
            setPackage(context.packageName)
            putExtra(AdbPairingNotificationService.EXTRA_PAIRING_PORT, pairingPort)
            putExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, connectPort)
            putExtra(AdbPairingNotificationService.EXTRA_CONNECT_SERVICE_LOST, connectServiceLost)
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
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
    ) {
        context.sendBroadcast(Intent(PairingCodeReceiver.ACTION_PROVISIONING_RESULT).apply {
            setPackage(context.packageName)
            putExtra(PairingCodeReceiver.EXTRA_SUCCESS, success)
            putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, flowMode.name)
            if (errorMessage != null) putExtra(PairingCodeReceiver.EXTRA_ERROR_MESSAGE, errorMessage)
            if (connectRecovery) putExtra(PairingCodeReceiver.EXTRA_CONNECT_PORT_RECOVERY, true)
            if (connectPort > 0) putExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, connectPort)
        })
    }

    private fun notificationManager(context: Context): NotificationManager? =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
}
