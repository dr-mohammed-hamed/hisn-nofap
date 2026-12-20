package com.drmohammed.antiporn.watchdog

import android.content.Context
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.network.dns.DnsResilienceManager
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.curfew.CurfewScheduler
import com.drmohammed.antiporn.curfew.DnsFastHealResult
import com.drmohammed.antiporn.curfew.ZeroTrustForegroundWatcher
import com.drmohammed.antiporn.curfew.notification.ProtectionNotificationCoordinator
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.waqfa.engine.WaqfaForegroundWatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe, idempotent, host-agnostic runtime controller for zero-trust protection watchdog observation.
 * Coordinates [PrivateDnsDriftWatcher], [AccessibilityDriftWatcher], [WatchdogSystemReceivers], and [ProtectionAuditEngine].
 */
object ProtectionWatchdogRuntime {

    private const val TAG = "AntiPorn_WatchdogRuntime"
    private const val EXPIRY_GUARD_BUFFER_MS = 350L

    internal fun saturatingAddMs(baseMs: Long, addMs: Long): Long {
        if (baseMs <= 0L) return addMs.coerceAtLeast(0L)
        if (addMs <= 0L) return baseMs
        return if (baseMs > Long.MAX_VALUE - addMs) Long.MAX_VALUE else baseMs + addMs
    }

    enum class WatchdogHost {
        NONE,
        DEVICE_ADMIN_SERVICE,
        LEGACY_BG_SERVICE,
        FGS_FALLBACK
    }

    @VisibleForTesting
    internal class ExternalDnsDriftTracker(
        private val windowMs: Long = 60_000L,
        private val maxEntries: Int = 16,
        private val clockMs: () -> Long = { safeElapsedRealtime() }
    ) {
        private val driftLock = Any()
        private val timestamps = ArrayDeque<Long>()

        fun recordDrift(nowMs: Long = clockMs()): Int = synchronized(driftLock) {
            val cutoff = nowMs - windowMs
            while (timestamps.isNotEmpty() && timestamps.first() < cutoff) {
                timestamps.removeFirst()
            }
            timestamps.addLast(nowMs)
            while (timestamps.size > maxEntries) {
                timestamps.removeFirst()
            }
            timestamps.size
        }

        fun reset() = synchronized(driftLock) {
            timestamps.clear()
        }
    }

    private val lock = Any()
    private val clockFallbackLogged = AtomicBoolean(false)

    private fun safeElapsedRealtime(): Long {
        return try {
            SystemClock.elapsedRealtime()
        } catch (e: RuntimeException) {
            if (clockFallbackLogged.compareAndSet(false, true)) {
                Timber.tag(TAG).d(e, "SystemClock.elapsedRealtime unavailable; falling back to nanoTime")
            }
            System.nanoTime() / 1_000_000L
        }
    }

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var activeHost: WatchdogHost = WatchdogHost.NONE
        private set

    @Volatile
    private var generationId: Long = 0L
    private var runtimeScope: CoroutineScope? = null
    private var fortressExpiryJob: Job? = null
    @Volatile
    private var armedExpiryEndWallMs: Long = 0L
    private var protectionCheckChannel: Channel<Unit>? = null
    private var appContextRef: Context? = null
    private var debounceHandler: Handler? = null
    private var heartbeatHandler: Handler? = null

    internal val externalDnsDriftTracker = ExternalDnsDriftTracker()

    private val driftWatcher = PrivateDnsDriftWatcher(
        driftTracker = externalDnsDriftTracker,
        isActiveGeneration = { gen -> synchronized(lock) { isRunning && gen == generationId } },
        scheduleDebouncedAudit = { delayMs ->
            synchronized(lock) {
                if (isRunning) scheduleDebouncedCheckLocked(delayMs)
            }
        }
    )

    private val a11yDriftWatcher = AccessibilityDriftWatcher(
        isActiveGeneration = { gen -> synchronized(lock) { isRunning && gen == generationId } }
    )

    private val systemReceivers = WatchdogSystemReceivers(
        driftTracker = externalDnsDriftTracker,
        isActiveGeneration = { gen -> synchronized(lock) { isRunning && gen == generationId } },
        scheduleCheck = { delayMs -> scheduleCheck(delayMs) },
        enqueueImmediateCheck = { protectionCheckChannel?.trySend(Unit) },
        postDebouncedLocked = { delayMs, block ->
            synchronized(lock) {
                val handler = debounceHandler ?: return@synchronized
                handler.removeCallbacksAndMessages(null)
                handler.postDelayed(block, delayMs)
            }
        }
    )

