package com.drmohammed.antiporn.core.network.dns

/**
 * Single Source of Truth for high-confidence Web Proxy & online bypass portals.
 *
 * Consumed by:
 * 1. [DnsPolicyEvaluator] (Tier 5) to block web proxy domains inside the Local DNS VPN
 *    even if the binary filter is unavailable or uninitialized.
 * 2. [com.drmohammed.antiporn.shields.BrowserShield] to enforce Chromium `URLBlocklist`
 *    rules even when the Local DNS VPN is IDLE (Standalone Private DNS mode).
 */
object WebProxyBypassRegistry {

    /**
     * Verified standalone Web Proxy domains (safe to block at root domain level).
     * Never include general-purpose developer/infrastructure domains (e.g. haproxy.org, nginx.org)
     * or supervised family DNS provider domains.
     */
    val WEB_PROXY_DOMAINS: Set<String> = setOf(
        // CroxyProxy & BlockAway family
        "croxyproxy.com",
        "croxyproxy.rocks",
        "croxyproxy.net",
        "croxyproxy.org",
        "blockaway.net",
        "youtubeunblocked.live",
        // ProxySite & PlainProxy family
        "proxysite.com",
        "proxysite.cloud",
        "proxysite.one",
        "proxysite.pro",
        "plainproxy.com",
        "proxyium.com",
        "proxyorb.com",
        "proxy-site.org",
        // Classic & high-traffic web proxies
        "kproxy.com",
        "4everproxy.com",
        "filterbypass.me",
        "hidester.com",
        "hidemyass.com",
        "zend2.com",
        "megaproxy.com",
        "anonymouse.org",
        "weboproxy.com",
        "proxify.com",
        "zalmos.com",
        "newipnow.com",
        "genmirror.com",
        "atozproxy.com",
        "freeproxy.win",
        "unblocksite.org",
        "unblockweb.co",
        "unblock-websites.com",
        "steganos.com",
        "whoer.net",
        "vpnbook.com",
        "hide.me",
        "hidemy.name",
        "proxysite.video",
        "proxyfreeonly.com",
        "stealthy.co",
        "blewpass.com",
        "rammerhead.org",
        "holyubofficial.net",
        "titaniumnetwork.org",
        "ultraviolet.network",
        "interstellar.network",
        "shadowbrowser.org",
        "dogeunblocker.com"
    )

    /**
     * Path-specific Chromium URLBlocklist patterns for general sites that host
     * a web proxy tool under a subpath (not safe to block at the root DNS level).
     */
    val WEB_PROXY_URL_PATTERNS: Set<String> = setOf(
        "proxyscrape.com/web-proxy*",
        "spatial.io/proxy*"
    )

    /**
     * Pre-sanitized lowercase root domains for zero-overhead O(1) lookup in [DnsPolicyEvaluator].
     */
    val SANITIZED_WEB_PROXY_DOMAINS: Set<String> =
        WEB_PROXY_DOMAINS
            .mapNotNull { DnsPacketParser.sanitizeRule(it).takeIf { s -> s.contains('.') } }
            .toSet()

    /**
     * Combined Chromium `URLBlocklist` entries (root domains + path-level patterns).
     */
    val CHROMIUM_URL_BLOCKLIST_ENTRIES: List<String> =
        (WEB_PROXY_DOMAINS + WEB_PROXY_URL_PATTERNS).distinct()

    /**
     * Protected family DNS provider domains that MUST NEVER be added to any proxy/bypass
     * blocklist (including automated online lists like HaGeZi).
     */
    val PROTECTED_FAMILY_DNS_DOMAINS: Set<String> = setOf(
        "family.cloudflare-dns.com",
        "cloudflare-dns.com",
        "family.adguard-dns.com",
        "adguard-dns.com",
        "adguard.com",
        "dns-family.adguard.com",
        "family-filter-dns.cleanbrowsing.org",
        "adult-filter-dns.cleanbrowsing.org",
        "doh.cleanbrowsing.org",
        "cleanbrowsing.org",
        "freedns.controld.com",
        "family.controld.com",
        "controld.com",
        "no-ads-porn.freedns.controld.com",
        "no-ads-drugs-malware-porn-gambling-dating-typo.freedns.controld.com",
        "dns.nextdns.io",
        "nextdns.io"
    )
}
