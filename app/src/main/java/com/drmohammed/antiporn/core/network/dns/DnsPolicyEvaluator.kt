package com.drmohammed.antiporn.core.network.dns

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.util.BrowserUrlSanitizer

/**
 * Deterministic 6-tier security policy evaluator for local DNS inspection.
 *
 * Evaluation Hierarchy:
 * - Tier 0: Captive Portals & Google System Essentials (Always Pass).
 * - Tier 1: Unbypassable Adult Content (PornKeywordMatcher + BinaryDomainFilter PORN).
 *           Cannot be overridden by custom whitelists.
 * - Tier 2: Telegram Web Shield (t.me, web.telegram.org) when enabled.
 * - Tier 3: Custom Guardian/User Rules (Blocklist / Whitelist-only mode).
 * - Tier 4: Local Ads & Trackers Filter (BinaryDomainFilter ADS).
 * - Tier 5: Anti-Bypass DoH Canary, Apple Private Relay, & Web Proxy Portal blocking.
 * - Tier 6: YouTube Restricted Mode (SafeSearch VIP response) when enabled.
 */
object DnsPolicyEvaluator {

    sealed class PolicyAction {
        object Pass : PolicyAction()
        object BlockPorn : PolicyAction()
        object BlockAds : PolicyAction()
        object BlockTelegramWeb : PolicyAction()
        object BlockCustom : PolicyAction()
        object BlockDohBypass : PolicyAction()
        object BlockWebProxyBypass : PolicyAction()
        object SynthesizeYouTubeRestricted : PolicyAction()
        object SynthesizeGoogleSafeSearch : PolicyAction()
    }

    val TELEGRAM_WEB_DOMAINS: Set<String> = setOf(
        "telegram.org",
        "web.telegram.org",
        "webk.telegram.org",
        "webz.telegram.org",
        "t.me",
        "telegram.me",
        "telegram.dog",
        "telegra.ph",
        "graph.org",
        "telesco.pe"
    )

    val DOH_BYPASS_DOMAINS: Set<String> = setOf(
        "use-application-dns.net",
        "mask.icloud.com",
        "mask-h2.icloud.com",
        "dns.google",
        "dns.google.com",
        "cloudflare-dns.com",
        "one.one.one.one",
        "dns.quad9.net",
        "doh.opendns.com",
        "dns.adguard-dns.com",
        "dns.nextdns.io",
        "dns.mullvad.net",
        "doh.dns.sb",
        "_dns.resolver.arpa",
        "dns9.quad9.net",
        "dns10.quad9.net",
        "dns11.quad9.net",
        "doh.umbrella.com",
        "unfiltered.adguard-dns.com",
        "dns-unfiltered.adguard.com",
        "p0.freedns.controld.com",
        "p1.freedns.controld.com",
        "p2.freedns.controld.com",
        "uncensored.freedns.controld.com",
        "base.dns.mullvad.net",
        "doh.pub",
        "dns.alidns.com",
        "dns.switch.ch",
        "doh.applied-privacy.net",
        "dns.digitale-gesellschaft.ch",
        "common.dot.dns.yandex.net"
    )

    val YOUTUBE_DOMAINS: Set<String> = setOf(
        "www.youtube.com",
        "m.youtube.com",
        "youtubei.googleapis.com",
        "youtube.googleapis.com",
        "www.youtube-nocookie.com"
    )

    val CORE_GOOGLE_SYSTEM_DOMAINS: Set<String> = setOf(
        "mtalk.google.com",
        "fcm.googleapis.com",
        "firebaseinstallations.googleapis.com",
        "android.clients.google.com",
        "play.googleapis.com",
        "accounts.google.com",
        "clients3.google.com",
        "gstatic.com",
        "android.com"
    )

    val ESSENTIAL_DEEP_LINK_DOMAINS: Set<String> = setOf(
        "branch.io",
        "app.link",
        "adjust.com",
        "appsflyer.com",
        "kochava.com",
        "singular.net"
    )

    private val SANITIZED_TELEGRAM_WEB_DOMAINS: Set<String> =
        TELEGRAM_WEB_DOMAINS.mapNotNull { DnsPacketParser.sanitizeRule(it).takeIf { s -> s.contains('.') } }.toSet()

    private val SANITIZED_DOH_BYPASS_DOMAINS: Set<String> =
        DOH_BYPASS_DOMAINS.mapNotNull { DnsPacketParser.sanitizeRule(it).takeIf { s -> s.contains('.') } }.toSet()

