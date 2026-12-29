package com.drmohammed.antiporn.curfew

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build
import android.os.Looper
import androidx.annotation.RequiresApi
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.core.model.ShieldResult
import com.drmohammed.antiporn.core.network.PhysicalNetworkResolver
import com.drmohammed.antiporn.core.network.dns.DnsResilienceManager
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber

/**
 * Coordinates Always-On VPN lockdown, local DNS filtering VPN activation/teardown,
 * and opportunistic Private DNS synchronization.
 */
internal object AlwaysOnVpnPolicyBridge {

    private const val TAG = "AntiPorn_VpnPolicyBridge"

    @Volatile
    private var lastAppliedBypassedPackages: Set<String>? = null

    internal fun updateCachedBypassedPackages(bypassedPackages: Set<String>?) {
        lastAppliedBypassedPackages = bypassedPackages
    }

    fun restoreDnsShieldOnCurfewRelease(context: Context): Boolean {
        if (!SafeDpmGateway.isDeviceOwner(context)) return true
        val result = SafeDpmGateway.executeRawBlocking(
            context = context,
            tag = BlackBoxRecorder.TAG_SHIELD,
            actionName = "restoreDnsShieldOnCurfewRelease"
        ) { dpm, admin ->
            DnsShield.apply(context, dpm, admin)
        }
        return result.getOrNull()?.success == true
    }

