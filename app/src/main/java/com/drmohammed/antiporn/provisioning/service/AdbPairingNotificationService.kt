package com.drmohammed.antiporn.provisioning.service

import android.app.ActivityManager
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
import com.drmohammed.antiporn.provisioning.engine.AdbMdnsDiscovery
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.provisioning.engine.ProvisioningAckStore
import com.drmohammed.antiporn.provisioning.engine.ProvisioningFreezeRecoveryStore
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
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
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground Service managing mDNS discovery, live settings guidance via ContentObserver,
 * and the high-priority Heads-Up pairing prompt notification.
 */
class AdbPairingNotificationService : Service() {

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.Main + serviceJob)
    private val mainHandler = Handler(Looper.getMainLooper())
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
            pendingStartCount.updateAndGet { c -> if (c > 0) c - 1 else 0 }
            pendingStopBeforeBind = false
            stopSelf()
            return
        }

        if (pendingStopBeforeBind) {
            pendingStopBeforeBind = false
            stoppedInOnCreate = true
            stopForegroundAndSelf()
            return
        }

        restorePersistedFlowState()
        registerAdbWifiObserver()
        val wirelessAdb = isWirelessAdbEnabled()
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
        pendingStartCount.updateAndGet { c -> if (c > 0) c - 1 else 0 }
        if (stoppedInOnCreate || pendingStopBeforeBind) {
            stoppedInOnCreate = false
            pendingStopBeforeBind = false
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
                currentFlowMode = WirelessAdbFlowMode.fromIntent(intent)
                currentAllowDirectEnable = WirelessAdbFlowMode.allowDirectEnableFromIntent(intent, false)
                persistFlowState(currentFlowMode, currentAllowDirectEnable)
            } else {
                var changed = false
                if (intent.hasExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE)) {
                    currentFlowMode = WirelessAdbFlowMode.fromIntent(intent)
                    changed = true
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
                stopSelf(startId)
                return START_NOT_STICKY
            }
        } else if (action == ACTION_START_SERVICE) {
            AdbPairingOutcomeDispatcher.notifyGuideStatus(this, isWirelessAdbEnabled(), currentFlowMode)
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
                        allowDirectEnable = currentAllowDirectEnable
                    )
                }
                return START_NOT_STICKY
            }
            ACTION_CLEAR_STICKY_OUTCOME -> {
                handleClearStickyOutcome(refreshPrompt = !intent.getBooleanExtra(EXTRA_SUPPRESS_REPROMPT, false))
                return START_NOT_STICKY
            }
            ACTION_SUBMIT_PAIRING_CODE -> {
                handleSubmitPairingCodeIntent(intent)
                return START_NOT_STICKY
            }
            ACTION_REFRESH_MDNS -> {
                isStopping = false
                if (!promptState.isPromoting && isWirelessAdbEnabled() &&
                    (promptState.capturedPairingPort <= 0 || promptState.capturedConnectPort <= 0)
                ) {
                    Timber.tag(TAG).i("Refreshing mDNS radar after stalled discovery")
                    mdnsDiscovery?.restartDiscovery() ?: startMdnsRadar()
                } else if (mdnsDiscovery == null) {
                    startMdnsRadar()
                }
                return START_NOT_STICKY
            }
        }
        isStopping = false
        startMdnsRadar()
        return START_NOT_STICKY
    }

    private fun handleSubmitPairingCodeIntent(intent: Intent) {
        val rawCode = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(PairingCodeReceiver.EXTRA_PAIRING_CODE)?.toString()
        val code = PairingCodeReceiver.sanitizePairingCode(rawCode)
        val ports = promptState.currentPorts()
        val port = intent.getIntExtra(EXTRA_PAIRING_PORT, 0).takeIf { it > 0 } ?: ports.first
        val connectPort = ports.second.takeIf { it > 0 } ?: intent.getIntExtra(EXTRA_CONNECT_PORT, 0)

        if (code.length == 6 && port > 0) {
            handlePairingCodeSubmission(code, port, connectPort)
        } else {
            AdbPairingOutcomeDispatcher.dispatchInvalidPairingInput(
                this,
                rawCode == null,
                code.length,
                port,
                ports,
                currentFlowMode,
                currentAllowDirectEnable
            )
        }
    }

    private fun handlePairingCodeSubmission(code: String, port: Int, connectPort: Int) {
        val flowMode = currentFlowMode
        val allowDirectEnable = currentAllowDirectEnable
        val isSilentUpgrade = flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE
        if (isSilentUpgrade || ProvisioningAckStore.hasValidAck(this)) {
            beginPromotionWithPairingCode(code, port, connectPort, flowMode, allowDirectEnable)
            return
        }
        if (pendingSubmissionCheckJob?.isActive == true || promptState.isPromoting || DeviceOwnerPromoter.isPromotionActive) {
            Timber.tag(TAG).w("Promotion or danger-ack check already in progress, ignoring duplicate submit")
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
            beginPromotionWithPairingCode(code, port, connectPort, flowMode, allowDirectEnable)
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
            Timber.tag(TAG).w("Promotion already in progress, ignoring duplicate submit")
            return
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.notify(
            PAIRING_PROMPT_NOTIFICATION_ID,
            AdbPairingNotificationFactory.buildInProgressNotification(this, flowMode = flowMode)
        )

        val dispatchCtx = OutcomeDispatchContext(
            context = this,
            promptState = promptState,
            pairingPort = port,
            connectPort = connectPort,
            onStopService = ::stopForegroundAndSelf,
            flowMode = flowMode,
            allowDirectEnable = allowDirectEnable
        )
        serviceScope.launch {
            try {
                val result = if (isSilentUpgrade) {
                    DeviceOwnerPromoter.pairAndUpgradeSilentPermissions(this@AdbPairingNotificationService, port, 0, code)
                } else {
                    DeviceOwnerPromoter.pairAndPromote(this@AdbPairingNotificationService, port, 0, code)
                }
                AdbPairingOutcomeDispatcher.dispatchResult(dispatchCtx, result)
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
        AdbPairingOutcomeDispatcher.dispatchClearSticky(this, snapshot, currentFlowMode, currentAllowDirectEnable)
    }

    private fun registerAdbWifiObserver() {
        try {
            val uri = Settings.Global.getUriFor("adb_wifi_enabled")
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    if (isStopping || isServiceDestroyed) return
                    val isEnabled = isWirelessAdbEnabled()
                    Timber.tag(TAG).i("Observed adb_wifi_enabled change: $isEnabled")
                    AdbPairingOutcomeDispatcher.notifyGuideStatus(this@AdbPairingNotificationService, isEnabled, currentFlowMode)
                }
            }
            adbWifiObserver = observer
            contentResolver.registerContentObserver(uri, false, observer)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed registering ContentObserver for adb_wifi_enabled: ${e.message}")
        }
    }

    private fun isWirelessAdbEnabled(): Boolean = try {
        Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "Failed reading adb_wifi_enabled")
        false
    }

    private fun startMdnsRadar() {
        val initialSnapshot = promptState.currentPortSnapshot(DeviceOwnerPromoter.isPromotionActive)
        if (initialSnapshot.pairingPort > 0 || initialSnapshot.connectPort > 0) {
            AdbPairingOutcomeDispatcher.dispatchPortSnapshot(
                this,
                initialSnapshot,
                syncCompanionPortsFromState(),
                currentFlowMode,
                currentAllowDirectEnable
            )
        }
        mdnsDiscovery?.stopDiscovery()
        mdnsDiscovery = AdbMdnsDiscovery(
            context = this,
            onPairingPortDiscovered = { port ->
                postMdnsEventOnMain {
                    val snapshot = promptState.onPairingPortDiscovered(port, DeviceOwnerPromoter.isPromotionActive)
                    AdbPairingOutcomeDispatcher.dispatchPortSnapshot(
                        this,
                        snapshot,
                        syncCompanionPortsFromState(),
                        currentFlowMode,
                        currentAllowDirectEnable
                    )
                }
            },
            onConnectPortDiscovered = { port ->
                postMdnsEventOnMain {
                    val snapshot = promptState.onConnectPortDiscovered(port, DeviceOwnerPromoter.isPromotionActive)
                    AdbPairingOutcomeDispatcher.dispatchPortSnapshot(
                        this,
                        snapshot,
                        syncCompanionPortsFromState(),
                        currentFlowMode,
                        currentAllowDirectEnable
                    )
                }
            },
            onPairingServiceLost = {
                Timber.tag(TAG).i("Pairing service lost via mDNS. Resetting pairing port.")
                postMdnsEventOnMain {
                    val snapshot = promptState.onPairingServiceLost(DeviceOwnerPromoter.isPromotionActive)
                    AdbPairingOutcomeDispatcher.dispatchServiceLost(this, snapshot, syncCompanionPortsFromState())
                }
            },
            onConnectServiceLost = {
                Timber.tag(TAG).i("Connect service lost via mDNS. Resetting connect port.")
                postMdnsEventOnMain {
                    val snapshot = promptState.onConnectServiceLost(DeviceOwnerPromoter.isPromotionActive)
                    AdbPairingOutcomeDispatcher.dispatchServiceLost(this, snapshot, syncCompanionPortsFromState(), connectServiceLost = true)
                }
            }
        ).also { it.startDiscovery() }
    }

    private inline fun postMdnsEventOnMain(crossinline block: () -> Unit) {
        if (isServiceDestroyed || isStopping) return
        mainHandler.post {
            if (isServiceDestroyed || isStopping || activeInstance?.get() !== this) return@post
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
        return ports
    }

    private fun promoteToForeground(wirelessAdb: Boolean) {
        val notification = AdbPairingNotificationFactory.buildGuideNotification(this, wirelessAdb, currentFlowMode)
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
        clearPersistedFlowState()
        unregisterAdbWifiObserver()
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
        pendingStopBeforeBind = false
        lastKnownConnectPortBeforeDestroy = capturedConnectPort
        mainHandler.removeCallbacksAndMessages(null)
        if (activeInstance?.get() === this) activeInstance = null
        serviceJob.cancel()
        unregisterAdbWifiObserver()
        mdnsDiscovery?.stopDiscovery()
        mdnsDiscovery = null
        promptState.reset()
        currentFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
        currentAllowDirectEnable = false
        clearPersistedFlowState()
        syncCompanionPortsFromState()
        AdbPairingOutcomeDispatcher.cancelPairingPromptNotification(this)
        super.onDestroy()
    }

    private fun persistFlowState(mode: WirelessAdbFlowMode, allowDirectEnable: Boolean) {
        try {
            getSharedPreferences(FLOW_STATE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PERSISTED_FLOW_MODE, mode.name)
                .putBoolean(KEY_PERSISTED_ALLOW_DIRECT_ENABLE, allowDirectEnable)
                .apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed persisting wireless ADB flow state")
        }
    }

    private fun restorePersistedFlowState() {
        try {
            val prefs = getSharedPreferences(FLOW_STATE_PREFS, Context.MODE_PRIVATE)
            val savedName = prefs.getString(KEY_PERSISTED_FLOW_MODE, null)
            currentFlowMode = savedName?.let { raw ->
                WirelessAdbFlowMode.entries.firstOrNull { it.name == raw }
            } ?: WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
            currentAllowDirectEnable = prefs.getBoolean(KEY_PERSISTED_ALLOW_DIRECT_ENABLE, false)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed restoring persisted wireless ADB flow state")
        }
    }

    private fun clearPersistedFlowState() {
        try {
            getSharedPreferences(FLOW_STATE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed clearing persisted wireless ADB flow state")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    sealed class StickyOutcomePayload {
        data class BlockingUsers(val usersJson: String, val connectPort: Int) : StickyOutcomePayload()
        data class OemPermission(
            val oemTypeName: String,
            val connectPort: Int,
            val flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
        ) : StickyOutcomePayload()
        data class AccountsBlocking(val accountsJson: String, val connectPort: Int) : StickyOutcomePayload()
    }

    companion object {
        fun discoveredConnectCandidates(): List<Pair<Int, String?>> =
            activeInstance?.get()?.mdnsDiscovery?.connectCandidates().orEmpty()
        private const val TAG = "AntiPorn_PairingSvc"
        private const val FLOW_STATE_PREFS = "adb_pairing_flow_state_prefs"
        private const val KEY_PERSISTED_FLOW_MODE = "persisted_flow_mode"
        private const val KEY_PERSISTED_ALLOW_DIRECT_ENABLE = "persisted_allow_direct_enable"
        const val CHANNEL_ID_GUIDE = "provisioning_guide_silent_v1"
        const val CHANNEL_ID_HEADS_UP = "provisioning_pairing_heads_up_v2"
        const val NOTIFICATION_ID = NotificationRegistry.ADB_PAIRING_ID
        const val PAIRING_PROMPT_NOTIFICATION_ID = 9902
        const val SUCCESS_NOTIFICATION_ID = 9903

        @Volatile var capturedPairingPort: Int = 0
        fun reportConnectDiscoveryAttempt(attempt: Int) {
            if (attempt !in 1..2) return
            val svc = activeInstance?.get() ?: return
            svc.mainHandler.post {
                if (!svc.isServiceDestroyed && !svc.isStopping && activeInstance?.get() === svc && svc.promptState.isPromoting && DeviceOwnerPromoter.isPromotionActive) {
                    (svc.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.notify(
                        PAIRING_PROMPT_NOTIFICATION_ID,
                        AdbPairingNotificationFactory.buildInProgressNotification(svc, attempt, svc.currentFlowMode)
                    )
                }
            }
        }
        @Volatile var capturedConnectPort: Int = 0
        @Volatile var unsubmittedPortCaptureCount: Int = 0
        @Volatile var pendingStickyOutcome: StickyOutcomePayload? = null
        @Volatile private var activeInstance: WeakReference<AdbPairingNotificationService>? = null
        private val pendingStartCount = AtomicInteger(0)
        @Volatile private var pendingStopBeforeBind = false

        private fun isProcessForegrounded(): Boolean = try {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking process foreground state")
            false
        }

        const val ACTION_START_SERVICE = "com.drmohammed.antiporn.START_PAIRING_SERVICE"
        const val ACTION_STOP_SERVICE = "com.drmohammed.antiporn.STOP_PAIRING_SERVICE"
        const val ACTION_REFRESH_ACK_STATE = "com.drmohammed.antiporn.ACTION_REFRESH_ACK_STATE"
        const val ACTION_CLEAR_STICKY_OUTCOME = "com.drmohammed.antiporn.ACTION_CLEAR_STICKY_OUTCOME"
        const val ACTION_SUBMIT_PAIRING_CODE = "com.drmohammed.antiporn.ACTION_SUBMIT_PAIRING_CODE"
        const val ACTION_REFRESH_MDNS = "com.drmohammed.antiporn.ACTION_REFRESH_MDNS"
        const val ACTION_PORTS_DISCOVERED = "com.drmohammed.antiporn.PORTS_DISCOVERED"
        const val EXTRA_PAIRING_PORT = "extra_pairing_port"
        const val EXTRA_CONNECT_PORT = "extra_connect_port"
        const val EXTRA_CONNECT_SERVICE_LOST = "extra_connect_service_lost"
        const val EXTRA_UNSUBMITTED_CAPTURE_COUNT = "extra_unsubmitted_capture_count"
        const val EXTRA_SUPPRESS_REPROMPT = "extra_suppress_reprompt"

        fun resetUnsubmittedCaptureCount() {
            unsubmittedPortCaptureCount = 0
            activeInstance?.get()?.let { svc ->
                svc.promptState.resetUnsubmittedCaptureCount()
            }
        }

        fun refreshNotificationState(context: Context) {
            if (capturedPairingPort <= 0) return
            val svc = activeInstance?.get()
            if (svc != null && !svc.isServiceDestroyed && !svc.isStopping) {
                svc.mainHandler.post {
                    if (!svc.isServiceDestroyed && !svc.isStopping) {
                        svc.promptState.refreshPromptPorts(DeviceOwnerPromoter.isPromotionActive)?.let { (pairPort, connPort) ->
                            AdbPairingOutcomeDispatcher.notifyPairingPrompt(
                                svc,
                                pairPort,
                                connPort,
                                alertOnce = true,
                                flowMode = svc.currentFlowMode,
                                allowDirectEnable = svc.currentAllowDirectEnable
                            )
                        }
                    }
                }
                return
            }
            if (!isProcessForegrounded()) {
                Timber.tag(TAG).d("Skipping ACTION_REFRESH_ACK_STATE FGS start while app is backgrounded")
                return
            }
            val appCtx = context.applicationContext ?: context
            val intent = Intent(appCtx, AdbPairingNotificationService::class.java).apply { action = ACTION_REFRESH_ACK_STATE }
            pendingStopBeforeBind = false
            pendingStartCount.incrementAndGet()
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) appCtx.startForegroundService(intent) else appCtx.startService(intent)
            } catch (e: Exception) {
                pendingStartCount.updateAndGet { c -> if (c > 0) c - 1 else 0 }
                Timber.tag(TAG).w(e, "Failed starting service for ACTION_REFRESH_ACK_STATE")
            }
        }

        fun clearStickyOutcome(context: Context, suppressReprompt: Boolean = false) {
            pendingStickyOutcome = null
            activeInstance?.get()?.takeIf { !it.isServiceDestroyed && !it.isStopping }?.let { svc ->
                svc.mainHandler.post {
                    if (!svc.isServiceDestroyed && !svc.isStopping) {
                        svc.handleClearStickyOutcome(refreshPrompt = !suppressReprompt)
                    }
                }
                return
            }
            if (!DeviceOwnerPromoter.isPromotionActive) {
                AdbPairingOutcomeDispatcher.cancelPairingPromptNotification(context)
            }
        }

        @JvmOverloads
        fun refreshMdns(
            context: Context,
            forConnectPort: Boolean = false,
            flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            allowDirectEnable: Boolean = false,
            allowServiceStart: Boolean = true
        ) {
            if (!forConnectPort && (capturedPairingPort > 0 || DeviceOwnerPromoter.isPromotionActive)) return
            if (forConnectPort && capturedConnectPort > 0) return
            val svc = activeInstance?.get()
            if (svc != null && !svc.isServiceDestroyed && !svc.isStopping) {
                svc.mainHandler.post {
                    if (svc.isServiceDestroyed || svc.isStopping || !svc.isWirelessAdbEnabled()) return@post
                    val needsPairing = !forConnectPort && svc.promptState.capturedPairingPort <= 0 && !svc.promptState.isPromoting
                    val needsConnect = forConnectPort && svc.promptState.capturedConnectPort <= 0
                    if (needsPairing || needsConnect) {
                        Timber.tag(TAG).i("Refreshing mDNS radar in-process after stalled discovery (forConnectPort=$forConnectPort)")
                        svc.mdnsDiscovery?.restartDiscovery() ?: svc.startMdnsRadar()
                    }
                }
                return
            }
            if (!allowServiceStart || !isProcessForegrounded()) {
                Timber.tag(TAG).d(
                    "Skipping refreshMdns service start (allowServiceStart=%b, foreground=%b)",
                    allowServiceStart,
                    isProcessForegrounded()
                )
                return
            }
            start(context.applicationContext ?: context, flowMode = flowMode, allowDirectEnable = allowDirectEnable)
        }

        fun start(
            context: Context,
            flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            allowDirectEnable: Boolean = false
        ) {
            val intent = Intent(context, AdbPairingNotificationService::class.java).apply {
                action = ACTION_START_SERVICE
                putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, flowMode.name)
                putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, allowDirectEnable)
            }
            pendingStopBeforeBind = false
            pendingStartCount.incrementAndGet()
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
            } catch (e: Exception) {
                pendingStartCount.updateAndGet { c -> if (c > 0) c - 1 else 0 }
                Timber.tag(TAG).w(e, "Failed starting AdbPairingNotificationService")
            }
        }

        fun stop(context: Context) {
            try {
                val svc = activeInstance?.get()
                if (svc != null && !svc.isServiceDestroyed) {
                    svc.mainHandler.post {
                        if (!svc.isServiceDestroyed) {
                            svc.ensureForegroundPromotedSafely()
                            svc.stopForegroundAndSelf()
                        }
                    }
                    return
                }
                if (pendingStartCount.get() > 0) {
                    pendingStopBeforeBind = true
                    val racedSvc = activeInstance?.get()
                    if (racedSvc != null && !racedSvc.isServiceDestroyed) {
                        pendingStopBeforeBind = false
                        racedSvc.mainHandler.post {
                            if (!racedSvc.isServiceDestroyed) {
                                racedSvc.ensureForegroundPromotedSafely()
                                racedSvc.stopForegroundAndSelf()
                            }
                        }
                    }
                    return
                }
                AdbPairingOutcomeDispatcher.cancelPairingPromptNotification(context)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed stopping AdbPairingNotificationService")
            }
        }
    }
}