    private val SANITIZED_ESSENTIAL_DEEP_LINK_DOMAINS: Set<String> =
        ESSENTIAL_DEEP_LINK_DOMAINS.mapNotNull { DnsPacketParser.sanitizeRule(it).takeIf { s -> s.contains('.') } }.toSet()

    /**
     * Evaluates a parsed DNS query against the active device policy bundle.
     */
    fun evaluate(
        query: DnsPacketParser.ParsedDnsQuery,
        policy: DevicePolicyBundle,
        compiledCustomBlocked: Set<String>
    ): PolicyAction {
        val qName = query.qName.trim().lowercase().trimEnd('.')

        // Tier 0: Captive Portals & Core OS Connectivity
        if (isCaptivePortalOrExempt(qName)) {
            return PolicyAction.Pass
        }

        // Hoist binary filter lookup once for Tier 1 (Porn) and Tier 4 (Ads)
        val binaryResult = BinaryDomainFilter.checkDomainWithSubdomains(qName)
        val normalizedPolicyDnsHost = policy.dnsHost.trim().lowercase().trimEnd('.')
        val isConfiguredPolicyDnsHost = normalizedPolicyDnsHost.isNotBlank() && qName == normalizedPolicyDnsHost

        // Tier 1: Unbypassable Adult Content (BinaryDomainFilter PORN is immutable;
        // PornKeywordMatcher overridable by explicit domain-level customAllowedUrls without skipping later tiers;
        // configured policy.dnsHost is exempt so supervised/custom DoT resolvers cannot self-block)
        if (!isConfiguredPolicyDnsHost && binaryResult == BinaryDomainFilter.FilterResult.BLOCKED_PORN) {
            if (isDomainInSanitizedSet(qName, SANITIZED_DOH_BYPASS_DOMAINS)) {
                return PolicyAction.BlockDohBypass
            }
            if (isDomainInSanitizedSet(qName, WebProxyBypassRegistry.SANITIZED_WEB_PROXY_DOMAINS)) {
                return PolicyAction.BlockWebProxyBypass
            }
            return PolicyAction.BlockPorn
        }
        if (!isConfiguredPolicyDnsHost &&
            PornKeywordMatcher.isAdultDomain(qName) &&
            !isDomainInSet(qName, policy.customAllowedUrls)
        ) {
            return PolicyAction.BlockPorn
        }

        // Tier 2: Telegram Web Shield
        if (policy.isTelegramWebBlocked && isDomainInSanitizedSet(qName, SANITIZED_TELEGRAM_WEB_DOMAINS)) {
            return PolicyAction.BlockTelegramWeb
        }

        // Tier 3: Guardian/User Custom Rules (strictly gated on full-system filtering; never short-circuit before Tiers 5 & 6)
        if (policy.isFullSystemFilteringEnabled) {
            when (policy.browserFilterMode) {
                DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY -> {
                    val isSystemExempt = isCoreGoogleSystemExempt(qName)
                    val isEducationalExempt = isEducationalDnsExempt(qName)
                    if (!isSystemExempt && !isEducationalExempt && !isDomainInSet(qName, policy.customAllowedUrls, isAllowlist = true)) {
                        return PolicyAction.BlockCustom
                    }
                }
                DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST -> {
                    if (DnsPacketParser.isDomainBlockedCompiled(qName, compiledCustomBlocked)) {
                        return PolicyAction.BlockCustom
                    }
                }
                DevicePolicyBundle.BROWSER_FILTER_OFF -> Unit
            }
        }

        // Tier 4: Local Ads & Trackers Filter (never short-circuit Pass before Tiers 5 & 6)
        if (policy.isFullSystemFilteringEnabled &&
            policy.isAdBlockingEnabled &&
            binaryResult == BinaryDomainFilter.FilterResult.BLOCKED_ADS
        ) {
            if (!isDomainInSanitizedSet(qName, SANITIZED_ESSENTIAL_DEEP_LINK_DOMAINS) &&
                !isDomainInSet(qName, policy.customAllowedUrls, isAllowlist = true)
            ) {
                return PolicyAction.BlockAds
            }
        }

        // Tier 5: Anti-Bypass DoH Canary, Encrypted Relay & Web Proxy Portal Blocking (exempt active supervisor policy.dnsHost)
        if (!isConfiguredPolicyDnsHost && isDomainInSanitizedSet(qName, SANITIZED_DOH_BYPASS_DOMAINS)) {
            return PolicyAction.BlockDohBypass
        }
        if (!isConfiguredPolicyDnsHost &&
            isDomainInSanitizedSet(qName, WebProxyBypassRegistry.SANITIZED_WEB_PROXY_DOMAINS)
        ) {
            return PolicyAction.BlockWebProxyBypass
        }

        // Tier 6: YouTube Restricted Mode & Google SafeSearch VIP Synthesis
        if (policy.isYouTubeRestrictedModeEnabled && isYouTubeRestrictedDomain(qName)) {
            return PolicyAction.SynthesizeYouTubeRestricted
        }
        if (isGoogleSafeSearchDomain(qName)) {
            return PolicyAction.SynthesizeGoogleSafeSearch
        }

        return PolicyAction.Pass
    }