    fun attach(context: Context, host: WatchdogHost) {
        synchronized(lock) {
            val appCtx = context.applicationContext ?: context
            if (isRunning) {
                if (activeHost == host) {
                    Timber.tag(TAG).d("Watchdog runtime already running on host $host; ignoring redundant attach.")
                    return
                }
                if (host == WatchdogHost.DEVICE_ADMIN_SERVICE) {
                    Timber.tag(TAG).i("Upgrading active watchdog host from $activeHost to $host.")
                    activeHost = host
                    return
                }
                if (activeHost == WatchdogHost.DEVICE_ADMIN_SERVICE && host == WatchdogHost.FGS_FALLBACK) {
                    Timber.tag(TAG).d("DeviceAdminService is already primary host; ignoring fallback attach request.")
                    return
                }
            }
            activeHost = host
            startRuntimeLocked(appCtx)
        }
    }

    fun detach(host: WatchdogHost) {
        synchronized(lock) {
            if (activeHost != host) {
                Timber.tag(TAG).d("Ignoring detach request from $host because activeHost is $activeHost.")
                return
            }
            stopRuntimeLocked()
            activeHost = WatchdogHost.NONE
        }
    }

    fun forceStop() {
        synchronized(lock) {
            stopRuntimeLocked()
            activeHost = WatchdogHost.NONE
        }
    }

    fun scheduleCheck(delayMs: Long = 0L) {
        synchronized(lock) {
            if (!isRunning) return
            if (delayMs <= 0L) {
                protectionCheckChannel?.trySend(Unit)
            } else {
                scheduleDebouncedCheckLocked(delayMs)
            }
        }
    }

    @VisibleForTesting
    internal fun evaluateExternalDriftAndDispatch(
        result: DnsFastHealResult,
        activeNet: Network?,
        transport: String?,
        isValidated: Boolean,
        recordTelemetry: (actionName: String, isSuccess: Boolean, details: String) -> Unit,
        escalateUnvalidated: (Network, String, Int) -> Boolean,
        triggerDpmFastAsync: () -> Unit
    ) {
        driftWatcher.evaluateExternalDriftAndDispatch(
            result = result,
            activeNet = activeNet,
            transport = transport,
            isValidated = isValidated,
            recordTelemetry = recordTelemetry,
            escalateUnvalidated = escalateUnvalidated,
            triggerDpmFastAsync = triggerDpmFastAsync
        )
    }

