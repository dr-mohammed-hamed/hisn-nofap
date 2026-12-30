package com.drmohammed.antiporn.core.network.dns

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.curfew.PrivateDnsSettingsBridge
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.core.network.DataSaverGuard
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import timber.log.Timber

/**
 * Executes the 3-tier transport-agnostic DNS resilience evaluation pipeline for [DnsResilienceManager].
 * Guards every state mutation against concurrent teardown, network loss, and epoch changes.
 */
internal object DnsResilienceEvaluationRunner {

    private const val TAG = "AntiPorn_DnsResEval"

    @VisibleForTesting
    @Volatile
    internal var tls443DetailedProbeOverride: ((Network) -> DnsResilienceProbeClient.Tls443ProbeResult)? = null

    @VisibleForTesting
    @Volatile
    internal var privateDnsModeProviderForTest: ((Context) -> String?)? = null
    private const val PROBE_COOLDOWN_MS = 15_000L
    private const val STAGE_A_PROBE_BUDGET_MS = 8_000L
    private const val LEVEL2_VALIDATION_GRACE_MS = 6_000L
    private const val LEVEL2_VALIDATION_POLL_MS = 500L
    private const val OS_QUIRK_RECHECK_GRACE_MS = 8_000L
    private const val OS_QUIRK_RECHECK_POLL_MS = 500L

    private enum class GraceWaitOutcome {
        ABORTED,
        VALIDATED,
        TIMED_OUT
    }

    private data class StageAResult(
        val handled: Boolean,
        val attemptedLevel2Override: Boolean
    )

    internal interface HostCallbacks {
        fun allowsStandaloneDns(context: Context): Boolean =
            DataSaverGuard.evaluateAutoFallbackPermission(context) ==
                DataSaverGuard.AutoFallbackDecision.ALLOW_STANDALONE_PRIVATE_DNS
        fun currentEpoch(): Long
        fun getSnapshot(): DnsResilienceManager.ResilienceRuntimeSnapshot
        fun isInCooldown(netId: String, nowMs: Long): Boolean
        fun shouldSkipDueToExhaustedConsent(context: Context, netId: String, nowMs: Long): Boolean
        fun markProbeAttempt(netId: String, nowMs: Long)
        fun activateLevel2(
            context: Context,
            overrideHost: String,
            netId: String,
            transport: String
        )
        fun clearLevel2StateWithoutDpm(context: Context)
        fun activateLevel3(
            context: Context,
            netId: String,
            transport: String,
            triggerClass: DnsResilienceManager.FailoverTriggerClass
        )
        fun scheduleSameNetworkPrimaryRecovery(
            context: Context,
            network: Network,
            netId: String,
            targetPolicyHost: String,
            triggerReason: String
        )
        fun rollbackToPrimarySync(context: Context, netId: String, transport: String, reason: String)
        fun markExhaustedDotAndNotify(
            context: Context,
            netId: String,
            transport: String,
            triggerClass: DnsResilienceManager.FailoverTriggerClass,
            restorePrimaryDpm: Boolean
        )
        fun applyDnsShieldSafely(context: Context): Boolean
        fun scheduleOfflineReprobe(context: Context, network: Network, netId: String, transport: String)
    }

