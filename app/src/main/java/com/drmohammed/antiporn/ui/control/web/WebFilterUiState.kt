package com.drmohammed.antiporn.ui.control.web

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.model.NewInstallFreezeMode
import com.drmohammed.antiporn.core.network.DnsFilteringValidator
import com.drmohammed.antiporn.core.network.dns.DnsPolicyEvaluator

enum class EngineMode {
    LIGHT_PRIVATE_DNS,
    LOCAL_VPN
}

enum class DnsPreset {
    CLOUDFLARE,
    ADGUARD,
    CONTROLD,
    CLEANBROWSING,
    CUSTOM
}

/**
 * Immutable UI state for Web Filter, DNS, and Browsing Restrictions.
 */
data class WebFilterUiState(
    val isRemote: Boolean = false,
    val isPreviewMode: Boolean = false,
    val wardId: String = "",
    val initialPolicy: DevicePolicyBundle = DevicePolicyBundle.defaultPolicy(),
    val dnsHost: String = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST,
    val isBlockExternalVpn: Boolean = true,
    val isIncognitoBlocked: Boolean = true,
    val isYouTubeRestricted: Boolean = false,
    val isForceGoogleSearchEnabled: Boolean = true,
    val isWhitelistOnlyMode: Boolean = false,
    val blockedUrls: Set<String> = emptySet(),
    val allowedUrls: Set<String> = emptySet(),
    val isFullSystemFiltering: Boolean = false,
    val isAdBlocking: Boolean = false,
    val isLocalVpnFallbackEnabled: Boolean = false,
    val isUnaffiliatedBlocked: Boolean = false,
    val canWriteSecureSettings: Boolean = false,
    val isSaving: Boolean = false,
    val isAdvancedExpanded: Boolean = false,
    val validatedCustomHosts: Set<String> = emptySet(),
    val unmanagedBrowserGuardConfig: com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserGuardConfig =
        com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserGuardConfig(),
    val newInstallFreezeConfig: NewInstallFreezeConfig = NewInstallFreezeConfig(),
    val guardianLockedTargets: Map<String, String> = emptyMap()
) {
    val isFreezeNewBrowsersEnabled: Boolean
        get() = when (newInstallFreezeConfig.mode) {
            NewInstallFreezeMode.ALL -> true
            NewInstallFreezeMode.CUSTOM -> newInstallFreezeConfig.freezeUnmanagedBrowsers
            NewInstallFreezeMode.OFF -> false
        }

    val isFreezeNewBrowsersLockedByAllMode: Boolean
        get() = newInstallFreezeConfig.mode == NewInstallFreezeMode.ALL

    val selectedDnsPreset: DnsPreset
        get() {
            val clean = dnsHost.trim().lowercase()
            return when (clean) {
                "",
                DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST.lowercase() -> DnsPreset.CLOUDFLARE
                DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST.lowercase() -> DnsPreset.ADGUARD
                DevicePolicyBundle.CONTROLD_NO_ADS_PORN_DNS_HOST.lowercase(),
                DevicePolicyBundle.CONTROLD_FAMILY_DNS_HOST.lowercase() -> DnsPreset.CONTROLD
                DevicePolicyBundle.CLEANBROWSING_FAMILY_DNS_HOST.lowercase() -> DnsPreset.CLEANBROWSING
                else -> DnsPreset.CUSTOM
            }
        }

    val showDnsAdblockBadge: Boolean
        get() = DnsFilteringValidator.isNativeAdBlockingPreset(dnsHost)

    val showBlockAdsToggle: Boolean
        get() = isFullSystemFiltering

    val needsLocalVpnForAdBlocking: Boolean
        get() = com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
            .requiresLocalVpnForAdBlocking(isAdBlocking, dnsHost, isFullSystemFiltering)

    val isLocalVpnNeeded: Boolean
        get() = isFullSystemFiltering || needsLocalVpnForAdBlocking

    val engineMode: EngineMode
        get() = if (isLocalVpnNeeded) EngineMode.LOCAL_VPN else EngineMode.LIGHT_PRIVATE_DNS

    val showWhitelistFullSystemWarning: Boolean
        get() = isWhitelistOnlyMode && isFullSystemFiltering

    val showUnaffiliatedLocalWarning: Boolean
        get() = !isRemote && isLocalVpnNeeded && isUnaffiliatedBlocked && !canWriteSecureSettings

    fun hasUnsavedChanges(): Boolean {
        val cleanInputDns = dnsHost.trim().ifBlank { DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST }
        val cleanInitialDns = initialPolicy.dnsHost.trim().ifBlank { DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST }
        val initialWasWhitelist = initialPolicy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY
        val initialBlockedUrls = if (initialPolicy.isTelegramWebBlocked) {
            initialPolicy.customBlockedUrls + (TELEGRAM_WEB_MIGRATION_DOMAINS - initialPolicy.customAllowedUrls)
        } else {
            initialPolicy.customBlockedUrls
        }
        val initialAdBlocking = initialPolicy.isFullSystemFilteringEnabled && initialPolicy.isAdBlockingEnabled
        return !cleanInputDns.equals(cleanInitialDns, ignoreCase = true) ||
            isIncognitoBlocked != initialPolicy.isIncognitoBlocked ||
            isYouTubeRestricted != initialPolicy.isYouTubeRestrictedModeEnabled ||
            isForceGoogleSearchEnabled != initialPolicy.isForceGoogleSearchEnabled ||
            isFullSystemFiltering != initialPolicy.isFullSystemFilteringEnabled ||
            isAdBlocking != initialAdBlocking ||
            isLocalVpnFallbackEnabled != initialPolicy.isLocalVpnFallbackEnabled ||
            isBlockExternalVpn != initialPolicy.isBlockExternalVpnEnabled ||
            isWhitelistOnlyMode != initialWasWhitelist ||
            blockedUrls != initialBlockedUrls ||
            allowedUrls != initialPolicy.customAllowedUrls ||
            unmanagedBrowserGuardConfig.normalized() != initialPolicy.unmanagedBrowserGuardConfig.normalized() ||
            newInstallFreezeConfig.normalized() != initialPolicy.effectiveNewInstallFreezeConfig().normalized() ||
            (isRemote && guardianLockedTargets != initialPolicy.guardianLockedTargets)
    }

    fun computeBrowserFilterMode(): Int = when {
        isWhitelistOnlyMode -> DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY
        isFullSystemFiltering || blockedUrls.isNotEmpty() || allowedUrls.isNotEmpty() ->
            DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST
        else -> DevicePolicyBundle.BROWSER_FILTER_OFF
    }

    companion object {
        val TELEGRAM_WEB_MIGRATION_DOMAINS: Set<String> = DnsPolicyEvaluator.TELEGRAM_WEB_DOMAINS

        fun fromPolicy(
            isRemote: Boolean,
            wardId: String,
            policy: DevicePolicyBundle
        ): WebFilterUiState {
            val migratedBlocked = if (policy.isTelegramWebBlocked) {
                policy.customBlockedUrls + (TELEGRAM_WEB_MIGRATION_DOMAINS - policy.customAllowedUrls)
            } else {
                policy.customBlockedUrls
            }
            return WebFilterUiState(
                isRemote = isRemote,
                wardId = wardId,
                initialPolicy = policy,
                dnsHost = policy.dnsHost,
                isBlockExternalVpn = policy.isBlockExternalVpnEnabled,
                isIncognitoBlocked = policy.isIncognitoBlocked,
                isYouTubeRestricted = policy.isYouTubeRestrictedModeEnabled,
                isForceGoogleSearchEnabled = policy.isForceGoogleSearchEnabled,
                isWhitelistOnlyMode = policy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
                blockedUrls = migratedBlocked,
                allowedUrls = policy.customAllowedUrls,
                isFullSystemFiltering = policy.isFullSystemFilteringEnabled,
                isAdBlocking = policy.isFullSystemFilteringEnabled && policy.isAdBlockingEnabled,
                isLocalVpnFallbackEnabled = policy.isLocalVpnFallbackEnabled,
                isAdvancedExpanded = policy.isFullSystemFilteringEnabled || policy.isLocalVpnFallbackEnabled,
                unmanagedBrowserGuardConfig = policy.unmanagedBrowserGuardConfig.normalized(),
                newInstallFreezeConfig = policy.effectiveNewInstallFreezeConfig().normalized(),
                guardianLockedTargets = policy.guardianLockedTargets
            )
        }
    }
}
