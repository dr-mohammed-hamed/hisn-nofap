package com.drmohammed.antiporn.core.network.dns

/**
 * Single source of truth for global search engines that are NOT protected by
 * Cloudflare Family DNS (1.1.1.3) SafeSearch CNAME/IP enforcement.
 *
 * Invariants:
 * - Never includes Google, Bing, DuckDuckGo, or Yandex (already enforced by 1.1.1.3).
 * - Uses search-specific subdomains for multi-purpose portals (e.g., search.yahoo.com,
 *   search.naver.com, go.mail.ru) so mail/news services remain unaffected.
 * - Every entry is a canonical lowercase hostname passing [BrowserUrlSanitizer.isValid].
 */
object UnprotectedSearchEnginesRegistry {

    /**
     * Major & alternative search engines lacking Cloudflare Family SafeSearch enforcement.
     */
    private val MAJOR_AND_ALTERNATIVE: Set<String> = linkedSetOf(
        "search.brave.com",
        "startpage.com",
        "ixquick.com",
        "ixquick.eu",
        "search.yahoo.com",
        "images.search.yahoo.com",
        "video.search.yahoo.com",
        "r.search.yahoo.com",
        "qwant.com",
        "ecosia.org",
        "search.aol.com",
        "ask.com",
        "dogpile.com",
        "webcrawler.com",
        "metacrawler.com",
        "info.com",
        "lycos.com",
        "excite.com"
    )

    /**
     * Uncensored, privacy-focused, and niche search engines.
     */
    private val PRIVACY_AND_UNCENSORED: Set<String> = linkedSetOf(
        "gibiru.com",
        "mojeek.com",
        "metager.org",
        "presearch.com",
        "presearch.io",
        "engine.presearch.org",
        "kagi.com",
        "yep.com",
        "lukol.com",
        "searchencrypt.com",
        "search.disconnect.me",
        "glow.ghostery.com",
        "stract.com",
        "search.marginalia.nu",
        "wiby.me",
        "boardreader.com",
        "swisscows.com"
    )

    /**
     * Popular public metasearch / SearXNG / Whoogle hubs.
     */
    private val METASEARCH_HUBS: Set<String> = linkedSetOf(
        "searx.org",
        "searxng.org",
        "searx.space",
        "searx.be",
        "searx.tiekoetter.com",
        "searx.work",
        "searx.fmac.xyz",
        "paulgo.io",
        "whoogle.io"
    )

    /**
     * Regional search engines (subdomain-scoped where the root hosts mail/news).
     */
    private val REGIONAL_SEARCH_ENGINES: Set<String> = linkedSetOf(
        "baidu.com",
        "sogou.com",
        "so.com",
        "m.sm.cn",
        "search.naver.com",
        "search.daum.net",
        "go.mail.ru",
        "nova.rambler.ru",
        "search.seznam.cz",
        "pesquisa.sapo.pt",
        "petalsearch.com"
    )

    /**
     * Complete canonical set of unprotected search engine domains.
     */
    val DOMAINS: Set<String> = linkedSetOf<String>().apply {
        addAll(MAJOR_AND_ALTERNATIVE)
        addAll(PRIVACY_AND_UNCENSORED)
        addAll(METASEARCH_HUBS)
        addAll(REGIONAL_SEARCH_ENGINES)
    }
}
