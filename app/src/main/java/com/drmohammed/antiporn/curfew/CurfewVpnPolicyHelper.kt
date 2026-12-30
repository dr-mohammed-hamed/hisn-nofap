package com.drmohammed.antiporn.curfew

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import com.drmohammed.antiporn.banking.BankingVpnBypassManager
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.PhysicalNetworkResolver
import com.drmohammed.antiporn.core.network.dns.DnsResilienceManager
import com.drmohammed.antiporn.core.network.dns.DnsUpstreamForwarder
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.Companion.CoalescedCommandResult
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.StartForegroundAction
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnCommand
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.watchdog.ProtectionWatchdogRuntime
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * Pure policy, command-coalescing, and lifecycle-predicate helpers extracted from
 * [CurfewBlackholeVpnService] to keep the service focused on tunnel I/O and Android bindings.
 */
internal object CurfewVpnPolicyHelper {

    private const val TAG = "AntiPorn_UnifiedVpn"

    /**
     * Structural snapshot of all [DevicePolicyBundle] fields consulted by DNS policy evaluation
     * and upstream cache invalidation. Using a typed `data class` avoids delimiter collisions.
     * `isForceGoogleSearchEnabled` is omitted because DNS evaluation enforces Google SafeSearch
     * unconditionally.
     */
    internal data class CachePolicySignature(
        val dnsHost: String,
        val customBlockedUrls: Set<String>,
        val customAllowedUrls: Set<String>,
        val browserFilterMode: Int,
        val isFullSystemFilteringEnabled: Boolean,
        val isAdBlockingEnabled: Boolean,
        val isTelegramWebBlocked: Boolean,
        val isYouTubeRestrictedModeEnabled: Boolean
    ) {
        companion object {
            fun fromPolicy(policy: DevicePolicyBundle): CachePolicySignature = CachePolicySignature(
                dnsHost = policy.dnsHost,
                customBlockedUrls = policy.customBlockedUrls.toSet(),
                customAllowedUrls = policy.customAllowedUrls.toSet(),
                browserFilterMode = policy.browserFilterMode,
                isFullSystemFilteringEnabled = policy.isFullSystemFilteringEnabled,
                isAdBlockingEnabled = policy.isAdBlockingEnabled,
                isTelegramWebBlocked = policy.isTelegramWebBlocked,
                isYouTubeRestrictedModeEnabled = policy.isYouTubeRestrictedModeEnabled
            )
        }
    }

    internal fun coalesceNextVpnCommands(
        initial: VpnCommand,
        tryReceiveNext: () -> VpnCommand?
    ): CoalescedCommandResult {
        if (initial !is VpnCommand.StartOrUpdate) {
            return CoalescedCommandResult(executeNow = initial, followUp = null)
        }
        var mergedForce = initial.forceRebuild
        while (true) {
            val next = tryReceiveNext() ?: break
            when (next) {
                is VpnCommand.StartOrUpdate -> {
                    mergedForce = mergedForce || next.forceRebuild
                }
                is VpnCommand.StopIfAllowed -> {
                    // Preserve strict FIFO ordering between StartOrUpdate and StopIfAllowed so
                    // policy refreshes and blackout enforcement complete before evaluating stop,
                    // without consuming commands queued after StopIfAllowed.
                    return CoalescedCommandResult(
                        executeNow = VpnCommand.StartOrUpdate(forceRebuild = mergedForce),
                        followUp = next
                    )
                }
                is VpnCommand.ForceTeardown -> {
                    return CoalescedCommandResult(
                        executeNow = VpnCommand.ForceTeardown,
                        followUp = null
                    )
                }
            }
        }
        return CoalescedCommandResult(
            executeNow = VpnCommand.StartOrUpdate(forceRebuild = mergedForce),
            followUp = null
        )
    }

    internal fun shouldRebuildForIpv6Change(
        hasActivePhysicalNetwork: Boolean,
        lastAppliedHasIpv6: Boolean?,
        currentHasIpv6: Boolean
    ): Boolean =
        hasActivePhysicalNetwork &&
            lastAppliedHasIpv6 != null &&
            currentHasIpv6 != lastAppliedHasIpv6

    internal fun shouldRestartWorkerOnCompletion(
        cause: Throwable?,
        expectedClose: Boolean,
        isServiceDestroyed: Boolean,
        isServiceRevoked: Boolean,
        currentMode: VpnMode,
        activeTunnelGen: Long,
        workerTunnelGen: Long,
        isSameInterface: Boolean
    ): Boolean =
        cause !is CancellationException &&
            !expectedClose &&
            !isServiceDestroyed &&
            !isServiceRevoked &&
            currentMode == VpnMode.DNS_FILTERING_ONLY &&
            activeTunnelGen == workerTunnelGen &&
            isSameInterface

    internal fun resolveStartForegroundAction(
        startedAsFgs: Boolean,
        canRunSilently: Boolean
    ): StartForegroundAction = when {
        startedAsFgs && canRunSilently -> StartForegroundAction.PROMOTE_THEN_DEMOTE
        startedAsFgs || !canRunSilently -> StartForegroundAction.PROMOTE_FGS_ONLY
        else -> StartForegroundAction.SKIP_SILENT_BOUND
    }

