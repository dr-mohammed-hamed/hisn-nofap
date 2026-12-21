package com.drmohammed.antiporn.browserguard.engine

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.dns.DnsPolicyEvaluator
import com.drmohammed.antiporn.core.network.dns.DomainRuleMatcher
import com.drmohammed.antiporn.core.network.dns.WebProxyBypassRegistry
import com.drmohammed.antiporn.core.util.BrowserUrlSanitizer

/**
 * Pure Kotlin URL host evaluator for unmanaged browsers when Local VPN filtering is disabled.
 * Mirrors the DNS/BrowserShield domain matching semantics without Android framework dependencies.
 */
class UnmanagedBrowserUrlEvaluator(policy: DevicePolicyBundle) {

    sealed class EvaluationResult {
        object Allowed : EvaluationResult()
        data class Blocked(val matchedHost: String) : EvaluationResult()
    }

    private val isWhitelistOnly: Boolean =
        policy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY

    private val compiledBlockedDomains: Set<String> = buildSet {
        addAll(DomainRuleMatcher.compileEffectiveBlockedDomains(policy.customBlockedUrls))
        addAll(DomainRuleMatcher.compileEffectiveBlockedDomains(WebProxyBypassRegistry.WEB_PROXY_DOMAINS))
        if (policy.isTelegramWebBlocked) {
            addAll(DomainRuleMatcher.compileEffectiveBlockedDomains(DnsPolicyEvaluator.TELEGRAM_WEB_DOMAINS))
        }
    }

    private val compiledAllowedDomains: Set<String> = if (isWhitelistOnly) {
        buildSet {
            for (rule in policy.customAllowedUrls) {
                val host = DomainRuleMatcher.extractHostForAllowlist(rule)
                if (host.isNotBlank()) add(host)
            }
            for (rule in BrowserUrlSanitizer.CAPTIVE_PORTAL_EXEMPTIONS) {
                val host = DomainRuleMatcher.extractHostForAllowlist(rule)
                if (host.isNotBlank()) add(host)
            }
            for (rule in BrowserUrlSanitizer.EDUCATIONAL_DNS_DOMAINS) {
                val host = DomainRuleMatcher.extractHostForAllowlist(rule)
                if (host.isNotBlank()) add(host)
            }
        }
    } else {
        emptySet()
    }

    fun evaluate(host: String): EvaluationResult {
        val normalized = host.trim().lowercase().trimEnd('.')
        if (normalized.isEmpty() || !normalized.contains('.')) {
            return EvaluationResult.Allowed
        }
        if (isWhitelistOnly) {
            return if (!DomainRuleMatcher.isDomainBlockedCompiled(normalized, compiledAllowedDomains)) {
                EvaluationResult.Blocked(normalized)
            } else {
                EvaluationResult.Allowed
            }
        }
        val isBlocked = DomainRuleMatcher.isDomainBlockedCompiled(normalized, compiledBlockedDomains)
        return if (isBlocked) {
            EvaluationResult.Blocked(normalized)
        } else {
            EvaluationResult.Allowed
        }
    }
}
