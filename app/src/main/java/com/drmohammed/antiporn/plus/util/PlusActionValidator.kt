package com.drmohammed.antiporn.plus.util

import java.net.URI

/**
 * Security validator for remote Hisn Plus payment channel actions and external links.
 */
object PlusActionValidator {

    private val USSD_REGEX = Regex("^[0-9*#]+$")

    /**
     * Trims [url] and verifies it is a well-formed `https://` URI with a non-blank host.
     * Rejects `http://`, `javascript:`, `file:`, `intent:`, and malformed URIs.
     */
    fun isSafeHttpsUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.contains('\\')) return false
        return try {
            val uri = URI(trimmed)
            uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Trims [ussd] and verifies it contains only `[0-9*#]` and includes `*` or `#`.
     */
    fun isValidUssd(ussd: String): Boolean {
        val trimmed = ussd.trim()
        if (trimmed.isEmpty()) return false
        if (!USSD_REGEX.matches(trimmed)) return false
        return trimmed.contains('*') || trimmed.contains('#')
    }
}
