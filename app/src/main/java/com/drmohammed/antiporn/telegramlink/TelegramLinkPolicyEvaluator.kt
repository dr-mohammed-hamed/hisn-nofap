package com.drmohammed.antiporn.telegramlink

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import java.util.Locale

/**
 * Evaluates whether scoped Telegram link redirection (`t.me`, `telegram.me`, `telegram.dog`)
 * should be active for the current [DevicePolicyBundle].
 */
object TelegramLinkPolicyEvaluator {

    val TELEGRAM_LINK_DOMAINS: Set<String> = setOf(
        "t.me",
        "telegram.me",
        "telegram.dog"
    )

    fun isTelegramLinkRedirectActive(policy: DevicePolicyBundle): Boolean {
        val normalizedBlocked = policy.customBlockedUrls
            .mapNotNull(::normalizeHost)
            .toSet()
        val normalizedAllowed = policy.customAllowedUrls
            .mapNotNull(::normalizeHost)
            .toSet()

        if (policy.isTelegramWebBlocked) {
            val allExplicitlyAllowed = TELEGRAM_LINK_DOMAINS.all { it in normalizedAllowed }
            return !allExplicitlyAllowed
        }

        if (policy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY) {
            return TELEGRAM_LINK_DOMAINS.none { it in normalizedAllowed }
        }

        return TELEGRAM_LINK_DOMAINS.any { it in normalizedBlocked && it !in normalizedAllowed }
    }

    fun isHostExplicitlyAllowed(rawUrl: String?, policy: DevicePolicyBundle): Boolean {
        val host = rawUrl?.let(::normalizeHost) ?: return false
        val normalizedAllowed = policy.customAllowedUrls
            .mapNotNull(::normalizeHost)
            .toSet()
        return host in normalizedAllowed
    }

    private fun normalizeHost(rawEntry: String): String? {
        var cleaned = rawEntry.trim().lowercase(Locale.ROOT)
        if (cleaned.isEmpty()) return null

        cleaned = cleaned
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("*.")
            .removePrefix("www.")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringBefore(':')
            .trim()

        return cleaned.ifEmpty { null }
    }
}
