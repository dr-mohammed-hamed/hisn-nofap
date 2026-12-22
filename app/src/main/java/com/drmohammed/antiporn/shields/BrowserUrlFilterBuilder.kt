package com.drmohammed.antiporn.shields

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.dns.DnsPolicyEvaluator
import com.drmohammed.antiporn.core.network.dns.WebProxyBypassRegistry
import com.drmohammed.antiporn.core.util.BrowserUrlSanitizer
import java.util.Locale

/**
 * Pure helper for building Chromium / Samsung Internet URLBlocklist and URLAllowlist arrays
 * while enforcing the platform 1,000-entry hard limit with deterministic priority ordering.
 */
internal object BrowserUrlFilterBuilder {

    const val MAX_CHROMIUM_URL_ENTRIES = 1_000
    const val MAX_WORD_SHIELD_CHROMIUM_DOMAINS = 200

    fun extractExplicitDomainsFromWordShield(policy: DevicePolicyBundle): List<String> {
        if (!policy.wordShieldConfig.isEffectivelyActive()) return emptyList()
        val result = LinkedHashSet<String>()
        for (raw in policy.wordShieldConfig.blockedWords) {
            if (result.size >= MAX_WORD_SHIELD_CHROMIUM_DOMAINS) break
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) continue
            if (trimmed.contains('*') || trimmed.contains('#') || !trimmed.contains('.')) continue

            val sanitized = BrowserUrlSanitizer.sanitize(trimmed) ?: continue
            if (sanitized.contains('*')) continue

            val hostPart = sanitized.substringBefore('/').substringBefore('?').substringBefore(':')
            val labels = hostPart.split('.')
            if (labels.size < 2) continue
            val tld = labels.last()
            if (tld.length < 2 || tld.none { it.isLetter() }) continue
            if (labels.all { label -> label.all { it.isDigit() } }) continue
            if (labels.all { it.length == 1 }) continue

            result.add(sanitized)
        }
        return result.toList()
    }

    fun isSamsungInternetPackage(packageName: String): Boolean {
        val lower = packageName.trim().lowercase()
        return lower == "com.sec.android.app.sbrowser" || lower.startsWith("com.sec.android.app.sbrowser.")
    }

    fun resolveUrlFilterLists(
        policy: DevicePolicyBundle,
        precomputedWordShieldDomains: List<String>? = null,
        isSamsungInternet: Boolean = false
    ): Pair<Array<String>, Array<String>> {
        if (policy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY) {
            val rawAllowed = policy.customAllowedUrls.map { BrowserUrlSanitizer.cleanForChromiumAllowlist(it) }
            val technicalHelpers = if (isSamsungInternet) {
                BrowserUrlSanitizer.SAMSUNG_INTERNET_HELPER_EXEMPTIONS
            } else {
                BrowserUrlSanitizer.TECHNICAL_HELPER_EXEMPTIONS
            }
            val blocklist = if (isSamsungInternet) {
                arrayOf("*", "internet://flags*")
            } else {
                arrayOf("*", "chrome://flags*")
            }
            val fullAllowlist = capWithPriority(
                technicalHelpers,
                BrowserUrlSanitizer.CAPTIVE_PORTAL_EXEMPTIONS,
                rawAllowed,
                BrowserUrlSanitizer.EDUCATIONAL_ALLOWLIST_RULES
            )
            return blocklist to fullAllowlist
        }
        val webProxyBlocked = WebProxyBypassRegistry.CHROMIUM_URL_BLOCKLIST_ENTRIES
        val telegramBlocked = if (policy.isTelegramWebBlocked) {
            DnsPolicyEvaluator.TELEGRAM_WEB_DOMAINS
        } else {
            emptySet()
        }
        val wordShieldDomains = precomputedWordShieldDomains ?: extractExplicitDomainsFromWordShield(policy)

        return when (policy.browserFilterMode) {
            DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST -> {
                val blocklist = capWithPriority(
                    telegramBlocked,
                    webProxyBlocked,
                    policy.customBlockedUrls,
                    wordShieldDomains
                )
                blocklist to emptyArray()
            }
            else -> {
                val blocklist = capWithPriority(
                    telegramBlocked,
                    webProxyBlocked,
                    wordShieldDomains
                )
                blocklist to emptyArray()
            }
        }
    }

    fun hasUrlFilterDrift(
        policy: DevicePolicyBundle,
        actualBlocklist: Array<String>?,
        actualAllowlist: Array<String>?,
        isSamsungInternet: Boolean = false,
        precomputedWordShieldDomains: List<String>? = null
    ): Boolean {
        val (expectedBlocklist, expectedAllowlist) = resolveUrlFilterLists(
            policy = policy,
            precomputedWordShieldDomains = precomputedWordShieldDomains,
            isSamsungInternet = isSamsungInternet
        )
        val actualBlockSet = actualBlocklist?.toSet() ?: emptySet()
        val actualAllowSet = actualAllowlist?.toSet() ?: emptySet()
        if (actualBlockSet != expectedBlocklist.toSet()) return true
        if (actualAllowSet != expectedAllowlist.toSet()) return true
        return false
    }

    private fun capWithPriority(vararg buckets: Collection<String>): Array<String> {
        val result = ArrayList<String>(MAX_CHROMIUM_URL_ENTRIES)
        val seenNormalized = HashSet<String>()
        for (bucket in buckets) {
            for (entry in bucket) {
                if (result.size >= MAX_CHROMIUM_URL_ENTRIES) return result.toTypedArray()
                val trimmed = entry.trim()
                if (trimmed.isNotEmpty() && seenNormalized.add(trimmed.lowercase(Locale.ROOT))) {
                    result.add(trimmed)
                }
            }
        }
        return result.toTypedArray()
    }
}
