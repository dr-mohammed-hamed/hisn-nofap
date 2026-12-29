package com.drmohammed.antiporn.curfew

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.banking.TelecomZeroRatedBypassManager
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.network.PhysicalNetworkResolver
import com.drmohammed.antiporn.core.network.dns.LinkIpFamilies
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber

/**
 * Configures TUN builder routes, bypassed application exclusions, and Always-On VPN
 * DevicePolicyManager bindings for [CurfewBlackholeVpnService].
 */
internal object CurfewVpnTunnelHandler {

    private const val TAG = "AntiPorn_UnifiedVpn"
    internal val CAPTIVE_PORTAL_LOGIN_PACKAGES = listOf(
        "com.android.captiveportallogin",
        "com.google.android.captiveportallogin"
    )

    internal val DNS_SINKHOLE_IPV4_ROUTES = listOf(
        // Hardcoded public IPv4 DNS/DoH resolvers (Hisn is excluded via addDisallowedApplication + protect())
        "8.8.8.8",
        "8.8.4.4",
        "1.1.1.1",
        "1.0.0.1",
        // Cloudflare Security (malware-only, non-adult-filtering)
        "1.1.1.2",
        "1.0.0.2",
        // CleanBrowsing Security (malware-only, non-adult-filtering)
        "185.228.168.9",
        "185.228.169.9",
        "9.9.9.9",
        "149.112.112.112",
        // OpenDNS Unfiltered
        "208.67.222.222",
        "208.67.220.220",
        // AdGuard Unfiltered
        "94.140.14.14",
        "94.140.15.15",
        "94.140.14.140",
        "94.140.14.141",
        // Control D Unfiltered
        "76.76.2.0",
        "76.76.10.0",
        // Quad9 Alt
        "9.9.9.10",
        "9.9.9.11",
        "149.112.112.9",
        "149.112.112.10",
        "149.112.112.11",
        // Control D Unfiltered Alt
        "76.76.2.1",
        "76.76.10.1",
        "76.76.2.2",
        "76.76.10.2",
        // DNS.SB
        "185.222.222.222",
        "45.11.45.11",
        // Mullvad Unfiltered
        "194.242.2.2",
        // Yandex Unfiltered
        "77.88.8.8",
        "77.88.8.1",
        // Level3
        "4.2.2.1",
        "4.2.2.2"
    )

    internal val DNS_SINKHOLE_IPV6_ROUTES = listOf(
        "2001:4860:4860::8888",
        "2001:4860:4860::8844",
        "2606:4700:4700::1111",
        "2606:4700:4700::1001",
        // Cloudflare Security IPv6 (malware-only, non-adult-filtering)
        "2606:4700:4700::1112",
        "2606:4700:4700::1002",
        // CleanBrowsing Security IPv6 (malware-only, non-adult-filtering)
        "2a0d:2a00:1::2",
        "2a0d:2a00:2::2",
        // Quad9 IPv6
        "2620:fe::fe",
        "2620:fe::9",
        "2620:fe::fe:9",
        "2620:fe::10",
        "2620:fe::11",
        // OpenDNS Unfiltered IPv6
        "2620:119:35::35",
        "2620:119:53::53",
        // AdGuard Unfiltered IPv6
        "2a10:50c0::ad1:ff",
        "2a10:50c0::ad2:ff",
        "2a10:50c0::1:ff",
        "2a10:50c0::2:ff",
        // Control D Unfiltered IPv6
        "2606:1a40::",
        "2606:1a40:1::",
        "2606:1a40::1",
        "2606:1a40::2",
        // DNS.SB IPv6
        "2a09::",
        "2a11::",
        // Mullvad Unfiltered IPv6
        "2a07:e340::2",
        // Yandex Unfiltered IPv6
        "2a02:6b8::feed:0ff"
    )

    data class TunnelConfigResult(
        val builder: VpnService.Builder,
        val appliedBypassedPackages: Set<String>?,
        val hasIpv6: Boolean = false
    )

    internal fun shouldConfigureIpv6Tunnel(hasIpv6: Boolean): Boolean = hasIpv6

