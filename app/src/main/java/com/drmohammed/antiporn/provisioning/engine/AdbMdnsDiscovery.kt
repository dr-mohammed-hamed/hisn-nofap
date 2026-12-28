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
    private val dispatchResolve: (item: T, onResolved: () -> Unit, onBusyFailure: () -> Unit, onFailed: () -> Unit) -> Unit
) {
    private data class PendingItem<T>(val item: T, val epoch: Long, val retriedAfterBusy: Boolean = false)

    private val queue = ArrayDeque<PendingItem<T>>()
    private val attemptSeq = AtomicLong(0L)
    private var epoch = 0L
    private var isStopped = false
    private var isResolving = false
    private var activeAttemptId = 0L
    private var timeoutFuture: ScheduledFuture<*>? = null
    private var scheduler: ScheduledExecutorService? = null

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
        queue.clear()
        isResolving = false
        activeAttemptId = 0L
        timeoutFuture?.cancel(false)
        timeoutFuture = null
    }

    @Synchronized
    fun stopAndClear() {
        isStopped = true
        epoch++
        queue.clear()
        isResolving = false
        activeAttemptId = 0L
        timeoutFuture?.cancel(false)
        timeoutFuture = null
        scheduler?.shutdownNow()
        scheduler = null
    }

    @Synchronized
    fun enqueue(item: T) {
        if (isStopped) return
        queue.add(PendingItem(item, epoch))
        processNextLocked()
    }

    @Synchronized
    private fun processNextLocked() {
        if (isStopped || isResolving || queue.isEmpty()) return
        val pending = queue.removeFirstOrNull() ?: return
        if (pending.epoch != epoch) {
            processNextLocked()
            return
        }

        isResolving = true
        val attemptId = attemptSeq.incrementAndGet()
        activeAttemptId = attemptId
        val completed = AtomicBoolean(false)
        val future = try {
            ensureScheduler().schedule({
                if (completed.compareAndSet(false, true)) {
                    Timber.tag("AntiPorn_AdbMdns").w("mDNS resolveService timed out after ${timeoutMs}ms for ${labelOf(pending.item)}")
                    finishStep(attemptId, pending.epoch)
                }
            }, timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Timber.tag("AntiPorn_AdbMdns").w(e, "Failed scheduling resolve timeout for ${labelOf(pending.item)}")
            null
        }
        timeoutFuture = future

        val onResolved = {
            if (completed.compareAndSet(false, true)) {
                future?.cancel(false)
                finishStep(attemptId, pending.epoch)
            }
        }
        val onBusyFailure = {
            if (completed.compareAndSet(false, true)) {
                future?.cancel(false)
                scheduleBusyRetryIfEligible(pending)
                finishStep(attemptId, pending.epoch)
            }
        }
        val onFailed = {
            if (completed.compareAndSet(false, true)) {
                future?.cancel(false)
                finishStep(attemptId, pending.epoch)
            }
        }

        try {
            dispatchResolve(pending.item, onResolved, onBusyFailure, onFailed)
        } catch (e: Exception) {
            if (completed.compareAndSet(false, true)) {
                future?.cancel(false)
                Timber.tag("AntiPorn_AdbMdns").w(e, "Exception dispatching resolve for ${labelOf(pending.item)}")
                finishStep(attemptId, pending.epoch)
            }
        }
    }

    @Synchronized
    private fun scheduleBusyRetryIfEligible(pending: PendingItem<T>) {
        if (isStopped || pending.epoch != epoch || pending.retriedAfterBusy) return
        try {
            ensureScheduler().schedule({
                synchronized(this) {
                    if (!isStopped && pending.epoch == epoch) {
                        queue.add(pending.copy(retriedAfterBusy = true))
                        processNextLocked()
                    }
                }
            }, busyRetryDelayMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Timber.tag("AntiPorn_AdbMdns").w(e, "Failed scheduling busy resolve retry for ${labelOf(pending.item)}")
        }
    }

    @Synchronized
    private fun finishStep(expectedAttemptId: Long, expectedEpoch: Long) {
        if (expectedEpoch != epoch || activeAttemptId != expectedAttemptId) return
        timeoutFuture = null
        isResolving = false
        processNextLocked()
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
    private val onPairingDiscoveryFailed: () -> Unit = {}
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
    @Volatile private var pairingStartFailed = false
    @Volatile private var connectStartFailed = false
    private var pairingFailureReported = false
    private var allFailureReported = false

    private val discoveryEpoch = AtomicLong(0L)
    private val pairingStartRetryAttempt = AtomicInteger(0)
    private val connectStartRetryAttempt = AtomicInteger(0)
    private var retryScheduler: ScheduledExecutorService? = null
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
        val epoch: Long,
        val onResolved: (Int, String?) -> Unit
    )

    private val resolveCoordinator = SerialResolveCoordinator<ResolveRequest>(
        timeoutMs = RESOLVE_TIMEOUT_MS,
        busyRetryDelayMs = RESOLVE_BUSY_RETRY_DELAY_MS,
        labelOf = { it.serviceInfo.serviceName ?: "unknown" }
    ) { req, onResolvedDone, onBusyFailure, onFailed ->
        val manager = nsdManager
        if (manager == null || isStopped || discoveryEpoch.get() != req.epoch) {
            onFailed()
            return@SerialResolveCoordinator
        }
        manager.resolveService(req.serviceInfo, object : NsdManager.ResolveListener {
            override fun onResolveFailed(failedInfo: NsdServiceInfo, errorCode: Int) {
                Timber.tag(TAG).w("Failed to resolve service ${failedInfo.serviceName}: error $errorCode")
                if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) onBusyFailure() else onFailed()
            }

            override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                try {
                    val port = resolvedInfo.port
                    val host = resolvedInfo.host?.hostAddress
                    if (!isStopped && discoveryEpoch.get() == req.epoch && port in 1..65535) {
                        req.onResolved(port, host)
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Exception in onResolved callback for ${req.serviceInfo.serviceName}")
                } finally {
                    onResolvedDone()
                }
            }
        })
    }

    private var probeExecutor: ExecutorService? = null
    private var callbackExecutorService: ExecutorService? = null
    private val serviceInfoCallbacks = ConcurrentHashMap<String, Any>()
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

    private fun createDiscoveryListener(isPairing: Boolean, epoch: Long): NsdManager.DiscoveryListener {
        val label = if (isPairing) "Pairing" else "Connect"
        val marker = if (isPairing) SERVICE_TYPE_PAIRING else SERVICE_TYPE_CONNECT
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Timber.tag(TAG).d("mDNS $label discovery started: $regType")
                val stale = isStopped || discoveryEpoch.get() != epoch
                val pending = if (isPairing) pendingStopPairing else pendingStopConnect
                if (stale || pending) {
                    if (discoveryEpoch.get() == epoch) {
                        updateChannel(isPairing, active = false, pending = false)
                    }
                    safely("Error stopping $label discovery") { nsdManager?.stopServiceDiscovery(this) }
                    return
                }
                updateChannel(isPairing, active = true, pending = false)
                if (isPairing) pairingStartRetryAttempt.set(0) else connectStartRetryAttempt.set(0)
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (isStopped || discoveryEpoch.get() != epoch || serviceInfo.serviceType?.contains(marker) != true) return
                val serviceKey = serviceKeyFor(serviceInfo)
                val isNew = recordServiceFound(serviceKey, isPairing, epoch)
                if (isPairing) Timber.tag(TAG).d("mDNS Service found: ${serviceInfo.serviceName} (${serviceInfo.serviceType})")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    if (shouldRegisterModernCallbackOnServiceFound(serviceKey, isNew)) {
                        registerModernServiceInfoCallback(serviceInfo, isPairing, epoch)
                    }
                } else {
                    resolveCoordinator.enqueue(ResolveRequest(serviceInfo, epoch) { port, host ->
                        if (isPairing) handleDiscoveredPairingPort(port, host, epoch, serviceKey = serviceKey)
                        else handleDiscoveredConnectPort(port, host, api34Plus = false, epoch = epoch, serviceKey = serviceKey)
                    })
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (isStopped || discoveryEpoch.get() != epoch) return
                Timber.tag(TAG).d("mDNS $label service lost: ${serviceInfo.serviceName}")
                val serviceKey = serviceKeyFor(serviceInfo)
                synchronized(this@AdbMdnsDiscovery) {
                    modernCallbackRetryAttempts.remove(serviceKey)
                }
                val alreadyReported = unregisterCallbackByKey(serviceKey)
                if (isStopped || discoveryEpoch.get() != epoch || alreadyReported) return
                if (!isPairing) {
                    handleConnectServiceLost(serviceKey, epoch)
                } else {
                    handlePairingServiceLost(serviceKey, epoch)
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                if (isPairing) Timber.tag(TAG).d("mDNS Pairing discovery stopped")
                if (discoveryEpoch.get() == epoch) {
                    updateChannel(isPairing, active = false, pending = false)
                }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Timber.tag(TAG).e("mDNS $label discovery start failed with error: $errorCode")
                BlackBoxRecorder.recordPairing(appContext, "MDNS_DISCOVERY_START_FAILED", isSuccess = false, details = "channel=$label, code=$errorCode")
                var retryDelayMs: Long? = null
                var retryAttempt = 0
                val shouldCheckTerminal = synchronized(this@AdbMdnsDiscovery) {
                    if (isStopped || discoveryEpoch.get() != epoch) return@synchronized false
                    val attempt = if (isPairing) {
                        pairingStartRetryAttempt.incrementAndGet()
                    } else {
                        connectStartRetryAttempt.incrementAndGet()
                    }
                    val delay = computeStartRetryDelayMs(attempt)
                    updateChannel(isPairing, active = false, pending = false)
                    if (delay != null) {
                        retryAttempt = attempt
                        retryDelayMs = delay
                        return@synchronized false
                    }
                    true
                }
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
                    scheduleStartRetry(isPairing = isPairing, epoch = epoch, delayMs = scheduledDelay)
                    return
                }
                if (shouldCheckTerminal) {
                    handleTerminalChannelStartFailure(isPairing = isPairing, epoch = epoch)
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Timber.tag(TAG).e("mDNS $label discovery stop failed with error: $errorCode")
                if (discoveryEpoch.get() == epoch) {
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
    internal fun putCallbackForTest(serviceKey: String, callback: Any) {
        synchronized(this) {
            serviceInfoCallbacks[serviceKey] = callback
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
    internal fun recordServiceFound(serviceKey: String, isPairing: Boolean, epoch: Long): Boolean =
        synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch) return@synchronized false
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
        if (isNew) return true
        return synchronized(this) {
            !serviceInfoCallbacks.containsKey(serviceKey) && !pendingModernRetryFutures.containsKey(serviceKey)
        }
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
        portProbe: (Int, String?) -> Boolean = { p, h -> isPortActuallyListening(p, h, localAddressesProvider) }
    ) {
        if (isStopped || discoveryEpoch.get() != epoch) return
        safely("Failed submitting port probe task") {
            val executor = synchronized(this) {
                if (isStopped || discoveryEpoch.get() != epoch) return
                ensureProbeExecutor()
            }
            executor.execute {
                if (isStopped || discoveryEpoch.get() != epoch) return@execute
                try {
                    val acceptedHost = resolveAcceptedPairingHost(port, host, localAddressesProvider, portProbe)
                    if (acceptedHost != null) {
                        var published = false
                        synchronized(this) {
                            if (isStopped || discoveryEpoch.get() != epoch || serviceKey !in activePairingServices ||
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
    internal fun handlePairingServiceLost(serviceKey: String, epoch: Long) {
        var shouldNotifyLost = false
        val fallback = synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch) return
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
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses
    ): Boolean {
        val trimmedHost = host?.trim()?.takeIf { it.isNotBlank() }
        if (trimmedHost != null && !LocalAdbEndpointPolicy.isAllowedLocalAddress(trimmedHost, localAddressesProvider)) {
            Timber.tag(TAG).w("Rejected non-local connect mDNS announcement for $serviceKey")
            return false
        }
        val acceptedHost = trimmedHost ?: LOCALHOST
        synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch || serviceKey !in activeConnectServices) return false
            connectServicePorts.remove(serviceKey)
            connectServicePorts[serviceKey] = port to acceptedHost
            Timber.tag(TAG).i("Captured dynamic connect port${if (api34Plus) " (API 34+)" else ""}")
            lastDiscoveredConnectHost = acceptedHost
            lastDiscoveredHost = acceptedHost.takeIf { it.isNotBlank() } ?: lastDiscoveredPairingHost
        }
        onConnectPortDiscovered(port)
        return true
    }

    private fun handleConnectServiceLost(serviceKey: String, epoch: Long) {
        val fallback = synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch) return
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
        onTimeout: () -> Unit
    ) {
        safely("Failed scheduling modern callback first-update timeout for $serviceKey") {
            synchronized(this) {
                if (isStopped || discoveryEpoch.get() != epoch || serviceInfoCallbacks[serviceKey] !== callback) return
                modernCallbackTimeoutFutures.remove(serviceKey)?.cancel(false)
                val future = ensureRetryScheduler().schedule({
                    val shouldRetry = synchronized(this) {
                        if (isStopped || discoveryEpoch.get() != epoch || serviceInfoCallbacks[serviceKey] !== callback) {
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
        retryAction: () -> Unit
    ): Boolean {
        val scheduledDelay: Long
        val attempt: Int
        synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch || !isServiceActiveLocked(serviceKey, isPairing)) return false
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
                        !isStopped && discoveryEpoch.get() == epoch && isServiceActiveLocked(serviceKey, isPairing)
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
            scheduleModernCallbackRetry(serviceKey, isPairing, epoch, retryAction)
        }
    }

    @VisibleForTesting
    internal fun resetModernCallbackRetryAttemptsForTest(serviceKey: String) {
        synchronized(this) {
            modernCallbackRetryAttempts.remove(serviceKey)
        }
    }

    @VisibleForTesting
    internal fun handleTerminalChannelStartFailure(isPairing: Boolean, epoch: Long) {
        var notifyPairingFailed = false
        var notifyAllFailed = false
        synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch) return
            if (isPairing) {
                pairingStartFailed = true
            } else {
                connectStartFailed = true
            }
            if (pairingStartFailed && !pairingFailureReported) {
                pairingFailureReported = true
                notifyPairingFailed = true
            }
            if (pairingStartFailed && connectStartFailed && !allFailureReported) {
                allFailureReported = true
                notifyAllFailed = true
            }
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
            lostReportedFlags.clear()
            cancelAllModernCallbackTimersLocked()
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
        unregisterCallback: () -> Unit = {},
        retryAction: () -> Unit
    ) {
        if (accepted) {
            synchronized(this) {
                if (isStopped || discoveryEpoch.get() != epoch || serviceInfoCallbacks[serviceKey] !== callback) return
                markModernCallbackVerifiedLocked(serviceKey, callback)
            }
            return
        }
        val shouldRetry = synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch || serviceInfoCallbacks[serviceKey] !== callback) {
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
        scheduleModernCallbackRetry(serviceKey, isPairing = true, epoch = epoch, retryAction = retryAction)
    }

    private fun registerModernServiceInfoCallback(serviceInfo: NsdServiceInfo, isPairing: Boolean, epoch: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || isStopped || discoveryEpoch.get() != epoch) return
        val serviceKey = serviceKeyFor(serviceInfo)
        unregisterCallbackByKey(serviceKey)
        synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch) return
            ensureProbeExecutor()
            ensureCallbackExecutor()
        }
        val callbackExecutor = createSafeCallbackExecutor(epoch)
        val lostFlag = AtomicBoolean(false)
        val firstUpdateReceived = AtomicBoolean(false)

        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                if (isStopped || discoveryEpoch.get() != epoch || serviceInfoCallbacks[serviceKey] !== this) return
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
                            onProbeOutcome = { accepted ->
                                handleModernPairingProbeOutcome(
                                    serviceKey = serviceKey,
                                    callback = this,
                                    accepted = accepted,
                                    epoch = epoch,
                                    unregisterCallback = {
                                        safely("Failed unregistering rejected ServiceInfoCallback: $serviceKey") {
                                            nsdManager?.unregisterServiceInfoCallback(this)
                                        }
                                    },
                                    retryAction = {
                                        registerModernServiceInfoCallback(serviceInfo, isPairing = true, epoch = epoch)
                                    }
                                )
                            }
                        )
                    } else {
                        val accepted = handleDiscoveredConnectPort(port, host, api34Plus = true, epoch = epoch, serviceKey = serviceKey)
                        if (accepted) {
                            synchronized(this@AdbMdnsDiscovery) {
                                markModernCallbackVerifiedLocked(serviceKey, this)
                            }
                        }
                    }
                }
            }

            override fun onServiceLost() {
                if (isStopped || discoveryEpoch.get() != epoch) return
                if (!claimCallbackLoss(serviceKey, this)) return
                synchronized(this@AdbMdnsDiscovery) {
                    cancelModernCallbackTimersLocked(serviceKey)
                    modernCallbackRetryAttempts.remove(serviceKey)
                }
                Timber.tag(TAG).d("mDNS ${if (isPairing) "Pairing" else "Connect"} service lost (API 34+): ${serviceInfo.serviceName}")
                if (!isPairing) {
                    handleConnectServiceLost(serviceKey, epoch)
                } else {
                    handlePairingServiceLost(serviceKey, epoch)
                }
            }

            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                if (isStopped || discoveryEpoch.get() != epoch || serviceInfoCallbacks[serviceKey] !== this) return
                Timber.tag(TAG).w("registerServiceInfoCallback failed for ${serviceInfo.serviceName}: error $errorCode")
                BlackBoxRecorder.recordPairing(appContext, "MDNS_CALLBACK_REGISTRATION_FAILED", isSuccess = false, details = "channel=${if (isPairing) "pairing" else "connect"}, code=$errorCode")
                detachCallback(serviceKey, this)
                scheduleModernCallbackRetry(serviceKey, isPairing, epoch) {
                    registerModernServiceInfoCallback(serviceInfo, isPairing, epoch)
                }
            }

            override fun onServiceInfoCallbackUnregistered() {
                Timber.tag(TAG).d("registerServiceInfoCallback unregistered for ${serviceInfo.serviceName}")
                detachCallback(serviceKey, this)
            }
        }

        val registered = synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch) {
                false
            } else {
                serviceInfoCallbacks[serviceKey] = callback
                lostReportedFlags[callback] = lostFlag
                modernCallbackFirstUpdateFlags[callback] = firstUpdateReceived
                true
            }
        }
        if (!registered) return
        try {
            nsdManager?.registerServiceInfoCallback(serviceInfo, callbackExecutor, callback)
            if (synchronized(this) { isStopped || discoveryEpoch.get() != epoch }) {
                safely("Failed unregistering late ServiceInfoCallback: $serviceKey") {
                    nsdManager?.unregisterServiceInfoCallback(callback)
                }
                detachCallback(serviceKey, callback)
                return
            }
            scheduleModernCallbackFirstUpdateTimeout(serviceKey, callback, epoch) {
                Timber.tag(TAG).w("ServiceInfoCallback first-update timeout after ${MODERN_CALLBACK_FIRST_UPDATE_TIMEOUT_MS}ms for $serviceKey")
                safely("Failed unregistering timed-out ServiceInfoCallback: $serviceKey") {
                    nsdManager?.unregisterServiceInfoCallback(callback)
                }
                detachCallback(serviceKey, callback)
                scheduleModernCallbackRetry(serviceKey, isPairing, epoch) {
                    registerModernServiceInfoCallback(serviceInfo, isPairing, epoch)
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error registering ServiceInfoCallback for ${serviceInfo.serviceName}")
            detachCallback(serviceKey, callback)
            scheduleModernCallbackRetry(serviceKey, isPairing, epoch) {
                registerModernServiceInfoCallback(serviceInfo, isPairing, epoch)
            }
        }
    }

    private fun detachCallback(serviceKey: String, callback: Any) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        synchronized(this) {
            if (serviceInfoCallbacks.remove(serviceKey, callback)) {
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

    private fun scheduleStartRetry(isPairing: Boolean, epoch: Long, delayMs: Long) {
        safely("Failed scheduling mDNS start retry") {
            synchronized(this) {
                if (isStopped || discoveryEpoch.get() != epoch) return
                ensureRetryScheduler().schedule({
                    runStartRetry(isPairing = isPairing, epoch = epoch)
                }, delayMs, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun runStartRetry(isPairing: Boolean, epoch: Long) {
        if (isStopped || discoveryEpoch.get() != epoch) return
        startSingleChannelDiscovery(isPairing = isPairing, epoch = epoch)
    }

    @VisibleForTesting
    internal fun startSingleChannelDiscoveryForTest(
        isPairing: Boolean,
        epoch: Long = discoveryEpoch.get(),
        discoverAction: () -> Unit
    ): Boolean = startSingleChannelDiscoveryInternal(
        isPairing = isPairing,
        epoch = epoch,
        listener = null,
        discoverAction = discoverAction
    )

    private fun startSingleChannelDiscovery(isPairing: Boolean, epoch: Long): Boolean {
        val manager = nsdManager ?: run {
            handleTerminalChannelStartFailure(isPairing = isPairing, epoch = epoch)
            return false
        }
        val serviceType = if (isPairing) "$SERVICE_TYPE_PAIRING._tcp" else "$SERVICE_TYPE_CONNECT._tcp"
        val listener = createDiscoveryListener(isPairing = isPairing, epoch = epoch)
        synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch) return false
            if (isPairing) activePairingListener = listener else activeConnectListener = listener
        }
        return startSingleChannelDiscoveryInternal(
            isPairing = isPairing,
            epoch = epoch,
            listener = listener,
            discoverAction = { manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }
        )
    }

    private fun startSingleChannelDiscoveryInternal(
        isPairing: Boolean,
        epoch: Long,
        listener: NsdManager.DiscoveryListener? = null,
        discoverAction: () -> Unit
    ): Boolean {
        val label = if (isPairing) "pairing" else "connect"
        return try {
            discoverAction()
            true
        } catch (e: Exception) {
            val isTerminalException = e is SecurityException || e is IllegalArgumentException
            var retryDelayMs: Long? = null
            var retryAttempt = 0
            val shouldTerminate = synchronized(this) {
                if (listener != null) {
                    if (isPairing && activePairingListener === listener) activePairingListener = null
                    if (!isPairing && activeConnectListener === listener) activeConnectListener = null
                }
                if (isStopped || discoveryEpoch.get() != epoch) return@synchronized false
                if (isTerminalException) {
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
            Timber.tag(TAG).w(e, "Error starting $label discovery (terminal=$isTerminalException)")
            val scheduledDelay = retryDelayMs
            if (scheduledDelay != null) {
                Timber.tag(TAG).w(
                    "Scheduling mDNS %s discovery retry %d/%d in %dms after exception",
                    label,
                    retryAttempt,
                    MAX_START_DISCOVERY_RETRIES,
                    scheduledDelay
                )
                scheduleStartRetry(isPairing = isPairing, epoch = epoch, delayMs = scheduledDelay)
                false
            } else {
                if (shouldTerminate) {
                    handleTerminalChannelStartFailure(isPairing = isPairing, epoch = epoch)
                }
                false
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
     * Starts monitoring for both pairing and connect mDNS services.
     */
    fun startDiscovery(): Boolean {
        if (nsdManager == null) {
            Timber.tag(TAG).e("NsdManager is not available on this device")
            return false
        }
        val epoch = synchronized(this) {
            isStopped = false
            ensureProbeExecutor()
            ensureCallbackExecutor()
            resolveCoordinator.resetForStart()
            pairingStartRetryAttempt.set(0)
            connectStartRetryAttempt.set(0)
            pendingStopPairing = false
            pendingStopConnect = false
            pairingStartFailed = false
            connectStartFailed = false
            pairingFailureReported = false
            allFailureReported = false
            discoveryEpoch.incrementAndGet()
        }

        safely("Failed acquiring WifiManager.MulticastLock") {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("Hisn_AdbMdnsLock")?.apply { setReferenceCounted(false) }
            }
            multicastLock?.takeIf { !it.isHeld }?.let {
                it.acquire()
                Timber.tag(TAG).d("Acquired WifiManager.MulticastLock for mDNS discovery")
            }
        }

        startSingleChannelDiscovery(isPairing = true, epoch = epoch)
        startSingleChannelDiscovery(isPairing = false, epoch = epoch)
        return synchronized(this) { !isStopped && (!pairingStartFailed || !connectStartFailed) }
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
            cancelAllModernCallbackTimersLocked()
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
        stopDiscovery()
        startDiscovery()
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