    suspend fun evaluate(
        context: Context,
        network: Network,
        transport: String,
        triggerReason: String,
        host: HostCallbacks
    ) {
        val entryEpoch = host.currentEpoch()
        DnsResilienceManager.ensureHydrated(context)
        val cm = DnsResilienceManager.getConnectivityManager(context)

        val liveTransport = DnsResilienceManager.resolvePhysicalTransportLabel(context, cm, network)
        if (liveTransport == null && DnsResilienceManager.physicalTransportProvider == null && cm != null) {
            Timber.tag(TAG).d("Target network already disconnected before evaluation; aborting")
            return
        }
        val resolvedTransport = liveTransport?.takeIf { it in DnsResilienceManager.SUPPORTED_TRANSPORTS }
            ?: transport
        if (resolvedTransport !in DnsResilienceManager.SUPPORTED_TRANSPORTS) {
            Timber.tag(TAG).d("Unsupported transport $resolvedTransport for resilience evaluation; skipping")
            return
        }

        val netId = DnsResilienceManager.resolveNetworkId(network)
        val initialSnap = host.getSnapshot()
        if (initialSnap.protectedNetworkId == netId &&
            initialSnap.mode == DnsResilienceManager.DnsResilienceMode.FALLBACK_LOCAL_VPN_DOH
        ) {
            Timber.tag(TAG).d("Network $netId ($resolvedTransport) is already protected in Level 3 Fallback; skipping")
            return
        }

        val isDpmHostNotServingTrigger = triggerReason.startsWith("dpm_host_not_serving:")
        val now = DnsResilienceManager.getElapsedRealtime()
        if (host.shouldSkipDueToExhaustedConsent(context, netId, now)) {
            Timber.tag(TAG).d("Exhausted DoT awaiting consent for $netId ($resolvedTransport); skipping re-probe")
            return
        }
        if (!isDpmHostNotServingTrigger && host.isInCooldown(netId, now)) {
            Timber.tag(TAG).d("Resilience evaluation in cooldown for $netId ($resolvedTransport)")
            return
        }

        if (protectionBusy(context)) {
            Timber.tag(TAG).d("Curfew or non-idle VPN is active; DnsResilienceManager will not intervene.")
            return
        }

        if (!isDpmHostNotServingTrigger && isNetworkValidatedUnderStrictPrivateDns(context, cm, network)) {
            Timber.tag(TAG).d("Network $netId ($resolvedTransport) is already validated; skipping resilience intervention.")
            return
        }
        if (!DnsResilienceManager.isTargetNetworkPrimaryOrSolePhysical(context, network)) {
            Timber.tag(TAG).d("Ignoring unvalidated background network net=$netId ($resolvedTransport)")
            return
        }

        val isCaptive = DnsResilienceManager.isNetworkCaptivePortal(cm, network)
        val cellularRound = if (resolvedTransport == "CELLULAR" && !isCaptive) {
            // An explicit consent decision must still be evaluated after automatic retries run out.
            val manual = triggerReason == "cellular_manual_retry"
            val approved = triggerReason == "manual_fallback_consent_approved"
            DnsResilienceNetworkRouter.cellularBudget.claim(netId, now, manual, approved) ?: run {
                if (!manual && !approved) {
                    WifiRecoveryNotice.show(network, WifiRecoveryNotice.Issue.UNCERTAIN, resolvedTransport)
                    recordNetworkSafe(context, "DNS_CELLULAR_BUDGET_EXHAUSTED", false, "net=$netId")
                }
                return
            }
        } else null
        if (DnsResilienceNetworkRouter.consumeSameNetRecoveredAndBlockIfRepeated(netId)) {
            Timber.tag(TAG).w("Primary DoT failed again after same-network recovery on $netId; locking primaryBlockedOnNetIds")
        }

        host.markProbeAttempt(netId, now)
        Timber.tag(TAG).w("Evaluating $resolvedTransport resilience for net=$netId (trigger=$triggerReason, activeMode=${initialSnap.mode})")

        val families = DnsResilienceProbeClient.detectLinkFamilies(cm, network)
        val tls443ProbeResult = if (isCaptive) {
            DnsResilienceProbeClient.Tls443ProbeResult(reachable = true, matchedEndpoint = "captive_portal")
        } else {
            tls443DetailedProbeOverride?.invoke(network)
                ?: DnsResilienceProbeClient.verifyPhysicalInternetAndDohReachableDetailed(
                    network = network,
                    families = families,
                    internetProbeOverride = DnsResilienceManager.internetProbeOverride
                )
        }
        val hasInternet = tls443ProbeResult.reachable

        val targetPolicyHost = resolvePolicyHost(context)
        if (isAbortedByStateOrDisconnect(host, entryEpoch, cm, network)) return

        if (!hasInternet) {
            fun stale() = isAbortedByStateOrDisconnect(host, entryEpoch, cm, network) ||
                !DnsResilienceManager.isTargetNetworkPrimaryOrSolePhysical(context, network) ||
                (!isDpmHostNotServingTrigger && isNetworkValidatedUnderStrictPrivateDns(context, cm, network)) ||
                protectionBusy(context)
            if (stale()) return
            val supportsDiagnostics = resolvedTransport == "WIFI" || resolvedTransport == "CELLULAR"
            val restricted = tls443ProbeResult.allPermissionDenied || DnsResilienceNetworkRouter.isBlocked(netId)
            if (restricted) {
                val saver = DataSaverGuard.isAppBlockedByDataSaver(context) && try {
                    cm?.getNetworkCapabilities(network)?.hasCapability(
                        android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                    ) == false
                } catch (_: RuntimeException) { false }
                if (supportsDiagnostics) WifiRecoveryNotice.show(network,
                    if (saver) WifiRecoveryNotice.Issue.DATA_SAVER else WifiRecoveryNotice.Issue.RESTRICTED, resolvedTransport)
                host.scheduleOfflineReprobe(context, network, netId, resolvedTransport)
                recordNetworkSafe(context, if (saver) "DNS_PROBE_BLOCKED_BY_DATA_SAVER" else "DNS_PROBE_RESTRICTED",
                    false, "net=$netId, transport=$resolvedTransport, trigger=$triggerReason")
                if (saver) DataSaverGuard.notifyDataSaverBlocking(context, fellBackToPrivateDns = false)
                return
            }
            if (supportsDiagnostics) {
                val started = DnsResilienceManager.getElapsedRealtime()
                val probes = WifiDotDiagnostics.probe(network, targetPolicyHost, families, cellularRound)
                if (stale()) return
                val primary = probes[targetPolicyHost]
                val healthy = primary?.reachable == true && primary.systemDnsResolved
                recordNetworkSafe(context, "DNS_${resolvedTransport}_DOT_CHECK", healthy,
                    "net=$netId, transport=$resolvedTransport, completed=${probes.size}, " +
                        "attempt=${DnsResilienceNetworkRouter.offlineReprobeAttemptsByNet[netId] ?: 0}, " +
                        "primary=${primary?.reachable}, system=${primary?.systemDnsResolved}, " +
                        "durationMs=${DnsResilienceManager.getElapsedRealtime() - started}, " +
                        "mixedDenied=${tls443ProbeResult.anyPermissionDenied}, err=${tls443ProbeResult.failureSummary}")
                if (DnsResilienceNetworkRouter.isBlocked(netId)) {
                    WifiRecoveryNotice.show(network, WifiRecoveryNotice.Issue.RESTRICTED, resolvedTransport)
                    host.scheduleOfflineReprobe(context, network, netId, resolvedTransport)
                    return
                }
                if (!healthy && primary != null) {
                    val stage = tryStageAAlternateDot(context, cm, network, netId, resolvedTransport,
                        targetPolicyHost, triggerReason, families, entryEpoch, host, probes)
                    if (stage.handled) return
                    if (stale()) {
                        // A late validation or priority change must not orphan the applied override.
                        if (stage.attemptedLevel2Override && !isAbortedByStateOrDisconnect(host, entryEpoch, cm, network)) {
                            host.scheduleSameNetworkPrimaryRecovery(context, network, netId, targetPolicyHost, triggerReason)
                        }
                        return
                    }
                    if (stage.attemptedLevel2Override) {
                        host.rollbackToPrimarySync(context, netId, resolvedTransport, "${resolvedTransport.lowercase()}_alternate_unvalidated")
                        host.scheduleOfflineReprobe(context, network, netId, resolvedTransport)
                        WifiRecoveryNotice.show(network, WifiRecoveryNotice.Issue.UNCERTAIN, resolvedTransport)
                        return
                    }
                }
                if ((DnsResilienceNetworkRouter.offlineReprobeAttemptsByNet[netId] ?: 0) > 0) {
                    WifiRecoveryNotice.show(network, WifiRecoveryNotice.Issue.UNCERTAIN, resolvedTransport)
                }
                if (healthy || primary == null) {
                    host.scheduleOfflineReprobe(context, network, netId, resolvedTransport)
                    return
                }
            }
            handleOfflineNetwork(
                context = context,
                network = network,
                netId = netId,
                resolvedTransport = resolvedTransport,
                triggerReason = triggerReason,
                isCaptive = isCaptive,
                families = families,
                targetPolicyHost = targetPolicyHost,
                failureSummary = tls443ProbeResult.failureSummary,
                host = host
            )
            return
        }

        val primaryProbeResult = if (isCaptive) {
            DnsResilienceProbeClient.DotProbeResult(
                reachable = false,
                systemDnsResolved = false,
                usedBootstrapFallback = false
            )
        } else {
            probeDotDetailed(
                network = network,
                host = targetPolicyHost,
                families = families,
                requireSystemDnsResolution = false
            )
        }
        val isPrimaryWorking = primaryProbeResult.reachable
        recordProbeTelemetry(context, netId, resolvedTransport, triggerReason, isCaptive, families, primaryProbeResult)

        if (isAbortedByStateOrDisconnect(host, entryEpoch, cm, network)) return
        if (!isDpmHostNotServingTrigger && isNetworkValidatedUnderStrictPrivateDns(context, cm, network)) {
            Timber.tag(TAG).i("Primary DoT host $targetPolicyHost validated on $netId ($resolvedTransport)")
            return
        }

        val resolvedTriggerClass = when {
            isCaptive -> DnsResilienceManager.FailoverTriggerClass.CAPTIVE_PORTAL
            isPrimaryWorking -> {
                if (!isDpmHostNotServingTrigger) {
                    when (
                        awaitValidationDuringGrace(
                            context = context,
                            graceMs = OS_QUIRK_RECHECK_GRACE_MS,
                            pollMs = OS_QUIRK_RECHECK_POLL_MS,
                            host = host,
                            entryEpoch = entryEpoch,
                            cm = cm,
                            network = network
                        )
                    ) {
                        GraceWaitOutcome.ABORTED -> {
                            Timber.tag(TAG).i("Aborting OS quirk grace poll for $netId: state epoch changed or network disconnected")
                            return
                        }
                        GraceWaitOutcome.VALIDATED -> {
                            Timber.tag(TAG).i("Network $netId ($resolvedTransport) validated during OS quirk grace period; remaining on PRIMARY_STRICT_DOT")
                            return
                        }
                        GraceWaitOutcome.TIMED_OUT -> Unit
                    }
                }
                Timber.tag(TAG).w("Primary DoT connected on Java, but OS validated=false ($resolvedTransport); trying Stage A alternate DoT before Level 3.")
                DnsResilienceManager.FailoverTriggerClass.OS_DOT_VALIDATION_QUIRK
            }
            else -> DnsResilienceManager.FailoverTriggerClass.PORT_853_BLOCKED
        }

        var attemptedLevel2Override = false
        if (!isCaptive) {
            val stageAResult = tryStageAAlternateDot(
                context = context,
                cm = cm,
                network = network,
                netId = netId,
                resolvedTransport = resolvedTransport,
                targetPolicyHost = targetPolicyHost,
                triggerReason = triggerReason,
                families = families,
                entryEpoch = entryEpoch,
                host = host
            )
            if (stageAResult.handled) return
            attemptedLevel2Override = stageAResult.attemptedLevel2Override
            if (isAbortedByStateOrDisconnect(host, entryEpoch, cm, network)) return
        }

        escalateToLevel3(
            context = context,
            netId = netId,
            resolvedTransport = resolvedTransport,
            triggerReason = triggerReason,
            resolvedTriggerClass = resolvedTriggerClass,
            targetPolicyHost = targetPolicyHost,
            attemptedLevel2Override = attemptedLevel2Override,
            entryEpoch = entryEpoch,
            cm = cm,
            network = network,
            host = host
        )
    }