    fun prepareTunnelConfig(
        service: CurfewBlackholeVpnService,
        appContext: Context,
        targetMode: VpnMode,
        lastBypassedPackages: Set<String>?,
        linkFamilies: LinkIpFamilies = PhysicalNetworkResolver.detectActivePhysicalLinkFamilies(appContext)
    ): TunnelConfigResult {
        val sessionName = if (targetMode == VpnMode.CURFEW_BLACKHOLE) {
            service.getString(R.string.curfew_vpn_session_name)
        } else {
            service.getString(R.string.curfew_vpn_dns_filter_session)
        }

        val builder = service.createTunnelBuilder()
            .setSession(sessionName)
            .addAddress("10.255.255.1", 30)
            .setMtu(1500)
            .setBlocking(true)

        val hasIpv6: Boolean
        if (targetMode == VpnMode.DNS_FILTERING_ONLY) {
            hasIpv6 = shouldConfigureIpv6Tunnel(linkFamilies.hasIpv6)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                try {
                    PhysicalNetworkResolver.resolveActivePhysicalNetwork(appContext)?.let { activeNet ->
                        builder.setUnderlyingNetworks(arrayOf(activeNet))
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed setting underlying networks on VPN builder")
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val isMetered = resolveActiveNetworkMetered(appContext)
                builder.setMetered(isMetered)
            }
            configureDnsSinkholeRoutes(builder, hasIpv6)
        } else {
            hasIpv6 = true
            builder.addDnsServer("10.255.255.1")
            builder.addAddress("fd00::1", 126)
            builder.addDnsServer("fd00::1")
            builder.addRoute("0.0.0.0", 0)
            builder.addRoute("::", 0)
        }

        builder.addDisallowedApplication(service.packageName)

        var appliedBypassedPackages: Set<String>? = null
        if (targetMode == VpnMode.CURFEW_BLACKHOLE) {
            val baseBypassed = EffectiveRestrictionResolver.resolve(appContext).effectiveVpnBypassPackages
            val bankingBypassed = com.drmohammed.antiporn.banking.BankingVpnBypassManager.getActiveBypassPackagesSet(appContext)
            val bypassedPackages = baseBypassed + bankingBypassed
            appliedBypassedPackages = bypassedPackages
            syncAlwaysOnBlackhole(appContext, service.packageName, bypassedPackages, lastBypassedPackages)
            for (pkg in bypassedPackages) {
                if (pkg == service.packageName) continue
                try {
                    builder.addDisallowedApplication(pkg)
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed to bypass package $pkg from VPN")
                }
            }
        } else {
            syncAlwaysOnDnsMode(appContext, targetMode)
            val temporaryDnsBypassed = resolveExpectedDnsBypassPackages(appContext)
            appliedBypassedPackages = temporaryDnsBypassed
            for (captivePkg in CAPTIVE_PORTAL_LOGIN_PACKAGES) {
                try {
                    builder.addDisallowedApplication(captivePkg)
                } catch (_: PackageManager.NameNotFoundException) {
                    // Captive portal login app not installed on this OEM/ROM
                }
            }
            for (pkg in temporaryDnsBypassed) {
                if (pkg == service.packageName) continue
                try {
                    builder.addDisallowedApplication(pkg)
                    Timber.tag(TAG).i("Temporarily excluding package from DNS tunnel: $pkg")
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed to exclude package $pkg from DNS VPN")
                }
            }
        }

        return TunnelConfigResult(builder, appliedBypassedPackages, hasIpv6 = hasIpv6)
    }

    internal fun resolveExpectedDnsBypassPackages(appContext: Context): Set<String> =
        TelecomZeroRatedBypassManager.getActiveBypassPackagesSet(appContext) +
            com.drmohammed.antiporn.banking.BankingVpnBypassManager.getActiveBypassPackagesSet(appContext) +
            com.drmohammed.antiporn.shields.KspDnsBypassManager.getActiveBypassPackagesSet(appContext) +
            resolveAutomaticPureBankingDnsExclusions(appContext)

    internal fun resolveAutomaticPureBankingDnsExclusions(appContext: Context): Set<String> {
        val isEmergencyActive = try {
            EffectiveRestrictionResolver.resolve(appContext).activeFortress?.isEmergency == true
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving Emergency Fortress state; failing closed for automatic banking DNS exclusion")
            true
        }
        if (isEmergencyActive) return emptySet()

        val blacklistLower = try {
            PolicyRepository.getInstance(appContext)
                .getCurrentPolicy()
                .customBlacklistPackages
                .map { it.trim().lowercase() }
                .toSet()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading customBlacklistPackages; failing closed for automatic banking DNS exclusion")
            return emptySet()
        }

        return BankingAppRegistry.getInstalledPureBankingPackages(appContext)
            .filterTo(LinkedHashSet()) { pkg -> pkg.trim().lowercase() !in blacklistLower }
    }

    private fun resolveActiveNetworkMetered(appContext: Context): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val activeNet = PhysicalNetworkResolver.resolveActivePhysicalNetwork(cm)
        val activeCaps = if (activeNet != null) cm.getNetworkCapabilities(activeNet) else null
        return if (activeCaps != null) {
            !activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        } else {
            cm.isActiveNetworkMetered
        }
    }