    private fun startRuntimeLocked(appContext: Context) {
        generationId++
        val currentGen = generationId
        appContextRef = appContext
        Timber.tag(TAG).i("Starting ProtectionWatchdogRuntime [generation=$currentGen, host=$activeHost]")

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        runtimeScope = scope
        val channel = Channel<Unit>(Channel.CONFLATED)
        protectionCheckChannel = channel
        debounceHandler = Handler(Looper.getMainLooper())
        val heartbeater = Handler(Looper.getMainLooper())
        heartbeatHandler = heartbeater

        scope.launch {
            try {
                DnsResilienceManager.reconcilePersistedStateOnStartup(appContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error reconciling persisted DNS resilience state on startup")
            }
            for (trigger in channel) {
                if (!isActive || currentGen != generationId) break
                try {
                    ProtectionAuditEngine.runAudit(appContext) { delayMs -> scheduleCheck(delayMs) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Error during serialized protection enforcement check")
                }
            }
        }

        scope.launch {
            // Hydrate activeSessionFlow on cold start/reboot so persisted sessions arm the expiry guard.
            FortressSessionController.getActiveSession(appContext)
            FortressSessionController.activeSessionFlow.collect { session ->
                if (!isActive || currentGen != generationId) return@collect
                val initialRemainingMs = if (session != null) {
                    FortressSessionController.remainingMs(appContext)
                } else {
                    0L
                }
                synchronized(lock) {
                    if (session == null &&
                        armedExpiryEndWallMs > 0L &&
                        FortressSessionController.lastExpiredEndWallMs == armedExpiryEndWallMs &&
                        fortressExpiryJob?.isActive == true
                    ) {
                        // Let the in-flight natural-expiry reconciliation complete without self-cancellation.
                        return@synchronized
                    }
                    fortressExpiryJob?.cancel()
                    fortressExpiryJob = null
                    armedExpiryEndWallMs = 0L
                    if (session == null || !isRunning || currentGen != generationId || initialRemainingMs <= 0L) {
                        return@synchronized
                    }
                    val targetEndWallMs = session.endWallMs
                    armedExpiryEndWallMs = targetEndWallMs
                    fortressExpiryJob = scope.launch {
                        var remainingMs = initialRemainingMs
                        while (remainingMs > 0L && isActive && currentGen == generationId) {
                            // In-process fast-path guard; AlarmManager.ELAPSED_REALTIME_WAKEUP remains authoritative in Doze.
                            delay(saturatingAddMs(remainingMs, EXPIRY_GUARD_BUFFER_MS))
                            if (!isActive || currentGen != generationId) return@launch
                            remainingMs = withContext(NonCancellable) {
                                FortressSessionController.remainingMs(appContext)
                            }
                            if (remainingMs <= 0L) break
                        }
                        if (currentGen != generationId || ProtectionTransitionGuard.isTeardownInProgress) {
                            return@launch
                        }
                        val naturallyExpired = FortressSessionController.lastExpiredEndWallMs == targetEndWallMs
                        if (!isActive && !naturallyExpired) return@launch
                        withContext(NonCancellable) {
                            try {
                                val wasBlockEnforced = CurfewConfig.isLastBlockEnforced(appContext)
                                CurfewEnforcer.syncBlockState(appContext)
                                if (wasBlockEnforced && !FortressSessionController.isFortressActive(appContext)) {
                                    CurfewScheduler.cancelFortressEndAlarm(appContext)
                                    if (naturallyExpired) {
                                        ProtectionNotificationCoordinator.postFortressEndedNotification(
                                            appContext,
                                            sessionEndWallMs = targetEndWallMs
                                        )
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Timber.tag(TAG).w(e, "Error reconciling fortress expiry in ProtectionWatchdogRuntime")
                            } finally {
                                synchronized(lock) {
                                    if (armedExpiryEndWallMs == targetEndWallMs) {
                                        armedExpiryEndWallMs = 0L
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        isRunning = true
        driftWatcher.register(appContext, currentGen)
        a11yDriftWatcher.register(appContext, currentGen)
        systemReceivers.registerAll(appContext, scope, heartbeater, currentGen)

        val shouldDefer = shouldDeferInitialAudit(appContext)
        if (shouldDefer) {
            Timber.tag(TAG).d("Deferring initial watchdog audit by 1500ms while Local VPN tunnel initializes")
            scheduleDebouncedCheckLocked(1_500L)
        } else {
            channel.trySend(Unit)
        }
        ApprovalRepository.getInstance(appContext).syncZeroTrustBaselineAndReconcileAsync()
        ZeroTrustForegroundWatcher.syncWatcherStateAsync(appContext)
        try {
            WaqfaForegroundWatcher.getInstance(appContext).start()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error starting WaqfaForegroundWatcher")
        }
    }

    internal fun shouldDeferInitialAudit(appContext: Context): Boolean = try {
        val requiredVpn = com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.evaluateRequiredMode(appContext)
        requiredVpn != com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode.IDLE &&
            !com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.isTunnelHealthy(requiredVpn)
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "Failed evaluating initial audit deferral; running immediately")
        false
    }

    private fun stopRuntimeLocked() {
        generationId++
        isRunning = false
        Timber.tag(TAG).w("Stopping ProtectionWatchdogRuntime [generation=$generationId]")

        val appContext = appContextRef
        if (appContext != null) {
            systemReceivers.unregisterAll(appContext, heartbeatHandler)
            driftWatcher.unregister(appContext)
            a11yDriftWatcher.unregister(appContext)
            try {
                WaqfaForegroundWatcher.getInstance(appContext).stop()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error stopping WaqfaForegroundWatcher")
            }
        } else {
            heartbeatHandler?.removeCallbacksAndMessages(null)
        }

        externalDnsDriftTracker.reset()
        debounceHandler?.removeCallbacksAndMessages(null)
        debounceHandler = null
        heartbeatHandler = null

        try {
            protectionCheckChannel?.close()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Error closing protection check channel")
        }
        fortressExpiryJob?.cancel()
        fortressExpiryJob = null
        armedExpiryEndWallMs = 0L
        protectionCheckChannel = null
        runtimeScope?.cancel()
        runtimeScope = null
        appContextRef = null
    }

    private fun scheduleDebouncedCheckLocked(delayMs: Long) {
        val currentGen = generationId
        val handler = debounceHandler ?: return
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({
            synchronized(lock) {
                if (isRunning && currentGen == generationId) {
                    protectionCheckChannel?.trySend(Unit)
                }
            }
        }, delayMs)
    }
}
