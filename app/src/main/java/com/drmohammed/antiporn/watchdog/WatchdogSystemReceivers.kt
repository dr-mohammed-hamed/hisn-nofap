package com.drmohammed.antiporn.watchdog

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.PackageChangeHandler
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.core.network.PhysicalNetworkResolver
import com.drmohammed.antiporn.core.network.dns.DnsResilienceManager
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ota.repository.OtaRepository
import com.drmohammed.antiporn.services.NetworkWatchdog
import com.drmohammed.antiporn.waqfa.engine.WaqfaForegroundWatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages [NetworkWatchdog], dynamic package/screen receivers, and the 15-minute
 * periodic heartbeat for [ProtectionWatchdogRuntime].
 */
internal class WatchdogSystemReceivers(
    private val driftTracker: ProtectionWatchdogRuntime.ExternalDnsDriftTracker,
    private val isActiveGeneration: (Long) -> Boolean,
    private val scheduleCheck: (Long) -> Unit,
    private val enqueueImmediateCheck: () -> Unit,
    private val postDebouncedLocked: (Long, () -> Unit) -> Unit
) {

    companion object {
        private const val TAG = "AntiPorn_WatchReceivers"
        private const val SCREEN_DEBOUNCE_DELAY_MS = 500L
        private const val HEARTBEAT_INTERVAL_MS = 15 * 60_000L
        private const val CLOUD_HEARTBEAT_INTERVAL_MS = 24 * 3600 * 1000L
        private const val OTA_UPDATE_CHECK_INTERVAL_MS = 12 * 3600 * 1000L
        private const val OTA_FAILURE_RETRY_INTERVAL_MS = 2 * 3600 * 1000L
    }

    private val networkWatchdog = NetworkWatchdog()
    private var isNetworkRegistered = false
    private var isPackageReceiverRegistered = false
    private var packageReceiver: BroadcastReceiver? = null
    private var isScreenReceiverRegistered = false
    private var screenReceiver: BroadcastReceiver? = null

    private val isSyncingApprovals = AtomicBoolean(false)
    private val needsApprovalResync = AtomicBoolean(false)
    private val lastCloudHeartbeatElapsed = AtomicLong(0L)
    private val lastOtaCheckElapsed = AtomicLong(0L)
    private val lastOtaCheckSucceeded = AtomicBoolean(true)
    private val otaCheckInFlight = AtomicBoolean(false)
    @Volatile
    private var heartbeatJob: Job? = null

    fun registerAll(appContext: Context, scope: CoroutineScope, gen: Long) {
        registerNetworkWatchdog(appContext, scope)
        registerPackageReceiver(appContext)
        registerScreenReceiver(appContext, scope, gen)
        startHeartbeat(appContext, scope, gen)
    }

    fun unregisterAll(appContext: Context) {
        unregisterNetworkWatchdog()
        unregisterPackageReceiver(appContext)
        unregisterScreenReceiver(appContext)
        heartbeatJob?.cancel()
        heartbeatJob = null
        Timber.tag(TAG).i("Layer 3 - Periodic heartbeat cancelled")
    }

    private fun registerNetworkWatchdog(appContext: Context, scope: CoroutineScope) {
        if (isNetworkRegistered) return
        networkWatchdog.register(
            context = appContext,
            onNetworkChanged = null,
            onDetailedNetworkTransition = { reason, network, transport ->
                if (reason.startsWith("net_validated")) {
                    driftTracker.reset()
                }
                DnsResilienceManager.onNetworkChanged(appContext, reason, network, transport)
            }
        ) {
            val isPendingDpmSync = CurfewConfig.isPendingDpmPrivateDnsSync(appContext)
            val delayMs = if (isPendingDpmSync) 250L else 1000L
            Timber.tag(TAG).i("Network became available! Debouncing protection check (${delayMs}ms, pendingDpmSync=$isPendingDpmSync)...")
            scheduleCheck(delayMs)
            TrustedTimeProvider.syncNowAsync(appContext)

            needsApprovalResync.set(true)
            if (isSyncingApprovals.compareAndSet(false, true)) {
                scope.launch {
                    while (isActive) {
                        try {
                            while (isActive && needsApprovalResync.getAndSet(false)) {
                                ApprovalRepository.getInstance(appContext).syncPendingApprovalsToCloud()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.tag(TAG).w("Failed syncing pending approvals on network recovery: ${e.message}")
                        } finally {
                            isSyncingApprovals.set(false)
                        }
                        if (!isActive || !(needsApprovalResync.get() && isSyncingApprovals.compareAndSet(false, true))) {
                            break
                        }
                    }
                }
            }
        }
        isNetworkRegistered = true
    }

    private fun unregisterNetworkWatchdog() {
        if (!isNetworkRegistered) return
        try {
            networkWatchdog.unregister()
            isNetworkRegistered = false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to unregister NetworkWatchdog")
        }
    }

    private fun registerPackageReceiver(appContext: Context) {
        if (isPackageReceiverRegistered) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent == null) return
                val action = intent.action ?: return
                val packageName = intent.data?.schemeSpecificPart?.takeIf { it.isNotBlank() } ?: return
                if (action == Intent.ACTION_PACKAGE_CHANGED) {
                    invalidatePackageCaches()
                    Timber.tag(TAG).d("[EVENT] [DYNAMIC_WATCHDOG_RECEIVER] onReceive: action=$action | package=$packageName; invalidated caches")
                    return
                }
                Timber.tag(TAG).w("[EVENT] [DYNAMIC_WATCHDOG_RECEIVER] onReceive: action=$action | package=$packageName")
                when (action) {
                    Intent.ACTION_PACKAGE_ADDED -> {
                        invalidatePackageCaches()
                        val isReplacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                        PackageChangeHandler.handlePackageAdded(appContext, packageName, isReplacing, "Dynamic_Watchdog")
                    }
                    Intent.ACTION_PACKAGE_REMOVED -> {
                        invalidatePackageCaches()
                        val isReplacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                        if (isReplacing) {
                            Timber.tag(TAG).i("[DYNAMIC_WATCHDOG_RECEIVER] Package $packageName is being replaced; ignoring removal.")
                            return
                        }
                        PackageChangeHandler.handlePackageRemoved(appContext, packageName, isReplacing, "Dynamic_Watchdog")
                    }
                }
            }
        }

        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
            }
            ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            packageReceiver = receiver
            isPackageReceiverRegistered = true
            Timber.tag(TAG).i("Layer 1 - Dynamic package BroadcastReceiver registered (RECEIVER_EXPORTED)")
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to register dynamic package receiver")
        }
    }

    private fun invalidatePackageCaches() {
        com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache.invalidate()
        com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache.invalidate()
        BankingAppRegistry.invalidateCache()
    }

    private fun unregisterPackageReceiver(appContext: Context) {
        if (!isPackageReceiverRegistered) return
        packageReceiver?.let {
            try {
                appContext.unregisterReceiver(it)
                Timber.tag(TAG).i("Layer 1 - Dynamic package BroadcastReceiver unregistered")
            } catch (e: Exception) {
                Timber.tag(TAG).w("Failed to unregister dynamic package receiver: ${e.message}")
            }
            packageReceiver = null
        }
        isPackageReceiverRegistered = false
    }

    private fun registerScreenReceiver(appContext: Context, scope: CoroutineScope, gen: Long) {
        if (isScreenReceiverRegistered) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action == Intent.ACTION_USER_PRESENT || action == Intent.ACTION_SCREEN_ON) {
                    if (!isActiveGeneration(gen)) return
                    scope.launch(Dispatchers.IO) {
                        if (!isActive || !isActiveGeneration(gen)) return@launch
                        val overdueRelease = try {
                            CurfewConfig.isLastBlockEnforced(appContext) &&
                                !CurfewEnforcer.isEffectiveBlockActive(appContext)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.tag(TAG).w(e, "Error checking overdue block release on screen wake")
                            false
                        }
                        if (overdueRelease && isActiveGeneration(gen)) {
                            Timber.tag(TAG).i("Layer 2 - Overdue block release detected on $action; triggering immediate audit")
                            enqueueImmediateCheck()
                        }
                    }
                    Timber.tag(TAG).d("Layer 2 - Screen event observed ($action). Debouncing scan...")
                    postDebouncedLocked(SCREEN_DEBOUNCE_DELAY_MS) {
                        if (isActiveGeneration(gen)) {
                            // ProtectionAuditEngine.runAudit() invokes syncZeroTrustBaselineAndReconcileAsync() once past settle/DO guards.
                            enqueueImmediateCheck()
                        }
                    }
                    try {
                        val watcher = WaqfaForegroundWatcher.getInstance(appContext)
                        watcher.onScreenStateChanged(true)
                        watcher.ensureRunningAndSyncScreenState()
                        OnDemandA11yController.ensureStandbyWatcherAlive(appContext)
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Error forwarding screen ON to WaqfaForegroundWatcher")
                    }
                    val unlockedInteractive = try {
                        com.drmohammed.antiporn.apptimer.engine.AppTimerSystemActions
                            .checkScreenInteractiveUnlocked(appContext)
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Error checking screen interactive unlocked state")
                        false
                    }
                    try {
                        com.drmohammed.antiporn.apptimer.engine.AppTimerCoordinator
                            .getInstance(appContext).onScreenStateChangedAsync(unlockedInteractive)
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Error forwarding screen ON to AppTimerCoordinator")
                    }
                    try {
                        com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
                            .getInstance(appContext).onScreenStateChanged(unlockedInteractive)
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Error forwarding screen ON to WaqfaSessionManager")
                    }
                } else if (action == Intent.ACTION_SCREEN_OFF) {
                    try {
                        WaqfaForegroundWatcher.getInstance(appContext).onScreenStateChanged(false)
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Error forwarding screen OFF to WaqfaForegroundWatcher")
                    }
                    try {
                        com.drmohammed.antiporn.apptimer.engine.AppTimerCoordinator
                            .getInstance(appContext).onScreenStateChangedAsync(false)
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Error forwarding screen OFF to AppTimerCoordinator")
                    }
                    try {
                        com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
                            .getInstance(appContext).onScreenStateChanged(false)
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Error forwarding screen OFF to WaqfaSessionManager")
                    }
                }
            }
        }

        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            screenReceiver = receiver
            isScreenReceiverRegistered = true
            Timber.tag(TAG).i("Layer 2 - Screen / User Present BroadcastReceiver registered")
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to register screen receiver")
        }
    }

    private fun unregisterScreenReceiver(appContext: Context) {
        if (!isScreenReceiverRegistered) return
        screenReceiver?.let {
            try {
                appContext.unregisterReceiver(it)
                Timber.tag(TAG).i("Layer 2 - Screen / User Present BroadcastReceiver unregistered")
            } catch (e: Exception) {
                Timber.tag(TAG).w("Failed to unregister screen receiver: ${e.message}")
            }
            screenReceiver = null
        }
        isScreenReceiverRegistered = false
    }

    private fun startHeartbeat(
        appContext: Context,
        scope: CoroutineScope,
        gen: Long
    ) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive && isActiveGeneration(gen)) {
                delay(HEARTBEAT_INTERVAL_MS)
                if (!isActive || !isActiveGeneration(gen)) break
                runHeartbeatTick(appContext, scope)
            }
        }
        Timber.tag(TAG).i("Layer 3 - Periodic heartbeat scheduled on IO coroutine (every ${HEARTBEAT_INTERVAL_MS / 1000}s)")
    }

    private fun runHeartbeatTick(appContext: Context, scope: CoroutineScope) {
        Timber.tag(TAG).d("Layer 3 - Periodic heartbeat (15m): verifying shields")
        try {
            if (OnDemandA11yController.isStandbyDormant(appContext) &&
                !OnDemandA11yController.isStandbyHealthy(appContext)
            ) {
                OnDemandA11yController.ensureStandbyWatcherAlive(appContext)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error recovering OnDemand standby watcher during heartbeat")
        }
        enqueueImmediateCheck()
        if (!PhysicalNetworkResolver.isDevicePhysicallyOffline(appContext)) {
            TrustedTimeProvider.syncNowAsync(appContext)
        } else {
            Timber.tag(TAG).d("Layer 3 - Skipping TrustedTime sync during heartbeat: device is physically offline")
        }

        val nowRealtime = SystemClock.elapsedRealtime()
        val lastCloud = lastCloudHeartbeatElapsed.get()
        if (CloudSyncManager.isCloudSyncEnabled(appContext)) {
            val isSupervised = PolicyRepository.getInstance(appContext).getCurrentPolicy().isSupervised
            if (isSupervised && (nowRealtime - lastCloud >= CLOUD_HEARTBEAT_INTERVAL_MS || lastCloud == 0L)) {
                scope.launch {
                    try {
                        if (AccountabilityRepository.getInstance(appContext).updateHeartbeat().isSuccess) {
                            lastCloudHeartbeatElapsed.set(nowRealtime)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Watchdog cloud heartbeat update error")
                    }
                }
            }
        }

        val lastOta = lastOtaCheckElapsed.get()
        val requiredOtaInterval = if (lastOtaCheckSucceeded.get()) {
            OTA_UPDATE_CHECK_INTERVAL_MS
        } else {
            OTA_FAILURE_RETRY_INTERVAL_MS
        }
        if ((nowRealtime - lastOta >= requiredOtaInterval || lastOta == 0L) &&
            otaCheckInFlight.compareAndSet(false, true)
        ) {
            scope.launch {
                try {
                    val otaResult = OtaRepository.getInstance(appContext)
                        .checkForUpdatesAndAutoInstall(appContext)
                    lastOtaCheckSucceeded.set(otaResult.isSuccess)
                    lastOtaCheckElapsed.set(SystemClock.elapsedRealtime())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastOtaCheckSucceeded.set(false)
                    lastOtaCheckElapsed.set(SystemClock.elapsedRealtime())
                    Timber.tag(TAG).w(e, "Watchdog periodic OTA update error")
                } finally {
                    otaCheckInFlight.set(false)
                }
            }
        }
    }
}
