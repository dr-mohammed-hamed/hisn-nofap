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
    private val onConnectServiceLost: () -> Unit = {}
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

    private val discoveryEpoch = AtomicLong(0L)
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
    private val serviceInfoCallbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()
    private val lostReportedFlags = ConcurrentHashMap<NsdManager.ServiceInfoCallback, AtomicBoolean>()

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
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (isStopped || discoveryEpoch.get() != epoch || serviceInfo.serviceType?.contains(marker) != true) return
                val serviceKey = "${serviceInfo.serviceName}_${serviceInfo.serviceType}"
                if (!isPairing) synchronized(this@AdbMdnsDiscovery) {
                    if (!isStopped && discoveryEpoch.get() == epoch) activeConnectServices.add(serviceKey)
                }
                if (isPairing) Timber.tag(TAG).d("mDNS Service found: ${serviceInfo.serviceName} (${serviceInfo.serviceType})")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    registerModernServiceInfoCallback(serviceInfo, isPairing, epoch)
                } else {
                    resolveCoordinator.enqueue(ResolveRequest(serviceInfo, epoch) { port, host ->
                        if (isPairing) handleDiscoveredPairingPort(port, host, epoch)
                        else handleDiscoveredConnectPort(port, host, api34Plus = false, epoch = epoch, serviceKey = serviceKey)
                    })
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (isStopped || discoveryEpoch.get() != epoch) return
                Timber.tag(TAG).d("mDNS $label service lost: ${serviceInfo.serviceName}")
                val alreadyReported = unregisterCallbackByKey("${serviceInfo.serviceName}_${serviceInfo.serviceType}")
                if (isStopped || discoveryEpoch.get() != epoch || alreadyReported) return
                if (!isPairing) {
                    handleConnectServiceLost("${serviceInfo.serviceName}_${serviceInfo.serviceType}", epoch)
                    return
                }
                synchronized(this@AdbMdnsDiscovery) {
                    if (isStopped || discoveryEpoch.get() != epoch) return
                    if (isPairing) {
                        lastDiscoveredPairingHost = null
                        lastDiscoveredHost = lastDiscoveredConnectHost
                    } else {
                        lastDiscoveredConnectHost = null
                        lastDiscoveredHost = lastDiscoveredPairingHost
                    }
                }
                if (isPairing) onPairingServiceLost() else onConnectServiceLost()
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
                if (discoveryEpoch.get() == epoch) {
                    updateChannel(isPairing, active = false, pending = false)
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
        return Executors.newSingleThreadExecutor().also { probeExecutor = it }
    }

    @VisibleForTesting
    internal fun initProbeExecutorForTest(): ExecutorService = synchronized(this) {
        isStopped = false
        ensureProbeExecutor()
    }

    @VisibleForTesting
    internal fun createSafeCallbackExecutor(epoch: Long): Executor = Executor { command ->
        if (isStopped || discoveryEpoch.get() != epoch) return@Executor
        val executor = synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch) return@Executor
            probeExecutor?.takeIf { !it.isShutdown }
        } ?: return@Executor
        try {
            executor.execute {
                if (!isStopped && discoveryEpoch.get() == epoch) {
                    try {
                        command.run()
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "NsdManager callback failed on probeExecutor (epoch=$epoch)")
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            Timber.tag(TAG).d("Ignored late NsdManager callback after discovery stopped (epoch=$epoch)")
        }
    }

    private fun handleDiscoveredPairingPort(port: Int, host: String?, epoch: Long) {
        if (isStopped || discoveryEpoch.get() != epoch) return
        safely("Failed submitting port probe task") {
            val executor = synchronized(this) {
                if (isStopped || discoveryEpoch.get() != epoch) return
                ensureProbeExecutor()
            }
            executor.execute {
                if (isStopped || discoveryEpoch.get() != epoch) return@execute
                try {
                    if (isPortActuallyListening(port, host)) {
                        synchronized(this) {
                            if (isStopped || discoveryEpoch.get() != epoch) return@execute
                            Timber.tag(TAG).i("Captured verified active pairing port")
                            lastDiscoveredPairingHost = host
                            lastDiscoveredHost = host?.takeIf { it.isNotBlank() } ?: lastDiscoveredConnectHost
                        }
                        onPairingPortDiscovered(port)
                    } else {
                        Timber.tag(TAG).w("Discarded stale pairing port")
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).w("Pairing port probe failed: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun handleDiscoveredConnectPort(port: Int, host: String?, api34Plus: Boolean, epoch: Long, serviceKey: String) {
        synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch || serviceKey !in activeConnectServices) return
            connectServicePorts.remove(serviceKey)
            connectServicePorts[serviceKey] = port to host
            Timber.tag(TAG).i("Captured dynamic connect port${if (api34Plus) " (API 34+)" else ""}")
            lastDiscoveredConnectHost = host
            lastDiscoveredHost = host?.takeIf { it.isNotBlank() } ?: lastDiscoveredPairingHost
        }
        onConnectPortDiscovered(port)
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

    private fun unregisterCallbackByKey(serviceKey: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val cb = serviceInfoCallbacks.remove(serviceKey) ?: return false
        val alreadyReported = lostReportedFlags.remove(cb)?.compareAndSet(false, true) == false
        safely("Failed unregistering ServiceInfoCallback: $serviceKey") {
            nsdManager?.unregisterServiceInfoCallback(cb)
        }
        return alreadyReported
    }

    private fun unregisterAllCallbacks() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        serviceInfoCallbacks.keys.toList().forEach { unregisterCallbackByKey(it) }
        lostReportedFlags.clear()
    }

    private fun registerModernServiceInfoCallback(serviceInfo: NsdServiceInfo, isPairing: Boolean, epoch: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || isStopped || discoveryEpoch.get() != epoch) return
        val serviceKey = "${serviceInfo.serviceName}_${serviceInfo.serviceType}"
        unregisterCallbackByKey(serviceKey)
        synchronized(this) {
            if (isStopped || discoveryEpoch.get() != epoch) return
            ensureProbeExecutor()
        }
        val callbackExecutor = createSafeCallbackExecutor(epoch)
        val lostFlag = AtomicBoolean(false)

        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                if (isStopped || discoveryEpoch.get() != epoch) return
                val port = updatedInfo.port
                val host = updatedInfo.hostAddresses.firstOrNull()?.hostAddress ?: updatedInfo.host?.hostAddress
                if (port in 1..65535) {
                    if (isPairing) handleDiscoveredPairingPort(port, host, epoch)
                    else handleDiscoveredConnectPort(port, host, api34Plus = true, epoch = epoch, serviceKey = serviceKey)
                }
            }

            override fun onServiceLost() {
                if (isStopped || discoveryEpoch.get() != epoch || !lostFlag.compareAndSet(false, true)) return
                Timber.tag(TAG).d("mDNS ${if (isPairing) "Pairing" else "Connect"} service lost (API 34+): ${serviceInfo.serviceName}")
                if (!isPairing) {
                    handleConnectServiceLost(serviceKey, epoch)
                    return
                }
                synchronized(this@AdbMdnsDiscovery) {
                    if (isStopped || discoveryEpoch.get() != epoch) return
                    if (isPairing) {
                        lastDiscoveredPairingHost = null
                        lastDiscoveredHost = lastDiscoveredConnectHost
                    } else {
                        lastDiscoveredConnectHost = null
                        lastDiscoveredHost = lastDiscoveredPairingHost
                    }
                }
                if (isPairing) onPairingServiceLost() else onConnectServiceLost()
            }

            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                Timber.tag(TAG).w("registerServiceInfoCallback failed for ${serviceInfo.serviceName}: error $errorCode")
                BlackBoxRecorder.recordPairing(appContext, "MDNS_CALLBACK_REGISTRATION_FAILED", isSuccess = false, details = "channel=${if (isPairing) "pairing" else "connect"}, code=$errorCode")
                detachCallback(serviceKey, this)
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
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error registering ServiceInfoCallback for ${serviceInfo.serviceName}")
            detachCallback(serviceKey, callback)
        }
    }

    private fun detachCallback(serviceKey: String, callback: NsdManager.ServiceInfoCallback) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        serviceInfoCallbacks.remove(serviceKey, callback)
        lostReportedFlags.remove(callback)
    }

    /**
     * Starts monitoring for both pairing and connect mDNS services.
     */
    fun startDiscovery() {
        val manager = nsdManager ?: run {
            Timber.tag(TAG).e("NsdManager is not available on this device")
            return
        }
        val epoch = synchronized(this) {
            isStopped = false
            ensureProbeExecutor()
            resolveCoordinator.resetForStart()
            pendingStopPairing = false
            pendingStopConnect = false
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

        safely("Error starting pairing discovery") {
            val listener = createDiscoveryListener(isPairing = true, epoch = epoch)
            activePairingListener = listener
            manager.discoverServices("$SERVICE_TYPE_PAIRING._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
        }
        safely("Error starting connect discovery") {
            val listener = createDiscoveryListener(isPairing = false, epoch = epoch)
            activeConnectListener = listener
            manager.discoverServices("$SERVICE_TYPE_CONNECT._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
        }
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
            activeConnectServices.clear()
            connectServicePorts.clear()
            lastDiscoveredPairingHost = null
            lastDiscoveredConnectHost = null
            lastDiscoveredHost = null
            executorToShutdown = probeExecutor
            probeExecutor = null
        }

        if (nsdManager != null) {
            pairingListenerToStop?.let { stopChannel(wasPairingActive, it, isPairing = true, "pairing") }
            connectListenerToStop?.let { stopChannel(wasConnectActive, it, isPairing = false, "connect") }
            unregisterAllCallbacks()
        }

        safely("Failed shutting down probeExecutor") {
            executorToShutdown?.shutdownNow()
        }

        safely("Failed releasing WifiManager.MulticastLock") {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
                Timber.tag(TAG).d("Released WifiManager.MulticastLock")
            }
        }
    }

    /**
     * Restarts mDNS discovery cleanly to recover from stalled Android 11 NsdManager announcements.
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
        private const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing"
        private const val SERVICE_TYPE_CONNECT = "_adb-tls-connect"
        internal const val RESOLVE_TIMEOUT_MS = 3_500L
        internal const val RESOLVE_BUSY_RETRY_DELAY_MS = 300L
        private const val SOCKET_PROBE_TIMEOUT_MS = 250

        @Volatile
        var lastDiscoveredHost: String? = null

        @Volatile
        var lastDiscoveredPairingHost: String? = null

        @Volatile
        var lastDiscoveredConnectHost: String? = null

        /**
         * Verifies whether [port] is actively accepting TCP connections on loopback or [host].
         */
        fun isPortActuallyListening(port: Int, host: String? = null): Boolean {
            if (port <= 0 || port > 65535) return false
            val candidateHosts = listOfNotNull(
                "127.0.0.1",
                host?.trim()?.takeIf { it.isNotBlank() && it != "127.0.0.1" }
            )
            for (candidateHost in candidateHosts) {
                val reachable = try {
                    java.net.Socket().use { socket ->
                        socket.connect(java.net.InetSocketAddress(candidateHost, port), SOCKET_PROBE_TIMEOUT_MS)
                    }
                    true
                } catch (_: IOException) {
                    false
                } catch (e: Exception) {
                    Timber.tag(TAG).w("Port probe failed: ${e.javaClass.simpleName}")
                    false
                }
                if (reachable) return true
            }
            return false
        }
    }
}