    private suspend fun tryStageAAlternateDot(
        context: Context,
        cm: ConnectivityManager?,
        network: Network,
        netId: String,
        resolvedTransport: String,
        targetPolicyHost: String,
        triggerReason: String,
        families: LinkIpFamilies,
        entryEpoch: Long,
        host: HostCallbacks,
        checked: Map<String, DnsResilienceProbeClient.DotProbeResult>? = null
    ): StageAResult {
        var totalProbeElapsedMs = 0L
        var attemptedLevel2Override = false
        val candidates = DnsResilienceProbeClient.ALTERNATE_FAMILY_PRESETS.filterNot {
            it.equals(targetPolicyHost, ignoreCase = true)
        }
        for (candidate in candidates) {
            if (isAbortedByStateOrDisconnect(host, entryEpoch, cm, network)) {
                return StageAResult(handled = true, attemptedLevel2Override = attemptedLevel2Override)
            }
            if (totalProbeElapsedMs >= STAGE_A_PROBE_BUDGET_MS) {
                Timber.tag(TAG).w("Stage A probe budget exceeded for $netId; escalating to Stage B")
                break
            }
            val probeStartMs = DnsResilienceManager.getElapsedRealtime()
            val candidateProbe = if (checked != null) checked[candidate] ?: continue
            else probeDotDetailed(
                network = network,
                host = candidate,
                families = families,
                requireSystemDnsResolution = false
            )
            totalProbeElapsedMs += (DnsResilienceManager.getElapsedRealtime() - probeStartMs).coerceAtLeast(0L)
            if (candidateProbe.reachable) {
                if (isAbortedByStateOrDisconnect(host, entryEpoch, cm, network)) {
                    return StageAResult(handled = true, attemptedLevel2Override = attemptedLevel2Override)
                }
                if (resolvedTransport == "CELLULAR" && !cellularAlternativeAllowed(context, targetPolicyHost, host)) break
                if ((checked != null || resolvedTransport == "CELLULAR") &&
                    (protectionBusy(context) || DnsResilienceNetworkRouter.isBlocked(netId) ||
                        !DnsResilienceManager.isTargetNetworkPrimaryOrSolePhysical(context, network) ||
                        (!triggerReason.startsWith("dpm_host_not_serving:") &&
                            isNetworkValidatedUnderStrictPrivateDns(context, cm, network)))) break
                if (!candidateProbe.systemDnsResolved && candidateProbe.usedBootstrapFallback) {
                    val remainingStageABudgetMs = (STAGE_A_PROBE_BUDGET_MS - totalProbeElapsedMs).coerceAtLeast(0L)
                    val routerProbeStartMs = DnsResilienceManager.getElapsedRealtime()
                    val routerDnsProbe = PhysicalDnsResolutionProbe.probeHostOnPhysicalDns(
                        cm = cm,
                        network = network,
                        host = candidate,
                        families = families,
                        maxBudgetMs = remainingStageABudgetMs
                    )
                    totalProbeElapsedMs += (DnsResilienceManager.getElapsedRealtime() - routerProbeStartMs).coerceAtLeast(0L)
                    if (isAbortedByStateOrDisconnect(host, entryEpoch, cm, network)) {
                        return StageAResult(handled = true, attemptedLevel2Override = attemptedLevel2Override)
                    }
                    if (routerDnsProbe.status == PhysicalDnsResolutionProbe.ResolutionStatus.UNRESOLVED) {
                        Timber.tag(TAG).w(
                            "Skipping Level 2 alternate DoT %s on %s: physical router DNS cannot resolve host (%s)",
                            candidate,
                            netId,
                            routerDnsProbe.detail
                        )
                        recordNetworkSafe(
                            context = context,
                            action = "DNS_RESILIENCE_STAGE_A_SKIPPED_ROUTER_DNS",
                            isSuccess = false,
                            details = "net=$netId, transport=$resolvedTransport, candidate=$candidate, detail=${routerDnsProbe.detail}"
                        )
                        continue
                    }
                    if (protectionBusy(context) || DnsResilienceNetworkRouter.isBlocked(netId) ||
                        !DnsResilienceManager.isTargetNetworkPrimaryOrSolePhysical(context, network) ||
                        (!triggerReason.startsWith("dpm_host_not_serving:") &&
                            isNetworkValidatedUnderStrictPrivateDns(context, cm, network))
                    ) break
                }
                Timber.tag(TAG).i("Alternate Family DoT $candidate works on $resolvedTransport $netId; activating Level 2")
                host.activateLevel2(context, candidate, netId, resolvedTransport)
                attemptedLevel2Override = true
                val applied = host.applyDnsShieldSafely(context)
                if (!applied) {
                    Timber.tag(TAG).w("Applying alternate DoT $candidate failed on $netId; clearing unapplied Level 2 state and trying next candidate")
                    if (checked == null) {
                        host.clearLevel2StateWithoutDpm(context)
                    }
                    continue
                }

                when (
                    awaitValidationDuringGrace(
                        context = context,
                        graceMs = LEVEL2_VALIDATION_GRACE_MS,
                        pollMs = LEVEL2_VALIDATION_POLL_MS,
                        host = host,
                        entryEpoch = entryEpoch,
                        cm = cm,
                        network = network
                    )
                ) {
                    GraceWaitOutcome.ABORTED -> {
                        Timber.tag(TAG).i("Aborting post-grace escalation for $netId: state epoch changed or network disconnected")
                        return StageAResult(handled = true, attemptedLevel2Override = attemptedLevel2Override)
                    }
                    GraceWaitOutcome.VALIDATED -> {
                        Timber.tag(TAG).i("$resolvedTransport $netId validated under alternate DoT $candidate; staying at Level 2")
                        recordNetworkSafe(
                            context = context,
                            action = "DNS_FAILOVER_ALTERNATE_DOT",
                            isSuccess = true,
                            details = "net=$netId, transport=$resolvedTransport, primary=$targetPolicyHost, fallback=$candidate"
                        )
                        WifiRecoveryNotice.clear(netId)
                        host.scheduleSameNetworkPrimaryRecovery(context, network, netId, targetPolicyHost, triggerReason)
                        return StageAResult(handled = true, attemptedLevel2Override = attemptedLevel2Override)
                    }
                    GraceWaitOutcome.TIMED_OUT -> Unit
                }
                Timber.tag(TAG).w("$resolvedTransport $netId unvalidated after 6s under alternate DoT $candidate; trying next candidate")
            }
        }
        // The diagnostic-only path owns its rollback. Keep persisted and actual DNS aligned until then.
        if (attemptedLevel2Override && checked == null) {
            host.clearLevel2StateWithoutDpm(context)
        }
        return StageAResult(handled = false, attemptedLevel2Override = attemptedLevel2Override)
    }

