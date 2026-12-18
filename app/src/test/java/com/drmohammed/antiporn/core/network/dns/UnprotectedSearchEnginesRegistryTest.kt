package com.drmohammed.antiporn.core.network.dns

import com.drmohammed.antiporn.core.util.BrowserUrlSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnprotectedSearchEnginesRegistryTest {

    @Test
    fun domains_isNonEmptyAndContainsKeyEngines() {
        assertTrue(UnprotectedSearchEnginesRegistry.DOMAINS.isNotEmpty())
        val expected = listOf(
            "search.brave.com",
            "startpage.com",
            "qwant.com",
            "search.yahoo.com",
            "gibiru.com",
            "baidu.com"
        )
        for (domain in expected) {
            assertTrue(
                "Expected $domain in UnprotectedSearchEnginesRegistry.DOMAINS",
                UnprotectedSearchEnginesRegistry.DOMAINS.contains(domain)
            )
        }
    }

    @Test
    fun domains_hasZeroOverlapWithCloudflareEnforcedEngines() {
        val cloudflareEnforced = listOf(
            "google.com",
            "www.google.com",
            "bing.com",
            "duckduckgo.com",
            "yandex.com",
            "yandex.ru"
        )
        for (domain in cloudflareEnforced) {
            assertFalse(
                "Cloudflare-enforced engine $domain must not be in DOMAINS",
                UnprotectedSearchEnginesRegistry.DOMAINS.contains(domain)
            )
        }
    }

    @Test
    fun domains_hasZeroRootMultiPurposePortals() {
        val rootPortals = listOf(
            "yahoo.com",
            "aol.com",
            "naver.com",
            "daum.net",
            "mail.ru",
            "rambler.ru",
            "seznam.cz",
            "sapo.pt"
        )
        for (portal in rootPortals) {
            assertFalse(
                "Root multi-purpose portal $portal must not be in DOMAINS",
                UnprotectedSearchEnginesRegistry.DOMAINS.contains(portal)
            )
        }
    }

    @Test
    fun domains_allEntriesAreCanonicalAndValid() {
        for (domain in UnprotectedSearchEnginesRegistry.DOMAINS) {
            assertEquals(
                "Domain $domain is not canonical according to BrowserUrlSanitizer.sanitize",
                domain,
                BrowserUrlSanitizer.sanitize(domain)
            )
            assertTrue(
                "Domain $domain failed BrowserUrlSanitizer.isValid",
                BrowserUrlSanitizer.isValid(domain)
            )
        }
    }
}
