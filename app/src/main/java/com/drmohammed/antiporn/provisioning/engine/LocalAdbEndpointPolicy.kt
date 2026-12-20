package com.drmohammed.antiporn.provisioning.engine

import timber.log.Timber
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale

/**
 * Enforces a strict local/loopback trust boundary for Wireless ADB discovery, pairing,
 * connection, and reconnect endpoints.
 *
 * Security invariants:
 * - Only numeric IPv4/IPv6 literals are accepted; non-IP hostnames are rejected without DNS lookups.
 * - Loopback addresses (`127.0.0.1`, `::1`, IPv4-mapped loopback) are always allowed.
 * - Non-loopback IP literals are allowed ONLY if they match a live local [NetworkInterface] address.
 * - On interface enumeration failure, fails closed to loopback only.
 */
object LocalAdbEndpointPolicy {

    private const val TAG = "AntiPorn_LocalAdb"
    const val LOOPBACK_IPV4 = "127.0.0.1"

    private val IPV4_LITERAL_REGEX = Regex(
        """^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$"""
    )
    private val IPV6_CHARS_REGEX = Regex("""^[0-9a-fA-F:.]+$""")
    private val IPV6_HEXTET_REGEX = Regex("""^[0-9a-fA-F]{1,4}$""")
    private val IPV6_ZONE_ID_REGEX = Regex("""^[a-zA-Z0-9._-]+$""")