    /**
     * Evaluates a CNAME target extracted from an upstream DNS answer against explicit block tiers ONLY:
     * - Tier 1: Porn (BinaryDomainFilter PORN + PornKeywordMatcher)
     * - Tier 2: Telegram Web Shield
     * - Tier 3: Custom Blocklist ONLY (NEVER `BROWSER_FILTER_WHITELIST_ONLY`, so CDN CNAMEs like
     *   CloudFront/Akamai/Fastly do not break allowlisted domains in Whitelist-Only mode)
     * - Tier 4: Ads & Trackers Filter
     * - Tier 5: DoH & Web Proxy Bypass Blocking
     *
     * Never returns Tier 6 SafeSearch/YouTube VIP synthesis actions.
     */
    fun evaluateCnameBlockOnly(
        cname: String,
        policy: DevicePolicyBundle,
        compiledCustomBlocked: Set<String>
    ): PolicyAction {
        val target = cname.trim().lowercase().trimEnd('.')
        if (target.isBlank()) return PolicyAction.Pass

        // Tier 0: Captive Portals & Core OS Connectivity
        if (isCaptivePortalOrExempt(target)) {
            return PolicyAction.Pass
        }

        val binaryResult = BinaryDomainFilter.checkDomainWithSubdomains(target)
        val normalizedPolicyDnsHost = policy.dnsHost.trim().lowercase().trimEnd('.')
        val isConfiguredPolicyDnsHost = normalizedPolicyDnsHost.isNotBlank() && target == normalizedPolicyDnsHost

        // Tier 1: Unbypassable Adult Content
        if (!isConfiguredPolicyDnsHost && binaryResult == BinaryDomainFilter.FilterResult.BLOCKED_PORN) {
            if (isDomainInSanitizedSet(target, SANITIZED_DOH_BYPASS_DOMAINS)) {
                return PolicyAction.BlockDohBypass
            }
            if (isDomainInSanitizedSet(target, WebProxyBypassRegistry.SANITIZED_WEB_PROXY_DOMAINS)) {
                return PolicyAction.BlockWebProxyBypass
            }
            return PolicyAction.BlockPorn
        }
        if (!isConfiguredPolicyDnsHost &&
            PornKeywordMatcher.isAdultDomain(target) &&
            !isDomainInSet(target, policy.customAllowedUrls)
        ) {
            return PolicyAction.BlockPorn
        }

        // Tier 2: Telegram Web Shield
        if (policy.isTelegramWebBlocked && isDomainInSanitizedSet(target, SANITIZED_TELEGRAM_WEB_DOMAINS)) {
            return PolicyAction.BlockTelegramWeb
        }

        // Tier 3: Custom Blocklist ONLY (explicitly skip BROWSER_FILTER_WHITELIST_ONLY)
        if (policy.isFullSystemFilteringEnabled &&
            policy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST &&
            DnsPacketParser.isDomainBlockedCompiled(target, compiledCustomBlocked)
        ) {
            return PolicyAction.BlockCustom
        }

        // Tier 4: Local Ads & Trackers Filter
        if (policy.isFullSystemFilteringEnabled &&
            policy.isAdBlockingEnabled &&
            binaryResult == BinaryDomainFilter.FilterResult.BLOCKED_ADS
        ) {
            if (!isDomainInSanitizedSet(target, SANITIZED_ESSENTIAL_DEEP_LINK_DOMAINS) &&
                !isDomainInSet(target, policy.customAllowedUrls, isAllowlist = true)
            ) {
                return PolicyAction.BlockAds
            }
        }

        // Tier 5: Anti-Bypass DoH Canary, Encrypted Relay & Web Proxy Portal Blocking
        if (!isConfiguredPolicyDnsHost && isDomainInSanitizedSet(target, SANITIZED_DOH_BYPASS_DOMAINS)) {
            return PolicyAction.BlockDohBypass
        }
        if (!isConfiguredPolicyDnsHost &&
            isDomainInSanitizedSet(target, WebProxyBypassRegistry.SANITIZED_WEB_PROXY_DOMAINS)
        ) {
            return PolicyAction.BlockWebProxyBypass
        }

        return PolicyAction.Pass
    }