    private fun escalateToLevel3(
        context: Context,
        netId: String,
        resolvedTransport: String,
        triggerReason: String,
        resolvedTriggerClass: DnsResilienceManager.FailoverTriggerClass,
        targetPolicyHost: String,
        attemptedLevel2Override: Boolean,
        entryEpoch: Long,
        cm: ConnectivityManager?,
        network: Network,
        host: HostCallbacks
    ) {
        if (isAbortedByStateOrDisconnect(host, entryEpoch, cm, network)) {
            if (attemptedLevel2Override &&
                !ProtectionTransitionGuard.isTeardownInProgress &&
                host.currentEpoch() == entryEpoch
            ) {
                host.applyDnsShieldSafely(context)
            }
            return
        }
        if (!triggerReason.startsWith("dpm_host_not_serving:") &&
            isNetworkValidatedUnderStrictPrivateDns(context, cm, network)
        ) {
            Timber.tag(TAG).i("Network $netId ($resolvedTransport) validated before Level 3 escalation; aborting escalation")
            if (attemptedLevel2Override && !ProtectionTransitionGuard.isTeardownInProgress) {
                host.applyDnsShieldSafely(context)
            }
            return
        }
        if (isExternalVpnCoexistenceActive(context, cm)) {
            Timber.tag(TAG).i("External VPN coexistence active on $resolvedTransport $netId; skipping Level 3 VPN escalation")
            if (attemptedLevel2Override) {
                host.applyDnsShieldSafely(context)
            }
            return
        }
        if (!DnsResilienceManager.isLocalVpnFallbackEnabled(context)) {
            Timber.tag(TAG).w("Local DNS VPN fallback is disabled; awaiting user consent on $resolvedTransport $netId ($resolvedTriggerClass)")
            host.markExhaustedDotAndNotify(
                context = context,
                netId = netId,
                transport = resolvedTransport,
                triggerClass = resolvedTriggerClass,
                restorePrimaryDpm = attemptedLevel2Override
            )
            recordNetworkSafe(
                context = context,
                action = "DNS_RESILIENCE_AWAITING_CONSENT",
                isSuccess = false,
                details = "net=$netId, transport=$resolvedTransport, triggerClass=$resolvedTriggerClass"
            )
            return
        }
        if (parkIfManualVpnConsentRequired(context, host, netId, resolvedTransport, resolvedTriggerClass, attemptedLevel2Override)) {
            return
        }

        Timber.tag(TAG).w("Escalating $resolvedTransport $netId ($resolvedTriggerClass) to Level 3 FALLBACK_LOCAL_VPN_DOH")

        val isDeviceOwner = DnsResilienceManager.isDeviceOwnerChecker?.invoke(context) ?: SafeDpmGateway.isDeviceOwner(context)
        if (!isDeviceOwner) {
            Timber.tag(TAG).e("Cannot activate Level 3 fallback: not Device Owner; restoring PRIMARY_STRICT_DOT")
            host.rollbackToPrimarySync(context, netId, resolvedTransport, "not_device_owner")
            return
        }

        val filterReady = try {
            DnsResilienceManager.binaryFilterInitOverride?.invoke(context) ?: BinaryDomainFilter.init(context)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "BinaryDomainFilter initialization failed before Level 3 activation")
            false
        }
        if (!filterReady) {
            Timber.tag(TAG).e("BinaryDomainFilter failed to initialize; aborting Level 3 escalation (Invariant #1)")
            host.rollbackToPrimarySync(context, netId, resolvedTransport, "binary_filter_failed")
            return
        }