    fun ensureOpportunisticDnsForLocalVpn(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        if (!SafeDpmGateway.isDeviceOwner(context)) return false
        return ensureOpportunisticDnsForLocalVpnInternal(context)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun ensureOpportunisticDnsForLocalVpnInternal(context: Context): Boolean {
        var dpmOk = true
        val dpmMode = PrivateDnsSettingsBridge.readDpmPrivateDnsMode(context)
        if (dpmMode != DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC) {
            ProtectionTransitionGuard.markInternalDnsMutation()
            val dpmRes = SafeDpmGateway.setGlobalPrivateDnsOpportunisticBlocking(context, BlackBoxRecorder.TAG_SHIELD)
            if (PrivateDnsSettingsBridge.isUnaffiliatedUsersException(dpmRes)) {
                PrivateDnsSettingsBridge.updatePrivateDnsBlockedByUnaffiliatedUsers(context, true)
                BlackBoxRecorder.recordShield(context, DnsShield.id, false, "setGlobalPrivateDnsOpportunistic blocked: unaffiliated users")
            } else if (dpmRes.isSuccess) {
                PrivateDnsSettingsBridge.updatePrivateDnsBlockedByUnaffiliatedUsers(context, false)
            }
            if (!dpmRes.isSuccess || dpmRes.getOrNull() != DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR) {
                dpmOk = false
                Timber.tag(TAG).w("SafeDpmGateway setGlobalPrivateDnsOpportunisticBlocking failed")
            }
        }
        val globalMode = PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_mode")
        if (!dpmOk || globalMode == "hostname") {
            ProtectionTransitionGuard.markInternalDnsMutation()
            try {
                if (PrivateDnsSettingsBridge.writePrivateDnsAtomic(context, "opportunistic", "")) {
                    PrivateDnsSettingsBridge.directGlobalWriteDenied = false
                }
            } catch (e: SecurityException) {
                PrivateDnsSettingsBridge.directGlobalWriteDenied = true
                Timber.tag(TAG).w(e, "Best-effort Settings.Global opportunistic fallback blocked by SecurityException")
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Could not write Settings.Global opportunistic mode for Local VPN")
            }
        }
        PrivateDnsSettingsBridge.lockDnsAndNetworkRestrictions(context)
        CurfewConfig.setPendingDpmPrivateDnsSync(context, false)
        return PrivateDnsSettingsBridge.isLocalVpnDnsStateConsistent(
            dpmMode = PrivateDnsSettingsBridge.readDpmPrivateDnsMode(context),
            globalMode = PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_mode"),
            globalHost = PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_specifier"),
            isUnaffiliatedBlocked = PrivateDnsSettingsBridge.isPrivateDnsBlockedByUnaffiliatedUsers(context),
            approvedPolicyHost = PrivateDnsSettingsBridge.readApprovedPolicyDnsHost(context)
        )
    }

    fun ensureBlackholeVpnActive(context: Context, alwaysOnPkg: String?, isLockdown: Boolean): Pair<Boolean, Boolean> {
        var changed = false
        var dpmOk = true
        try {
            val bypassedPackages = EffectiveRestrictionResolver.resolve(context).effectiveVpnBypassPackages +
                com.drmohammed.antiporn.banking.BankingVpnBypassManager.getActiveBypassPackagesSet(context)
            val bypassChanged = lastAppliedBypassedPackages != bypassedPackages
            if (alwaysOnPkg != context.packageName || !isLockdown || bypassChanged) {
                val res = SafeDpmGateway.setAlwaysOnVpnPackageBlocking(context, context.packageName, true, bypassedPackages)
                if (res.isSuccess) {
                    lastAppliedBypassedPackages = bypassedPackages
                    Timber.tag(TAG).i("Always-on Blackhole VPN configured (bypassCount=${bypassedPackages.size})")
                    changed = true
                } else {
                    dpmOk = false
                    Timber.tag(TAG).e("Failed configuring Always-On Blackhole VPN via SafeDpmGateway")
                }
            }
            if (dpmOk || AlwaysOnVpnConsentHelper.isVpnConsentGranted(context)) {
                if (!CurfewBlackholeVpnService.isServiceOrTunnelActive() ||
                    CurfewBlackholeVpnService.currentMode != CurfewBlackholeVpnService.VpnMode.CURFEW_BLACKHOLE
                ) {
                    CurfewBlackholeVpnService.start(context)
                    changed = true
                } else if (bypassChanged) {
                    CurfewBlackholeVpnService.syncPolicy(context)
                    changed = true
                }
            } else {
                dpmOk = false
                Timber.tag(TAG).w("Skipping Blackhole VPN start: Always-On failed & consent missing")
            }
            if (AlwaysOnVpnConsentHelper.waitForAndVerifyVpnReady(context, CurfewBlackholeVpnService.VpnMode.CURFEW_BLACKHOLE)) {
                if (!ensureOpportunisticDnsForLocalVpn(context)) {
                    dpmOk = false
                    Timber.tag(TAG).w("Failed ensuring opportunistic DNS while activating Blackhole VPN")
                }
            } else {
                dpmOk = false
                Timber.tag(TAG).w("Blackhole VPN consent or TUN not ready; skipping opportunistic downgrade")
            }
        } catch (e: Exception) {
            dpmOk = false
            Timber.tag(TAG).e(e, "Error configuring Always-On Blackhole VPN")
        }
        return changed to dpmOk
    }

    internal fun computeMergedLockdownBypassPackages(
        baseBypassed: Set<String>,
        bankingBypassed: Set<String>
    ): Set<String> = baseBypassed + bankingBypassed

    fun syncLockdownAllowlistForBankingBypass(context: Context): Boolean {
        if (ProtectionTransitionGuard.isTeardownInProgress || !SafeDpmGateway.isDeviceOwner(context)) return false
        val isLockdown = SafeDpmGateway.isAlwaysOnVpnLockdownEnabledBlocking(context, recordSuccess = false).getOrNull() == true
        if (!isLockdown) return true
        val alwaysOnPkg = SafeDpmGateway.getAlwaysOnVpnPackageBlocking(context, recordSuccess = false).getOrNull() ?: return false
        val mergedBypass = computeMergedLockdownBypassPackages(
            EffectiveRestrictionResolver.resolve(context).effectiveVpnBypassPackages,
            com.drmohammed.antiporn.banking.BankingVpnBypassManager.getActiveBypassPackagesSet(context)
        )
        if (lastAppliedBypassedPackages == mergedBypass) return true
        val res = SafeDpmGateway.setAlwaysOnVpnPackageBlocking(
            context = context,
            vpnPackage = alwaysOnPkg,
            lockdown = true,
            bypassedPackages = mergedBypass
        )
        if (res.isSuccess) {
            lastAppliedBypassedPackages = mergedBypass
        }
        return res.isSuccess
    }

    fun applyLocalVpnDnsPolicy(
        context: Context,
        shieldId: String,
        targetHost: String,
        requiredMode: CurfewBlackholeVpnService.VpnMode,
        allowStandaloneFallback: Boolean
    ): ShieldResult {
        if (!AlwaysOnVpnConsentHelper.isVpnConsentGranted(context) && SafeDpmGateway.isDeviceOwner(context)) {
            val lockdown = requiredMode == CurfewBlackholeVpnService.VpnMode.CURFEW_BLACKHOLE
            val bypassed = if (lockdown) {
                EffectiveRestrictionResolver.resolve(context).effectiveVpnBypassPackages +
                    com.drmohammed.antiporn.banking.BankingVpnBypassManager.getActiveBypassPackagesSet(context)
            } else {
                null
            }
            AlwaysOnVpnConsentHelper.resolveTargetAlwaysOnPackage(context, requiredMode)?.let { targetPkg ->
                val currentPkg = SafeDpmGateway.getAlwaysOnVpnPackageBlocking(context, recordSuccess = false).getOrNull()
                val currentLockdown = SafeDpmGateway.isAlwaysOnVpnLockdownEnabledBlocking(context, recordSuccess = false).getOrNull() == true
                if (currentPkg != targetPkg || currentLockdown != lockdown || (lockdown && lastAppliedBypassedPackages != bypassed)) {
                    val res = SafeDpmGateway.setAlwaysOnVpnPackageBlocking(context, targetPkg, lockdown, bypassed)
                    if (res.isSuccess) {
                        updateCachedBypassedPackages(if (lockdown) bypassed else null)
                    }
                }
            }
        }
        if (!AlwaysOnVpnConsentHelper.isVpnConsentGranted(context)) {
            Timber.tag(TAG).w("VpnService.prepare returned non-null; preserving standalone DoT")
            if (allowStandaloneFallback &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !DnsResilienceManager.isExhaustedDotOnNetwork(context)
            ) {
                StandaloneDotEnforcer.applyStandaloneDot(context, targetHost)
            }
            PrivateDnsSettingsBridge.lockDnsAndNetworkRestrictions(context)
            val message = if (AlwaysOnVpnConsentHelper.needsManualEmergencyVpnConsent(context)) {
                context.getString(R.string.shield_dns_emergency_vpn_needs_consent)
            } else {
                context.getString(R.string.card_dns_inactive)
            }
            return ShieldResult(shieldId, false, message, CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_FAILURE_SETTING)
        }

        try {
            CurfewBlackholeVpnService.syncPolicy(context)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to sync Unified VPN policy from DnsShield")
        }

        if (!AlwaysOnVpnConsentHelper.waitForAndVerifyVpnReady(context, requiredMode)) {
            Timber.tag(TAG).w("VPN TUN verification failed; preserving standalone DoT")
            if (allowStandaloneFallback &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !DnsResilienceManager.isLocalVpnFallbackActive() &&
                !DnsResilienceManager.isExhaustedDotOnNetwork(context)
            ) {
                StandaloneDotEnforcer.applyStandaloneDot(context, targetHost)
            }
            PrivateDnsSettingsBridge.lockDnsAndNetworkRestrictions(context)
            return ShieldResult(shieldId, false, context.getString(R.string.card_dns_inactive), CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_FAILURE_SETTING)
        }

        val opportunisticOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ensureOpportunisticDnsForLocalVpnInternal(context)
        } else {
            PrivateDnsSettingsBridge.lockDnsAndNetworkRestrictions(context)
            true
        }
        if (opportunisticOk) {
            val currentGlobalMode = PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_mode")
            val currentGlobalHost = PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_specifier")
            val unaffiliatedBlocked = PrivateDnsSettingsBridge.isPrivateDnsBlockedByUnaffiliatedUsers(context)
            val approvedHost = PrivateDnsSettingsBridge.readApprovedPolicyDnsHost(context)
            val isUnaffiliatedFallback = unaffiliatedBlocked && currentGlobalMode == "hostname" &&
                PrivateDnsSettingsBridge.hasActiveVerifiedFamilyDns(currentGlobalMode, currentGlobalHost, approvedHost)
            val message = when {
                isUnaffiliatedFallback -> context.getString(R.string.shield_dns_local_filter_unaffiliated_notice, currentGlobalHost ?: DnsShield.DEFAULT_DNS_HOST)
                unaffiliatedBlocked -> context.getString(
                    R.string.shield_dns_emergency_vpn_active_notice,
                    SecondaryProfileDetector.formatClonedAppsSummary(context) ?: context.getString(R.string.shield_dns_cloned_app_default)
                )
                DnsResilienceManager.isLocalVpnFallbackActive() -> context.getString(R.string.shield_dns_resilience_doh_active)
                else -> context.getString(R.string.shield_dns_local_filter_active)
            }
            return ShieldResult(shieldId, true, message, CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR)
        }

        val unaffiliatedBlocked = PrivateDnsSettingsBridge.isPrivateDnsBlockedByUnaffiliatedUsers(context)
        val blockingHost = PrivateDnsSettingsBridge.getBlockingNonFamilyPrivateDnsHost(context)
        if (unaffiliatedBlocked && blockingHost != null) {
            val effectiveProfile = EffectiveRestrictionResolver.resolve(context)
            if (requiredMode == CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY &&
                !effectiveProfile.isBlockActive
            ) {
                if (CurfewBlackholeVpnService.isServiceOrTunnelActive() &&
                    CurfewBlackholeVpnService.currentMode == CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY
                ) {
                    CurfewBlackholeVpnService.forceReleaseVpnAndAwait(context, 1500L)
                }
                if (SafeDpmGateway.getAlwaysOnVpnPackageBlocking(context, recordSuccess = false).getOrNull() == context.packageName) {
                    SafeDpmGateway.setAlwaysOnVpnPackageBlocking(context, null, false)
                }
            }
            val cloneSummary = SecondaryProfileDetector.formatClonedAppsSummary(context) ?: context.getString(R.string.shield_dns_cloned_app_default)
            return ShieldResult(
                shieldId,
                false,
                context.getString(R.string.shield_dns_unaffiliated_hostile_dns_error, blockingHost, cloneSummary),
                CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_FAILURE_SETTING
            )
        }
        return ShieldResult(shieldId, false, context.getString(R.string.card_dns_inactive), CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_FAILURE_SETTING)
    }

