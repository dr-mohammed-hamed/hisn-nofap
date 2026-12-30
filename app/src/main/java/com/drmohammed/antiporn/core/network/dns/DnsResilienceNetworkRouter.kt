package com.drmohammed.antiporn.core.network.dns

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * Handles physical network transition routing, multi-network default guards,
 * 10-second unvalidated debounce jobs, external Private DNS drift fast-tracking,
 * and same-network/captive-portal primary DoT recovery tracking for [DnsResilienceManager].
 */
internal class DnsResilienceNetworkRouter(
    private val scope: CoroutineScope,
    private val cooldownMs: Long,
    private val driftFastTrackDelayMs: Long
) {

    companion object {
        private const val TAG = "AntiPorn_DnsNetRouter"
        private const val UNVALIDATED_DEBOUNCE_MS = 10_000L

        const val MAX_SAME_NET_RECOVERY_ATTEMPTS = 2
        const val CAPTIVE_PORTAL_RECOVERY_DELAY_MS = 3_000L
        const val EXHAUSTED_CONSENT_BACKOFF_MS = 5L * 60_000L
        val SAME_NET_RECOVERY_DELAYS_MS = longArrayOf(15L * 60_000L, 60L * 60_000L)
        val OFFLINE_REPROBE_DELAYS_MS = longArrayOf(20_000L, 60_000L)
        internal val cellularBudget = CellularRecoveryPolicy()
        private val blockedNetworks: MutableSet<String> = ConcurrentHashMap.newKeySet()

        fun isBlocked(netId: String): Boolean = netId in blockedNetworks

        internal fun updateBlocked(netId: String, blocked: Boolean): Boolean =
            if (blocked) blockedNetworks.add(netId) else blockedNetworks.remove(netId)

        internal fun retryDelay(transport: String, attempts: Int): Long? =
            OFFLINE_REPROBE_DELAYS_MS.getOrNull(attempts)
                ?: if ((transport == "WIFI" || transport == "CELLULAR") &&
                    attempts == OFFLINE_REPROBE_DELAYS_MS.size) 120_000L else null

        val recoveryAttemptCountByNet = ConcurrentHashMap<String, Int>()
        internal val offlineReprobeAttemptsByNet = ConcurrentHashMap<String, Int>()
        val primaryBlockedOnNetIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val sameNetRecoveredNetIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val exhaustedDotNetLastMs = ConcurrentHashMap<String, Long>()
        val consentPromptedNetIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

        @Volatile
        var activeRecoveryJob: Job? = null

        @Volatile
        var activeCaptivePortalRecoveryJob: Job? = null

        @VisibleForTesting
        internal var recoveryDelayOverride: (suspend (Long) -> Unit)? = null

        fun markPrimaryBlockedOnNetwork(netId: String) {
            primaryBlockedOnNetIds.add(netId)
        }

        fun isPrimaryBlockedOnNetwork(netId: String): Boolean = primaryBlockedOnNetIds.contains(netId)

        fun markSameNetRecovered(netId: String) {
            sameNetRecoveredNetIds.add(netId)
        }

        fun consumeSameNetRecoveredAndBlockIfRepeated(netId: String): Boolean {
            if (sameNetRecoveredNetIds.remove(netId)) {
                primaryBlockedOnNetIds.add(netId)
                return true
            }
            return false
        }

        fun markExhaustedDot(netId: String, nowMs: Long) {
            exhaustedDotNetLastMs[netId] = nowMs
        }

        fun isExhaustedDot(netId: String, nowMs: Long): Boolean {
            val ts = exhaustedDotNetLastMs[netId] ?: return false
            return (nowMs - ts) in 0L until EXHAUSTED_CONSENT_BACKOFF_MS
        }

        fun markConsentPromptedIfNew(netId: String): Boolean = consentPromptedNetIds.add(netId)

        fun hasPendingConsentPrompts(): Boolean = consentPromptedNetIds.isNotEmpty()

        fun clearConsentAndExhaustedForNetwork(netId: String) {
            exhaustedDotNetLastMs.remove(netId)
            consentPromptedNetIds.remove(netId)
        }

        fun clearAllStateForNetwork(netId: String) {
            blockedNetworks.remove(netId)
            WifiRecoveryNotice.clear(netId)
            recoveryAttemptCountByNet.remove(netId)
            offlineReprobeAttemptsByNet.remove(netId)
            primaryBlockedOnNetIds.remove(netId)
            sameNetRecoveredNetIds.remove(netId)
            exhaustedDotNetLastMs.remove(netId)
            consentPromptedNetIds.remove(netId)
        }

        fun reset() {
            cellularBudget.reset()
            blockedNetworks.clear()
            WifiRecoveryNotice.clear()
            recoveryAttemptCountByNet.clear()
            offlineReprobeAttemptsByNet.clear()
            primaryBlockedOnNetIds.clear()
            sameNetRecoveredNetIds.clear()
            exhaustedDotNetLastMs.clear()
            consentPromptedNetIds.clear()
            activeRecoveryJob?.cancel()
            activeRecoveryJob = null
            activeCaptivePortalRecoveryJob?.cancel()
            activeCaptivePortalRecoveryJob = null
            recoveryDelayOverride = null
        }

        fun cancelRecoveryJobs() {
            activeRecoveryJob?.cancel()
            activeRecoveryJob = null
            activeCaptivePortalRecoveryJob?.cancel()
            activeCaptivePortalRecoveryJob = null
        }

        fun onNetworkLost(netId: String) {
            clearAllStateForNetwork(netId)
            cancelRecoveryJobs()
        }
    }

    private val pendingJobsLock = Any()
    private val pendingEvaluationJobs = ConcurrentHashMap<String, Job>()
    private val pendingDueTimes = mutableMapOf<String, Long>()

    @Volatile
    private var lastImmediateDriftEscalatedNetId: String? = null

    fun cancelAll() {
        synchronized(pendingJobsLock) {
            pendingEvaluationJobs.values.forEach { it.cancel() }
            pendingEvaluationJobs.clear()
            pendingDueTimes.clear()
        }
        lastImmediateDriftEscalatedNetId = null
        reset()
    }

    fun cancelForNetwork(netId: String) {
        synchronized(pendingJobsLock) {
            pendingDueTimes.remove(netId)
            pendingEvaluationJobs.remove(netId)?.cancel()
        }
    }

    fun isTargetNetworkPrimaryOrSolePhysical(context: Context, targetNetwork: Network): Boolean {
        val cm = DnsResilienceManager.getConnectivityManager(context)
        val targetId = DnsResilienceManager.resolveNetworkId(targetNetwork)
        val activeNet = try {
            DnsResilienceManager.activeNetworkProvider?.invoke(context) ?: cm?.activeNetwork
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading activeNetwork in isTargetNetworkPrimaryOrSolePhysical")
            null
        }
        if (activeNet != null) {
            val activeTransport = DnsResilienceManager.resolvePhysicalTransportLabel(context, cm, activeNet)
            if (activeTransport != null && activeTransport != "VPN") {
                if (DnsResilienceManager.resolveNetworkId(activeNet) == targetId) return true
                if (DnsResilienceManager.isNetworkValidated(cm, activeNet)) return false
            }
        }
        val physicalNets = DnsResilienceManager.getAllPhysicalNetworks(context, cm)
        return physicalNets.none { other ->
            DnsResilienceManager.resolveNetworkId(other) != targetId &&
                DnsResilienceManager.isNetworkValidated(cm, other)
        }
    }

    fun onDpmHostNotServing(
        context: Context,
        failedHost: String,
        lastProbeElapsedMs: Long,
        lastProbedNetworkId: String?
    ) {
        val cm = DnsResilienceManager.getConnectivityManager(context)
        val activeNet = try {
            DnsResilienceManager.activeNetworkProvider?.invoke(context) ?: cm?.activeNetwork
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading activeNetwork in isTargetNetworkPrimaryOrSolePhysical")
            null
        }
        val targetNet = if (activeNet != null &&
            DnsResilienceManager.resolvePhysicalTransportLabel(context, cm, activeNet) in DnsResilienceManager.SUPPORTED_TRANSPORTS
        ) {
            activeNet
        } else {
            DnsResilienceManager.getAllPhysicalNetworks(context, cm).firstOrNull { net ->
                DnsResilienceManager.resolvePhysicalTransportLabel(context, cm, net) in DnsResilienceManager.SUPPORTED_TRANSPORTS
            }
        } ?: return

        val netId = DnsResilienceManager.resolveNetworkId(targetNet)
        val now = DnsResilienceManager.getElapsedRealtime()
        if ((now - lastProbeElapsedMs) < cooldownMs && lastProbedNetworkId == netId) {
            Timber.tag(TAG).d("onDpmHostNotServing debounced for $failedHost on $netId")
            return
        }
        val transport = DnsResilienceManager.resolvePhysicalTransportLabel(context, cm, targetNet) ?: return
        if (transport in DnsResilienceManager.SUPPORTED_TRANSPORTS &&
            isTargetNetworkPrimaryOrSolePhysical(context, targetNet)
        ) {
            DnsResilienceManager.evaluateNetworkUnvalidatedOrDotError(
                context,
                targetNet,
                transport,
                "dpm_host_not_serving:$failedHost"
            )
        }
    }

    fun onExternalDnsResetWhileUnvalidated(
        context: Context,
        network: Network,
        transport: String,
        driftCount60s: Int,
        resetCooldownForNewNet: () -> Unit
    ): Boolean {
        if (transport !in DnsResilienceManager.SUPPORTED_TRANSPORTS) return false
        val snap = DnsResilienceManager.getRuntimeSnapshot()
        if (snap.mode != DnsResilienceManager.DnsResilienceMode.PRIMARY_STRICT_DOT || snap.isRestoringPrimary) {
            return false
        }
        val cm = DnsResilienceManager.getConnectivityManager(context)
        if (DnsResilienceEvaluationRunner.isNetworkValidatedUnderStrictPrivateDns(context, cm, network) ||
            !isTargetNetworkPrimaryOrSolePhysical(context, network)
        ) {
            return false
        }

        val key = DnsResilienceManager.resolveNetworkId(network)
        return if (driftCount60s <= 1) {
            schedulePendingEvaluation(key, driftFastTrackDelayMs) {
                val freshCm = DnsResilienceManager.getConnectivityManager(context)
                val freshTransport = DnsResilienceManager.resolvePhysicalTransportLabel(context, freshCm, network)
                    ?: if (DnsResilienceManager.physicalTransportProvider == null && freshCm != null) return@schedulePendingEvaluation else transport
                if (freshTransport in DnsResilienceManager.SUPPORTED_TRANSPORTS &&
                    !DnsResilienceEvaluationRunner.isNetworkValidatedUnderStrictPrivateDns(context, freshCm, network) &&
                    isTargetNetworkPrimaryOrSolePhysical(context, network)
                ) {
                    DnsResilienceManager.evaluateNetworkUnvalidatedOrDotError(
                        context,
                        network,
                        freshTransport,
                        "external_dns_drift_fasttrack_1500ms"
                    )
                }
            }
            false
        } else {
            cancelForNetwork(key)
            if (lastImmediateDriftEscalatedNetId != key) {
                resetCooldownForNewNet()
                lastImmediateDriftEscalatedNetId = key
            }
            DnsResilienceManager.evaluateNetworkUnvalidatedOrDotError(
                context,
                network,
                transport,
                "external_dns_drift_unvalidated:count=$driftCount60s"
            )
            true
        }
    }

    fun onNetworkChanged(
        context: Context,
        transitionType: String,
        network: Network?,
        transport: String?,
        onCaptivePortalValidated: (Network, String) -> Unit,
        restorePrimary: (String) -> Unit
    ) {
        val netId = network?.let(DnsResilienceManager::resolveNetworkId)
        if (netId != null) {
            when (transitionType) {
                "net_blocked" -> {
                    updateBlocked(netId, true)
                    com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor.onOsBlockedChanged(
                        blocked = true,
                        transport = transport,
                        context = context
                    )
                    return
                }
                "net_private_dns_changed" -> if ((transport != "WIFI" && transport != "CELLULAR") ||
                    !offlineReprobeAttemptsByNet.containsKey(netId)) return
                "wifi_manual_retry" -> if (transport != "WIFI") return
                "cellular_manual_retry" -> if (transport != "CELLULAR") return
            }
        }
        val snap = DnsResilienceManager.getRuntimeSnapshot()
        Timber.tag(TAG).d(
            "onNetworkChanged: transition=$transitionType, net=$netId, transport=$transport, mode=${snap.mode}, prot=${snap.protectedNetworkId}"
        )

        if (transitionType.startsWith("net_validated") || transitionType.startsWith("net_available")) {
            WifiRecoveryNotice.incident.value?.let { notice ->
                val noticeId = DnsResilienceManager.resolveNetworkId(notice.network)
                if (noticeId != netId && !isTargetNetworkPrimaryOrSolePhysical(context, notice.network)) {
                    WifiRecoveryNotice.clear(noticeId)
                }
            }
        }
        val isLostOrValidated = transitionType.startsWith("net_lost") || transitionType.startsWith("net_validated")
        if (netId != null && isLostOrValidated) {
            cancelForNetwork(netId)
            WifiRecoveryNotice.clear(netId)
            offlineReprobeAttemptsByNet.remove(netId)
            if (transitionType.startsWith("net_lost")) blockedNetworks.remove(netId)
        }
        val retryRequested = transitionType == "wifi_manual_retry" || transitionType == "cellular_manual_retry" ||
            transitionType == "net_unblocked" ||
            transitionType == "net_private_dns_changed"
        if (retryRequested && (snap.isRestoringPrimary || snap.mode != DnsResilienceManager.DnsResilienceMode.PRIMARY_STRICT_DOT)) return
        val isProtectedNetValidated = snap.mode != DnsResilienceManager.DnsResilienceMode.PRIMARY_STRICT_DOT &&
            netId == snap.protectedNetworkId &&
            transitionType.startsWith("net_validated")
        if (netId != null && isLostOrValidated && !isProtectedNetValidated) {
            clearConsentAndExhaustedForNetwork(netId)
            offlineReprobeAttemptsByNet.remove(netId)
            primaryBlockedOnNetIds.remove(netId)
            sameNetRecoveredNetIds.remove(netId)
            DnsFallbackConsentNotifier.cancelNotificationIfIdle(context)
        }

        if (snap.mode != DnsResilienceManager.DnsResilienceMode.PRIMARY_STRICT_DOT) {
            val protectedNet = snap.protectedNetworkId
            val protTransport = snap.protectedTransport

            if (netId != null && netId == protectedNet && transitionType.startsWith("net_validated")) {
                if (snap.triggerClass == DnsResilienceManager.FailoverTriggerClass.CAPTIVE_PORTAL && network != null) {
                    onCaptivePortalValidated(network, netId)
                }
                return
            }
            if (netId != null && netId == protectedNet && transitionType.startsWith("net_lost")) {
                onNetworkLost(netId)
                DnsFallbackConsentNotifier.cancelNotificationIfIdle(context)
                restorePrimary("protected_net_lost:${protTransport ?: transport}:$netId")
                return
            }
            if (network != null &&
                netId != protectedNet &&
                (transport == "WIFI" || transport == "ETHERNET") &&
                !transitionType.startsWith("net_lost") &&
                (protTransport == "CELLULAR" || protTransport == "WIFI")
            ) {
                val cm = DnsResilienceManager.getConnectivityManager(context)
                val isValidatedEvent = transitionType.startsWith("net_validated")
                val isActiveDefault = try {
                    val activeNet = DnsResilienceManager.activeNetworkProvider?.invoke(context) ?: cm?.activeNetwork
                    activeNet != null && DnsResilienceManager.resolveNetworkId(activeNet) == netId &&
                        DnsResilienceManager.resolvePhysicalTransportLabel(context, cm, activeNet) == transport
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed checking active default transport in onNetworkChanged")
                    false
                }
                if (isValidatedEvent || (protTransport == "CELLULAR" && isActiveDefault)) {
                    Timber.tag(TAG).i("Preferred physical network $transport ($netId) active/validated; restoring PRIMARY_STRICT_DOT")
                    if (protectedNet != null) onNetworkLost(protectedNet)
                    DnsFallbackConsentNotifier.cancelNotificationIfIdle(context)
                    restorePrimary("preferred_transport_active:$transport:$netId")
                    return
                }
            }
            if (protTransport == "WIFI" && transport == "CELLULAR") {
                if (netId != null && transitionType.startsWith("net_lost")) {
                    cancelForNetwork(netId)
                    clearAllStateForNetwork(netId)
                    DnsFallbackConsentNotifier.cancelNotificationIfIdle(context)
                }
                return
            }
        }

        if (transport == null || transport !in DnsResilienceManager.SUPPORTED_TRANSPORTS || network == null) return
        val key = netId ?: network.toString()

        if (isLostOrValidated) {
            cancelForNetwork(key)
            if (transitionType.startsWith("net_lost")) {
                clearAllStateForNetwork(key)
                if (lastImmediateDriftEscalatedNetId == key) {
                    lastImmediateDriftEscalatedNetId = null
                }
            }
            DnsFallbackConsentNotifier.cancelNotificationIfIdle(context)
            return
        }
        if (transitionType.startsWith("net_captive_portal")) {
            cancelForNetwork(key)
            if (isTargetNetworkPrimaryOrSolePhysical(context, network)) {
                DnsResilienceManager.evaluateNetworkUnvalidatedOrDotError(
                    context,
                    network,
                    transport,
                    "${transport.lowercase()}_captive_portal_immediate"
                )
            }
            return
        }
        if (retryRequested || transitionType.startsWith("net_unvalidated") || transitionType.startsWith("net_available")) {
            if (!retryRequested && !isTargetNetworkPrimaryOrSolePhysical(context, network)) return
            val debounce = if (retryRequested) 0L else UNVALIDATED_DEBOUNCE_MS
            val wait = maxOf(debounce, DnsResilienceManager.remainingCooldownMs(key))
            val manual = transitionType.endsWith("_manual_retry")
            schedulePendingEvaluation(key, wait, keepEarlier = !manual) {
                val cm = DnsResilienceManager.getConnectivityManager(context)
                val currentTransport = DnsResilienceManager.resolvePhysicalTransportLabel(context, cm, network)
                    ?: if (DnsResilienceManager.physicalTransportProvider == null && cm != null) return@schedulePendingEvaluation else transport
                if (DnsResilienceEvaluationRunner.isNetworkValidatedUnderStrictPrivateDns(context, cm, network)) {
                    WifiRecoveryNotice.clear(key)
                    return@schedulePendingEvaluation
                }
                if (manual && currentTransport != transport) {
                    WifiRecoveryNotice.clear(key)
                    return@schedulePendingEvaluation
                }
                if (currentTransport in DnsResilienceManager.SUPPORTED_TRANSPORTS &&
                    isTargetNetworkPrimaryOrSolePhysical(context, network)
                ) {
                    DnsResilienceManager.evaluateNetworkUnvalidatedOrDotError(
                        context,
                        network,
                        currentTransport,
                        if (retryRequested) transitionType else "${currentTransport.lowercase()}_unvalidated_timeout_10s"
                    )
                }
            }
        }
    }

    fun scheduleOfflineReprobe(context: Context, network: Network, netId: String, transport: String) {
        val current = offlineReprobeAttemptsByNet[netId] ?: 0
        val delayMs = retryDelay(transport, current)
        if (delayMs == null) {
            Timber.tag(TAG).d("Offline reprobe budget exhausted for $netId ($transport); stopping")
            return
        }
        val attempt = current + 1
        offlineReprobeAttemptsByNet[netId] = attempt
        if (DnsResilienceManager.delayOverride != null) {
            Timber.tag(TAG).d("Skipping async offline reprobe launch under test delayOverride for $netId (attempt=$attempt)")
            return
        }
        Timber.tag(TAG).i("Scheduling offline reprobe #$attempt in ${delayMs}ms for $netId ($transport)")
        schedulePendingEvaluation(netId, delayMs, keepEarlier = true) {
            val snap = DnsResilienceManager.getRuntimeSnapshot()
            if (snap.mode != DnsResilienceManager.DnsResilienceMode.PRIMARY_STRICT_DOT || snap.isRestoringPrimary) {
                return@schedulePendingEvaluation
            }
            val cm = DnsResilienceManager.getConnectivityManager(context)
            val currentTransport = DnsResilienceManager.resolvePhysicalTransportLabel(context, cm, network)
                ?: if (DnsResilienceManager.physicalTransportProvider == null && cm != null) return@schedulePendingEvaluation else transport
            if (currentTransport in DnsResilienceManager.SUPPORTED_TRANSPORTS &&
                !DnsResilienceEvaluationRunner.isNetworkValidatedUnderStrictPrivateDns(context, cm, network) &&
                isTargetNetworkPrimaryOrSolePhysical(context, network)
            ) {
                DnsResilienceManager.evaluateNetworkUnvalidatedOrDotError(
                    context,
                    network,
                    currentTransport,
                    "${currentTransport.lowercase()}_offline_reprobe_$attempt"
                )
            }
        }
    }

    private fun schedulePendingEvaluation(key: String, delayMs: Long, keepEarlier: Boolean = false, block: suspend () -> Unit) {
        synchronized(pendingJobsLock) {
            val due = getElapsedRealtime() + delayMs
            if (keepEarlier && (pendingDueTimes[key] ?: Long.MAX_VALUE) <= due) return
            pendingEvaluationJobs.remove(key)?.cancel()
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val override = DnsResilienceManager.delayOverride
                    if (override != null) override.invoke(delayMs) else delay(delayMs)
                    synchronized(pendingJobsLock) {
                        if (pendingEvaluationJobs[key] !== coroutineContext[Job]) return@launch
                        pendingDueTimes.remove(key)
                    }
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Error in scheduled pending DNS resilience evaluation for $key")
                }
            }
            pendingEvaluationJobs[key] = job
            pendingDueTimes[key] = due
            job.invokeOnCompletion {
                synchronized(pendingJobsLock) {
                    if (pendingEvaluationJobs.remove(key, job)) pendingDueTimes.remove(key)
                }
            }
            job.start()
        }
    }

    fun getElapsedRealtime(): Long = try {
        android.os.SystemClock.elapsedRealtime()
    } catch (_: RuntimeException) {
        System.nanoTime() / 1_000_000L
    }

    fun getConnectivityManager(context: Context): ConnectivityManager? = try {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    } catch (_: RuntimeException) {
        null
    }

    fun resolvePhysicalTransportLabel(context: Context, cm: ConnectivityManager?, network: Network): String? {
        DnsResilienceManager.physicalTransportProvider?.invoke(context, network)?.let { return it }
        val caps = try {
            cm?.getNetworkCapabilities(network)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading NetworkCapabilities for transport label")
            null
        } ?: return null
        return com.drmohammed.antiporn.core.network.PhysicalNetworkResolver.resolveTransportLabel(caps)
    }

    fun getAllPhysicalNetworks(context: Context, cm: ConnectivityManager?): List<Network> {
        DnsResilienceManager.allPhysicalNetworksProvider?.invoke(context)?.let { return it }
        if (cm == null) return emptyList()
        return com.drmohammed.antiporn.core.network.PhysicalNetworkResolver.getAllPhysicalInternetNetworks(cm)
    }

    fun isNetworkValidated(cm: ConnectivityManager?, network: Network): Boolean {
        DnsResilienceManager.isNetworkValidatedChecker?.let { return it(network) }
        DnsResilienceManager.isWifiValidatedChecker?.let { return it(network) }
        return try {
            cm?.getNetworkCapabilities(network)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed checking NET_CAPABILITY_VALIDATED")
            false
        }
    }

    fun isNetworkCaptivePortal(cm: ConnectivityManager?, network: Network): Boolean {
        DnsResilienceManager.isNetworkCaptivePortalChecker?.let { return it(network) }
        DnsResilienceManager.isWifiCaptivePortalChecker?.let { return it(network) }
        return try {
            cm?.getNetworkCapabilities(network)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed checking NET_CAPABILITY_CAPTIVE_PORTAL")
            false
        }
    }
}