    internal fun isExistingTunnelReusable(
        appContext: Context,
        targetMode: VpnMode,
        isDnsWorkerActive: Boolean,
        lastBypassedPackages: Set<String>?,
        lastAppliedHasIpv6: Boolean?
    ): Boolean {
        val bankingBypass = BankingVpnBypassManager.getActiveBypassPackagesSet(appContext)
        return when (targetMode) {
            VpnMode.CURFEW_BLACKHOLE -> {
                val expectedBlackholeBypass =
                    EffectiveRestrictionResolver.resolve(appContext).effectiveVpnBypassPackages + bankingBypass
                expectedBlackholeBypass == lastBypassedPackages
            }
            VpnMode.DNS_FILTERING_ONLY -> {
                if (!isDnsWorkerActive) return false
                val currentHasIpv6 = PhysicalNetworkResolver.detectActivePhysicalLinkFamilies(appContext).hasIpv6
                val expectedDnsBypass = CurfewVpnTunnelHandler.resolveExpectedDnsBypassPackages(appContext)
                lastAppliedHasIpv6 == currentHasIpv6 && lastBypassedPackages == expectedDnsBypass
            }
            VpnMode.IDLE -> false
        }
    }

    internal fun shouldAbortForPostTeardown(appContext: Context): Boolean {
        if (ProtectionTransitionGuard.isTeardownInProgress) return true
        return try {
            !SafeDpmGateway.isDeviceOwner(appContext) &&
                PolicyRepository.getInstance(appContext).getCurrentPolicy().deactivationStatus ==
                DevicePolicyBundle.DEACTIVATION_STATUS_COMPLETED &&
                CurfewVpnStateCoordinator.evaluateRequiredMode(appContext) == VpnMode.IDLE
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error evaluating shouldAbortForPostTeardown")
            false
        }
    }

    @Suppress("DEPRECATION")
    internal fun isExternalVpnCoexistenceActive(appContext: Context): Boolean {
        if (CurfewVpnStateCoordinator.isBlackoutActive(appContext)) return false
        val policy = try {
            PolicyRepository.getInstance(appContext).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading current policy in isExternalVpnCoexistenceActive")
            return false
        }
        if (policy.isBlockExternalVpnEnabled) return false
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val myUid = Process.myUid()
        return cm.allNetworks.any { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@any false
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@any false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && caps.ownerUid >= 0) {
                caps.ownerUid != myUid
            } else {
                val lp = cm.getLinkProperties(net)
                val isHisnTun = lp?.linkAddresses?.any { it.address?.hostAddress == "10.255.255.1" } == true
                !isHisnTun
            }
        }
    }

    internal fun rebindPhysicalNetworkOnChange(
        appContext: Context,
        lastAppliedHasIpv6: Boolean?,
        dnsForwarder: DnsUpstreamForwarder?,
        setUnderlyingNetworks: (Array<android.net.Network>) -> Boolean,
        onBoundNetworkUpdated: (android.net.Network) -> Unit,
        onIpv6RebuildRequired: () -> Unit
    ) {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activePhysicalNet = cm?.let { PhysicalNetworkResolver.resolveActivePhysicalNetwork(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1 && activePhysicalNet != null) {
            try {
                if (setUnderlyingNetworks(arrayOf(activePhysicalNet))) {
                    // Only responses from the new binding may confirm a cellular handoff.
                    dnsForwarder?.onNetworkChanged()
                    onBoundNetworkUpdated(activePhysicalNet)
                } else {
                    Timber.tag(TAG).w("VPN underlying network update rejected")
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed updating underlying networks on network change")
            }
        }
        if (activePhysicalNet != null) {
            val hasIpv6 = PhysicalNetworkResolver.detectLinkFamilies(cm, activePhysicalNet).hasIpv6
            if (shouldRebuildForIpv6Change(
                    hasActivePhysicalNetwork = true,
                    lastAppliedHasIpv6 = lastAppliedHasIpv6,
                    currentHasIpv6 = hasIpv6
                )
            ) {
                Timber.tag(TAG).i("Physical IPv6 link family changed ($lastAppliedHasIpv6 -> $hasIpv6); rebuilding DNS tunnel")
                onIpv6RebuildRequired()
            }
        } else {
            Timber.tag(TAG).d("Skipping IPv6 link-family rebuild check during offline/NET_LOST state")
        }
    }

    internal suspend fun preArmFailClosedIfNeeded(appContext: Context, wasRevoked: Boolean) {
        try {
            if (ProtectionTransitionGuard.hasActiveTransitions() || !SafeDpmGateway.isDeviceOwner(appContext)) {
                return
            }
            if (wasRevoked && isExternalVpnCoexistenceActive(appContext)) {
                Timber.tag(TAG).i("External VPN coexistence revoke detected; skipping fail-closed DoT pre-arm")
                DnsResilienceManager.onExternalVpnCoexistenceRevoked(appContext)
                return
            }
            if (CurfewVpnStateCoordinator.evaluateRequiredMode(appContext) != VpnMode.IDLE) {
                if (wasRevoked || !CurfewVpnDnsBridge.isVpnConsentGranted(appContext)) {
                    ProtectionTransitionGuard.runInternalTransition {
                        if (ProtectionTransitionGuard.isTeardownInProgress ||
                            CurfewVpnStateCoordinator.isTunnelHealthy() ||
                            (CurfewVpnStateCoordinator.isServiceOrTunnelActive() &&
                                CurfewVpnDnsBridge.isVpnConsentGranted(appContext))
                        ) {
                            return@runInternalTransition
                        }
                        if (DnsResilienceManager.isLocalVpnDohResilienceActiveForBlocked853()) {
                            Timber.tag(TAG).i(
                                "Skipping fail-closed DoT pre-arm on PORT_853_BLOCKED network; scheduling Local VPN recovery instead"
                            )
                        } else {
                            CurfewVpnDnsBridge.preArmStandaloneDotFailClosed(
                                appContext,
                                DnsShield.getEffectiveDnsHost(appContext)
                            )
                        }
                    }
                }
                ProtectionWatchdogRuntime.scheduleCheck(500L)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error pre-arming Standalone DoT fail-closed on unexpected stop")
        }
    }
}