        if (isAbortedByStateOrDisconnect(host, entryEpoch, cm, network)) {
            if (attemptedLevel2Override &&
                !ProtectionTransitionGuard.isTeardownInProgress &&
                host.currentEpoch() == entryEpoch
            ) {
                host.applyDnsShieldSafely(context)
            }
            return
        }
        if (isExternalVpnCoexistenceActive(context, cm)) {
            Timber.tag(TAG).i("External VPN coexistence active on $resolvedTransport $netId; skipping Level 3 VPN escalation")
            if (attemptedLevel2Override) {
                host.applyDnsShieldSafely(context)
            }
            return
        }
        if (!DnsResilienceManager.isLocalVpnFallbackEnabled(context)) {
            Timber.tag(TAG).w("Local DNS VPN fallback toggled off before Level 3 activation on $netId; awaiting consent")
            host.markExhaustedDotAndNotify(
                context = context,
                netId = netId,
                transport = resolvedTransport,
                triggerClass = resolvedTriggerClass,
                restorePrimaryDpm = attemptedLevel2Override
            )
            recordNetworkSafe(
                context = context,
                action = "DNS_RESILIENCE_AWAITING_CONSENT",
                isSuccess = false,
                details = "net=$netId, transport=$resolvedTransport, triggerClass=$resolvedTriggerClass"
            )
            return
        }
        if (parkIfManualVpnConsentRequired(context, host, netId, resolvedTransport, resolvedTriggerClass, attemptedLevel2Override)) {
            return
        }