    /**
     * Queries all numeric IP addresses currently assigned to local network interfaces,
     * stripping IPv6 scope/zone identifiers (e.g. `%wlan0`).
     * Returns an empty set on failure (failing closed to loopback-only).
     */
    fun queryLocalInterfaceAddresses(): Set<String> {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptySet()
            buildSet {
                for (ni in interfaces.toList()) {
                    for (addr in ni.inetAddresses.toList()) {
                        val normalized = addr.hostAddress?.substringBefore('%')?.trim()?.lowercase(Locale.ROOT)
                        if (!normalized.isNullOrBlank()) {
                            add(normalized)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed enumerating local network interfaces; failing closed to loopback only")
            emptySet()
        }
    }

    /**
     * Returns `true` if [rawHost] is a valid numeric IP literal that is either loopback
     * or currently assigned to a local network interface on this device.
     *
     * Never performs DNS resolution for hostnames.
     */
    fun isAllowedLocalAddress(
        rawHost: String?,
        localAddressesProvider: () -> Set<String> = ::queryLocalInterfaceAddresses
    ): Boolean {
        val unbracketed = stripBrackets(rawHost) ?: return false
        val cleaned = if (unbracketed.contains('%')) {
            val hostPart = unbracketed.substringBefore('%').trim()
            val zone = unbracketed.substringAfter('%')
            if (!hostPart.contains(':') || (zone.isNotEmpty() && !IPV6_ZONE_ID_REGEX.matches(zone))) {
                return false
            }
            hostPart
        } else {
            unbracketed
        }
        val parsed = parseNumericIpLiteralOrNull(cleaned) ?: return false
        if (parsed.isAnyLocalAddress || parsed.isMulticastAddress) return false
        if (parsed.isLoopbackAddress) return true

        val canonicalTarget = parsed.hostAddress?.substringBefore('%')?.lowercase(Locale.ROOT) ?: return false
        val localAddresses = try {
            localAddressesProvider()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Local address provider failed; failing closed to loopback only")
            emptySet()
        }
        if (localAddresses.isEmpty()) return false

        for (localRaw in localAddresses) {
            val localCleaned = stripBracketsAndZone(localRaw) ?: continue
            val localParsed = parseNumericIpLiteralOrNull(localCleaned) ?: continue
            val canonicalLocal = localParsed.hostAddress?.substringBefore('%')?.lowercase(Locale.ROOT) ?: continue
            if (canonicalLocal == canonicalTarget) return true
        }
        return false
    }

    /**
     * Filters [candidates] to allowed local IP literals, preserving order, deduplicating
     * canonical addresses, and placing `127.0.0.1` first when present.
     */
    fun filterAllowedHosts(
        candidates: List<String?>,
        localAddressesProvider: () -> Set<String> = ::queryLocalInterfaceAddresses
    ): List<String> {
        val localSnapshot = try {
            localAddressesProvider()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Local address provider failed; failing closed to loopback only")
            emptySet()
        }
        val cachedProvider: () -> Set<String> = { localSnapshot }
        val seenCanonical = linkedSetOf<String>()
        val allowed = mutableListOf<String>()
        for (raw in candidates) {
            val unbracketed = stripBrackets(raw) ?: continue
            val hasPercent = unbracketed.contains('%')
            val hostWithoutZone = unbracketed.substringBefore('%').trim().takeIf { it.isNotBlank() } ?: continue
            val outputHost = if (hasPercent) {
                if (!hostWithoutZone.contains(':')) continue
                val zone = unbracketed.substringAfter('%')
                when {
                    zone.isEmpty() -> hostWithoutZone
                    IPV6_ZONE_ID_REGEX.matches(zone) -> "$hostWithoutZone%$zone"
                    else -> continue
                }
            } else {
                unbracketed
            }
            if (!isAllowedLocalAddress(hostWithoutZone, cachedProvider)) continue
            val parsed = parseNumericIpLiteralOrNull(hostWithoutZone) ?: continue
            val canonical = parsed.hostAddress?.substringBefore('%')?.lowercase(Locale.ROOT) ?: continue
            if (seenCanonical.add(canonical)) {
                allowed.add(outputHost)
            }
        }
        val ipv4LoopbackIdx = allowed.indexOf(LOOPBACK_IPV4)
        val firstLoopbackIdx = if (ipv4LoopbackIdx >= 0) {
            ipv4LoopbackIdx
        } else {
            allowed.indexOfFirst { host ->
                parseNumericIpLiteralOrNull(host.substringBefore('%'))?.isLoopbackAddress == true
            }
        }
        return if (firstLoopbackIdx > 0) {
            buildList(allowed.size) {
                add(allowed[firstLoopbackIdx])
                allowed.forEachIndexed { idx, value -> if (idx != firstLoopbackIdx) add(value) }
            }
        } else {
            allowed
        }
    }

    internal fun stripBrackets(rawHost: String?): String? {
        val trimmed = rawHost?.trim() ?: return null
        if (trimmed.isBlank()) return null
        val unbracketed = if (trimmed.startsWith('[') && trimmed.endsWith(']')) {
            trimmed.substring(1, trimmed.length - 1).trim()
        } else {
            trimmed
        }
        return unbracketed.takeIf { it.isNotBlank() }
    }

    internal fun stripBracketsAndZone(rawHost: String?): String? {
        val unbracketed = stripBrackets(rawHost) ?: return null
        val withoutZone = unbracketed.substringBefore('%').trim()
        return withoutZone.takeIf { it.isNotBlank() }
    }

    /**
     * Validates strict RFC 4291 numeric IPv6 syntax (including leading/trailing `::` and
     * optional embedded IPv4 suffix) before delegating to [InetAddress.getByName], ensuring
     * malformed strings never trigger DNS resolution.
     */
    internal fun isValidIpv6Literal(cleaned: String): Boolean {
        if (cleaned.isEmpty() || !IPV6_CHARS_REGEX.matches(cleaned)) return false
        if (cleaned.contains(":::")) return false
        val doubleColonIdx = cleaned.indexOf("::")
        if (doubleColonIdx != cleaned.lastIndexOf("::")) return false

        val hasCompression = doubleColonIdx >= 0
        val leftParts: List<String>
        val rightParts: List<String>
        if (hasCompression) {
            val leftRaw = cleaned.substring(0, doubleColonIdx)
            val rightRaw = cleaned.substring(doubleColonIdx + 2)
            if (leftRaw.startsWith(':') || leftRaw.endsWith(':') ||
                rightRaw.startsWith(':') || rightRaw.endsWith(':')
            ) {
                return false
            }
            leftParts = if (leftRaw.isEmpty()) emptyList() else leftRaw.split(':')
            rightParts = if (rightRaw.isEmpty()) emptyList() else rightRaw.split(':')
        } else {
            if (cleaned.startsWith(':') || cleaned.endsWith(':')) return false
            leftParts = cleaned.split(':')
            rightParts = emptyList()
        }

        val allGroups = leftParts + rightParts
        val hasDot = cleaned.contains('.')
        if (hasDot) {
            if (hasCompression && rightParts.isEmpty()) return false
            val lastGroup = allGroups.lastOrNull() ?: return false
            if (!IPV4_LITERAL_REGEX.matches(lastGroup)) return false
            for (i in 0 until allGroups.lastIndex) {
                if (!IPV6_HEXTET_REGEX.matches(allGroups[i])) return false
            }
            val hextetCount = allGroups.size - 1 + 2
            return if (hasCompression) hextetCount <= 7 else hextetCount == 8
        }

        if (!allGroups.all { IPV6_HEXTET_REGEX.matches(it) }) return false
        return if (hasCompression) allGroups.size <= 7 else allGroups.size == 8
    }

    /**
     * Strictly parses numeric IPv4 or IPv6 literals without triggering DNS resolution.
     * Any hostname, malformed string, or blank input returns `null`.
     */
    internal fun parseNumericIpLiteralOrNull(cleaned: String): InetAddress? {
        if (cleaned.isBlank()) return null
        if (cleaned.contains(':')) {
            if (!isValidIpv6Literal(cleaned)) return null
            return runCatching { InetAddress.getByName(cleaned) }.getOrNull()
        }
        if (!IPV4_LITERAL_REGEX.matches(cleaned)) return null
        val parts = cleaned.split('.')
        val bytes = ByteArray(4) { i -> parts[i].toInt().toByte() }
        return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
    }
}