    internal fun configureDnsSinkholeRoutes(builder: VpnService.Builder, hasIpv6: Boolean) {
        builder.addDnsServer("10.255.255.2")
        builder.addRoute("10.255.255.2", 32)
        for (ip in DNS_SINKHOLE_IPV4_ROUTES) {
            builder.addRoute(ip, 32)
        }

        if (!shouldConfigureIpv6Tunnel(hasIpv6)) {
            return
        }

        builder.addAddress("fd00::1", 126)
        builder.addDnsServer("fd00::2")
        builder.addRoute("fd00::2", 128)
        for (ip6 in DNS_SINKHOLE_IPV6_ROUTES) {
            builder.addRoute(ip6, 128)
        }
        // Note: Cloudflare Family IPv6 (2606:4700:4700::1113 / 1003) and CleanBrowsing Adult/Family
        // are intentionally omitted from TUN sinkholing to allow Android's Private DNS probe and
        // adult-filtering upstreams to operate cleanly.
    }

    private fun syncAlwaysOnBlackhole(
        appContext: Context,
        selfPackage: String,
        bypassedPackages: Set<String>,
        lastBypassedPackages: Set<String>?
    ) {
        if (ProtectionTransitionGuard.isTeardownInProgress || !SafeDpmGateway.isDeviceOwner(appContext)) return
        try {
            val alwaysOnPkg = SafeDpmGateway.getAlwaysOnVpnPackageBlocking(appContext, recordSuccess = false).getOrNull()
            val isLockdown = SafeDpmGateway.isAlwaysOnVpnLockdownEnabledBlocking(appContext, recordSuccess = false).getOrNull() == true
            if (alwaysOnPkg != selfPackage || !isLockdown || lastBypassedPackages != bypassedPackages) {
                val res = SafeDpmGateway.setAlwaysOnVpnPackageBlocking(
                    context = appContext,
                    vpnPackage = selfPackage,
                    lockdown = true,
                    bypassedPackages = bypassedPackages
                )
                if (res.isSuccess) {
                    AlwaysOnVpnPolicyBridge.updateCachedBypassedPackages(bypassedPackages)
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not update Always-On VPN lockdown bypassed packages")
        }
    }

    private fun syncAlwaysOnDnsMode(appContext: Context, targetMode: VpnMode) {
        if (ProtectionTransitionGuard.isTeardownInProgress || !SafeDpmGateway.isDeviceOwner(appContext)) return
        try {
            val alwaysOnPkg = SafeDpmGateway.getAlwaysOnVpnPackageBlocking(appContext, recordSuccess = false).getOrNull()
            val isLockdown = SafeDpmGateway.isAlwaysOnVpnLockdownEnabledBlocking(appContext, recordSuccess = false).getOrNull() == true
            val targetAlwaysOnPkg = CurfewVpnDnsBridge.resolveTargetAlwaysOnPackage(appContext, targetMode)
            if (alwaysOnPkg != targetAlwaysOnPkg || isLockdown) {
                val res = SafeDpmGateway.setAlwaysOnVpnPackageBlocking(
                    context = appContext,
                    vpnPackage = targetAlwaysOnPkg,
                    lockdown = false
                )
                if (res.isSuccess) {
                    AlwaysOnVpnPolicyBridge.updateCachedBypassedPackages(null)
                }
                Timber.tag(TAG).i("Always-On VPN configured to target=$targetAlwaysOnPkg with lockdown=false for daytime DNS mode")
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not configure Always-On VPN for daytime DNS mode")
        }
    }
}