        if (resolvedTransport == "CELLULAR" && (protectionBusy(context) ||
                DnsResilienceNetworkRouter.isBlocked(netId) ||
                !DnsResilienceManager.isTargetNetworkPrimaryOrSolePhysical(context, network) ||
                isAbortedByStateOrDisconnect(host, entryEpoch, cm, network))) {
            if (attemptedLevel2Override &&
                !ProtectionTransitionGuard.isTeardownInProgress &&
                host.currentEpoch() == entryEpoch
            ) {
                host.applyDnsShieldSafely(context)
            }
            return
        }
        host.activateLevel3(context, netId, resolvedTransport, resolvedTriggerClass)

        val result = DnsResilienceManager.level3ActivationOverride?.invoke(context, targetPolicyHost)
            ?: ProtectionTransitionGuard.runInternalTransition {
                val dpmRes = SafeDpmGateway.executeRawBlocking(
                    context = context,
                    tag = BlackBoxRecorder.TAG_SHIELD,
                    actionName = "activateLevel3DnsResilience"
                ) { dpm, admin ->
                    CurfewVpnDnsBridge.applyDnsShieldPolicy(
                        context = context,
                        dpm = dpm,
                        admin = admin,
                        shieldId = DnsShield.id,
                        targetHost = targetPolicyHost
                    )
                }
                dpmRes.getOrNull()?.success == true
            }

        if (isAbortedByStateOrDisconnect(host, entryEpoch, cm, network)) return

