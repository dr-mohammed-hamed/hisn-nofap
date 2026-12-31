package com.drmohammed.antiporn.provisioning.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.coach.capture.CoachScreenCaptureService
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.notification.CoachNotificationReplyHandler
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner
import com.drmohammed.antiporn.provisioning.engine.AdbMdnsDiscovery
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.DiscoveryAccessPolicy
import com.drmohammed.antiporn.provisioning.engine.DiscoveryStopReason
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.provisioning.engine.PromotionResult
import com.drmohammed.antiporn.provisioning.engine.ProvisioningAckStore
import com.drmohammed.antiporn.provisioning.engine.ProvisioningFreezeRecoveryStore
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.drmohammed.antiporn.provisioning.ui.ActivationInputValidator
import com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import org.koin.core.context.GlobalContext
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground Service managing mDNS discovery, live settings guidance via ContentObserver,
 * and the high-priority Heads-Up pairing prompt notification.
 */
class AdbPairingNotificationService : Service() {

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.Main + serviceJob)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingRadarNudgeRunnable: Runnable? = null
    private val companionSyncLock = Any()
    private val promptState = AdbPairingPromptState()

    @Volatile
    private var isServiceDestroyed = false
    @Volatile
    private var isStopping = false
    @Volatile
    private var hasForegroundStartFailed = false
    @Volatile
    private var isForegroundPromoted = false
    @Volatile
    private var stoppedInOnCreate = false
    @Volatile
    private var lastKnownConnectPortBeforeDestroy = 0
    @Volatile
    private var lastLoggedMdnsPorts: Pair<Int, Int>? = null
    @Volatile
    private var currentFlowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
    @Volatile
    private var currentAllowDirectEnable: Boolean = false
    @Volatile
    private var currentAttemptToken: String = ""
    @Volatile
    private var isRadarRunning: Boolean = false
    @Volatile
    private var isPairingDiscoveryHealthy: Boolean = true
    @Volatile
    private var activeRadarFlowMode: WirelessAdbFlowMode? = null
    @Volatile
    private var lastObservedAdbWifiEnabled: Boolean? = null
    private val radarGeneration = AtomicLong(0L)
    private val attemptTokenSeq = AtomicLong(0L)
    private var mdnsDiscovery: AdbMdnsDiscovery? = null
    private var adbWifiObserver: ContentObserver? = null
    private var pendingSubmissionCheckJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        isStopping = false
        hasForegroundStartFailed = false
        isForegroundPromoted = false
        stoppedInOnCreate = false
        lastKnownConnectPortBeforeDestroy = 0
        activeInstance = WeakReference(this)
        AdbPairingNotificationFactory.createNotificationChannels(this)
        try {
            // Promote IMMEDIATELY with safe defaults before any Binder IPC or prefs reads (Android 14 FGS contract).
            promoteToForeground(wirelessAdb = false)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to promote service to foreground in onCreate; stopping self")
            BlackBoxRecorder.recordPairing(
                context = this,
                action = "PAIRING_SVC_FGS_FAIL",
                isSuccess = false,
                error = "${e.javaClass.simpleName}: ${e.message?.take(120) ?: "unknown"}",
                details = "sdk=${Build.VERSION.SDK_INT}"
            )
            hasForegroundStartFailed = true
            AdbPairingServiceController.broadcastFgsStartFailed(this, e)
            AdbPairingServiceController.pendingStartCount.updateAndGet { c -> if (c > 0) c - 1 else 0 }
            AdbPairingServiceController.pendingStopBeforeBind = false
            stopSelf()
            return
        }

        if (AdbPairingServiceController.pendingStopBeforeBind) {
            AdbPairingServiceController.pendingStopBeforeBind = false
            stoppedInOnCreate = true
            stopForegroundAndSelf()
            return
        }

        restorePersistedFlowState()
        registerAdbWifiObserver()
        val wirelessAdb = isWirelessAdbEnabled()
        coachStateStore()?.updateWirelessAdbEnabled(wirelessAdb)
        if (wirelessAdb || currentFlowMode != WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING) {
            try {
                promoteToForeground(wirelessAdb)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed updating foreground notification after state restore")
            }
        }
        BlackBoxRecorder.recordPairing(
            context = this,
            action = "PAIRING_SVC_STARTED",
            isSuccess = true,
            details = "sdk=${Build.VERSION.SDK_INT}, wirelessAdb=$wirelessAdb"
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (hasForegroundStartFailed) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        AdbPairingServiceController.pendingStartCount.updateAndGet { c -> if (c > 0) c - 1 else 0 }
        if (stoppedInOnCreate || AdbPairingServiceController.pendingStopBeforeBind) {
            stoppedInOnCreate = false
            AdbPairingServiceController.pendingStopBeforeBind = false
            ensureForegroundPromotedSafely()
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }
        val action = intent?.action
        if (intent == null || action == ACTION_STOP_SERVICE) {
            ensureForegroundPromotedSafely()
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }
        val canMutateFlow = !promptState.isPromoting && !DeviceOwnerPromoter.isPromotionActive
        if (canMutateFlow) {
            if (action == ACTION_START_SERVICE) {
                val parsedMode = WirelessAdbFlowMode.fromIntentOrNull(intent)
                if (parsedMode == null) {
                    Timber.tag(TAG).w("ACTION_START_SERVICE rejected: missing or unknown flowMode")
                    if (!isRadarRunning && !promptState.isPromoting && !DeviceOwnerPromoter.isPromotionActive && pendingSubmissionCheckJob?.isActive != true) {
                        ensureForegroundPromotedSafely()
                        stopForegroundAndSelf()
                    }
                    return START_NOT_STICKY
                }
                val previousMode = currentFlowMode
                currentFlowMode = parsedMode
                currentAllowDirectEnable = WirelessAdbFlowMode.allowDirectEnableFromIntent(intent, false)
                if (previousMode != parsedMode) {
                    resetStateForFlowModeSwitch(previousMode, parsedMode)
                } else if (currentAttemptToken.isBlank()) {
                    rotateAttemptToken()
                }
                persistFlowState(currentFlowMode, currentAllowDirectEnable)
            } else if (action != ACTION_SUBMIT_PAIRING_CODE &&
                action != ACTION_SUBMIT_SILENT_UPGRADE_CODE &&
                action != ACTION_PAIRING_PROMPT_DISMISSED &&
                action != ACTION_REOPEN_PAIRING_PROMPT
            ) {
                var changed = false
                if (intent.hasExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE)) {
                    val parsedMode = WirelessAdbFlowMode.fromIntentOrNull(intent)
                    if (parsedMode != null) {
                        if (parsedMode != currentFlowMode) {
                            val previousMode = currentFlowMode
                            currentFlowMode = parsedMode
                            resetStateForFlowModeSwitch(previousMode, parsedMode)
                        }
                        changed = true
                    } else {
                        Timber.tag(TAG).w("Ignoring unknown EXTRA_FLOW_MODE on action=%s", action)
                    }
                }
                if (intent.hasExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE)) {
                    currentAllowDirectEnable = WirelessAdbFlowMode.allowDirectEnableFromIntent(intent, currentAllowDirectEnable)
                    changed = true
                }
                if (changed) {
                    persistFlowState(currentFlowMode, currentAllowDirectEnable)
                }
            }
        }
        if (isStopping || !isForegroundPromoted) {
            try {
                promoteToForeground(isWirelessAdbEnabled())
                isStopping = false
                if (adbWifiObserver == null) registerAdbWifiObserver()
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to re-promote service to foreground in onStartCommand; stopping self")
                hasForegroundStartFailed = true
                AdbPairingServiceController.broadcastFgsStartFailed(this, e)
                stopSelf(startId)
                return START_NOT_STICKY
            }
        } else if (action == ACTION_START_SERVICE) {
            val anyChannelDenied =
                DiscoveryAccessPolicy.isTerminalStopReason(
                    AdbPairingServiceController.channelStopReason(isPairing = true, flowMode = currentFlowMode)
                ) || DiscoveryAccessPolicy.isTerminalStopReason(
                    AdbPairingServiceController.channelStopReason(isPairing = false, flowMode = currentFlowMode)
                )
            AdbPairingOutcomeDispatcher.notifyGuideStatus(
                context = this,
                isWirelessAdbOn = isWirelessAdbEnabled(),
                flowMode = currentFlowMode,
                isDiscoveryDeniedOrUnavailable = anyChannelDenied,
                allowDirectEnable = currentAllowDirectEnable
            )
        }
        when (action) {
            ACTION_REFRESH_ACK_STATE -> {
                promptState.refreshPromptPorts(DeviceOwnerPromoter.isPromotionActive)?.let { (pairPort, connPort) ->
                    AdbPairingOutcomeDispatcher.notifyPairingPrompt(
                        this,
                        pairPort,
                        connPort,
                        alertOnce = true,
                        flowMode = currentFlowMode,
                        allowDirectEnable = currentAllowDirectEnable,
                        attemptToken = ensureAttemptToken()
                    )
                }
                return START_NOT_STICKY
            }
            ACTION_CLEAR_STICKY_OUTCOME -> {
                handleClearStickyOutcome(refreshPrompt = !intent.getBooleanExtra(EXTRA_SUPPRESS_REPROMPT, false))
                return START_NOT_STICKY
            }
            ACTION_PAIRING_PROMPT_DISMISSED -> {
                val intentMode = WirelessAdbFlowMode.fromIntentOrNull(intent)
                if (intentMode == null || intentMode == currentFlowMode) {
                    val dismissedPort = intent.getIntExtra(EXTRA_PAIRING_PORT, 0)
                    promptState.clearLastPromptedPairingPort(dismissedPort)
                    if (isForegroundPromoted && isRadarRunning) {
                        AdbPairingOutcomeDispatcher.notifyGuideStatus(
                            context = this,
                            isWirelessAdbOn = isWirelessAdbEnabled(),
                            flowMode = currentFlowMode,
                            showReopenPromptAction = promptState.capturedPairingPort > 0 &&
                                !promptState.isPromoting &&
                                !DeviceOwnerPromoter.isPromotionActive,
                            isDiscoveryDeniedOrUnavailable = isAnyChannelDiscoveryDeniedOrUnavailable(currentFlowMode),
                            allowDirectEnable = currentAllowDirectEnable
                        )
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_REOPEN_PAIRING_PROMPT -> {
                val intentMode = WirelessAdbFlowMode.fromIntentOrNull(intent)
                if ((intentMode == null || intentMode == currentFlowMode) &&
                    !promptState.isPromoting && !DeviceOwnerPromoter.isPromotionActive
                ) {
                    val (pairPort, connPort) = promptState.currentPorts()
                    if (pairPort > 0) {
                        AdbPairingOutcomeDispatcher.notifyPairingPrompt(
                            this,
                            pairPort,
                            connPort,
                            alertOnce = false,
                            flowMode = currentFlowMode,
                            allowDirectEnable = currentAllowDirectEnable,
                            attemptToken = ensureAttemptToken()
                        )
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_ASK_COACH_TEXT -> {
                // §9.2: Keep assistant Q&A strictly separated from the dedicated pairing reply box.
                // Any standalone 6-digit code typed here is intercepted locally and redirected
                // without invoking activation, sending to AI, or logging the code.
                CoachNotificationReplyHandler.handle(
                    context = this,
                    intent = intent,
                    onPairingCodeDetected = null
                ) {
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        if (isForegroundPromoted) {
                            AdbPairingOutcomeDispatcher.notifyGuideStatus(
                                context = this,
                                isWirelessAdbOn = isWirelessAdbEnabled(),
                                flowMode = currentFlowMode,
                                isDiscoveryDeniedOrUnavailable = isAnyChannelDiscoveryDeniedOrUnavailable(currentFlowMode),
                                allowDirectEnable = currentAllowDirectEnable
                            )
                        }
                        if (!isRadarRunning && !promptState.isPromoting && !DeviceOwnerPromoter.isPromotionActive && pendingSubmissionCheckJob?.isActive != true) {
                            stopForegroundAndSelf()
                        }
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_SUBMIT_PAIRING_CODE,
            ACTION_SUBMIT_SILENT_UPGRADE_CODE -> {
                handleSubmitPairingCodeIntent(intent)
                return START_NOT_STICKY
            }
            ACTION_REFRESH_MDNS -> {
                isStopping = false
                val explicitUserRetry = intent.getBooleanExtra(EXTRA_EXPLICIT_USER_RETRY, false)
                val forConnectOnly = intent.getBooleanExtra(EXTRA_FOR_CONNECT_PORT, false)
                AdbPairingServiceController.ensureDiscoveryOwner(currentFlowMode)
                if (explicitUserRetry) {
                    if (forConnectOnly) {
                        AdbPairingServiceController.resetChannelStopReason(isPairing = false)
                    } else {
                        AdbPairingServiceController.resetChannelStopReason(isPairing = true)
                    }
                }
                val allowPairing = !forConnectOnly &&
                    !promptState.isPromoting &&
                    promptState.capturedPairingPort <= 0 &&
                    DiscoveryAccessPolicy.shouldAutoRestartChannel(
                        AdbPairingServiceController.channelStopReason(isPairing = true, flowMode = currentFlowMode),
                        explicitUserRetry = explicitUserRetry
                    )
                val allowConnect = forConnectOnly &&
                    promptState.capturedConnectPort <= 0 &&
                    DiscoveryAccessPolicy.shouldAutoRestartChannel(
                        AdbPairingServiceController.channelStopReason(isPairing = false, flowMode = currentFlowMode),
                        explicitUserRetry = explicitUserRetry
                    )
                if (!allowPairing && !allowConnect) {
                    Timber.tag(TAG).w("Skipping ACTION_REFRESH_MDNS: target channel ineligible or denied (forConnect=$forConnectOnly)")
                    return START_NOT_STICKY
                }
                if (isWirelessAdbEnabled()) {
                    val discovery = mdnsDiscovery
                    if (discovery != null) {
                        val startedPairing = allowPairing && discovery.restartChannel(isPairing = true, explicitUserRetry = explicitUserRetry)
                        val startedConnect = allowConnect && discovery.restartChannel(isPairing = false, explicitUserRetry = explicitUserRetry)
                        if (startedPairing || startedConnect) {
                            isRadarRunning = true
                            if (startedPairing) isPairingDiscoveryHealthy = true
                            activeRadarFlowMode = currentFlowMode
                        }
                    } else {
                        startMdnsRadar()
                    }
                }
                return START_NOT_STICKY
            }
        }
        isStopping = false
        AdbPairingServiceController.ensureDiscoveryOwner(currentFlowMode)
        val pairingTerminal = DiscoveryAccessPolicy.isTerminalStopReason(
            AdbPairingServiceController.channelStopReason(isPairing = true, flowMode = currentFlowMode)
        )
        val connectTerminal = DiscoveryAccessPolicy.isTerminalStopReason(
            AdbPairingServiceController.channelStopReason(isPairing = false, flowMode = currentFlowMode)
        )
        if (action == ACTION_START_SERVICE && pairingTerminal && connectTerminal && activeRadarFlowMode == currentFlowMode) {
            Timber.tag(TAG).w("Skipping auto-restart of mDNS radar: both channels terminally stopped in this session")
            return START_NOT_STICKY
        }
        // N06: Make ACTION_START_SERVICE idempotent when live discovery is already active for the same flow mode.
        if (action == ACTION_START_SERVICE && isRadarRunning && (isPairingDiscoveryHealthy || pairingTerminal) && mdnsDiscovery != null && activeRadarFlowMode == currentFlowMode) {
            Timber.tag(TAG).d("mDNS radar already active for flowMode=$currentFlowMode; skipping restart")
            val currentSnapshot = promptState.currentPortSnapshot(DeviceOwnerPromoter.isPromotionActive)
            if (currentSnapshot.pairingPort > 0 || currentSnapshot.connectPort > 0) {
                AdbPairingOutcomeDispatcher.dispatchPortSnapshot(
                    this,
                    currentSnapshot.copy(shouldPrompt = false),
                    syncCompanionPortsFromState(),
                    currentFlowMode,
                    currentAllowDirectEnable,
                    attemptToken = ensureAttemptToken(),
                    discoveryGeneration = radarGeneration.get()
                )
            }
            return START_NOT_STICKY
        }
        startMdnsRadar()
        return START_NOT_STICKY
    }

    private fun handleSubmitPairingCodeIntent(intent: Intent) {
        val intentFlowMode = WirelessAdbFlowMode.fromIntentOrNull(intent)
        val intentToken = intent.getStringExtra(WirelessAdbFlowMode.EXTRA_ATTEMPT_TOKEN)
        val intentPairingPort = intent.getIntExtra(EXTRA_PAIRING_PORT, 0)
        val ports = promptState.currentPorts()
        val livePairingPort = ports.first
        val routingDecision = WirelessAdbRequestRouter.validateLivePairingSubmission(
            action = intent.action,
            intentFlowMode = intentFlowMode,
            intentAttemptToken = intentToken,
            intentPairingPort = intentPairingPort,
            liveFlowMode = currentFlowMode,
            liveAttemptToken = currentAttemptToken,
            livePairingPort = livePairingPort
        )
        if (routingDecision is WirelessAdbRequestRouter.ReplyDecision.Reject) {
            Timber.tag(TAG).w(
                "Rejected pairing reply (reason=%s, action=%s, intentMode=%s, liveMode=%s, livePortAvailable=%b)",
                routingDecision.reason,
                intent.action,
                intentFlowMode?.name,
                currentFlowMode.name,
                livePairingPort in 1..65535
            )
            BlackBoxRecorder.recordPairing(
                this,
                "PAIRING_REPLY_REJECTED",
                isSuccess = false,
                details = "reason=${routingDecision.reason}, liveMode=${currentFlowMode.name}, livePortAvailable=${livePairingPort in 1..65535}"
            )
            val targetMode = WirelessAdbRequestRouter.resolveRejectedReplyTargetMode(
                intentFlowMode = intentFlowMode,
                liveFlowMode = currentFlowMode,
                liveAttemptToken = currentAttemptToken
            )
            val targetAllowDirect = if (targetMode == currentFlowMode) currentAllowDirectEnable else false
            if (promptState.isPromoting || DeviceOwnerPromoter.isPromotionActive) {
                if (promptState.isPromoting) {
                    Timber.tag(TAG).i("Ignoring stale/duplicate pairing reply while service-owned promotion is active")
                } else {
                    AdbPairingOutcomeDispatcher.dispatchBusy(this, targetMode, targetAllowDirect)
                }
                return
            }
            val willStopIdleService = !isRadarRunning && !promptState.isPromoting && !DeviceOwnerPromoter.isPromotionActive && pendingSubmissionCheckJob?.isActive != true
            if (routingDecision.reason == WirelessAdbRequestRouter.RejectReason.MISSING_LIVE_PAIRING_PORT ||
                (livePairingPort !in 1..65535 &&
                    (routingDecision.reason == WirelessAdbRequestRouter.RejectReason.MISSING_OR_STALE_TOKEN ||
                        routingDecision.reason == WirelessAdbRequestRouter.RejectReason.PAIRING_PORT_MISMATCH))
            ) {
                AdbPairingOutcomeDispatcher.notifyMissingLivePortManualFallback(
                    context = this,
                    flowMode = targetMode,
                    allowDirectEnable = targetAllowDirect,
                    discoveryDeniedOrUnavailable = isPairingDiscoveryDenied(targetMode),
                    surviveServiceStop = willStopIdleService
                )
            } else {
                AdbPairingOutcomeDispatcher.dispatchStaleOrInvalidReply(
                    this,
                    targetMode,
                    targetAllowDirect
                )
            }
            if (willStopIdleService) {
                ensureForegroundPromotedSafely()
                stopForegroundAndSelf()
            }
            return
        }

        val acceptedMode = (routingDecision as WirelessAdbRequestRouter.ReplyDecision.Accept).flowMode
        val rawCode = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(PairingCodeReceiver.EXTRA_PAIRING_CODE)
            ?.toString()
            ?: intent.getStringExtra(PairingCodeReceiver.EXTRA_PAIRING_CODE)
        val validatedCode = ActivationInputValidator.validatePairingCode(rawCode).validCodeOrNull
        val connectPort = ports.second.takeIf { it in 1..65535 } ?: 0

        if (validatedCode != null) {
            handlePairingCodeSubmission(
                code = validatedCode,
                port = livePairingPort,
                connectPort = connectPort,
                flowMode = acceptedMode,
                expectedAttemptToken = intentToken.orEmpty(),
                expectedAction = intent.action
            )
        } else {
            AdbPairingOutcomeDispatcher.dispatchInvalidPairingInput(
                this,
                rawCode == null,
                rawCode?.trim()?.length ?: 0,
                livePairingPort,
                ports,
                acceptedMode,
                currentAllowDirectEnable,
                attemptToken = ensureAttemptToken()
            )
        }
    }

    private fun handlePairingCodeSubmission(
        code: String,
        port: Int,
        connectPort: Int,
        flowMode: WirelessAdbFlowMode = currentFlowMode,
        expectedAttemptToken: String = currentAttemptToken,
        expectedAction: String? = submitActionForMode(flowMode)
    ) {
        val allowDirectEnable = currentAllowDirectEnable
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        if (isSilentUpgrade || ProvisioningAckStore.hasValidAck(this)) {
            val liveCheck = WirelessAdbRequestRouter.validateLivePairingSubmission(
                action = expectedAction,
                intentFlowMode = flowMode,
                intentAttemptToken = expectedAttemptToken,
                intentPairingPort = port,
                liveFlowMode = currentFlowMode,
                liveAttemptToken = currentAttemptToken,
                livePairingPort = promptState.currentPorts().first
            )
            if (liveCheck is WirelessAdbRequestRouter.ReplyDecision.Reject) {
                AdbPairingOutcomeDispatcher.notifyMissingLivePortManualFallback(
                    context = this,
                    flowMode = flowMode,
                    allowDirectEnable = allowDirectEnable,
                    discoveryDeniedOrUnavailable = isPairingDiscoveryDenied(flowMode)
                )
                return
            }
            beginPromotionWithPairingCode(code, port, connectPort, flowMode, allowDirectEnable)
            return
        }
        if (pendingSubmissionCheckJob?.isActive == true || promptState.isPromoting || DeviceOwnerPromoter.isPromotionActive) {
            // N10: Keep service-owned in-progress notification intact; only post dismissible busy hint for external/ViewModel promotions.
            if (promptState.isPromoting) {
                Timber.tag(TAG).w("Service-owned promotion already in progress, keeping progress notification intact")
            } else {
                Timber.tag(TAG).w("External promotion or danger-ack check already in progress, notifying dismissible busy state")
                AdbPairingOutcomeDispatcher.dispatchBusy(this, flowMode, allowDirectEnable)
            }
            return
        }
        val appCtx = applicationContext ?: this
        pendingSubmissionCheckJob = serviceScope.launch {
            val requiresAck = try {
                withContext(Dispatchers.IO) {
                    OemProvisioningHelper.requiresPreActivationDangerAck(appCtx)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed checking danger ack requirement on submission; failing closed")
                true
            }
            if (isServiceDestroyed || isStopping) return@launch
            if (requiresAck && !ProvisioningAckStore.hasValidAck(this@AdbPairingNotificationService)) {
                AdbPairingOutcomeDispatcher.dispatchAckRequiredBlocked(
                    this@AdbPairingNotificationService,
                    port,
                    promptState.currentPorts()
                )
                return@launch
            }
            // Re-validate live port, flowMode, and attemptToken immediately before executing
            // in case the pairing dialog closed or changed while checking pre-activation risk.
            val livePortsNow = promptState.currentPorts()
            val postAckDecision = WirelessAdbRequestRouter.validateLivePairingSubmission(
                action = expectedAction,
                intentFlowMode = flowMode,
                intentAttemptToken = expectedAttemptToken,
                intentPairingPort = port,
                liveFlowMode = currentFlowMode,
                liveAttemptToken = currentAttemptToken,
                livePairingPort = livePortsNow.first
            )
            if (postAckDecision is WirelessAdbRequestRouter.ReplyDecision.Reject) {
                Timber.tag(TAG).w("Aborted pairing submission after ack check: %s", postAckDecision.reason)
                if (livePortsNow.first !in 1..65535) {
                    AdbPairingOutcomeDispatcher.notifyMissingLivePortManualFallback(
                        context = this@AdbPairingNotificationService,
                        flowMode = flowMode,
                        allowDirectEnable = allowDirectEnable,
                        discoveryDeniedOrUnavailable = isPairingDiscoveryDenied(flowMode)
                    )
                } else {
                    AdbPairingOutcomeDispatcher.dispatchStaleOrInvalidReply(
                        this@AdbPairingNotificationService,
                        flowMode,
                        allowDirectEnable
                    )
                }
                return@launch
            }
            beginPromotionWithPairingCode(code, livePortsNow.first, livePortsNow.second, flowMode, allowDirectEnable)
        }
    }

    private fun beginPromotionWithPairingCode(
        code: String,
        port: Int,
        connectPort: Int,
        flowMode: WirelessAdbFlowMode,
        allowDirectEnable: Boolean
    ) {
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        if (!promptState.tryBeginPromotion(DeviceOwnerPromoter.isPromotionActive)) {
            if (promptState.isPromoting) {
                Timber.tag(TAG).w("Service-owned promotion already in progress, keeping progress notification intact")
            } else {
                Timber.tag(TAG).w("External promotion already in progress, notifying dismissible busy state")
                AdbPairingOutcomeDispatcher.dispatchBusy(this, flowMode, allowDirectEnable)
            }
            return
        }
        coachStateStore()?.updatePromotionState(true)
        AdbPairingOutcomeDispatcher.invalidatePendingPrompt()
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.notify(
                PAIRING_PROMPT_NOTIFICATION_ID,
                AdbPairingNotificationFactory.buildInProgressNotification(this, flowMode = flowMode)
            )
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "Missing permission to post in-progress pairing notification")
        }

        val dispatchCtx = OutcomeDispatchContext(
            context = this,
            promptState = promptState,
            pairingPort = port,
            connectPort = connectPort,
            onStopService = ::stopForegroundAndSelf,
            flowMode = flowMode,
            allowDirectEnable = allowDirectEnable,
            attemptToken = rotateAttemptToken()
        )
        serviceScope.launch {
            try {
                val result = if (isSilentUpgrade) {
                    DeviceOwnerPromoter.pairAndUpgradeSilentPermissions(
                        context = this@AdbPairingNotificationService,
                        pairingPort = port,
                        connectPort = 0,
                        pairingCode = code,
                        owner = ActivationOperationOwner.NOTIFICATION_SERVICE
                    )
                } else {
                    DeviceOwnerPromoter.pairAndPromote(
                        context = this@AdbPairingNotificationService,
                        pairingPort = port,
                        connectPort = 0,
                        pairingCode = code,
                        owner = ActivationOperationOwner.NOTIFICATION_SERVICE
                    )
                }
                AdbPairingOutcomeDispatcher.dispatchResult(dispatchCtx, result)
                if (result is PromotionResult.Success || result is PromotionResult.PartialSuccess) {
                    coachStateStore()?.resetOnActivationSuccess()
                    CoachScreenCaptureService.stop(this@AdbPairingNotificationService)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    val lastKnownConnectPort = connectPort.takeIf { it > 0 }
                        ?: capturedConnectPort.takeIf { it > 0 }
                        ?: lastKnownConnectPortBeforeDestroy
                    promptState.cancelPromotionWithoutStickyOutcome()
                    withContext(NonCancellable + Dispatchers.IO) {
                        notifyRecoveryOnCancellationIfNeeded(lastKnownConnectPort)
                    }
                    throw t
                }
                AdbPairingOutcomeDispatcher.dispatchUnexpectedError(dispatchCtx, t)
            } finally {
                coachStateStore()?.updatePromotionState(false)
            }
        }
    }

    private fun notifyRecoveryOnCancellationIfNeeded(connectPortSnapshot: Int) {
        try {
            val stranded = ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(this)
            if (stranded.isEmpty()) return
            val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            if (!canNotify) return

            val recoveryIntent = Intent(this, ProvisioningWizardActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(ProvisioningWizardActivity.EXTRA_SHOW_RECOVERY_DIALOG, true)
                if (connectPortSnapshot > 0) putExtra(ProvisioningWizardActivity.EXTRA_CONNECT_PORT, connectPortSnapshot)
            }
            val notif = AdbPairingNotificationFactory.buildFreezeRecoveryNotification(
                context = this,
                affectedCount = stranded.size,
                wizardIntent = recoveryIntent
            )
            (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?.notify(NotificationRegistry.EVENT_FREEZE_RECOVERY_ID, notif)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed posting freeze recovery notification on cancellation")
        }
    }

    private fun handleClearStickyOutcome(refreshPrompt: Boolean = true) {
        val snapshot = promptState.clearStickyOutcome(DeviceOwnerPromoter.isPromotionActive, refreshPrompt)
        AdbPairingOutcomeDispatcher.dispatchClearSticky(
            this,
            snapshot,
            currentFlowMode,
            currentAllowDirectEnable,
            attemptToken = ensureAttemptToken()
        )
    }

    private fun registerAdbWifiObserver() {
        try {
            val uri = Settings.Global.getUriFor("adb_wifi_enabled")
            lastObservedAdbWifiEnabled = isWirelessAdbEnabled()
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    if (isStopping || isServiceDestroyed) return
                    val isEnabled = isWirelessAdbEnabled()
                    val prev = lastObservedAdbWifiEnabled
                    lastObservedAdbWifiEnabled = isEnabled
                    Timber.tag(TAG).i("Observed adb_wifi_enabled change: $isEnabled (prev=$prev)")
                    coachStateStore()?.updateWirelessAdbEnabled(isEnabled)
                    AdbPairingOutcomeDispatcher.notifyGuideStatus(
                        context = this@AdbPairingNotificationService,
                        isWirelessAdbOn = isEnabled,
                        flowMode = currentFlowMode,
                        isDiscoveryDeniedOrUnavailable = isAnyChannelDiscoveryDeniedOrUnavailable(currentFlowMode),
                        allowDirectEnable = currentAllowDirectEnable
                    )
                    // N06: When adb_wifi_enabled transitions to 1 and no pairing port is active,
                    // stop any existing discovery now and start a fresh instance after 250ms so
                    // asynchronous NsdManager.stopServiceDiscovery() finishes before restarting.
                    if (isEnabled &&
                        prev != true &&
                        !promptState.isPromoting &&
                        !DeviceOwnerPromoter.isPromotionActive &&
                        promptState.capturedPairingPort <= 0
                    ) {
                        resetDiscoveryStopReasons()
                        Timber.tag(TAG).i("adb_wifi_enabled turned ON with no pairing port; scheduling settled mDNS radar restart")
                        pendingRadarNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
                        val stoppedGeneration = radarGeneration.incrementAndGet()
                        mdnsDiscovery?.stopDiscovery()
                        mdnsDiscovery = null
                        isRadarRunning = false
                        activeRadarFlowMode = null
                        val nudge = Runnable {
                            pendingRadarNudgeRunnable = null
                            if (!isStopping && !isServiceDestroyed &&
                                radarGeneration.get() == stoppedGeneration &&
                                !promptState.isPromoting &&
                                !DeviceOwnerPromoter.isPromotionActive &&
                                promptState.capturedPairingPort <= 0
                            ) {
                                startMdnsRadar()
                            }
                        }
                        pendingRadarNudgeRunnable = nudge
                        mainHandler.postDelayed(nudge, 250L)
                    }
                }
            }
            adbWifiObserver = observer
            contentResolver.registerContentObserver(uri, false, observer)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed registering ContentObserver for adb_wifi_enabled: ${e.message}")
        }
    }

    private fun coachStateStore(): ActivationCoachStateStore? =
        GlobalContext.getOrNull()?.getOrNull()

    private fun isWirelessAdbEnabled(): Boolean = try {
        Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "Failed reading adb_wifi_enabled")
        false
    }

    private fun startMdnsRadar() {
        // N05: Advance generation token and stop any previous discovery instance BEFORE emitting snapshots.
        val generation = radarGeneration.incrementAndGet()
        val radarFlowMode = currentFlowMode
        AdbPairingServiceController.ensureDiscoveryOwner(radarFlowMode)
        val initialPairingReason = AdbPairingServiceController.channelStopReason(isPairing = true, flowMode = radarFlowMode)
        val initialConnectReason = AdbPairingServiceController.channelStopReason(isPairing = false, flowMode = radarFlowMode)
        val allowPairingStart = DiscoveryAccessPolicy.shouldAutoRestartChannel(initialPairingReason, explicitUserRetry = false)
        val allowConnectStart = DiscoveryAccessPolicy.shouldAutoRestartChannel(initialConnectReason, explicitUserRetry = false)
        mdnsDiscovery?.stopDiscovery()
        mdnsDiscovery = null
        isRadarRunning = allowPairingStart || allowConnectStart
        isPairingDiscoveryHealthy = allowPairingStart
        activeRadarFlowMode = radarFlowMode
        AdbPairingOutcomeDispatcher.cancelStaleReplyReopenNotification(this)

        val initialSnapshot = promptState.currentPortSnapshot(DeviceOwnerPromoter.isPromotionActive)
        if (initialSnapshot.pairingPort > 0 || initialSnapshot.connectPort > 0) {
            val token = ensureAttemptToken()
            AdbPairingOutcomeDispatcher.dispatchPortSnapshot(
                this,
                initialSnapshot,
                syncCompanionPortsFromState(),
                radarFlowMode,
                currentAllowDirectEnable,
                attemptToken = token,
                discoveryGeneration = generation
            )
        }
        if (!allowPairingStart && !allowConnectStart) {
            Timber.tag(TAG).w("Both mDNS channels terminally stopped in session; not creating discovery instance")
            if (isForegroundPromoted && !promptState.isPromoting && !DeviceOwnerPromoter.isPromotionActive) {
                AdbPairingOutcomeDispatcher.notifyGuideStatus(
                    context = this,
                    isWirelessAdbOn = isWirelessAdbEnabled(),
                    flowMode = radarFlowMode,
                    isDiscoveryDeniedOrUnavailable = true,
                    allowDirectEnable = currentAllowDirectEnable
                )
            }
            return
        }
        mdnsDiscovery = AdbMdnsDiscovery(
            context = this,
            initialPairingStopReason = initialPairingReason,
            initialConnectStopReason = initialConnectReason,
            onPairingPortDiscovered = { port ->
                postMdnsEventOnMain(generation) {
                    val previousPairingPort = promptState.capturedPairingPort
                    val snapshot = promptState.onPairingPortDiscovered(port, DeviceOwnerPromoter.isPromotionActive)
                    if (snapshot.clearedStickyOutcome) {
                        pendingStickyOutcome = null
                    }
                    if (port > 0 && port != previousPairingPort) {
                        rotateAttemptToken()
                    }
                    AdbPairingOutcomeDispatcher.dispatchPortSnapshot(
                        this,
                        snapshot,
                        syncCompanionPortsFromState(),
                        currentFlowMode,
                        currentAllowDirectEnable,
                        attemptToken = ensureAttemptToken(),
                        discoveryGeneration = generation
                    )
                }
            },
            onConnectPortDiscovered = { port ->
                postMdnsEventOnMain(generation) {
                    val snapshot = promptState.onConnectPortDiscovered(port, DeviceOwnerPromoter.isPromotionActive)
                    val token = ensureAttemptToken()
                    AdbPairingOutcomeDispatcher.dispatchPortSnapshot(
                        this,
                        snapshot,
                        syncCompanionPortsFromState(),
                        currentFlowMode,
                        currentAllowDirectEnable,
                        attemptToken = token,
                        discoveryGeneration = generation
                    )
                }
            },
            onPairingServiceLost = {
                Timber.tag(TAG).i("Pairing service lost via mDNS. Resetting pairing port and invalidating prompt token.")
                postMdnsEventOnMain(generation) {
                    invalidateAttemptToken()
                    val snapshot = promptState.onPairingServiceLost(DeviceOwnerPromoter.isPromotionActive)
                    AdbPairingOutcomeDispatcher.dispatchServiceLost(
                        this,
                        snapshot,
                        syncCompanionPortsFromState(),
                        flowMode = currentFlowMode,
                        discoveryGeneration = generation
                    )
                }
            },
            onConnectServiceLost = {
                Timber.tag(TAG).i("Connect service lost via mDNS. Resetting connect port.")
                postMdnsEventOnMain(generation) {
                    val snapshot = promptState.onConnectServiceLost(DeviceOwnerPromoter.isPromotionActive)
                    AdbPairingOutcomeDispatcher.dispatchServiceLost(
                        this,
                        snapshot,
                        syncCompanionPortsFromState(),
                        connectServiceLost = true,
                        flowMode = currentFlowMode,
                        discoveryGeneration = generation
                    )
                }
            },
            onChannelFailure = { isPairing, reason, errorCode ->
                postMdnsEventOnMain(generation) {
                    if (currentFlowMode != radarFlowMode) return@postMdnsEventOnMain
                    recordChannelStopReason(isPairing, reason, radarFlowMode)
                    val channelName = if (isPairing) "pairing" else "connect"
                    BlackBoxRecorder.recordPairing(
                        context = this,
                        action = "MDNS_CHANNEL_STOPPED",
                        isSuccess = false,
                        details = "channel=$channelName, reason=${reason.name}, code=$errorCode, gen=$generation, flow=${radarFlowMode.name}"
                    )
                    if (DiscoveryAccessPolicy.isTerminalStopReason(reason)) {
                        Timber.tag(TAG).w("mDNS $channelName channel terminally stopped (reason=$reason, code=$errorCode); suppressing auto-retry")
                        if (isPairing) isPairingDiscoveryHealthy = false
                        activeRadarFlowMode = radarFlowMode
                        if (isForegroundPromoted && !promptState.isPromoting && !DeviceOwnerPromoter.isPromotionActive) {
                            if (isPairing && promptState.capturedPairingPort <= 0) {
                                AdbPairingOutcomeDispatcher.notifyDiscoveryDeniedFallback(
                                    context = this,
                                    isWirelessAdbOn = isWirelessAdbEnabled(),
                                    flowMode = radarFlowMode,
                                    allowDirectEnable = currentAllowDirectEnable
                                )
                            } else {
                                AdbPairingOutcomeDispatcher.notifyGuideStatus(
                                    context = this,
                                    isWirelessAdbOn = isWirelessAdbEnabled(),
                                    flowMode = radarFlowMode,
                                    isDiscoveryDeniedOrUnavailable = true,
                                    allowDirectEnable = currentAllowDirectEnable
                                )
                            }
                        }
                    }
                }
            },
            onServiceFailure = { isPairing, _, reason, errorCode ->
                postMdnsEventOnMain(generation) {
                    if (currentFlowMode != radarFlowMode) return@postMdnsEventOnMain
                    val channelName = if (isPairing) "pairing" else "connect"
                    Timber.tag(TAG).w("Single mDNS service rejected on $channelName (reason=$reason, code=$errorCode); sibling services remain active")
                }
            },
            onPairingDiscoveryFailed = {
                postMdnsEventOnMain(generation) {
                    Timber.tag(TAG).w("Pairing mDNS discovery channel failed; marking pairing discovery unhealthy")
                    isPairingDiscoveryHealthy = false
                }
            },
            onAllDiscoveryFailed = {
                postMdnsEventOnMain(generation) {
                    val bothTerminal = DiscoveryAccessPolicy.isTerminalStopReason(
                        AdbPairingServiceController.channelStopReason(isPairing = true, flowMode = radarFlowMode)
                    ) && DiscoveryAccessPolicy.isTerminalStopReason(
                        AdbPairingServiceController.channelStopReason(isPairing = false, flowMode = radarFlowMode)
                    )
                    Timber.tag(TAG).w("All mDNS discovery channels failed (bothTerminal=$bothTerminal)")
                    isRadarRunning = false
                    isPairingDiscoveryHealthy = false
                    if (!bothTerminal) {
                        activeRadarFlowMode = null
                    }
                }
            }
        ).also { discovery ->
            if (!discovery.startDiscovery(allowPairing = allowPairingStart, allowConnect = allowConnectStart)) {
                isRadarRunning = false
                isPairingDiscoveryHealthy = false
                val bothTerminal = DiscoveryAccessPolicy.isTerminalStopReason(
                    AdbPairingServiceController.channelStopReason(isPairing = true, flowMode = radarFlowMode)
                ) && DiscoveryAccessPolicy.isTerminalStopReason(
                    AdbPairingServiceController.channelStopReason(isPairing = false, flowMode = radarFlowMode)
                )
                if (!bothTerminal) {
                    activeRadarFlowMode = null
                }
            }
        }
    }

    private inline fun postMdnsEventOnMain(expectedGeneration: Long, crossinline block: () -> Unit) {
        if (isServiceDestroyed || isStopping || radarGeneration.get() != expectedGeneration) return
        mainHandler.post {
            if (isServiceDestroyed || isStopping || activeInstance?.get() !== this || radarGeneration.get() != expectedGeneration) {
                return@post
            }
            block()
        }
    }

    private fun syncCompanionPortsFromState(): Pair<Int, Int> {
        var newlyDiscoveredPorts: Pair<Int, Int>? = null
        val ports = synchronized(companionSyncLock) {
            val current = promptState.currentPorts()
            capturedPairingPort = current.first
            capturedConnectPort = current.second
            unsubmittedPortCaptureCount = promptState.currentUnsubmittedCaptureCount()
            if ((current.first > 0 || current.second > 0) && current != lastLoggedMdnsPorts) {
                lastLoggedMdnsPorts = current
                newlyDiscoveredPorts = current
            }
            current
        }
        newlyDiscoveredPorts?.let { discovered ->
            BlackBoxRecorder.recordPairing(
                context = this,
                action = "MDNS_PORTS_DISCOVERED",
                isSuccess = true,
                details = "pairAvailable=${discovered.first > 0}, connectAvailable=${discovered.second > 0}"
            )
        }
        if (!isServiceDestroyed && !isStopping) {
            coachStateStore()?.updateAdbPorts(ports.first, ports.second, currentAttemptToken, currentFlowMode)
        }
        return ports
    }

    private fun isAnyChannelDiscoveryDeniedOrUnavailable(mode: WirelessAdbFlowMode = currentFlowMode): Boolean =
        DiscoveryAccessPolicy.isTerminalStopReason(
            AdbPairingServiceController.channelStopReason(isPairing = true, flowMode = mode)
        ) || DiscoveryAccessPolicy.isTerminalStopReason(
            AdbPairingServiceController.channelStopReason(isPairing = false, flowMode = mode)
        )

    private fun promoteToForeground(wirelessAdb: Boolean) {
        val notification = AdbPairingNotificationFactory.buildGuideNotification(
            context = this,
            isWirelessAdbOn = wirelessAdb,
            flowMode = currentFlowMode,
            isDiscoveryDeniedOrUnavailable = isAnyChannelDiscoveryDeniedOrUnavailable(currentFlowMode),
            allowDirectEnable = currentAllowDirectEnable
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isForegroundPromoted = true
    }

    private fun ensureForegroundPromotedSafely() {
        if (isForegroundPromoted || hasForegroundStartFailed) return
        try {
            promoteToForeground(wirelessAdb = false)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed ensuring foreground promotion before stopSelf")
        }
    }

    private fun unregisterAdbWifiObserver() {
        adbWifiObserver?.let {
            try {
                contentResolver.unregisterContentObserver(it)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error unregistering adbWifiObserver")
            }
            adbWifiObserver = null
        }
    }

    private fun stopForegroundAndSelf() {
        isStopping = true
        isForegroundPromoted = false
        isRadarRunning = false
        isPairingDiscoveryHealthy = true
        activeRadarFlowMode = null
        radarGeneration.incrementAndGet()
        clearPersistedFlowState()
        unregisterAdbWifiObserver()
        pendingRadarNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRadarNudgeRunnable = null
        try {
            AdbPairingOutcomeDispatcher.cancelPairingPromptNotification(this)
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error stopping foreground on ACTION_STOP_SERVICE")
        }
        mdnsDiscovery?.stopDiscovery()
        mdnsDiscovery = null
        stopSelf()
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        isForegroundPromoted = false
        isRadarRunning = false
        isPairingDiscoveryHealthy = true
        activeRadarFlowMode = null
        radarGeneration.incrementAndGet()
        AdbPairingServiceController.pendingStopBeforeBind = false
        lastKnownConnectPortBeforeDestroy = capturedConnectPort
        pendingRadarNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRadarNudgeRunnable = null
        mainHandler.removeCallbacksAndMessages(null)
        if (activeInstance?.get() === this) activeInstance = null
        serviceJob.cancel()
        unregisterAdbWifiObserver()
        mdnsDiscovery?.stopDiscovery()
        mdnsDiscovery = null
        promptState.reset()
        currentFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
        currentAllowDirectEnable = false
        currentAttemptToken = ""
        clearPersistedFlowState()
        syncCompanionPortsFromState()
        AdbPairingOutcomeDispatcher.cancelPairingPromptNotification(this)
        super.onDestroy()
    }

    private fun resetStateForFlowModeSwitch(previousMode: WirelessAdbFlowMode, newMode: WirelessAdbFlowMode) {
        cancelPendingIntentForMode(previousMode)
        AdbPairingOutcomeDispatcher.cancelPairingPromptNotification(this)
        promptState.reset()
        syncCompanionPortsFromState()
        val sticky = pendingStickyOutcome
        val stickyMismatches = when (sticky) {
            is StickyOutcomePayload.OemPermission -> sticky.flowMode != newMode
            is StickyOutcomePayload.BlockingUsers,
            is StickyOutcomePayload.AccountsBlocking -> newMode != WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
            null -> false
        }
        if (stickyMismatches) {
            pendingStickyOutcome = null
        }
        rotateAttemptToken()
    }

    internal fun isLive(): Boolean = !isServiceDestroyed && !isStopping
    internal fun isDestroyedFlag(): Boolean = isServiceDestroyed
    internal fun activeFlowMode(): WirelessAdbFlowMode = currentFlowMode
    internal fun activeAllowDirectEnable(): Boolean = currentAllowDirectEnable
    internal fun isServicePromoting(): Boolean = promptState.isPromoting
    internal fun currentOrRotatedAttemptToken(): String = ensureAttemptToken()
    internal fun postToMain(block: () -> Unit) {
        mainHandler.post(block)
    }

    internal fun refreshPromptIfAvailable() {
        promptState.refreshPromptPorts(DeviceOwnerPromoter.isPromotionActive)?.let { (pairPort, connPort) ->
            AdbPairingOutcomeDispatcher.notifyPairingPrompt(
                this,
                pairPort,
                connPort,
                alertOnce = true,
                flowMode = currentFlowMode,
                allowDirectEnable = currentAllowDirectEnable,
                attemptToken = ensureAttemptToken()
            )
        }
    }

    internal fun clearStickyOutcomeSync(
        isExternalPromotionActive: Boolean,
        refreshPrompt: Boolean
    ) = promptState.clearStickyOutcome(
        isExternalPromotionActive = isExternalPromotionActive,
        refreshPrompt = refreshPrompt
    )

    internal fun restartMdnsIfNeeded(forConnectPort: Boolean, explicitUserRetry: Boolean = false) {
        if (!isLive() || !isWirelessAdbEnabled()) return
        val targetMode = currentFlowMode
        if (explicitUserRetry) {
            AdbPairingServiceController.resetChannelStopReason(isPairing = !forConnectPort)
        }
        val channelReason = AdbPairingServiceController.channelStopReason(isPairing = !forConnectPort, flowMode = targetMode)
        if (!DiscoveryAccessPolicy.shouldAutoRestartChannel(channelReason, explicitUserRetry)) {
            Timber.tag(TAG).w(
                "Skipping restartMdnsIfNeeded(forConnectPort=%b): stopped in this session (%s)",
                forConnectPort,
                channelReason
            )
            return
        }
        val needsPairing = !forConnectPort && promptState.capturedPairingPort <= 0 && !promptState.isPromoting
        val needsConnect = forConnectPort && promptState.capturedConnectPort <= 0
        if (needsPairing || needsConnect) {
            Timber.tag(TAG).i("Refreshing single mDNS channel (forConnectPort=$forConnectPort, explicitRetry=$explicitUserRetry)")
            val discovery = mdnsDiscovery
            if (discovery != null) {
                val started = discovery.restartChannel(isPairing = !forConnectPort, explicitUserRetry = explicitUserRetry)
                if (started) {
                    isRadarRunning = true
                    if (!forConnectPort) isPairingDiscoveryHealthy = true
                    activeRadarFlowMode = targetMode
                }
            } else {
                startMdnsRadar()
            }
        }
    }

    internal fun stopSafelyFromController() {
        ensureForegroundPromotedSafely()
        stopForegroundAndSelf()
    }

    private fun ensureAttemptToken(): String {
        if (currentAttemptToken.isBlank()) {
            return rotateAttemptToken()
        }
        return currentAttemptToken
    }

    private fun rotateAttemptToken(): String {
        val token = "${currentFlowMode.name}:${System.nanoTime()}:${attemptTokenSeq.incrementAndGet()}"
        currentAttemptToken = token
        persistFlowState(currentFlowMode, currentAllowDirectEnable)
        return token
    }

    private fun invalidateAttemptToken() {
        currentAttemptToken = ""
        cancelPendingIntentForMode(currentFlowMode)
        persistFlowState(currentFlowMode, currentAllowDirectEnable)
    }

    private fun cancelPendingIntentForMode(mode: WirelessAdbFlowMode) =
        WirelessAdbFlowStateStore.cancelPendingIntentForMode(this, mode)

    private fun persistFlowState(mode: WirelessAdbFlowMode, allowDirectEnable: Boolean) =
        WirelessAdbFlowStateStore.persist(this, mode, allowDirectEnable, currentAttemptToken)

    private fun restorePersistedFlowState() {
        WirelessAdbFlowStateStore.restore(this)?.let { restored ->
            currentFlowMode = restored.flowMode
            currentAllowDirectEnable = restored.allowDirectEnable
            currentAttemptToken = restored.attemptToken
        }
    }

    private fun clearPersistedFlowState() = WirelessAdbFlowStateStore.clear(this)

    override fun onBind(intent: Intent?): IBinder? = null

    sealed class StickyOutcomePayload {
        data class BlockingUsers(val usersJson: String, val connectPort: Int) : StickyOutcomePayload()
        data class OemPermission(
            val oemTypeName: String,
            val connectPort: Int,
            val flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            val allowDirectEnable: Boolean = false
        ) : StickyOutcomePayload()
        data class AccountsBlocking(val accountsJson: String, val connectPort: Int) : StickyOutcomePayload()
    }

    companion object {
        fun discoveredConnectCandidates(): List<Pair<Int, String?>> =
            activeInstance?.get()?.mdnsDiscovery?.connectCandidates().orEmpty()

        private const val TAG = "AntiPorn_PairingSvc"
        const val CHANNEL_ID_GUIDE = "provisioning_guide_silent_v1"
        const val CHANNEL_ID_HEADS_UP = "provisioning_pairing_heads_up_v3"
        const val NOTIFICATION_ID = NotificationRegistry.ADB_PAIRING_ID
        const val PAIRING_PROMPT_NOTIFICATION_ID = 9902
        const val SUCCESS_NOTIFICATION_ID = 9903

        @Volatile var capturedPairingPort: Int = 0
        @Volatile var capturedConnectPort: Int = 0
        @Volatile var unsubmittedPortCaptureCount: Int = 0
        @Volatile var pendingStickyOutcome: StickyOutcomePayload? = null
        internal var pairingDiscoveryStopReason: DiscoveryStopReason
            get() = AdbPairingServiceController.pairingDiscoveryStopReason
            set(value) { AdbPairingServiceController.pairingDiscoveryStopReason = value }
        internal var connectDiscoveryStopReason: DiscoveryStopReason
            get() = AdbPairingServiceController.connectDiscoveryStopReason
            set(value) { AdbPairingServiceController.connectDiscoveryStopReason = value }

        internal fun recordChannelStopReason(
            isPairing: Boolean,
            reason: DiscoveryStopReason,
            flowMode: WirelessAdbFlowMode? = AdbPairingServiceController.discoveryOwnerFlowMode
        ) = AdbPairingServiceController.recordChannelStopReason(isPairing, reason, flowMode)

        internal fun resetDiscoveryStopReasons() = AdbPairingServiceController.resetDiscoveryStopReasons()

        fun isPairingDiscoveryDenied(flowMode: WirelessAdbFlowMode? = null): Boolean =
            AdbPairingServiceController.isPairingDiscoveryDenied(flowMode)

        fun isConnectDiscoveryDenied(flowMode: WirelessAdbFlowMode? = null): Boolean =
            AdbPairingServiceController.isConnectDiscoveryDenied(flowMode)

        fun isConnectDiscoveryInvalidConfig(flowMode: WirelessAdbFlowMode? = null): Boolean =
            AdbPairingServiceController.isConnectDiscoveryInvalidConfig(flowMode)

        private var activeInstance: WeakReference<AdbPairingNotificationService>?
            get() = AdbPairingServiceController.activeInstance
            set(value) {
                AdbPairingServiceController.activeInstance = value
            }

        const val ACTION_START_SERVICE = "com.drmohammed.antiporn.START_PAIRING_SERVICE"
        const val ACTION_STOP_SERVICE = "com.drmohammed.antiporn.STOP_PAIRING_SERVICE"
        const val ACTION_REFRESH_ACK_STATE = "com.drmohammed.antiporn.ACTION_REFRESH_ACK_STATE"
        const val ACTION_CLEAR_STICKY_OUTCOME = "com.drmohammed.antiporn.ACTION_CLEAR_STICKY_OUTCOME"
        const val ACTION_PAIRING_PROMPT_DISMISSED = "com.drmohammed.antiporn.ACTION_PAIRING_PROMPT_DISMISSED"
        const val ACTION_REOPEN_PAIRING_PROMPT = "com.drmohammed.antiporn.ACTION_REOPEN_PAIRING_PROMPT"
        const val ACTION_SUBMIT_PAIRING_CODE = "com.drmohammed.antiporn.ACTION_SUBMIT_PAIRING_CODE"
        const val ACTION_SUBMIT_SILENT_UPGRADE_CODE = "com.drmohammed.antiporn.ACTION_SUBMIT_SILENT_UPGRADE_CODE"
        const val ACTION_ASK_COACH_TEXT = "com.drmohammed.antiporn.provisioning.action.ASK_COACH_TEXT"
        const val EXTRA_COACH_QUESTION = "extra_coach_question"
        const val EXTRA_DISCOVERY_GENERATION = "extra_discovery_generation"
        const val ACTION_REFRESH_MDNS = "com.drmohammed.antiporn.ACTION_REFRESH_MDNS"
        const val EXTRA_EXPLICIT_USER_RETRY = "extra_explicit_user_retry"
        const val EXTRA_FOR_CONNECT_PORT = "extra_for_connect_port"
        const val ACTION_PORTS_DISCOVERED = "com.drmohammed.antiporn.PORTS_DISCOVERED"
        const val ACTION_FGS_START_FAILED = "com.drmohammed.antiporn.ACTION_FGS_START_FAILED"
        const val EXTRA_FGS_ERROR_MESSAGE = "extra_fgs_error_message"
        const val EXTRA_PAIRING_PORT = "extra_pairing_port"
        const val EXTRA_CONNECT_PORT = "extra_connect_port"
        const val EXTRA_CONNECT_SERVICE_LOST = "extra_connect_service_lost"
        const val EXTRA_UNSUBMITTED_CAPTURE_COUNT = "extra_unsubmitted_capture_count"
        const val EXTRA_SUPPRESS_REPROMPT = "extra_suppress_reprompt"

        internal fun submitActionForMode(flowMode: WirelessAdbFlowMode): String =
            when (flowMode) {
                WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING -> ACTION_SUBMIT_PAIRING_CODE
                WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE -> ACTION_SUBMIT_SILENT_UPGRADE_CODE
            }

        internal fun replyRequestCodeForMode(flowMode: WirelessAdbFlowMode): Int =
            when (flowMode) {
                WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING -> NotificationRegistry.REQUEST_CODE_PAIRING_REPLY
                WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE -> NotificationRegistry.REQUEST_CODE_PAIRING_REPLY_SILENT_UPGRADE
            }

        fun reportConnectDiscoveryAttempt(attempt: Int) =
            AdbPairingServiceController.reportConnectDiscoveryAttempt(attempt)

        fun resetUnsubmittedCaptureCount() {
            unsubmittedPortCaptureCount = 0
            activeInstance?.get()?.let { svc ->
                svc.promptState.resetUnsubmittedCaptureCount()
            }
        }

        fun refreshNotificationState(context: Context) =
            AdbPairingServiceController.refreshNotificationState(context)

        fun clearStickyOutcome(context: Context, suppressReprompt: Boolean = false) =
            AdbPairingServiceController.clearStickyOutcome(context, suppressReprompt)

        @JvmOverloads
        fun refreshMdns(
            context: Context,
            forConnectPort: Boolean = false,
            flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            allowDirectEnable: Boolean = false,
            allowServiceStart: Boolean = true,
            explicitUserRetry: Boolean = false
        ) = AdbPairingServiceController.refreshMdns(context, forConnectPort, flowMode, allowDirectEnable, allowServiceStart, explicitUserRetry)

        fun start(
            context: Context,
            flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            allowDirectEnable: Boolean = false
        ) = AdbPairingServiceController.start(context, flowMode, allowDirectEnable)

        @VisibleForTesting
        internal fun shouldStopServiceForOwner(
            isDeviceOwner: Boolean,
            activeFlowMode: WirelessAdbFlowMode?,
            expectedMode: WirelessAdbFlowMode,
            isServicePromoting: Boolean,
            isExternalPromotionActive: Boolean
        ): Boolean = AdbPairingServiceController.shouldStopServiceForOwner(
            isDeviceOwner = isDeviceOwner,
            activeFlowMode = activeFlowMode,
            expectedMode = expectedMode,
            isServicePromoting = isServicePromoting,
            isExternalPromotionActive = isExternalPromotionActive
        )

        fun isServiceActive(): Boolean = AdbPairingServiceController.isServiceActive()

        fun activeFlowMode(): WirelessAdbFlowMode? = AdbPairingServiceController.activeFlowMode()

        fun stopIfOwnedBy(context: Context, expectedMode: WirelessAdbFlowMode): Boolean =
            AdbPairingServiceController.stopIfOwnedBy(context, expectedMode)

        fun stop(context: Context) = AdbPairingServiceController.stop(context)
    }
}