    private val CORE_CONNECTIVITY_PROBES: Set<String> = setOf(
        "connectivitycheck.gstatic.com",
        "connectivitycheck.android.com",
        "clients3.google.com",
        "captive.apple.com",
        "msftconnecttest.com"
    )

    private fun isCoreGoogleSystemExempt(qName: String): Boolean {
        for (domain in CORE_GOOGLE_SYSTEM_DOMAINS) {
            if (qName == domain || qName.endsWith(".$domain")) {
                return true
            }
        }
        return false
    }

    private fun isEducationalDnsExempt(qName: String): Boolean {
        for (domain in BrowserUrlSanitizer.EDUCATIONAL_DNS_DOMAINS) {
            if (qName == domain || qName.endsWith(".$domain")) {
                return true
            }
        }
        return false
    }

    private val GOOGLE_SAFESEARCH_DOMAIN_REGEX =
        Regex("""^((www|images|encrypted|ipv6)\.)?google\.(com|cat|[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})$""")

    private fun isYouTubeRestrictedDomain(qName: String): Boolean {
        if (YOUTUBE_DOMAINS.contains(qName)) return true
        for (target in YOUTUBE_DOMAINS) {
            if (qName.endsWith(".$target")) {
                return true
            }
        }
        return false
    }

    internal fun isGoogleSafeSearchDomain(qName: String): Boolean {
        return GOOGLE_SAFESEARCH_DOMAIN_REGEX.matches(qName)
    }

    private fun isCaptivePortalOrExempt(qName: String): Boolean {
        if (CORE_CONNECTIVITY_PROBES.contains(qName)) return true
        for (exempt in BrowserUrlSanitizer.CAPTIVE_PORTAL_EXEMPTIONS) {
            if (qName == exempt || qName.endsWith(".$exempt")) {
                return true
            }
        }
        return false
    }

    private fun isDomainInSanitizedSet(normalizedQName: String, sanitizedSet: Set<String>): Boolean {
        if (sanitizedSet.isEmpty()) return false
        val noWwwQuery = if (normalizedQName.startsWith("www.") && normalizedQName.removePrefix("www.").contains('.')) {
            normalizedQName.removePrefix("www.")
        } else {
            normalizedQName
        }
        if (sanitizedSet.contains(normalizedQName) || sanitizedSet.contains(noWwwQuery)) {
            return true
        }
        var dotIndex = noWwwQuery.indexOf('.')
        while (dotIndex != -1 && dotIndex < noWwwQuery.length - 1) {
            if (sanitizedSet.contains(noWwwQuery.substring(dotIndex + 1))) {
                return true
            }
            dotIndex = noWwwQuery.indexOf('.', dotIndex + 1)
        }
        return false
    }

    private fun isDomainInSet(qName: String, domainSet: Set<String>, isAllowlist: Boolean = false): Boolean {
        if (domainSet.isEmpty()) return false
        val normalizedQName = qName.trim().lowercase().trimEnd('.')
        val noWwwQuery = if (normalizedQName.startsWith("www.") && normalizedQName.removePrefix("www.").contains('.')) {
            normalizedQName.removePrefix("www.")
        } else {
            normalizedQName
        }

        for (target in domainSet) {
            val cleanTarget = if (isAllowlist) {
                DnsPacketParser.extractHostForAllowlist(target)
            } else {
                DnsPacketParser.sanitizeRule(target)
            }
            if (cleanTarget.isBlank() || !cleanTarget.contains('.')) continue

            if (normalizedQName == cleanTarget || normalizedQName.endsWith(".$cleanTarget")) {
                return true
            }
            if (noWwwQuery == cleanTarget || noWwwQuery.endsWith(".$cleanTarget")) {
                return true
            }
        }
        return false
    }
}