        recordNetworkSafe(
            context = context,
            action = "DNS_FAILOVER_LOCAL_VPN_DOH",
            isSuccess = result,
            details = "net=$netId, transport=$resolvedTransport, triggerClass=$resolvedTriggerClass, " +
                "reason=$triggerReason, dohPort=443, applied=$result, " +
                "validated=${isNetworkValidatedUnderStrictPrivateDns(context, cm, network)}, " +
                "osValidated=${DnsResilienceManager.isNetworkValidated(cm, network)}"
        )
        if (!result) {
            if (DnsResilienceManager.requiresManualVpnConsentForLevel3(context)) {
                Timber.tag(TAG).w("Level 3 VPN activation blocked by missing manual VPN consent on $netId; parking in exhausted-consent state")
                host.markExhaustedDotAndNotify(
                    context = context,
                    netId = netId,
                    transport = resolvedTransport,
                    triggerClass = resolvedTriggerClass,
                    restorePrimaryDpm = attemptedLevel2Override
                )
            } else {
                Timber.tag(TAG).e("Level 3 VPN activation failed; rolling back to PRIMARY_STRICT_DOT")
                host.rollbackToPrimarySync(context, netId, resolvedTransport, "level3_activation_failed")
            }
        } else {
            WifiRecoveryNotice.clear(netId)
            Timber.tag(TAG).i("Level 3 Local VPN DNS + DoH 443 activated for $resolvedTransport $netId")
            if (resolvedTriggerClass != DnsResilienceManager.FailoverTriggerClass.OS_DOT_VALIDATION_QUIRK) {
                host.scheduleSameNetworkPrimaryRecovery(context, network, netId, targetPolicyHost, triggerReason)
            } else {
                Timber.tag(TAG).i("Skipping same-network recovery for OS_DOT_VALIDATION_QUIRK on $netId; will restore on network change")
            }
        }
    }

    private fun isExternalVpnCoexistenceActive(context: Context, cm: ConnectivityManager?): Boolean {
        val allowExternalVpn = runCatching {
            com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(context)
                .getCurrentPolicy().isBlockExternalVpnEnabled == false
        }.getOrDefault(false)
        if (!allowExternalVpn || CurfewBlackholeVpnService.isServiceOrTunnelActive()) return false
        return cm?.allNetworks?.any { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
        } == true
    }

    private fun cellularAlternativeAllowed(context: Context, primary: String, host: HostCallbacks): Boolean {
        if (DnsResilienceProbeClient.ALTERNATE_FAMILY_PRESETS.none { it.equals(primary, true) }) return false
        return host.allowsStandaloneDns(context) && resolvePolicyHost(context).equals(primary, true)
    }

    private fun protectionBusy(context: Context): Boolean = try {
        DnsResilienceManager.curfewOrVpnActiveChecker?.invoke(context) ?: (
            CurfewEnforcer.isEffectiveBlockActive(context) ||
                CurfewBlackholeVpnService.isBlackoutActive(context) ||
                CurfewBlackholeVpnService.isTunnelHealthy(CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY)
            )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "Failed checking Curfew/VPN pre-condition in resilience evaluation")
        true
    }

    private fun handleOfflineNetwork(
        context: Context,
        network: Network,
        netId: String,
        resolvedTransport: String,
        triggerReason: String,
        isCaptive: Boolean,
        families: LinkIpFamilies,
        targetPolicyHost: String,
        failureSummary: String?,
        host: HostCallbacks
    ) {
        Timber.tag(TAG).w("Network $netId ($resolvedTransport) reachability uncertain. Preserving PRIMARY_STRICT_DOT.")
        host.scheduleOfflineReprobe(context, network, netId, resolvedTransport)
        recordNetworkSafe(
            context = context,
            action = "DNS_RESILIENCE_PROBE",
            isSuccess = false,
            details = "net=$netId, transport=$resolvedTransport, trigger=$triggerReason, captive=$isCaptive, tls443=false, v4=${families.hasIpv4}, v6=${families.hasIpv6}, err=${failureSummary ?: "none"}"
        )
        val isDo = DnsResilienceManager.isDeviceOwnerChecker?.invoke(context) ?: SafeDpmGateway.isDeviceOwner(context)
        if (isDo && !DnsResilienceManager.isLocalVpnDohResilienceActiveForBlocked853()) {
            CurfewVpnDnsBridge.preArmStandaloneDotFailClosed(context, targetPolicyHost)
        }
    }

    private fun recordProbeTelemetry(
        context: Context,
        netId: String,
        resolvedTransport: String,
        triggerReason: String,
        isCaptive: Boolean,
        families: LinkIpFamilies,
        probeResult: DnsResilienceProbeClient.DotProbeResult
    ) {
        recordNetworkSafe(
            context = context,
            action = "DNS_RESILIENCE_PROBE",
            isSuccess = true,
            details = "net=$netId, transport=$resolvedTransport, trigger=$triggerReason, captive=$isCaptive, tls443=true, v4=${families.hasIpv4}, v6=${families.hasIpv6}, primaryDot=${probeResult.reachable}, sysDns=${probeResult.systemDnsResolved}, bootstrap=${probeResult.usedBootstrapFallback}"
        )
    }

    internal fun resolvePolicyHost(context: Context): String {
        val fallback = DnsShield.DEFAULT_DNS_HOST
        return try {
            DnsResilienceManager.policyHostProvider?.invoke(context)
                ?: com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(context)
                    .getCurrentPolicy().dnsHost.takeIf { it.isNotBlank() }
                ?: fallback
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed resolving target policy DNS host; using default")
            fallback
        }
    }

    private suspend fun awaitValidationDuringGrace(
        context: Context,
        graceMs: Long,
        pollMs: Long,
        host: HostCallbacks,
        entryEpoch: Long,
        cm: ConnectivityManager?,
        network: Network
    ): GraceWaitOutcome {
        val delayFn = DnsResilienceManager.delayOverride
        if (delayFn != null) {
            delayFn.invoke(graceMs)
        } else {
            val graceDeadlineMs = DnsResilienceManager.getElapsedRealtime() + graceMs
            while (DnsResilienceManager.getElapsedRealtime() < graceDeadlineMs) {
                delay(pollMs)
                if (isAbortedByStateOrDisconnect(host, entryEpoch, cm, network)) {
                    return GraceWaitOutcome.ABORTED
                }
                if (isNetworkValidatedUnderStrictPrivateDns(context, cm, network)) {
                    return GraceWaitOutcome.VALIDATED
                }
            }
        }
        if (isAbortedByStateOrDisconnect(host, entryEpoch, cm, network)) {
            return GraceWaitOutcome.ABORTED
        }
        return if (isNetworkValidatedUnderStrictPrivateDns(context, cm, network)) {
            GraceWaitOutcome.VALIDATED
        } else {
            GraceWaitOutcome.TIMED_OUT
        }
    }

    private fun probeDotDetailed(
        network: Network,
        host: String,
        families: LinkIpFamilies,
        requireSystemDnsResolution: Boolean
    ): DnsResilienceProbeClient.DotProbeResult =
        DnsResilienceManager.dotProbeDetailedOverride?.invoke(network, host, requireSystemDnsResolution)
            ?: DnsResilienceProbeClient.probeDotHostDetailed(
                network = network,
                host = host,
                families = families,
                requireSystemDnsResolution = requireSystemDnsResolution,
                dotProbeOverride = DnsResilienceManager.dotProbeOverride
            )

    /**
     * Returns true only when [network] is OS-validated AND either strict Private DNS cannot
     * be enforced on this device (non-DO or unaffiliated users), an internal transition is
     * actively flushing Private DNS, or system Private DNS is confirmed in strict "hostname"
     * mode with a non-blank specifier.
     */
    internal fun isNetworkValidatedUnderStrictPrivateDns(
        context: Context,
        cm: ConnectivityManager?,
        network: Network
    ): Boolean {
        if (!DnsResilienceManager.isNetworkValidated(cm, network)) return false
        val isDeviceOwner = DnsResilienceManager.isDeviceOwnerChecker?.invoke(context)
            ?: SafeDpmGateway.isDeviceOwner(context)
        val unaffiliatedBlocked = try {
            PrivateDnsSettingsBridge.isPrivateDnsBlockedByUnaffiliatedUsers(context)
        } catch (_: RuntimeException) {
            false
        }
        if (!isDeviceOwner || unaffiliatedBlocked) {
            return true
        }
        if (ProtectionTransitionGuard.hasActiveTransitions()) {
            return true
        }
        val testProvider = privateDnsModeProviderForTest
        val mode = if (testProvider != null) {
            testProvider.invoke(context)
        } else {
            PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_mode")
        }
        if (!mode.equals("hostname", ignoreCase = true)) {
            Timber.tag(TAG).w(
                "Ignoring NET_VALIDATED because system private_dns_mode=%s (not strict hostname)",
                mode ?: "null"
            )
            return false
        }
        if (testProvider == null) {
            val specifier = PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_specifier")
            if (specifier.isNullOrBlank()) {
                Timber.tag(TAG).w("Ignoring NET_VALIDATED because system private_dns_specifier is blank")
                return false
            }
        }
        return true
    }

    private fun isAbortedByStateOrDisconnect(
        host: HostCallbacks,
        entryEpoch: Long,
        cm: ConnectivityManager?,
        network: Network
    ): Boolean {
        if (host.currentEpoch() != entryEpoch || ProtectionTransitionGuard.isTeardownInProgress) {
            return true
        }
        if (DnsResilienceManager.physicalTransportProvider == null && cm != null) {
            val stillConnected = try {
                cm.getNetworkCapabilities(network) != null
            } catch (_: Exception) {
                false
            }
            if (!stillConnected) return true
        }
        return false
    }

    private fun recordNetworkSafe(context: Context, action: String, isSuccess: Boolean, details: String) {
        try {
            BlackBoxRecorder.recordNetwork(context = context, action = action, isSuccess = isSuccess, details = details)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "BlackBoxRecorder.recordNetwork skipped/failed for $action")
        }
    }

    private fun parkIfManualVpnConsentRequired(
        context: Context,
        host: HostCallbacks,
        netId: String,
        transport: String,
        triggerClass: DnsResilienceManager.FailoverTriggerClass,
        restorePrimaryDpm: Boolean
    ): Boolean {
        if (!DnsResilienceManager.requiresManualVpnConsentForLevel3(context)) return false
        Timber.tag(TAG).w(
            "Level 3 Local VPN fallback requires manual VpnService consent while external VPNs are allowed on $transport $netId ($triggerClass)"
        )
        host.markExhaustedDotAndNotify(
            context = context,
            netId = netId,
            transport = transport,
            triggerClass = triggerClass,
            restorePrimaryDpm = restorePrimaryDpm
        )
        recordNetworkSafe(
            context = context,
            action = "DNS_RESILIENCE_AWAITING_VPN_CONSENT",
            isSuccess = false,
            details = "net=$netId, transport=$transport, triggerClass=$triggerClass"
        )
        return true
    }

    internal const val DEFAULT_COOLDOWN_MS = PROBE_COOLDOWN_MS
}
