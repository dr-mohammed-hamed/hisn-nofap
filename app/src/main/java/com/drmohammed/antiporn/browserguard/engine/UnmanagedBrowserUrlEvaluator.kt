package com.drmohammed.antiporn.browserguard.engine

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.dns.DnsPolicyEvaluator
import com.drmohammed.antiporn.core.network.dns.DomainRuleMatcher
import com.drmohammed.antiporn.core.network.dns.WebProxyBypassRegistry
import com.drmohammed.antiporn.core.util.BrowserUrlSanitizer
import java.util.Locale

/**
 * Pure Kotlin URL host & path evaluator for unmanaged browsers when Local VPN filtering is disabled.
 * Mirrors the DNS/BrowserShield domain matching semantics without Android framework dependencies.
 */
class UnmanagedBrowserUrlEvaluator(policy: DevicePolicyBundle) {

    private data class PathBlockRule(
        val host: String,
        val pathPrefix: String,
        val isWildcardPrefix: Boolean
    )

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

    private val compiledBlockedPathRules: List<PathBlockRule> = buildList {
        val sources = policy.customBlockedUrls + WebProxyBypassRegistry.CHROMIUM_URL_BLOCKLIST_ENTRIES
        val seen = HashSet<PathBlockRule>()
        for (raw in sources) {
            val cleaned = stripUrlScheme(raw.trim().lowercase(Locale.ROOT))
            val slashIdx = cleaned.indexOfAny(charArrayOf('/', '\\'))
            if (slashIdx <= 0) continue
            val host = DomainRuleMatcher.extractHostForAllowlist(cleaned.substring(0, slashIdx))
            if (host.isBlank() || !host.contains('.')) continue
            val rawPath = cleaned.substring(slashIdx)
                .replace('\\', '/')
                .substringBefore('?')
                .substringBefore('#')
                .replace(MULTIPLE_SLASHES_REGEX, "/")
            val isWildcardPrefix = rawPath.endsWith('*') && !rawPath.endsWith("/*")
            val pathPrefix = rawPath.trimEnd('*', '/')
            if (pathPrefix.length <= 1) continue
            val rule = PathBlockRule(
                host = host,
                pathPrefix = pathPrefix,
                isWildcardPrefix = isWildcardPrefix
            )
            if (seen.add(rule)) add(rule)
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

    fun evaluate(urlOrHost: String): EvaluationResult {
        val cleaned = stripUrlScheme(urlOrHost.trim().lowercase(Locale.ROOT))
        val delimIdx = cleaned.indexOfAny(charArrayOf('/', '\\', '?', '#'))
        var hostPart = if (delimIdx >= 0) cleaned.substring(0, delimIdx) else cleaned
        if (hostPart.contains('@')) hostPart = hostPart.substringAfterLast('@')
        val portIdx = hostPart.indexOf(':')
        if (portIdx >= 0) hostPart = hostPart.substring(0, portIdx)
        hostPart = hostPart.removePrefix("www.").trimEnd('.')

        val pathPart = if (delimIdx >= 0 && (cleaned[delimIdx] == '/' || cleaned[delimIdx] == '\\')) {
            normalizePath(cleaned.substring(delimIdx))
        } else {
            ""
        }
        if (hostPart.isEmpty() || !hostPart.contains('.')) {
            return EvaluationResult.Allowed
        }
        if (isWhitelistOnly) {
            return if (!DomainRuleMatcher.isDomainBlockedCompiled(hostPart, compiledAllowedDomains)) {
                EvaluationResult.Blocked(hostPart)
            } else {
                EvaluationResult.Allowed
            }
        }
        if (DomainRuleMatcher.isDomainBlockedCompiled(hostPart, compiledBlockedDomains)) {
            return EvaluationResult.Blocked(hostPart)
        }
        if (pathPart.isNotEmpty()) {
            for (rule in compiledBlockedPathRules) {
                val hostMatches = hostPart == rule.host || hostPart.endsWith(".${rule.host}")
                if (!hostMatches) continue
                val pathMatches = if (rule.isWildcardPrefix) {
                    pathPart.startsWith(rule.pathPrefix)
                } else {
                    pathPart == rule.pathPrefix || pathPart.startsWith("${rule.pathPrefix}/")
                }
                if (pathMatches) {
                    return EvaluationResult.Blocked("${rule.host}${rule.pathPrefix}")
                }
            }
        }
        return EvaluationResult.Allowed
    }

    private fun stripUrlScheme(lowerValue: String): String =
        lowerValue
            .removePrefix("view-source:")
            .removePrefix("https://")
            .removePrefix("http://")

    private fun normalizePath(rawPath: String): String {
        val beforeQuery = rawPath
            .substringBefore('?')
            .substringBefore('#')
        val decoded = decodePercentEncodingSafe(beforeQuery).lowercase(Locale.ROOT)
        return decoded
            .replace('\\', '/')
            .replace(MULTIPLE_SLASHES_REGEX, "/")
            .trimEnd('/')
    }

    private fun decodePercentEncodingSafe(input: String): String {
        if ('%' !in input) return input
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (c == '%' && i + 2 < input.length) {
                val hi = hexValue(input[i + 1])
                val lo = hexValue(input[i + 2])
                if (hi >= 0 && lo >= 0) {
                    sb.append(((hi shl 4) or lo).toChar())
                    i += 3
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    companion object {
        private val MULTIPLE_SLASHES_REGEX = Regex("/+")
    }
}