    internal fun releaseLocalDnsAfterStrictReady(
        stillRequired: () -> Boolean,
        prepare: () -> Boolean,
        strictReady: () -> Boolean,
        clearOwnAlwaysOn: () -> Boolean,
        release: () -> Boolean,
        onVerificationFailedAfterRelease: () -> Unit = {}
    ): Boolean {
        if (!stillRequired() || !prepare() || !stillRequired() || !strictReady()) return false
        if (!clearOwnAlwaysOn() || !stillRequired() || !strictReady()) return false
        if (!release()) return false
        if (stillRequired() && strictReady()) return true
        onVerificationFailedAfterRelease()
        return false
    }

    private fun handOverLocalDns(context: Context): Boolean {
        val target = DnsShield.getEffectiveDnsHost(context)
        if (target.isBlank()) return false
        fun strictReady() =
            PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_mode") == "hostname" &&
                PrivateDnsSettingsBridge.readGlobalSetting(context, "private_dns_specifier")
                    ?.equals(target, ignoreCase = true) == true
        val released = releaseLocalDnsAfterStrictReady(
            stillRequired = {
                !ProtectionTransitionGuard.isTeardownInProgress &&
                    !DnsResilienceManager.isLocalVpnDohResilienceActiveForBlocked853() &&
                    CurfewBlackholeVpnService.evaluateRequiredMode(
                        context, CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY
                    ) == CurfewBlackholeVpnService.VpnMode.IDLE &&
                    DnsShield.getEffectiveDnsHost(context).equals(target, ignoreCase = true)
            },
            prepare = {
                StandaloneDotEnforcer.preArmStandaloneDotFailClosed(context, target) ||
                    restoreDnsShieldOnCurfewRelease(context)
            },
            strictReady = ::strictReady,
            clearOwnAlwaysOn = {
                val current = SafeDpmGateway.getAlwaysOnVpnPackageBlocking(context, recordSuccess = false)
                current.isSuccess && (current.getOrNull() != context.packageName ||
                    SafeDpmGateway.setAlwaysOnVpnPackageBlocking(context, null, false).isSuccess)
            },
            release = { CurfewBlackholeVpnService.forceReleaseVpnAndAwait(context, 2000L) },
            onVerificationFailedAfterRelease = {
                if (!ProtectionTransitionGuard.isTeardownInProgress) {
                    CurfewConfig.setDnsRestorePending(context, true)
                    com.drmohammed.antiporn.watchdog.ProtectionWatchdogRuntime.scheduleCheck()
                }
            }
        )
        if (!released) return false
        val restored = restoreDnsShieldOnCurfewRelease(context) && strictReady()
        if (!restored) CurfewConfig.setDnsRestorePending(context, true)
        return restored
    }

