package com.drmohammed.antiporn.telemetry

import java.util.Locale

/**
 * Redacts private DNS hostnames, email addresses, and sensitive subdomains
 * before diagnostic reports are exported or uploaded to cloud telemetry.
 */
object TelemetryRedactor {

    private val PUBLIC_DNS_WHITELIST = setOf(
        "family.adguard-dns.com",
        "dns.adguard-dns.com",
        "family.cloudflare-dns.com",
        "security.cloudflare-dns.com",
        "one.one.one.one",
        "dns.quad9.net",
        "dns.google",
        "cleanbrowsing.org"
    )

    private val PRIVATE_DNS_SUFFIXES = listOf(
        ".dns.nextdns.io",
        ".dns.controld.com",
        ".d.adguard-dns.com"
    )

    private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val EMAIL_REGEX = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val INLINE_PRIVATE_DNS_REGEX = Regex(
        """([a-zA-Z0-9-]{3,})(${PRIVATE_DNS_SUFFIXES.joinToString("|") { Regex.escape(it) }})""",
        RegexOption.IGNORE_CASE
    )

    fun redactDnsHost(host: String?): String {
        if (host == null) return "None"
        val trimmed = host.trim()
        if (trimmed.isEmpty() || trimmed.equals("None", ignoreCase = true)) {
            return host
        }
        val lower = trimmed.lowercase(Locale.US)
        if (lower in PUBLIC_DNS_WHITELIST || lower.endsWith(".cleanbrowsing.org")) {
            return trimmed
        }
        if (IPV4_REGEX.matches(lower)) {
            return trimmed
        }

        val isKnownPrivate = PRIVATE_DNS_SUFFIXES.any { lower.endsWith(it) }
        val dotIndex = trimmed.indexOf('.')
        if (dotIndex <= 0) {
            return trimmed
        }

        val subdomain = trimmed.substring(0, dotIndex)
        val rest = trimmed.substring(dotIndex + 1)
        val hasSubdomain = rest.contains('.')

        return if (isKnownPrivate || hasSubdomain) {
            val suffix = if (subdomain.length > 2) subdomain.takeLast(2) else ""
            "***$suffix.$rest"
        } else {
            trimmed
        }
    }

    fun redactEmails(raw: String): String {
        return EMAIL_REGEX.replace(raw, "[REDACTED_EMAIL]")
    }

    fun sanitizeForCloudUpload(rawReport: String): String {
        val afterEmails = redactEmails(rawReport)
        return INLINE_PRIVATE_DNS_REGEX.replace(afterEmails) { match ->
            "***${match.groupValues[2]}"
        }
    }
}
