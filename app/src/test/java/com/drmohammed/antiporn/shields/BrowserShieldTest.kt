package com.drmohammed.antiporn.shields

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.dns.DnsPolicyEvaluator
import com.drmohammed.antiporn.core.network.dns.WebProxyBypassRegistry
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserShieldTest {

    @Test
    fun browserFilterOff_includesWebProxyBlocklistEntriesEvenWhenTelegramWebDisabled() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_OFF,
            isTelegramWebBlocked = false
        )

        val (blocklist, allowlist) = BrowserShield.resolveUrlFilterLists(policy)

        assertTrue(blocklist.contains("croxyproxy.com"))
        assertTrue(blocklist.contains("proxysite.com"))
        assertTrue(blocklist.contains("proxyscrape.com/web-proxy*"))
        assertFalse(blocklist.contains("web.telegram.org"))
        assertEquals(0, allowlist.size)
    }

    @Test
    fun browserFilterOff_mergesTelegramWebDomainsAndWebProxyEntriesWithoutDuplicates() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_OFF,
            isTelegramWebBlocked = true
        )

        val (blocklist, allowlist) = BrowserShield.resolveUrlFilterLists(policy)

        assertTrue(blocklist.contains("croxyproxy.com"))
        assertTrue(blocklist.containsAllSafe(DnsPolicyEvaluator.TELEGRAM_WEB_DOMAINS))
        assertEquals(blocklist.distinct().size, blocklist.size)
        assertEquals(0, allowlist.size)
    }

    @Test
    fun browserFilterBlocklist_mergesCustomBlockedUrlsWithWebProxyEntriesWithoutDuplicates() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            isTelegramWebBlocked = false,
            customBlockedUrls = setOf("example.com", "croxyproxy.com")
        )

        val (blocklist, allowlist) = BrowserShield.resolveUrlFilterLists(policy)

        assertTrue(blocklist.contains("example.com"))
        assertTrue(blocklist.containsAllSafe(WebProxyBypassRegistry.CHROMIUM_URL_BLOCKLIST_ENTRIES))
        assertEquals(blocklist.distinct().size, blocklist.size)
        assertEquals(0, allowlist.size)
    }

    @Test
    fun browserFilterWhitelistOnly_keepsWildcardBlocklistAndDoesNotPolluteAllowlistWithProxies() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            customAllowedUrls = setOf("wikipedia.org")
        )

        val (blocklist, allowlist) = BrowserShield.resolveUrlFilterLists(policy)

        assertArrayEquals(arrayOf("*", "chrome://flags*"), blocklist)
        assertTrue(allowlist.contains("wikipedia.org"))
        assertFalse(allowlist.contains("croxyproxy.com"))
        assertFalse(allowlist.contains("proxysite.com"))
    }

    @Test
    fun buildBrowserRestrictionsEntries_whenForceGoogleSearchEnabled_setsDefaultSearchProviderKeys() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(isForceGoogleSearchEnabled = true)
        val entries = BrowserShield.buildBrowserRestrictionsEntries(policy)

        assertEquals(true, entries["ForceGoogleSafeSearch"])
        assertEquals(false, entries["SSLErrorOverrideAllowed"])
        assertEquals(true, entries["DefaultSearchProviderEnabled"])
        assertEquals("Google", entries["DefaultSearchProviderName"])
        assertEquals(
            "https://www.google.com/search?q={searchTerms}&safe=active",
            entries["DefaultSearchProviderSearchURL"]
        )
        assertEquals(
            "https://www.google.com/complete/search?output=chrome&q={searchTerms}",
            entries["DefaultSearchProviderSuggestURL"]
        )
    }

    @Test
    fun buildBrowserRestrictionsEntries_whenForceGoogleSearchDisabled_omitsDefaultSearchProviderKeys() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(isForceGoogleSearchEnabled = false)
        val entries = BrowserShield.buildBrowserRestrictionsEntries(policy)

        assertEquals(true, entries["ForceGoogleSafeSearch"])
        assertEquals(false, entries["SSLErrorOverrideAllowed"])
        assertFalse(entries.containsKey("DefaultSearchProviderEnabled"))
        assertFalse(entries.containsKey("DefaultSearchProviderName"))
        assertFalse(entries.containsKey("DefaultSearchProviderSearchURL"))
        assertFalse(entries.containsKey("DefaultSearchProviderSuggestURL"))
    }

    @Test
    fun extractExplicitDomainsFromWordShield_filtersStrictlyAndCapsAtMax() {
        val overCapDomains = (1..250).map { "blocked$it.example" }
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf(
                    "badsite.com",
                    "https://site.net/path",
                    "خالد",
                    "s.e.x",
                    "*",
                    "*.wildcard.com",
                    "x.com",
                    "   ",
                    "two words.com"
                ) + overCapDomains
            )
        )

        val extracted = BrowserShield.extractExplicitDomainsFromWordShield(policy)

        assertTrue(extracted.contains("badsite.com"))
        assertTrue(extracted.contains("site.net/path"))
        assertTrue(extracted.contains("x.com"))
        assertFalse(extracted.contains("خالد"))
        assertFalse(extracted.contains("s.e.x"))
        assertFalse(extracted.contains("*"))
        assertFalse(extracted.contains("*.wildcard.com"))
        assertFalse(extracted.contains("two words.com"))
        assertEquals(BrowserShield.MAX_WORD_SHIELD_CHROMIUM_DOMAINS, extracted.size)
    }

    @Test
    fun resolveUrlFilterLists_includesWordShieldDomainsWhenBrowserFilterOff() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_OFF,
            isTelegramWebBlocked = false,
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("badsite.com", "https://site.net/path", "خالد", "s.e.x")
            )
        )

        val (blocklist, allowlist) = BrowserShield.resolveUrlFilterLists(policy)

        assertTrue(blocklist.contains("badsite.com"))
        assertTrue(blocklist.contains("site.net/path"))
        assertFalse(blocklist.contains("خالد"))
        assertFalse(blocklist.contains("s.e.x"))
        assertEquals(0, allowlist.size)
    }

    @Test
    fun extractExplicitDomainsFromWordShield_returnsEmptyWhenDisabled() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = false,
                blockedWords = listOf("badsite.com")
            )
        )
        assertTrue(BrowserShield.extractExplicitDomainsFromWordShield(policy).isEmpty())
    }

    @Test
    fun extractExplicitDomainsFromWordShield_rejectsNumericIpv4AndFragmentUrls() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf(
                    "3.14",
                    "192.168.1.10",
                    "v1.10",
                    "https://example.com#badword",
                    "valid.example"
                )
            )
        )

        val extracted = BrowserShield.extractExplicitDomainsFromWordShield(policy)
        assertEquals(listOf("valid.example"), extracted)
    }

    @Test
    fun resolveUrlFilterLists_whitelistOnlyIgnoresWordShieldDomains() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("badsite.com")
            )
        )

        val (blocklist, _) = BrowserShield.resolveUrlFilterLists(policy)
        assertFalse(blocklist.contains("badsite.com"))
        assertTrue(blocklist.contains("*"))
    }

    private fun Array<String>.containsAllSafe(expected: Collection<String>): Boolean {
        val set = toHashSet()
        return expected.all { it in set }
    }
}