    fun reconcileNonBlackholeVpnAndDns(
        context: Context,
        requiredMode: CurfewBlackholeVpnService.VpnMode,
        alwaysOnPkg: String?,
        isLockdown: Boolean
    ): Boolean {
        return try {
            if (requiredMode == CurfewBlackholeVpnService.VpnMode.CURFEW_BLACKHOLE ||
                ProtectionTransitionGuard.isTeardownInProgress) return false
            var allOk = true
            lastAppliedBypassedPackages = null
            if (requiredMode == CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY) {
                val targetAlwaysOnPkg = AlwaysOnVpnConsentHelper.resolveTargetAlwaysOnPackage(context, requiredMode)
                if (alwaysOnPkg != targetAlwaysOnPkg || isLockdown) {
                    val vpnRes = SafeDpmGateway.setAlwaysOnVpnPackageBlocking(context, targetAlwaysOnPkg, false)
                    if (!vpnRes.isSuccess) {
                        Timber.tag(TAG).e("Failed configuring Always-on VPN (target=$targetAlwaysOnPkg)")
                        allOk = false
                    } else {
                        Timber.tag(TAG).i("Always-on VPN configured to target=$targetAlwaysOnPkg (lockdown=false)")
                    }
                }
                CurfewBlackholeVpnService.syncPolicy(context)
                if (!AlwaysOnVpnConsentHelper.waitForAndVerifyVpnReady(context, requiredMode)) {
                    allOk = false
                } else if (!DnsShieldPolicyEvaluator.isLocalVpnDnsModeHealthy(context) && !ensureOpportunisticDnsForLocalVpn(context)) {
                    allOk = false
                    if (PrivateDnsSettingsBridge.hasUnclearableHostilePrivateDns(context)) {
                        CurfewBlackholeVpnService.forceReleaseVpnAndAwait(context, 1500L)
                        if (alwaysOnPkg == context.packageName || targetAlwaysOnPkg == context.packageName) {
                            SafeDpmGateway.setAlwaysOnVpnPackageBlocking(context, null, false)
                            lastAppliedBypassedPackages = null
                        }
                    }
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                CurfewBlackholeVpnService.currentMode == CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY &&
                CurfewBlackholeVpnService.isServiceOrTunnelActive() && SafeDpmGateway.isDeviceOwner(context)
            ) {
                return handOverLocalDns(context)
            } else {
                if (alwaysOnPkg == context.packageName || (alwaysOnPkg == null && isLockdown)) {
                    val vpnRes = SafeDpmGateway.setAlwaysOnVpnPackageBlocking(context, null, false)
                    if (!vpnRes.isSuccess) {
                        Timber.tag(TAG).e("Failed clearing Always-on Blackhole VPN via SafeDpmGateway")
                        allOk = false
                    } else {
                        lastAppliedBypassedPackages = null
                        Timber.tag(TAG).i("Always-on Blackhole VPN released via SafeDpmGateway")
                    }
                }
                var vpnWasTornDown = false
                if (CurfewBlackholeVpnService.isServiceOrTunnelActive()) {
                    if (!CurfewBlackholeVpnService.forceReleaseVpnAndAwait(context, 2000L)) return false
                    vpnWasTornDown = true
                }
                if (vpnWasTornDown || !DnsShieldPolicyEvaluator.isStandaloneDnsShieldActive(context)) {
                    var restored = restoreDnsShieldOnCurfewRelease(context)
                    if (!restored) {
                        val targetHost = DnsShield.getEffectiveDnsHost(context)
                        if (!DnsResilienceManager.isLocalVpnDohResilienceActiveForBlocked853()) {
                            val preArmed = StandaloneDotEnforcer.preArmStandaloneDotFailClosed(context, targetHost)
                            if (preArmed) {
                                Timber.tag(TAG).i("Post-curfew DPM DNS deferred; fail-closed Settings.Global pre-armed to $targetHost")
                                CurfewConfig.setDnsRestorePending(context, true)
                                restored = true
                            }
                        }
                    }
                    if (!restored) {
                        allOk = false
                    }
                }
            }
            Timber.tag(TAG).i("VPN Blackhole is disabled and network is released (ok=$allOk).")
            allOk
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error releasing Always-On Blackhole VPN")
            false
        }
    }

    fun isBlackholeVpnLockdownEnforced(context: Context): Boolean = try {
        val currentPkg = SafeDpmGateway.getAlwaysOnVpnPackageBlocking(context, tag = BlackBoxRecorder.TAG_SHIELD, recordSuccess = false).getOrNull()
        val isLockdown = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            SafeDpmGateway.isAlwaysOnVpnLockdownEnabledBlocking(context, tag = BlackBoxRecorder.TAG_SHIELD, recordSuccess = false).getOrNull() ?: false
        } else true
        currentPkg == context.packageName && isLockdown
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "Failed querying always-on VPN package during curfew check")
        false
    }

    fun isLingeringVpnLockdownPresent(context: Context): Boolean = try {
        val isBlackholeRunning = CurfewBlackholeVpnService.isServiceOrTunnelActive() &&
            CurfewBlackholeVpnService.currentMode == CurfewBlackholeVpnService.VpnMode.CURFEW_BLACKHOLE
        val currentPkg = SafeDpmGateway.getAlwaysOnVpnPackageBlocking(context, tag = BlackBoxRecorder.TAG_SHIELD, recordSuccess = false).getOrNull()
        val isVpnLingeringWhenIdle = CurfewBlackholeVpnService.evaluateRequiredMode(context) == CurfewBlackholeVpnService.VpnMode.IDLE &&
            currentPkg == context.packageName
        val isLockdownActive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            SafeDpmGateway.isAlwaysOnVpnLockdownEnabledBlocking(context, tag = BlackBoxRecorder.TAG_SHIELD, recordSuccess = false).getOrNull() ?: false
        } else false
        isBlackholeRunning || isVpnLingeringWhenIdle || isLockdownActive
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "Failed querying always-on VPN lockdown during release check")
        false
    }
}
