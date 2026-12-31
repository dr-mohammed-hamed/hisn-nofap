package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Serializes mDNS service resolution with per-attempt timeouts, single busy-retry handling,
 * and epoch-based cancellation so stalled or restarted sessions cannot leak or overlap.
 */
internal class SerialResolveCoordinator<T>(
    private val timeoutMs: Long,
    private val busyRetryDelayMs: Long,
    private val labelOf: (T) -> String,
    private val channelOf: (T) -> Any? = { null },
    private val dispatchResolve: (item: T, attempt: ResolveAttemptHandle) -> Unit
) {
    internal interface ResolveAttemptHandle {
        /**
         * Atomically claims exclusive completion ownership for this in-flight resolve attempt.
         * Returns `true` at most once and ONLY if this attempt is still the active attempt for
         * its current session and channel epoch (not timed out, reset, or stopped).
         * Callers MUST win [tryClaim] BEFORE mutating external state or invoking callbacks.
         */
        fun tryClaim(): Boolean

        /**
         * Releases the coordinator slot and advances to the next queued item after [tryClaim]
         * succeeded. Must be called OUTSIDE any external caller lock.
         */
        fun finishClaimed(scheduleBusyRetry: Boolean = false)

        /** Aborts an unclaimed attempt cleanly without scheduling a busy retry. */
        fun completeFailed() {
            if (tryClaim()) {
                finishClaimed(scheduleBusyRetry = false)
            }
        }
    }

    private data class PendingItem<T>(
        val item: T,
        val epoch: Long,
        val channelEpoch: Long,
        val retriedAfterBusy: Boolean = false
    )

    private val queue = ArrayDeque<PendingItem<T>>()
    private val attemptSeq = AtomicLong(0L)
    private val channelEpochs = mutableMapOf<Any?, Long>()
    private var epoch = 0L
    private var isStopped = false
    private var isResolving = false
    private var activeAttemptId = 0L
    private var activeChannel: Any? = null
    private var timeoutFuture: ScheduledFuture<*>? = null
    private var scheduler: ScheduledExecutorService? = null

    private fun channelEpochOfLocked(channel: Any?): Long = channelEpochs[channel] ?: 0L

    @Synchronized
    private fun ensureScheduler(): ScheduledExecutorService {
        val existing = scheduler
        if (existing != null && !existing.isShutdown) return existing
        return Executors.newSingleThreadScheduledExecutor().also { scheduler = it }
    }

    @Synchronized
    fun resetForStart() {
        isStopped = false
        epoch++
        channelEpochs.clear()
        queue.clear()
        isResolving = false
        activeAttemptId = 0L
        activeChannel = null
        timeoutFuture?.cancel(false)
        timeoutFuture = null
    }

    /**
     * Cancels only queued and in-flight resolve requests belonging to [channel], preserving
     * pending requests of sibling channels. Returns a dispatch action to invoke OUTSIDE
     * any caller lock if cancelling an in-flight request freed the slot for a sibling item.
     */
    fun resetChannel(channel: Any?): (() -> Unit)? = synchronized(this) {
        isStopped = false
        channelEpochs[channel] = channelEpochOfLocked(channel) + 1L
        queue.removeAll { channelOf(it.item) == channel }
        if (isResolving && activeChannel == channel) {
            timeoutFuture?.cancel(false)
            timeoutFuture = null
            isResolving = false
            activeAttemptId = 0L
            activeChannel = null
            claimNextLocked()
        } else {
            null
        }
    }

    @Synchronized
    fun stopAndClear() {
        isStopped = true
        epoch++
        channelEpochs.clear()
        queue.clear()
        isResolving = false
        activeAttemptId = 0L
        activeChannel = null
        timeoutFuture?.cancel(false)
        timeoutFuture = null
        scheduler?.shutdownNow()
        scheduler = null
    }

    fun enqueue(item: T) {
        val dispatch = synchronized(this) {
            if (isStopped) return
            val channel = channelOf(item)
            queue.add(PendingItem(item, epoch, channelEpochOfLocked(channel)))
            claimNextLocked()
        }
        dispatch?.invoke()
    }

    private fun claimNextLocked(): (() -> Unit)? {
        while (!isStopped && !isResolving && queue.isNotEmpty()) {
            val pending = queue.removeFirstOrNull() ?: return null
            val itemChannel = channelOf(pending.item)
            if (pending.epoch != epoch || pending.channelEpoch != channelEpochOfLocked(itemChannel)) continue

            isResolving = true
            val attemptId = attemptSeq.incrementAndGet()
            activeAttemptId = attemptId
            activeChannel = itemChannel
            val completed = AtomicBoolean(false)
            val future = try {
                ensureScheduler().schedule({
                    val timedOut = synchronized(this@SerialResolveCoordinator) {
                        if (isStopped ||
                            pending.epoch != epoch ||
                            pending.channelEpoch != channelEpochOfLocked(itemChannel) ||
                            activeAttemptId != attemptId
                        ) {
                            false
                        } else {
                            completed.compareAndSet(false, true)
                        }
                    }
                    if (timedOut) {
                        val label = runCatching { labelOf(pending.item) }.getOrDefault("unknown")
                        Timber.tag("AntiPorn_AdbMdns").w("mDNS resolveService timed out after ${timeoutMs}ms for $label")
                        finishStep(attemptId, pending.epoch, itemChannel, pending.channelEpoch)
                    }
                }, timeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                Timber.tag("AntiPorn_AdbMdns").w(e, "Failed scheduling resolve timeout for ${labelOf(pending.item)}")
                null
            }
            timeoutFuture = future

            val attemptHandle = object : ResolveAttemptHandle {
                override fun tryClaim(): Boolean {
                    val claimed = synchronized(this@SerialResolveCoordinator) {
                        if (isStopped ||
                            pending.epoch != epoch ||
                            pending.channelEpoch != channelEpochOfLocked(itemChannel) ||
                            activeAttemptId != attemptId
                        ) {
                            false
                        } else {
                            completed.compareAndSet(false, true)
                        }
                    }
                    if (claimed) {
                        future?.cancel(false)
                    }
                    return claimed
                }

                override fun finishClaimed(scheduleBusyRetry: Boolean) {
                    if (scheduleBusyRetry) {
                        scheduleBusyRetryIfEligible(pending)
                    }
                    finishStep(attemptId, pending.epoch, itemChannel, pending.channelEpoch)
                }
            }

            return {
                try {
                    dispatchResolve(pending.item, attemptHandle)
                } catch (e: Exception) {
                    if (attemptHandle.tryClaim()) {
                        Timber.tag("AntiPorn_AdbMdns").w(e, "Exception dispatching resolve for ${labelOf(pending.item)}")
                        attemptHandle.finishClaimed(scheduleBusyRetry = false)
                    }
                }
            }
        }
        return null
    }

    @Synchronized
    private fun scheduleBusyRetryIfEligible(pending: PendingItem<T>) {
        val itemChannel = channelOf(pending.item)
        if (isStopped ||
            pending.epoch != epoch ||
            pending.channelEpoch != channelEpochOfLocked(itemChannel) ||
            pending.retriedAfterBusy
        ) return
        try {
            ensureScheduler().schedule({
                val dispatch = synchronized(this) {
                    if (!isStopped &&
                        pending.epoch == epoch &&
                        pending.channelEpoch == channelEpochOfLocked(itemChannel)
                    ) {
                        queue.add(pending.copy(retriedAfterBusy = true))
                        claimNextLocked()
                    } else {
                        null
                    }
                }
                dispatch?.invoke()
            }, busyRetryDelayMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Timber.tag("AntiPorn_AdbMdns").w(e, "Failed scheduling busy resolve retry for ${labelOf(pending.item)}")
        }
    }

    private fun finishStep(expectedAttemptId: Long, expectedEpoch: Long, itemChannel: Any?, expectedChannelEpoch: Long) {
        val dispatch = synchronized(this) {
            if (expectedEpoch != epoch ||
                expectedChannelEpoch != channelEpochOfLocked(itemChannel) ||
                activeAttemptId != expectedAttemptId
            ) return
            timeoutFuture = null
            isResolving = false
            activeChannel = null
            claimNextLocked()
        }
        dispatch?.invoke()
    }
}

/**
 * mDNS Network Service Discovery for Android 11+ Wireless Debugging.
 *
 * Monitors `_adb-tls-pairing._tcp` and `_adb-tls-connect._tcp` to capture dynamic ports
 * automatically without requiring split-screen or manual port entry.
 */
class AdbMdnsDiscovery(
    context: Context,
    private val onPairingPortDiscovered: (port: Int) -> Unit,
    private val onConnectPortDiscovered: (port: Int) -> Unit,
    private val onPairingServiceLost: () -> Unit = {},
    private val onConnectServiceLost: () -> Unit = {},
    private val onAllDiscoveryFailed: () -> Unit = {},
    private val onPairingDiscoveryFailed: () -> Unit = {},
    private val onChannelFailure: (isPairing: Boolean, reason: DiscoveryStopReason, errorCode: Int?) -> Unit = { _, _, _ -> },
    private val onServiceFailure: (isPairing: Boolean, serviceKey: String, reason: DiscoveryStopReason, errorCode: Int?) -> Unit = { _, _, _, _ -> },
    initialPairingStopReason: DiscoveryStopReason = DiscoveryStopReason.NONE,
    initialConnectStopReason: DiscoveryStopReason = DiscoveryStopReason.NONE,
    resolveTimeoutMs: Long = RESOLVE_TIMEOUT_MS
) {

    private val appContext = context.applicationContext ?: context
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    @Volatile private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile private var isPairingDiscoveryActive = false
    @Volatile private var isConnectDiscoveryActive = false
    @Volatile private var pendingStopPairing = false
    @Volatile private var pendingStopConnect = false
    @Volatile private var isStopped = false
    @Volatile private var pairingStartFailed = DiscoveryAccessPolicy.isTerminalStopReason(initialPairingStopReason)
    @Volatile private var connectStartFailed = DiscoveryAccessPolicy.isTerminalStopReason(initialConnectStopReason)
    @Volatile private var pairingStopReason = initialPairingStopReason
    @Volatile private var connectStopReason = initialConnectStopReason
    private var pairingFailureReported = pairingStartFailed
    private var connectFailureReported = connectStartFailed
    private var allFailureReported = pairingStartFailed && connectStartFailed

    private val discoveryEpoch = AtomicLong(0L)
    private val pairingChannelEpoch = AtomicLong(0L)
    private val connectChannelEpoch = AtomicLong(0L)
    private val pairingStartRetryAttempt = AtomicInteger(0)
    private val connectStartRetryAttempt = AtomicInteger(0)
    private var retryScheduler: ScheduledExecutorService? = null
    private var pairingStartRetryFuture: ScheduledFuture<*>? = null
    private var connectStartRetryFuture: ScheduledFuture<*>? = null
    private val deniedServices = ConcurrentHashMap<String, DiscoveryStopReason>()
    private val deniedServiceChannels = ConcurrentHashMap<String, Boolean>()
    @Volatile internal var resolveServiceOverrideForTest: ((NsdServiceInfo, NsdManager.ResolveListener) -> Unit)? = null
    @Volatile internal var extractResolvedPortHostForTest: ((NsdServiceInfo) -> Pair<Int, String?>)? = null
    @Volatile internal var startChannelOverrideForTest: ((isPairing: Boolean) -> Unit)? = null
    @Volatile internal var stopChannelOverrideForTest: ((isPairing: Boolean) -> Unit)? = null
    @Volatile internal var nsdDiscoverOverrideForTest: ((serviceType: String, listener: NsdManager.DiscoveryListener) -> Unit)? = null
    @Volatile internal var nsdStopOverrideForTest: ((listener: NsdManager.DiscoveryListener) -> Unit)? = null

    private fun channelEpochFor(isPairing: Boolean): Long =
        if (isPairing) pairingChannelEpoch.get() else connectChannelEpoch.get()

    private fun isChannelEpochCurrent(isPairing: Boolean, epoch: Long, channelEpoch: Long): Boolean =
        !isStopped && discoveryEpoch.get() == epoch && channelEpochFor(isPairing) == channelEpoch

    private fun markServiceDenied(serviceKey: String, isPairing: Boolean, reason: DiscoveryStopReason) {
        deniedServices[serviceKey] = reason
        deniedServiceChannels[serviceKey] = isPairing
    }

    private fun clearDeniedServicesForChannel(isPairing: Boolean) {
        val keys = deniedServiceChannels.entries.filter { it.value == isPairing }.map { it.key }
        keys.forEach { key ->
            deniedServices.remove(key)
            deniedServiceChannels.remove(key)
        }
    }

    @VisibleForTesting
    internal fun isServiceDeniedForTest(serviceKey: String): Boolean = deniedServices.containsKey(serviceKey)
    private val activePairingServices = mutableSetOf<String>()
    private val pairingServicePorts = linkedMapOf<String, Pair<Int, String?>>()
    private val activeConnectServices = mutableSetOf<String>()
    private val connectServicePorts = linkedMapOf<String, Pair<Int, String?>>()

    @Synchronized
    fun connectCandidates(): List<Pair<Int, String?>> = connectServicePorts.values.toList()
    @Volatile private var activePairingListener: NsdManager.DiscoveryListener? = null
    @Volatile private var activeConnectListener: NsdManager.DiscoveryListener? = null

    private data class ResolveRequest(
        val serviceInfo: NsdServiceInfo,
        val isPairing: Boolean,
        val serviceKey: String,
        val epoch: Long,
        val channelEpoch: Long,
        val onResolved: (Int, String?) -> Unit
    )

    private val resolveCoordinator = SerialResolveCoordinator<ResolveRequest>(
        timeoutMs = resolveTimeoutMs,
        busyRetryDelayMs = RESOLVE_BUSY_RETRY_DELAY_MS,
        labelOf = { it.serviceKey },
        channelOf = { it.isPairing }
    ) { req, attempt ->
        val stillEligible = synchronized(this@AdbMdnsDiscovery) {
            isChannelEpochCurrent(req.isPairing, req.epoch, req.channelEpoch) &&
                !deniedServices.containsKey(req.serviceKey)
        }
        if (!stillEligible) {
            attempt.completeFailed()
            return@SerialResolveCoordinator
        }
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(failedInfo: NsdServiceInfo, errorCode: Int) {
                if (!attempt.tryClaim()) return
                var scheduleBusyRetry = false
                try {
                    val errorClass = DiscoveryAccessPolicy.classifyNsdErrorCode(errorCode)
                    if (errorClass == NsdErrorClass.PERMISSION_DENIED) {
                        val stopReason = DiscoveryAccessPolicy.toStopReason(errorClass)
                        val accepted = synchronized(this@AdbMdnsDiscovery) {
                            if (!isChannelEpochCurrent(req.isPairing, req.epoch, req.channelEpoch)) {
                                false
                            } else {
                                markServiceDenied(req.serviceKey, req.isPairing, stopReason)
                                true
                            }
                        }
                        if (accepted) {
                            Timber.tag(TAG).w("Resolve denied for service key=${req.serviceKey}: error $errorCode")
                            BlackBoxRecorder.recordPairing(
                                appContext,
                                "MDNS_RESOLVE_PERMISSION_DENIED",
                                isSuccess = false,
                                details = "channel=${if (req.isPairing) "pairing" else "connect"}, code=$errorCode"
                            )
                            onServiceFailure(req.isPairing, req.serviceKey, stopReason, errorCode)
                        }
                        return
                    }
                    val isCurrent = synchronized(this@AdbMdnsDiscovery) {
                        isChannelEpochCurrent(req.isPairing, req.epoch, req.channelEpoch)
                    }
                    if (isCurrent) {
                        Timber.tag(TAG).w("Failed to resolve service key=${req.serviceKey}: error $errorCode")
                        scheduleBusyRetry = errorClass == NsdErrorClass.BUSY
                    }
                } finally {
                    attempt.finishClaimed(scheduleBusyRetry = scheduleBusyRetry)
                }
            }

            override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                if (!attempt.tryClaim()) return
                try {
                    val (port, host) = extractResolvedPortHostForTest?.invoke(resolvedInfo)
                        ?: (resolvedInfo.port to resolvedInfo.host?.hostAddress)
                    val accepted = synchronized(this@AdbMdnsDiscovery) {
                        isChannelEpochCurrent(req.isPairing, req.epoch, req.channelEpoch) &&
                            !deniedServices.containsKey(req.serviceKey) &&
                            port in 1..65535
                    }
                    if (accepted) {
                        req.onResolved(port, host)
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Exception in onResolved callback for ${req.serviceInfo.serviceName}")
                } finally {
                    attempt.finishClaimed(scheduleBusyRetry = false)
                }
            }
        }
        val override = resolveServiceOverrideForTest
        if (override != null) {
            try {
                override(req.serviceInfo, listener)
            } catch (e: Exception) {
                handleSyncResolveException(req, e, attempt)
            }
            return@SerialResolveCoordinator
        }
        val manager = nsdManager
        if (manager == null) {
            attempt.completeFailed()
            return@SerialResolveCoordinator
        }
        try {
            @Suppress("DEPRECATION")
            manager.resolveService(req.serviceInfo, listener)
        } catch (e: Exception) {
            handleSyncResolveException(req, e, attempt)
        }
    }

    private fun handleSyncResolveException(
        req: ResolveRequest,
        e: Exception,
        attempt: SerialResolveCoordinator.ResolveAttemptHandle
    ) {
        if (!attempt.tryClaim()) return
        try {
            val errorClass = DiscoveryAccessPolicy.classifyStartException(e)
            val stopReason = DiscoveryAccessPolicy.toStopReason(errorClass)
            val shouldNotifyDenied = synchronized(this) {
                if (!isChannelEpochCurrent(req.isPairing, req.epoch, req.channelEpoch)) {
                    false
                } else if (DiscoveryAccessPolicy.isTerminalAccessOrConfigError(errorClass)) {
                    markServiceDenied(req.serviceKey, req.isPairing, stopReason)
                    true
                } else {
                    false
                }
            }
            Timber.tag(TAG).w("resolveService threw ${e.javaClass.simpleName} (class=$errorClass)")
            if (shouldNotifyDenied) {
                onServiceFailure(req.isPairing, req.serviceKey, stopReason, null)
            }
        } finally {
            attempt.finishClaimed(scheduleBusyRetry = false)
        }
    }

    @VisibleForTesting
    internal fun enqueueLegacyResolveForTest(
        serviceKey: String,
        isPairing: Boolean,
        serviceInfo: NsdServiceInfo,
        onResolved: (Int, String?) -> Unit = { _, _ -> }
    ) {
        synchronized(this) {
            isStopped = false
            resolveCoordinator.resetForStart()
            if (isPairing) activePairingServices.add(serviceKey) else activeConnectServices.add(serviceKey)
        }
        resolveCoordinator.enqueue(
            ResolveRequest(
                serviceInfo = serviceInfo,
                isPairing = isPairing,
                serviceKey = serviceKey,
                epoch = discoveryEpoch.get(),
                channelEpoch = channelEpochFor(isPairing),
                onResolved = onResolved
            )
        )
    }

    @VisibleForTesting
    internal fun enqueueLegacyResolveItemForTest(
        serviceKey: String,
        isPairing: Boolean,
        serviceInfo: NsdServiceInfo,
        onResolved: (Int, String?) -> Unit = { _, _ -> }
    ) {
        synchronized(this) {
            isStopped = false
            if (isPairing) activePairingServices.add(serviceKey) else activeConnectServices.add(serviceKey)
        }
        resolveCoordinator.enqueue(
            ResolveRequest(
                serviceInfo = serviceInfo,
                isPairing = isPairing,
                serviceKey = serviceKey,
                epoch = discoveryEpoch.get(),
                channelEpoch = channelEpochFor(isPairing),
                onResolved = onResolved
            )
        )
    }

    private var probeExecutor: ExecutorService? = null
    private var callbackExecutorService: ExecutorService? = null
    private val serviceInfoCallbacks = ConcurrentHashMap<String, Any>()
    private val serviceInfoCallbackChannels = ConcurrentHashMap<String, Boolean>()
    private val lostReportedFlags = ConcurrentHashMap<Any, AtomicBoolean>()
    private val modernCallbackFirstUpdateFlags = ConcurrentHashMap<Any, AtomicBoolean>()
    private val modernCallbackTimeoutFutures = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val modernCallbackRetryAttempts = ConcurrentHashMap<String, Int>()
    private val pendingModernRetryFutures = ConcurrentHashMap<String, ScheduledFuture<*>>()

    private inline fun safely(label: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, label)
        }
    }

    private fun updateChannel(isPairing: Boolean, active: Boolean, pending: Boolean) {
        if (isPairing) {
            isPairingDiscoveryActive = active
            pendingStopPairing = pending
        } else {
            isConnectDiscoveryActive = active
            pendingStopConnect = pending
        }
    }

    private fun createDiscoveryListener(isPairing: Boolean, epoch: Long, channelEpoch: Long = channelEpochFor(isPairing)): NsdManager.DiscoveryListener {
        val label = if (isPairing) "Pairing" else "Connect"
        val marker = if (isPairing) SERVICE_TYPE_PAIRING else SERVICE_TYPE_CONNECT
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Timber.tag(TAG).d("mDNS $label discovery started: $regType")
                val shouldStopImmediately = synchronized(this@AdbMdnsDiscovery) {
                    val stale = !isChannelEpochCurrent(isPairing, epoch, channelEpoch)
                    val pending = if (isPairing) pendingStopPairing else pendingStopConnect
                    if (stale || pending) {
                        if (discoveryEpoch.get() == epoch && channelEpochFor(isPairing) == channelEpoch) {
                            updateChannel(isPairing, active = false, pending = false)
                        }
                        true
                    } else {
                        updateChannel(isPairing, active = true, pending = false)
                        if (isPairing) pairingStartRetryAttempt.set(0) else connectStartRetryAttempt.set(0)
                        false
                    }
                }
                if (shouldStopImmediately) {
                    safely("Error stopping $label discovery") {
                        nsdStopOverrideForTest?.invoke(this) ?: nsdManager?.stopServiceDiscovery(this)
                    }
                }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch) || serviceInfo.serviceType?.contains(marker) != true) return
                val serviceKey = serviceKeyFor(serviceInfo)
                if (deniedServices.containsKey(serviceKey)) return
                val isNew = recordServiceFound(serviceKey, isPairing, epoch, channelEpoch)
                if (isPairing) Timber.tag(TAG).d("mDNS Service found: ${serviceInfo.serviceName} (${serviceInfo.serviceType})")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    if (shouldRegisterModernCallbackOnServiceFound(serviceKey, isNew)) {
                        registerModernServiceInfoCallback(serviceInfo, isPairing, epoch, channelEpoch)
                    }
                } else {
                    resolveCoordinator.enqueue(
                        ResolveRequest(serviceInfo, isPairing, serviceKey, epoch, channelEpoch) { port, host ->
                            if (isPairing) handleDiscoveredPairingPort(port, host, epoch, serviceKey = serviceKey, channelEpoch = channelEpoch)
                            else handleDiscoveredConnectPort(port, host, api34Plus = false, epoch = epoch, serviceKey = serviceKey, channelEpoch = channelEpoch)
                        }
                    )
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val serviceKey = serviceKeyFor(serviceInfo)
                val shouldProceed = synchronized(this@AdbMdnsDiscovery) {
                    if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch)) {
                        false
                    } else {
                        modernCallbackRetryAttempts.remove(serviceKey)
                        deniedServices.remove(serviceKey)
                        deniedServiceChannels.remove(serviceKey)
                        true
                    }
                }
                if (!shouldProceed) return
                Timber.tag(TAG).d("mDNS $label service lost: ${serviceInfo.serviceName}")
                val alreadyReported = unregisterCallbackByKey(serviceKey)
                if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch) || alreadyReported) return
                if (!isPairing) {
                    handleConnectServiceLost(serviceKey, epoch, channelEpoch)
                } else {
                    handlePairingServiceLost(serviceKey, epoch, channelEpoch)
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                if (isPairing) Timber.tag(TAG).d("mDNS Pairing discovery stopped")
                if (discoveryEpoch.get() == epoch && channelEpochFor(isPairing) == channelEpoch) {
                    updateChannel(isPairing, active = false, pending = false)
                }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                handleChannelStartFailed(isPairing = isPairing, epoch = epoch, channelEpoch = channelEpoch, label = label, errorCode = errorCode)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Timber.tag(TAG).e("mDNS $label discovery stop failed with error: $errorCode")
                if (discoveryEpoch.get() == epoch && channelEpochFor(isPairing) == channelEpoch) {
                    updateChannel(isPairing, active = false, pending = false)
                }
            }
        }
    }

    @Synchronized
    private fun ensureProbeExecutor(): ExecutorService {
        val existing = probeExecutor
        if (existing != null && !existing.isShutdown) return existing
        return Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Hisn-AdbMdnsProbe").apply { isDaemon = true }
        }.also { probeExecutor = it }
    }

    @Synchronized
    private fun ensureCallbackExecutor(): ExecutorService {
        val existing = callbackExecutorService
        if (existing != null && !existing.isShutdown) return existing
        return Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Hisn-AdbMdnsCallback").apply { isDaemon = true }
        }.also { callbackExecutorService = it }
    }

    @VisibleForTesting
    internal fun initProbeExecutorForTest(): ExecutorService = synchronized(this) {
        isStopped = false
        ensureCallbackExecutor()
        ensureProbeExecutor()
    }

    @VisibleForTesting
    internal fun initCallbackExecutorForTest(): ExecutorService = synchronized(this) {
        isStopped = false
        ensureCallbackExecutor()
    }

    @VisibleForTesting
    internal fun createSafeCallbackExecutor(epoch: Long): Executor = Executor { command ->
        if (isStopped || discoveryEpoch.get() != epoch) return@Executor
        val executor = synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch) return@Executor
            callbackExecutorService?.takeIf { !it.isShutdown }
        } ?: return@Executor
        try {
            executor.execute {
                if (!isStopped && discoveryEpoch.get() == epoch) {
                    try {
                        command.run()
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "NsdManager callback failed on callbackExecutor (epoch=$epoch)")
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            Timber.tag(TAG).d("Ignored late NsdManager callback after discovery stopped (epoch=$epoch)")
        }
    }

    @VisibleForTesting
    internal fun resolveAcceptedPairingHost(
        port: Int,
        host: String?,
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses,
        portProbe: (Int, String?) -> Boolean = { p, h -> isPortActuallyListening(p, h, localAddressesProvider) }
    ): String? {
        val trimmedHost = host?.trim()?.takeIf { it.isNotBlank() }
        val hostIsLocal = trimmedHost != null && LocalAdbEndpointPolicy.isAllowedLocalAddress(trimmedHost, localAddressesProvider)
        if (trimmedHost != null && !hostIsLocal) {
            Timber.tag(TAG).w("Ignoring non-local pairing mDNS host announcement; checking loopback only")
            return if (portProbe(port, LOCALHOST)) LOCALHOST else null
        }
        return if (portProbe(port, trimmedHost)) (trimmedHost ?: LOCALHOST) else null
    }

    @VisibleForTesting
    internal fun registerPairingServiceForTest(serviceKey: String) = synchronized(this) {
        activePairingServices.add(serviceKey)
    }

    @VisibleForTesting
    internal fun isCallbackCurrentForTest(serviceKey: String, callback: Any): Boolean =
        serviceInfoCallbacks[serviceKey] === callback

    @VisibleForTesting
    internal fun putCallbackForTest(serviceKey: String, callback: Any, isPairing: Boolean = true) {
        synchronized(this) {
            serviceInfoCallbacks[serviceKey] = callback
            serviceInfoCallbackChannels[serviceKey] = isPairing
            lostReportedFlags[callback] = AtomicBoolean(false)
        }
    }

    @VisibleForTesting
    internal fun claimCallbackLoss(serviceKey: String, callback: Any): Boolean =
        synchronized(this) {
            if (serviceInfoCallbacks[serviceKey] !== callback) return@synchronized false
            val flag = lostReportedFlags[callback] ?: return@synchronized false
            flag.compareAndSet(false, true)
        }

    @VisibleForTesting
    internal fun unregisterCallbackByKeyForTest(
        serviceKey: String,
        sdkInt: Int = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    ): Boolean = unregisterCallbackByKey(serviceKey, sdkInt)

    private fun serviceKeyFor(serviceInfo: NsdServiceInfo): String {
        val networkId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            serviceInfo.network?.networkHandle?.toString() ?: "default"
        } else {
            null
        }
        return buildServiceKey(serviceInfo.serviceName, serviceInfo.serviceType, networkId)
    }

    @VisibleForTesting
    internal fun buildServiceKey(serviceName: String?, serviceType: String?, networkId: String? = null): String {
        val base = "${serviceName}_${serviceType}"
        return if (networkId.isNullOrBlank()) base else "${base}_net$networkId"
    }

    @VisibleForTesting
    internal fun selectPreferredHost(
        candidates: List<String?>,
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses
    ): String? = LocalAdbEndpointPolicy.filterAllowedHosts(candidates, localAddressesProvider).firstOrNull()

    @VisibleForTesting
    internal fun recordServiceFound(
        serviceKey: String,
        isPairing: Boolean,
        epoch: Long,
        channelEpoch: Long? = null
    ): Boolean =
        synchronized(this) {
            val epochValid = if (channelEpoch != null) {
                isChannelEpochCurrent(isPairing, epoch, channelEpoch)
            } else {
                !isStopped && discoveryEpoch.get() == epoch
            }
            if (!epochValid) return@synchronized false
            val isNew = if (isPairing) activePairingServices.add(serviceKey)
            else activeConnectServices.add(serviceKey)
            if (isNew) {
                modernCallbackRetryAttempts.remove(serviceKey)
            }
            isNew
        }

    @VisibleForTesting
    internal fun getModernCallbackRetryAttemptsForTest(serviceKey: String): Int =
        synchronized(this) { modernCallbackRetryAttempts[serviceKey] ?: 0 }

    @VisibleForTesting
    internal fun setModernCallbackRetryAttemptsForTest(serviceKey: String, attempts: Int) {
        synchronized(this) { modernCallbackRetryAttempts[serviceKey] = attempts }
    }

    @VisibleForTesting
    internal fun shouldRegisterModernCallbackOnServiceFound(serviceKey: String, isNew: Boolean): Boolean {
        if (deniedServices.containsKey(serviceKey)) return false
        if (isNew) return true
        return synchronized(this) {
            !deniedServices.containsKey(serviceKey) &&
                !serviceInfoCallbacks.containsKey(serviceKey) &&
                !pendingModernRetryFutures.containsKey(serviceKey)
        }
    }

    @VisibleForTesting
    internal fun recordModernCallbackDeniedForTest(serviceKey: String, isPairing: Boolean, reason: DiscoveryStopReason, errorCode: Int? = 7) {
        markServiceDenied(serviceKey, isPairing, reason)
        synchronized(this) {
            cancelModernCallbackTimersLocked(serviceKey)
        }
        onServiceFailure(isPairing, serviceKey, reason, errorCode)
    }

    @VisibleForTesting
    internal fun handleDiscoveredPairingPort(
        port: Int,
        host: String?,
        epoch: Long,
        serviceKey: String = DEFAULT_PAIRING_SERVICE_KEY,
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses,
        onProbeOutcome: ((accepted: Boolean) -> Unit)? = null,
        expectedCallback: Any? = null,
        channelEpoch: Long? = null,
        portProbe: (Int, String?) -> Boolean = { p, h -> isPortActuallyListening(p, h, localAddressesProvider) }
    ) {
        if (isStopped || discoveryEpoch.get() != epoch || (channelEpoch != null && pairingChannelEpoch.get() != channelEpoch)) return
        safely("Failed submitting port probe task") {
            val executor = synchronized(this) {
                if (isStopped || discoveryEpoch.get() != epoch || (channelEpoch != null && pairingChannelEpoch.get() != channelEpoch)) return
                ensureProbeExecutor()
            }
            executor.execute {
                if (isStopped || discoveryEpoch.get() != epoch || (channelEpoch != null && pairingChannelEpoch.get() != channelEpoch)) return@execute
                try {
                    val acceptedHost = resolveAcceptedPairingHost(port, host, localAddressesProvider, portProbe)
                    if (acceptedHost != null) {
                        var published = false
                        synchronized(this) {
                            if (isStopped || discoveryEpoch.get() != epoch ||
                                (channelEpoch != null && pairingChannelEpoch.get() != channelEpoch) ||
                                serviceKey !in activePairingServices ||
                                (expectedCallback != null && serviceInfoCallbacks[serviceKey] !== expectedCallback)
                            ) {
                                Timber.tag(TAG).d("Dropping late pairing probe result for inactive or superseded service: $serviceKey")
                                return@execute
                            }
                            pairingServicePorts.remove(serviceKey)
                            pairingServicePorts[serviceKey] = port to acceptedHost
                            Timber.tag(TAG).i("Captured verified active pairing port")
                            lastDiscoveredPairingHost = acceptedHost
                            lastDiscoveredHost = acceptedHost.takeIf { it.isNotBlank() } ?: lastDiscoveredConnectHost
                            published = true
                        }
                        if (published) {
                            onProbeOutcome?.invoke(true)
                            onPairingPortDiscovered(port)
                        }
                    } else {
                        Timber.tag(TAG).w("Discarded stale or non-local pairing port")
                        onProbeOutcome?.invoke(false)
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).w("Pairing port probe failed: ${e.javaClass.simpleName}")
                    onProbeOutcome?.invoke(false)
                }
            }
        }
    }

    @VisibleForTesting
    internal fun handlePairingServiceLost(serviceKey: String, epoch: Long, channelEpoch: Long? = null) {
        var shouldNotifyLost = false
        val fallback = synchronized(this) {
            val epochValid = if (channelEpoch != null) {
                isChannelEpochCurrent(isPairing = true, epoch = epoch, channelEpoch = channelEpoch)
            } else {
                !isStopped && discoveryEpoch.get() == epoch
            }
            if (!epochValid) return
            activePairingServices.remove(serviceKey)
            val removed = pairingServicePorts.remove(serviceKey) ?: return
            val candidate = pairingServicePorts.values.lastOrNull()
            if (candidate != null) {
                lastDiscoveredPairingHost = candidate.second
                lastDiscoveredHost = candidate.second?.takeIf { it.isNotBlank() } ?: lastDiscoveredConnectHost
            } else {
                lastDiscoveredPairingHost = null
                lastDiscoveredHost = lastDiscoveredConnectHost
                shouldNotifyLost = removed.first > 0
            }
            candidate
        }
        if (fallback != null) {
            onPairingPortDiscovered(fallback.first)
        } else if (shouldNotifyLost) {
            onPairingServiceLost()
        }
    }

    @VisibleForTesting
    internal fun handleDiscoveredConnectPort(
        port: Int,
        host: String?,
        api34Plus: Boolean,
        epoch: Long,
        serviceKey: String,
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses,
        channelEpoch: Long? = null
    ): Boolean {
        val trimmedHost = host?.trim()?.takeIf { it.isNotBlank() }
        if (trimmedHost != null && !LocalAdbEndpointPolicy.isAllowedLocalAddress(trimmedHost, localAddressesProvider)) {
            Timber.tag(TAG).w("Rejected non-local connect mDNS announcement for $serviceKey")
            return false
        }
        val acceptedHost = trimmedHost ?: LOCALHOST
        synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch ||
                (channelEpoch != null && connectChannelEpoch.get() != channelEpoch) ||
                serviceKey !in activeConnectServices
            ) return false
            connectServicePorts.remove(serviceKey)
            connectServicePorts[serviceKey] = port to acceptedHost
            Timber.tag(TAG).i("Captured dynamic connect port${if (api34Plus) " (API 34+)" else ""}")
            lastDiscoveredConnectHost = acceptedHost
            lastDiscoveredHost = acceptedHost.takeIf { it.isNotBlank() } ?: lastDiscoveredPairingHost
        }
        onConnectPortDiscovered(port)
        return true
    }

    private fun handleConnectServiceLost(serviceKey: String, epoch: Long, channelEpoch: Long? = null) {
        val fallback = synchronized(this) {
            val epochValid = if (channelEpoch != null) {
                isChannelEpochCurrent(isPairing = false, epoch = epoch, channelEpoch = channelEpoch)
            } else {
                !isStopped && discoveryEpoch.get() == epoch
            }
            if (!epochValid) return
            activeConnectServices.remove(serviceKey)
            connectServicePorts.remove(serviceKey) ?: return
            val candidate = connectServicePorts.values.lastOrNull()
            if (candidate != null) {
                lastDiscoveredConnectHost = candidate.second
                lastDiscoveredHost = candidate.second?.takeIf { it.isNotBlank() } ?: lastDiscoveredPairingHost
            } else {
                lastDiscoveredConnectHost = null
                lastDiscoveredHost = lastDiscoveredPairingHost
            }
            candidate
        }
        if (fallback == null) onConnectServiceLost() else onConnectPortDiscovered(fallback.first)
    }

    private fun unregisterCallbackByKey(
        serviceKey: String,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean {
        if (sdkInt < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val (cb, alreadyReported) = synchronized(this) {
            cancelModernCallbackTimersLocked(serviceKey)
            val callback = serviceInfoCallbacks.remove(serviceKey) ?: return@synchronized (null to false)
            serviceInfoCallbackChannels.remove(serviceKey)
            modernCallbackFirstUpdateFlags.remove(callback)
            val flag = lostReportedFlags.remove(callback)
            val reported = flag?.compareAndSet(false, true) == false
            callback to reported
        }
        if (cb != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            safely("Failed unregistering ServiceInfoCallback: $serviceKey") {
                (cb as? NsdManager.ServiceInfoCallback)?.let { nsdManager?.unregisterServiceInfoCallback(it) }
            }
        }
        return alreadyReported
    }

    private fun cancelModernCallbackTimersLocked(serviceKey: String) {
        modernCallbackTimeoutFutures.remove(serviceKey)?.cancel(false)
        pendingModernRetryFutures.remove(serviceKey)?.cancel(false)
    }

    private fun cancelAllModernCallbackTimersLocked() {
        modernCallbackTimeoutFutures.values.forEach { it.cancel(false) }
        modernCallbackTimeoutFutures.clear()
        pendingModernRetryFutures.values.forEach { it.cancel(false) }
        pendingModernRetryFutures.clear()
        modernCallbackRetryAttempts.clear()
        modernCallbackFirstUpdateFlags.clear()
    }

    private fun scheduleModernCallbackFirstUpdateTimeout(
        serviceKey: String,
        callback: Any,
        epoch: Long,
        timeoutMs: Long = MODERN_CALLBACK_FIRST_UPDATE_TIMEOUT_MS,
        isPairing: Boolean? = null,
        channelEpoch: Long? = null,
        onTimeout: () -> Unit
    ) {
        safely("Failed scheduling modern callback first-update timeout for $serviceKey") {
            synchronized(this) {
                val epochOk = if (isPairing != null && channelEpoch != null) {
                    isChannelEpochCurrent(isPairing, epoch, channelEpoch)
                } else {
                    !isStopped && discoveryEpoch.get() == epoch
                }
                if (!epochOk || serviceInfoCallbacks[serviceKey] !== callback) return
                modernCallbackTimeoutFutures.remove(serviceKey)?.cancel(false)
                val future = ensureRetryScheduler().schedule({
                    val shouldRetry = synchronized(this) {
                        val stillCurrent = if (isPairing != null && channelEpoch != null) {
                            isChannelEpochCurrent(isPairing, epoch, channelEpoch)
                        } else {
                            !isStopped && discoveryEpoch.get() == epoch
                        }
                        if (!stillCurrent || serviceInfoCallbacks[serviceKey] !== callback) {
                            return@synchronized false
                        }
                        val firstUpdate = modernCallbackFirstUpdateFlags[callback] ?: return@synchronized false
                        if (!firstUpdate.compareAndSet(false, true)) return@synchronized false
                        modernCallbackTimeoutFutures.remove(serviceKey)
                        true
                    }
                    if (shouldRetry) onTimeout()
                }, timeoutMs, TimeUnit.MILLISECONDS)
                modernCallbackTimeoutFutures[serviceKey] = future
            }
        }
    }

    private fun isServiceActiveLocked(serviceKey: String, isPairing: Boolean): Boolean =
        if (isPairing) serviceKey in activePairingServices else serviceKey in activeConnectServices

    private fun scheduleModernCallbackRetry(
        serviceKey: String,
        isPairing: Boolean,
        epoch: Long,
        channelEpoch: Long? = null,
        retryAction: () -> Unit
    ): Boolean {
        val scheduledDelay: Long
        val attempt: Int
        synchronized(this) {
            val epochOk = if (channelEpoch != null) {
                isChannelEpochCurrent(isPairing, epoch, channelEpoch)
            } else {
                !isStopped && discoveryEpoch.get() == epoch
            }
            if (!epochOk || deniedServices.containsKey(serviceKey) || !isServiceActiveLocked(serviceKey, isPairing)) return false
            val nextAttempt = (modernCallbackRetryAttempts[serviceKey] ?: 0) + 1
            val delay = computeModernCallbackRetryDelayMs(nextAttempt) ?: return false
            modernCallbackRetryAttempts[serviceKey] = nextAttempt
            attempt = nextAttempt
            scheduledDelay = delay
            pendingModernRetryFutures.remove(serviceKey)?.cancel(false)
            val future = try {
                ensureRetryScheduler().schedule({
                    val canRun = synchronized(this) {
                        pendingModernRetryFutures.remove(serviceKey)
                        val stillCurrent = if (channelEpoch != null) {
                            isChannelEpochCurrent(isPairing, epoch, channelEpoch)
                        } else {
                            !isStopped && discoveryEpoch.get() == epoch
                        }
                        stillCurrent && !deniedServices.containsKey(serviceKey) && isServiceActiveLocked(serviceKey, isPairing)
                    }
                    if (canRun) retryAction()
                }, scheduledDelay, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed scheduling ServiceInfoCallback retry for $serviceKey")
                return false
            }
            pendingModernRetryFutures[serviceKey] = future
        }
        Timber.tag(TAG).w(
            "Scheduling ServiceInfoCallback retry %d/%d in %dms for %s",
            attempt,
            MAX_MODERN_CALLBACK_RETRIES,
            scheduledDelay,
            serviceKey
        )
        return true
    }

    @VisibleForTesting
    internal fun registerModernCallbackTimeoutForTest(
        serviceKey: String,
        callback: Any,
        isPairing: Boolean = true,
        epoch: Long = discoveryEpoch.get(),
        timeoutMs: Long = 50L,
        retryAction: () -> Unit
    ) {
        synchronized(this) {
            isStopped = false
            modernCallbackFirstUpdateFlags[callback] = AtomicBoolean(false)
        }
        scheduleModernCallbackFirstUpdateTimeout(serviceKey, callback, epoch, timeoutMs) {
            scheduleModernCallbackRetry(serviceKey, isPairing, epoch, retryAction = retryAction)
        }
    }

    @VisibleForTesting
    internal fun resetModernCallbackRetryAttemptsForTest(serviceKey: String) {
        synchronized(this) {
            modernCallbackRetryAttempts.remove(serviceKey)
        }
    }

    @VisibleForTesting
    internal fun handleChannelStartFailed(
        isPairing: Boolean,
        epoch: Long,
        channelEpoch: Long = channelEpochFor(isPairing),
        label: String = if (isPairing) "Pairing" else "Connect",
        errorCode: Int
    ) {
        val errorClass = DiscoveryAccessPolicy.classifyNsdErrorCode(errorCode)
        var retryDelayMs: Long? = null
        var retryAttempt = 0
        var terminalReason: DiscoveryStopReason? = null
        val isCurrent = synchronized(this@AdbMdnsDiscovery) {
            if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch)) {
                false
            } else {
                updateChannel(isPairing, active = false, pending = false)
                if (DiscoveryAccessPolicy.isTerminalAccessOrConfigError(errorClass)) {
                    cancelStartRetryLocked(isPairing)
                    terminalReason = DiscoveryAccessPolicy.toStopReason(errorClass)
                } else {
                    val attempt = if (isPairing) {
                        pairingStartRetryAttempt.incrementAndGet()
                    } else {
                        connectStartRetryAttempt.incrementAndGet()
                    }
                    val delay = computeStartRetryDelayMs(attempt)
                    if (delay != null) {
                        retryAttempt = attempt
                        retryDelayMs = delay
                    } else {
                        terminalReason = DiscoveryStopReason.TRANSIENT_EXHAUSTED
                    }
                }
                true
            }
        }
        if (!isCurrent) return
        Timber.tag(TAG).e("mDNS $label discovery start failed with error: $errorCode (class=$errorClass)")
        BlackBoxRecorder.recordPairing(
            appContext,
            "MDNS_DISCOVERY_START_FAILED",
            isSuccess = false,
            details = "channel=$label, code=$errorCode, class=${errorClass.name}"
        )
        val scheduledDelay = retryDelayMs
        if (scheduledDelay != null) {
            Timber.tag(TAG).w(
                "Scheduling mDNS %s discovery retry %d/%d in %dms (code=%d)",
                label,
                retryAttempt,
                MAX_START_DISCOVERY_RETRIES,
                scheduledDelay,
                errorCode
            )
            scheduleStartRetry(isPairing = isPairing, epoch = epoch, channelEpoch = channelEpoch, delayMs = scheduledDelay)
            return
        }
        terminalReason?.let { reason ->
            handleTerminalChannelStartFailure(
                isPairing = isPairing,
                epoch = epoch,
                channelEpoch = channelEpoch,
                reason = reason,
                errorCode = errorCode
            )
        }
    }

    @VisibleForTesting
    internal fun channelStopReasonForTest(isPairing: Boolean): DiscoveryStopReason =
        if (isPairing) pairingStopReason else connectStopReason

    @VisibleForTesting
    internal fun hasPendingStartRetryForTest(isPairing: Boolean): Boolean = synchronized(this) {
        val future = if (isPairing) pairingStartRetryFuture else connectStartRetryFuture
        future != null && !future.isDone && !future.isCancelled
    }

    @VisibleForTesting
    internal fun handleTerminalChannelStartFailure(
        isPairing: Boolean,
        epoch: Long,
        channelEpoch: Long = channelEpochFor(isPairing),
        reason: DiscoveryStopReason = DiscoveryStopReason.TRANSIENT_EXHAUSTED,
        errorCode: Int? = null
    ) {
        var notifyChannel = false
        var notifyPairingFailed = false
        var notifyAllFailed = false
        synchronized(this) {
            if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch)) return
            cancelStartRetryLocked(isPairing)
            if (isPairing) {
                pairingStartFailed = true
                pairingStopReason = reason
                if (!pairingFailureReported) {
                    pairingFailureReported = true
                    notifyPairingFailed = true
                    notifyChannel = true
                }
            } else {
                connectStartFailed = true
                connectStopReason = reason
                if (!connectFailureReported) {
                    connectFailureReported = true
                    notifyChannel = true
                }
            }
            if (pairingStartFailed && connectStartFailed && !allFailureReported) {
                allFailureReported = true
                notifyAllFailed = true
            }
        }
        if (notifyChannel) {
            onChannelFailure(isPairing, reason, errorCode)
        }
        if (notifyPairingFailed) {
            onPairingDiscoveryFailed()
        }
        if (notifyAllFailed) {
            releaseMulticastLock()
            onAllDiscoveryFailed()
        }
    }

    private fun unregisterAllCallbacks() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val keys = synchronized(this) { serviceInfoCallbacks.keys.toList() }
        keys.forEach { unregisterCallbackByKey(it) }
        synchronized(this) {
            serviceInfoCallbackChannels.clear()
            lostReportedFlags.clear()
            cancelStartRetryLocked(isPairing = true)
            cancelStartRetryLocked(isPairing = false)
            cancelAllModernCallbackTimersLocked()
            deniedServices.clear()
            deniedServiceChannels.clear()
            pairingChannelEpoch.incrementAndGet()
            connectChannelEpoch.incrementAndGet()
        }
    }

    private fun markModernCallbackVerifiedLocked(serviceKey: String, callback: Any) {
        if (serviceInfoCallbacks[serviceKey] !== callback) return
        modernCallbackFirstUpdateFlags[callback]?.set(true)
        modernCallbackTimeoutFutures.remove(serviceKey)?.cancel(false)
        pendingModernRetryFutures.remove(serviceKey)?.cancel(false)
        modernCallbackRetryAttempts.remove(serviceKey)
    }

    @VisibleForTesting
    internal fun handleModernPairingProbeOutcome(
        serviceKey: String,
        callback: Any,
        accepted: Boolean,
        epoch: Long,
        channelEpoch: Long? = null,
        unregisterCallback: () -> Unit = {},
        retryAction: () -> Unit
    ) {
        if (accepted) {
            synchronized(this) {
                val epochOk = if (channelEpoch != null) {
                    isChannelEpochCurrent(isPairing = true, epoch = epoch, channelEpoch = channelEpoch)
                } else {
                    !isStopped && discoveryEpoch.get() == epoch
                }
                if (!epochOk || serviceInfoCallbacks[serviceKey] !== callback) return
                markModernCallbackVerifiedLocked(serviceKey, callback)
            }
            return
        }
        val shouldRetry = synchronized(this) {
            val epochOk = if (channelEpoch != null) {
                isChannelEpochCurrent(isPairing = true, epoch = epoch, channelEpoch = channelEpoch)
            } else {
                !isStopped && discoveryEpoch.get() == epoch
            }
            if (!epochOk || serviceInfoCallbacks[serviceKey] !== callback) {
                return@synchronized false
            }
            val claimed = modernCallbackFirstUpdateFlags
                .computeIfAbsent(callback) { AtomicBoolean(false) }
                .compareAndSet(false, true)
            if (!claimed) return@synchronized false
            modernCallbackTimeoutFutures.remove(serviceKey)?.cancel(false)
            true
        }
        if (!shouldRetry) return
        unregisterCallback()
        detachCallback(serviceKey, callback)
        scheduleModernCallbackRetry(serviceKey, isPairing = true, epoch = epoch, channelEpoch = channelEpoch, retryAction = retryAction)
    }

    private fun registerModernServiceInfoCallback(
        serviceInfo: NsdServiceInfo,
        isPairing: Boolean,
        epoch: Long,
        channelEpoch: Long = channelEpochFor(isPairing)
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || !isChannelEpochCurrent(isPairing, epoch, channelEpoch)) return
        val serviceKey = serviceKeyFor(serviceInfo)
        if (deniedServices.containsKey(serviceKey)) return
        unregisterCallbackByKey(serviceKey)
        synchronized(this) {
            if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch)) return
            ensureProbeExecutor()
            ensureCallbackExecutor()
        }
        val callbackExecutor = createSafeCallbackExecutor(epoch)
        val lostFlag = AtomicBoolean(false)
        val firstUpdateReceived = AtomicBoolean(false)

        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch) || serviceInfoCallbacks[serviceKey] !== this) return
                val port = updatedInfo.port
                val rawHosts = updatedInfo.hostAddresses.mapNotNull { it?.hostAddress }
                    .ifEmpty { listOfNotNull(updatedInfo.host?.hostAddress) }
                val host = selectPreferredHost(rawHosts) ?: rawHosts.firstOrNull()
                if (port in 1..65535) {
                    if (isPairing) {
                        handleDiscoveredPairingPort(
                            port = port,
                            host = host,
                            epoch = epoch,
                            serviceKey = serviceKey,
                            expectedCallback = this,
                            channelEpoch = channelEpoch,
                            onProbeOutcome = { accepted ->
                                handleModernPairingProbeOutcome(
                                    serviceKey = serviceKey,
                                    callback = this,
                                    accepted = accepted,
                                    epoch = epoch,
                                    channelEpoch = channelEpoch,
                                    unregisterCallback = {
                                        safely("Failed unregistering rejected ServiceInfoCallback: $serviceKey") {
                                            nsdManager?.unregisterServiceInfoCallback(this)
                                        }
                                    },
                                    retryAction = {
                                        registerModernServiceInfoCallback(serviceInfo, isPairing = true, epoch = epoch, channelEpoch = channelEpoch)
                                    }
                                )
                            }
                        )
                    } else {
                        val accepted = handleDiscoveredConnectPort(port, host, api34Plus = true, epoch = epoch, serviceKey = serviceKey, channelEpoch = channelEpoch)
                        if (accepted) {
                            synchronized(this@AdbMdnsDiscovery) {
                                markModernCallbackVerifiedLocked(serviceKey, this)
                            }
                        }
                    }
                }
            }

            override fun onServiceLost() {
                val shouldProceed = synchronized(this@AdbMdnsDiscovery) {
                    if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch) || !claimCallbackLoss(serviceKey, this)) {
                        false
                    } else {
                        cancelModernCallbackTimersLocked(serviceKey)
                        modernCallbackRetryAttempts.remove(serviceKey)
                        deniedServices.remove(serviceKey)
                        deniedServiceChannels.remove(serviceKey)
                        true
                    }
                }
                if (!shouldProceed) return
                Timber.tag(TAG).d("mDNS ${if (isPairing) "Pairing" else "Connect"} service lost (API 34+): ${serviceInfo.serviceName}")
                if (!isPairing) {
                    handleConnectServiceLost(serviceKey, epoch, channelEpoch)
                } else {
                    handlePairingServiceLost(serviceKey, epoch, channelEpoch)
                }
            }

            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                val errorClass = DiscoveryAccessPolicy.classifyNsdErrorCode(errorCode)
                val isTerminal = DiscoveryAccessPolicy.isTerminalAccessOrConfigError(errorClass)
                val stopReason = DiscoveryAccessPolicy.toStopReason(errorClass)
                val owned = synchronized(this@AdbMdnsDiscovery) {
                    if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch) || serviceInfoCallbacks[serviceKey] !== this) {
                        false
                    } else {
                        serviceInfoCallbacks.remove(serviceKey, this)
                        serviceInfoCallbackChannels.remove(serviceKey)
                        lostReportedFlags.remove(this)
                        modernCallbackFirstUpdateFlags.remove(this)
                        modernCallbackTimeoutFutures.remove(serviceKey)?.cancel(false)
                        if (isTerminal) {
                            markServiceDenied(serviceKey, isPairing, stopReason)
                            cancelModernCallbackTimersLocked(serviceKey)
                        }
                        true
                    }
                }
                if (!owned) return
                Timber.tag(TAG).w("registerServiceInfoCallback failed for ${serviceInfo.serviceName}: error $errorCode (class=$errorClass)")
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "MDNS_CALLBACK_REGISTRATION_FAILED",
                    isSuccess = false,
                    details = "channel=${if (isPairing) "pairing" else "connect"}, code=$errorCode, class=${errorClass.name}"
                )
                if (isTerminal) {
                    onServiceFailure(isPairing, serviceKey, stopReason, errorCode)
                    return
                }
                scheduleModernCallbackRetry(serviceKey, isPairing, epoch, channelEpoch) {
                    registerModernServiceInfoCallback(serviceInfo, isPairing, epoch, channelEpoch)
                }
            }

            override fun onServiceInfoCallbackUnregistered() {
                Timber.tag(TAG).d("registerServiceInfoCallback unregistered for ${serviceInfo.serviceName}")
                detachCallback(serviceKey, this)
            }
        }

        val registered = synchronized(this) {
            if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch) || deniedServices.containsKey(serviceKey)) {
                false
            } else {
                serviceInfoCallbacks[serviceKey] = callback
                serviceInfoCallbackChannels[serviceKey] = isPairing
                lostReportedFlags[callback] = lostFlag
                modernCallbackFirstUpdateFlags[callback] = firstUpdateReceived
                true
            }
        }
        if (!registered) return
        try {
            nsdManager?.registerServiceInfoCallback(serviceInfo, callbackExecutor, callback)
            if (synchronized(this) { !isChannelEpochCurrent(isPairing, epoch, channelEpoch) }) {
                safely("Failed unregistering late ServiceInfoCallback: $serviceKey") {
                    nsdManager?.unregisterServiceInfoCallback(callback)
                }
                detachCallback(serviceKey, callback)
                return
            }
            scheduleModernCallbackFirstUpdateTimeout(
                serviceKey = serviceKey,
                callback = callback,
                epoch = epoch,
                isPairing = isPairing,
                channelEpoch = channelEpoch
            ) {
                Timber.tag(TAG).w("ServiceInfoCallback first-update timeout after ${MODERN_CALLBACK_FIRST_UPDATE_TIMEOUT_MS}ms for $serviceKey")
                safely("Failed unregistering timed-out ServiceInfoCallback: $serviceKey") {
                    nsdManager?.unregisterServiceInfoCallback(callback)
                }
                detachCallback(serviceKey, callback)
                scheduleModernCallbackRetry(serviceKey, isPairing, epoch, channelEpoch) {
                    registerModernServiceInfoCallback(serviceInfo, isPairing, epoch, channelEpoch)
                }
            }
        } catch (e: Exception) {
            val errorClass = DiscoveryAccessPolicy.classifyStartException(e)
            val isTerminal = DiscoveryAccessPolicy.isTerminalAccessOrConfigError(errorClass)
            val stopReason = DiscoveryAccessPolicy.toStopReason(errorClass)
            val owned = synchronized(this) {
                if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch) || serviceInfoCallbacks[serviceKey] !== callback) {
                    false
                } else {
                    serviceInfoCallbacks.remove(serviceKey, callback)
                    serviceInfoCallbackChannels.remove(serviceKey)
                    lostReportedFlags.remove(callback)
                    modernCallbackFirstUpdateFlags.remove(callback)
                    modernCallbackTimeoutFutures.remove(serviceKey)?.cancel(false)
                    if (isTerminal) {
                        markServiceDenied(serviceKey, isPairing, stopReason)
                        cancelModernCallbackTimersLocked(serviceKey)
                    }
                    true
                }
            }
            if (!owned) return
            Timber.tag(TAG).w("Error registering ServiceInfoCallback for ${serviceInfo.serviceName}: ${e.javaClass.simpleName} (class=$errorClass)")
            if (isTerminal) {
                onServiceFailure(isPairing, serviceKey, stopReason, null)
                return
            }
            scheduleModernCallbackRetry(serviceKey, isPairing, epoch, channelEpoch) {
                registerModernServiceInfoCallback(serviceInfo, isPairing, epoch, channelEpoch)
            }
        }
    }

    private fun detachCallback(serviceKey: String, callback: Any) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        synchronized(this) {
            if (serviceInfoCallbacks.remove(serviceKey, callback)) {
                serviceInfoCallbackChannels.remove(serviceKey)
                modernCallbackTimeoutFutures.remove(serviceKey)?.cancel(false)
            }
            lostReportedFlags.remove(callback)
            modernCallbackFirstUpdateFlags.remove(callback)
        }
    }

    @Synchronized
    private fun ensureRetryScheduler(): ScheduledExecutorService {
        val existing = retryScheduler
        if (existing != null && !existing.isShutdown) return existing
        return Executors.newSingleThreadScheduledExecutor().also { retryScheduler = it }
    }

    private fun cancelStartRetryLocked(isPairing: Boolean) {
        if (isPairing) {
            pairingStartRetryFuture?.cancel(false)
            pairingStartRetryFuture = null
        } else {
            connectStartRetryFuture?.cancel(false)
            connectStartRetryFuture = null
        }
    }

    private fun scheduleStartRetry(isPairing: Boolean, epoch: Long, channelEpoch: Long = channelEpochFor(isPairing), delayMs: Long) {
        safely("Failed scheduling mDNS start retry") {
            synchronized(this) {
                if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch)) return
                cancelStartRetryLocked(isPairing)
                val future = ensureRetryScheduler().schedule({
                    synchronized(this) {
                        if (isPairing) pairingStartRetryFuture = null else connectStartRetryFuture = null
                    }
                    runStartRetry(isPairing = isPairing, epoch = epoch, channelEpoch = channelEpoch)
                }, delayMs, TimeUnit.MILLISECONDS)
                if (isPairing) pairingStartRetryFuture = future else connectStartRetryFuture = future
            }
        }
    }

    private fun runStartRetry(isPairing: Boolean, epoch: Long, channelEpoch: Long = channelEpochFor(isPairing)) {
        if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch)) return
        startSingleChannelDiscovery(isPairing = isPairing, epoch = epoch, channelEpoch = channelEpoch)
    }

    @VisibleForTesting
    internal fun startSingleChannelDiscoveryForTest(
        isPairing: Boolean,
        epoch: Long = discoveryEpoch.get(),
        discoverAction: () -> Unit
    ): Boolean = startSingleChannelDiscoveryInternal(
        isPairing = isPairing,
        epoch = epoch,
        channelEpoch = channelEpochFor(isPairing),
        listener = null,
        discoverAction = discoverAction
    )

    private fun startSingleChannelDiscovery(isPairing: Boolean, epoch: Long, channelEpoch: Long = channelEpochFor(isPairing)): Boolean {
        val testOverride = startChannelOverrideForTest
        if (testOverride != null) {
            return startSingleChannelDiscoveryInternal(
                isPairing = isPairing,
                epoch = epoch,
                channelEpoch = channelEpoch,
                listener = null,
                discoverAction = { testOverride(isPairing) }
            )
        }
        val nsdDiscoverOverride = nsdDiscoverOverrideForTest
        if (nsdDiscoverOverride != null) {
            val serviceType = if (isPairing) "$SERVICE_TYPE_PAIRING._tcp" else "$SERVICE_TYPE_CONNECT._tcp"
            val listener = createDiscoveryListener(isPairing = isPairing, epoch = epoch, channelEpoch = channelEpoch)
            synchronized(this) {
                if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch)) return false
                if (isPairing) activePairingListener = listener else activeConnectListener = listener
            }
            return startSingleChannelDiscoveryInternal(
                isPairing = isPairing,
                epoch = epoch,
                channelEpoch = channelEpoch,
                listener = listener,
                discoverAction = { nsdDiscoverOverride(serviceType, listener) }
            )
        }
        val manager = nsdManager ?: run {
            handleTerminalChannelStartFailure(
                isPairing = isPairing,
                epoch = epoch,
                channelEpoch = channelEpoch,
                reason = DiscoveryStopReason.UNAVAILABLE,
                errorCode = null
            )
            return false
        }
        val serviceType = if (isPairing) "$SERVICE_TYPE_PAIRING._tcp" else "$SERVICE_TYPE_CONNECT._tcp"
        val listener = createDiscoveryListener(isPairing = isPairing, epoch = epoch, channelEpoch = channelEpoch)
        synchronized(this) {
            if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch)) return false
            if (isPairing) activePairingListener = listener else activeConnectListener = listener
        }
        return startSingleChannelDiscoveryInternal(
            isPairing = isPairing,
            epoch = epoch,
            channelEpoch = channelEpoch,
            listener = listener,
            discoverAction = { manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }
        )
    }

    private fun startSingleChannelDiscoveryInternal(
        isPairing: Boolean,
        epoch: Long,
        channelEpoch: Long = channelEpochFor(isPairing),
        listener: NsdManager.DiscoveryListener? = null,
        discoverAction: () -> Unit
    ): Boolean {
        val label = if (isPairing) "pairing" else "connect"
        return try {
            discoverAction()
            true
        } catch (e: Exception) {
            val errorClass = DiscoveryAccessPolicy.classifyStartException(e)
            val isTerminalException = DiscoveryAccessPolicy.isTerminalAccessOrConfigError(errorClass)
            var retryDelayMs: Long? = null
            var retryAttempt = 0
            val shouldTerminate = synchronized(this) {
                if (listener != null) {
                    if (isPairing && activePairingListener === listener) activePairingListener = null
                    if (!isPairing && activeConnectListener === listener) activeConnectListener = null
                }
                if (!isChannelEpochCurrent(isPairing, epoch, channelEpoch)) return@synchronized false
                if (isTerminalException) {
                    cancelStartRetryLocked(isPairing)
                    true
                } else {
                    val attempt = if (isPairing) {
                        pairingStartRetryAttempt.incrementAndGet()
                    } else {
                        connectStartRetryAttempt.incrementAndGet()
                    }
                    val delay = computeStartRetryDelayMs(attempt)
                    if (delay != null) {
                        retryAttempt = attempt
                        retryDelayMs = delay
                        false
                    } else {
                        true
                    }
                }
            }
            Timber.tag(TAG).w("Error starting $label discovery: ${e.javaClass.simpleName} (class=$errorClass)")
            val scheduledDelay = retryDelayMs
            if (scheduledDelay != null) {
                Timber.tag(TAG).w(
                    "Scheduling mDNS %s discovery retry %d/%d in %dms after exception",
                    label,
                    retryAttempt,
                    MAX_START_DISCOVERY_RETRIES,
                    scheduledDelay
                )
                scheduleStartRetry(isPairing = isPairing, epoch = epoch, channelEpoch = channelEpoch, delayMs = scheduledDelay)
                false
            } else {
                if (shouldTerminate) {
                    handleTerminalChannelStartFailure(
                        isPairing = isPairing,
                        epoch = epoch,
                        channelEpoch = channelEpoch,
                        reason = DiscoveryAccessPolicy.toStopReason(errorClass),
                        errorCode = null
                    )
                }
                false
            }
        }
    }

    private fun acquireMulticastLockSafely() {
        safely("Failed acquiring WifiManager.MulticastLock") {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("Hisn_AdbMdnsLock")?.apply { setReferenceCounted(false) }
            }
            multicastLock?.takeIf { !it.isHeld }?.let {
                it.acquire()
                Timber.tag(TAG).d("Acquired WifiManager.MulticastLock for mDNS discovery")
            }
        }
    }

    private fun releaseMulticastLock() {
        safely("Failed releasing WifiManager.MulticastLock") {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
                Timber.tag(TAG).d("Released WifiManager.MulticastLock")
            }
        }
    }

    /**
     * Starts monitoring eligible mDNS services without restarting channels that are already
     * terminals (permission denied, SecurityException, or invalid configuration) unless
     * explicitly cleared via [restartChannel] with `explicitUserRetry = true`.
     */
    @JvmOverloads
    fun startDiscovery(
        allowPairing: Boolean = true,
        allowConnect: Boolean = true
    ): Boolean {
        val canStartPairing = allowPairing && DiscoveryAccessPolicy.shouldAutoRestartChannel(pairingStopReason, explicitUserRetry = false)
        val canStartConnect = allowConnect && DiscoveryAccessPolicy.shouldAutoRestartChannel(connectStopReason, explicitUserRetry = false)
        if (!canStartPairing && !canStartConnect) {
            Timber.tag(TAG).w("Skipping startDiscovery: no eligible mDNS channel (pairing=$pairingStopReason, connect=$connectStopReason)")
            return false
        }
        val epoch: Long
        val pairEpoch: Long
        val connEpoch: Long
        synchronized(this) {
            isStopped = false
            ensureProbeExecutor()
            ensureCallbackExecutor()
            resolveCoordinator.resetForStart()
            epoch = discoveryEpoch.incrementAndGet()
            pairEpoch = pairingChannelEpoch.incrementAndGet()
            connEpoch = connectChannelEpoch.incrementAndGet()
            if (canStartPairing) {
                pairingStartRetryAttempt.set(0)
                pendingStopPairing = false
                pairingStartFailed = false
                pairingStopReason = DiscoveryStopReason.NONE
                pairingFailureReported = false
                cancelStartRetryLocked(isPairing = true)
            }
            if (canStartConnect) {
                connectStartRetryAttempt.set(0)
                pendingStopConnect = false
                connectStartFailed = false
                connectStopReason = DiscoveryStopReason.NONE
                connectFailureReported = false
                cancelStartRetryLocked(isPairing = false)
            }
            allFailureReported = pairingStartFailed && connectStartFailed
        }

        if (nsdManager == null && startChannelOverrideForTest == null && nsdDiscoverOverrideForTest == null) {
            Timber.tag(TAG).e("NsdManager is not available on this device")
            if (canStartPairing) {
                handleTerminalChannelStartFailure(
                    isPairing = true,
                    epoch = epoch,
                    channelEpoch = pairEpoch,
                    reason = DiscoveryStopReason.UNAVAILABLE,
                    errorCode = null
                )
            }
            if (canStartConnect) {
                handleTerminalChannelStartFailure(
                    isPairing = false,
                    epoch = epoch,
                    channelEpoch = connEpoch,
                    reason = DiscoveryStopReason.UNAVAILABLE,
                    errorCode = null
                )
            }
            return false
        }

        acquireMulticastLockSafely()

        if (canStartPairing) {
            startSingleChannelDiscovery(isPairing = true, epoch = epoch, channelEpoch = pairEpoch)
        }
        if (canStartConnect) {
            startSingleChannelDiscovery(isPairing = false, epoch = epoch, channelEpoch = connEpoch)
        }
        return synchronized(this) { !isStopped && ((canStartPairing && !pairingStartFailed) || (canStartConnect && !connectStartFailed)) }
    }

    /**
     * Restarts only one channel ([isPairing]) without stopping, clearing, or resetting the
     * healthy sibling channel or any denied channel unless [explicitUserRetry] is true.
     */
    fun restartChannel(isPairing: Boolean, explicitUserRetry: Boolean = false): Boolean {
        val currentReason = if (isPairing) pairingStopReason else connectStopReason
        if (!DiscoveryAccessPolicy.shouldAutoRestartChannel(currentReason, explicitUserRetry)) {
            Timber.tag(TAG).w("Skipping restartChannel(isPairing=$isPairing): terminal reason=$currentReason")
            return false
        }
        if (nsdManager == null && startChannelOverrideForTest == null && nsdDiscoverOverrideForTest == null) {
            return false
        }
        val listenerToStop: NsdManager.DiscoveryListener?
        val wasActive: Boolean
        val epoch: Long
        val newChannelEpoch: Long
        val pendingSiblingDispatch: (() -> Unit)?
        val channelCallbackKeysToUnregister: List<String>
        synchronized(this) {
            isStopped = false
            ensureProbeExecutor()
            ensureCallbackExecutor()
            pendingSiblingDispatch = resolveCoordinator.resetChannel(isPairing)
            epoch = discoveryEpoch.get()
            if (isPairing) {
                newChannelEpoch = pairingChannelEpoch.incrementAndGet()
                listenerToStop = activePairingListener
                activePairingListener = null
                wasActive = isPairingDiscoveryActive
                isPairingDiscoveryActive = false
                pairingStartRetryAttempt.set(0)
                pendingStopPairing = false
                pairingStartFailed = false
                pairingStopReason = DiscoveryStopReason.NONE
                pairingFailureReported = false
                cancelStartRetryLocked(isPairing = true)
                activePairingServices.clear()
                pairingServicePorts.clear()
                lastDiscoveredPairingHost = null
                lastDiscoveredHost = lastDiscoveredConnectHost
            } else {
                newChannelEpoch = connectChannelEpoch.incrementAndGet()
                listenerToStop = activeConnectListener
                activeConnectListener = null
                wasActive = isConnectDiscoveryActive
                isConnectDiscoveryActive = false
                connectStartRetryAttempt.set(0)
                pendingStopConnect = false
                connectStartFailed = false
                connectStopReason = DiscoveryStopReason.NONE
                connectFailureReported = false
                cancelStartRetryLocked(isPairing = false)
                activeConnectServices.clear()
                connectServicePorts.clear()
                lastDiscoveredConnectHost = null
                lastDiscoveredHost = lastDiscoveredPairingHost
            }
            allFailureReported = pairingStartFailed && connectStartFailed
            clearDeniedServicesForChannel(isPairing)
            channelCallbackKeysToUnregister = serviceInfoCallbackChannels.entries
                .filter { it.value == isPairing }
                .map { it.key }
            channelCallbackKeysToUnregister.forEach { modernCallbackRetryAttempts.remove(it) }
        }
        pendingSiblingDispatch?.invoke()
        channelCallbackKeysToUnregister.forEach { unregisterCallbackByKey(it) }
        acquireMulticastLockSafely()
        val stopOverride = stopChannelOverrideForTest
        if (stopOverride != null) {
            stopOverride(isPairing)
        } else if (wasActive && listenerToStop != null && (nsdManager != null || nsdStopOverrideForTest != null)) {
            // If !wasActive, incremented channelEpoch ensures listenerToStop self-stops in
            // onDiscoveryStarted() without setting shared pendingStop* for the new listener.
            safely("Error stopping ${if (isPairing) "pairing" else "connect"} discovery") {
                nsdStopOverrideForTest?.invoke(listenerToStop) ?: nsdManager?.stopServiceDiscovery(listenerToStop)
            }
        }
        return startSingleChannelDiscovery(isPairing = isPairing, epoch = epoch, channelEpoch = newChannelEpoch)
    }

    /**
     * Stops all active mDNS discovery listeners and shuts down background probing.
     */
    fun stopDiscovery() {
        val pairingListenerToStop: NsdManager.DiscoveryListener?
        val connectListenerToStop: NsdManager.DiscoveryListener?
        val wasPairingActive: Boolean
        val wasConnectActive: Boolean
        val executorToShutdown: ExecutorService?
        val callbackExecutorToShutdown: ExecutorService?
        val retrySchedulerToShutdown: ScheduledExecutorService?
        synchronized(this) {
            isStopped = true
            discoveryEpoch.incrementAndGet()
            pairingListenerToStop = activePairingListener
            connectListenerToStop = activeConnectListener
            activePairingListener = null
            activeConnectListener = null
            wasPairingActive = isPairingDiscoveryActive
            wasConnectActive = isConnectDiscoveryActive
            resolveCoordinator.stopAndClear()
            activePairingServices.clear()
            pairingServicePorts.clear()
            activeConnectServices.clear()
            connectServicePorts.clear()
            lastDiscoveredPairingHost = null
            lastDiscoveredConnectHost = null
            lastDiscoveredHost = null
            cancelStartRetryLocked(isPairing = true)
            cancelStartRetryLocked(isPairing = false)
            cancelAllModernCallbackTimersLocked()
            deniedServices.clear()
            deniedServiceChannels.clear()
            pairingChannelEpoch.incrementAndGet()
            connectChannelEpoch.incrementAndGet()
            executorToShutdown = probeExecutor
            probeExecutor = null
            callbackExecutorToShutdown = callbackExecutorService
            callbackExecutorService = null
            retrySchedulerToShutdown = retryScheduler
            retryScheduler = null
        }

        safely("Failed shutting down retryScheduler") {
            retrySchedulerToShutdown?.shutdownNow()
        }

        if (nsdManager != null) {
            pairingListenerToStop?.let { stopChannel(wasPairingActive, it, isPairing = true, "pairing") }
            connectListenerToStop?.let { stopChannel(wasConnectActive, it, isPairing = false, "connect") }
            unregisterAllCallbacks()
        }

        safely("Failed shutting down probeExecutor") {
            executorToShutdown?.shutdownNow()
        }
        safely("Failed shutting down callbackExecutorService") {
            callbackExecutorToShutdown?.shutdownNow()
        }

        releaseMulticastLock()
    }

    /**
     * Restarts mDNS discovery cleanly to recover from stalled Android 11 NsdManager announcements.
     *
     * Note: Avoid calling immediately after `adb_wifi_enabled` transitions ON, because
     * `NsdManager.stopServiceDiscovery()` completes asynchronously. Prefer scheduling a fresh
     * instance after a short settle delay (e.g., 250ms) when restarting from a settings observer.
     */
    fun restartDiscovery() {
        val allowPairing = DiscoveryAccessPolicy.shouldAutoRestartChannel(pairingStopReason, explicitUserRetry = false)
        val allowConnect = DiscoveryAccessPolicy.shouldAutoRestartChannel(connectStopReason, explicitUserRetry = false)
        if (allowPairing) restartChannel(isPairing = true, explicitUserRetry = false)
        if (allowConnect) restartChannel(isPairing = false, explicitUserRetry = false)
    }

    private fun stopChannel(isActive: Boolean, listener: NsdManager.DiscoveryListener, isPairing: Boolean, label: String) {
        if (isActive) {
            safely("Error stopping $label discovery") { nsdManager?.stopServiceDiscovery(listener) }
            updateChannel(isPairing, active = false, pending = false)
        } else {
            updateChannel(isPairing, active = false, pending = true)
        }
    }

    companion object {
        private const val TAG = "AntiPorn_AdbMdns"
        private const val LOCALHOST = LocalAdbEndpointPolicy.LOOPBACK_IPV4
        private const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing"
        private const val SERVICE_TYPE_CONNECT = "_adb-tls-connect"
        private const val DEFAULT_PAIRING_SERVICE_KEY = "default_pairing_service"
        internal const val RESOLVE_TIMEOUT_MS = 3_500L
        internal const val RESOLVE_BUSY_RETRY_DELAY_MS = 300L
        internal const val MAX_START_DISCOVERY_RETRIES = 3
        internal const val START_DISCOVERY_RETRY_BASE_DELAY_MS = 1_000L
        internal const val MODERN_CALLBACK_FIRST_UPDATE_TIMEOUT_MS = 5_000L
        internal const val MAX_MODERN_CALLBACK_RETRIES = 2
        internal const val MODERN_CALLBACK_RETRY_BASE_DELAY_MS = 600L
        internal const val SOCKET_PROBE_TIMEOUT_MS = 250
        internal const val SOCKET_PROBE_MAX_ATTEMPTS = 3
        internal const val SOCKET_PROBE_RETRY_DELAY_MS = 150L

        @VisibleForTesting
        internal fun computeModernCallbackRetryDelayMs(attempt: Int): Long? {
            if (attempt !in 1..MAX_MODERN_CALLBACK_RETRIES) return null
            return attempt * MODERN_CALLBACK_RETRY_BASE_DELAY_MS
        }

        @VisibleForTesting
        internal fun computeStartRetryDelayMs(attempt: Int): Long? {
            if (attempt !in 1..MAX_START_DISCOVERY_RETRIES) return null
            return attempt * START_DISCOVERY_RETRY_BASE_DELAY_MS
        }

        @Volatile
        var lastDiscoveredHost: String? = null

        @Volatile
        var lastDiscoveredPairingHost: String? = null

        @Volatile
        var lastDiscoveredConnectHost: String? = null

        /**
         * Verifies whether [port] is actively accepting TCP connections on loopback or a verified local [host].
         * Uses bounded retries so freshly spawned `adbd` pairing sockets warming up on first entry are not discarded.
         */
        fun isPortActuallyListening(
            port: Int,
            host: String? = null,
            localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses
        ): Boolean = isPortActuallyListening(
            port = port,
            host = host,
            localAddressesProvider = localAddressesProvider,
            maxAttempts = SOCKET_PROBE_MAX_ATTEMPTS,
            retryDelayMs = SOCKET_PROBE_RETRY_DELAY_MS,
            singleProbe = ::probeTcpEndpoint
        )

        /**
         * Retry-configurable overload of [isPortActuallyListening] for deterministic unit testing.
         */
        @VisibleForTesting
        internal fun isPortActuallyListening(
            port: Int,
            host: String? = null,
            localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses,
            maxAttempts: Int,
            retryDelayMs: Long,
            singleProbe: (String, Int, Int) -> Boolean = ::probeTcpEndpoint
        ): Boolean {
            if (port <= 0 || port > 65535) return false
            val candidateHosts = LocalAdbEndpointPolicy.filterAllowedHosts(
                candidates = listOf(LOCALHOST, host),
                localAddressesProvider = localAddressesProvider
            )
            if (candidateHosts.isEmpty()) return false
            val attempts = maxAttempts.coerceAtLeast(1)
            for (attempt in 1..attempts) {
                for (candidateHost in candidateHosts) {
                    if (singleProbe(candidateHost, port, SOCKET_PROBE_TIMEOUT_MS)) {
                        return true
                    }
                }
                if (attempt < attempts && retryDelayMs > 0L) {
                    try {
                        Thread.sleep(retryDelayMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                }
            }
            return false
        }

        private fun probeTcpEndpoint(candidateHost: String, port: Int, timeoutMs: Int): Boolean =
            try {
                java.net.Socket().use { socket ->
                    socket.connect(java.net.InetSocketAddress(candidateHost, port), timeoutMs)
                }
                true
            } catch (_: IOException) {
                false
            } catch (e: Exception) {
                Timber.tag(TAG).w("Port probe failed: ${e.javaClass.simpleName}")
                false
            }
    }
}
