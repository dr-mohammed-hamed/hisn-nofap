package com.drmohammed.antiporn.core.network.dns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebProxyBypassRegistryTest {

    @Test
    fun webProxyDomains_containsCoreProxyPortals() {
        val coreProxies = listOf("croxyproxy.com", "proxysite.com", "blockaway.net", "plainproxy.com")
        coreProxies.forEach { domain ->
            assertTrue("Expected $domain in WEB_PROXY_DOMAINS", domain in WebProxyBypassRegistry.WEB_PROXY_DOMAINS)
        }
    }

    @Test
    fun sanitizedWebProxyDomains_areLowercaseTrimmedAndNonBlank() {
        assertFalse(WebProxyBypassRegistry.SANITIZED_WEB_PROXY_DOMAINS.isEmpty())
        WebProxyBypassRegistry.SANITIZED_WEB_PROXY_DOMAINS.forEach { domain ->
            assertTrue(domain.isNotBlank())
            assertEquals(domain.lowercase(), domain)
            assertFalse(domain.startsWith("."))
            assertFalse(domain.endsWith("."))
            assertTrue(domain.contains('.'))
        }
    }

    @Test
    fun webProxyDomains_hasZeroOverlapWithProtectedFamilyDnsDomains() {
        val matches = WebProxyBypassRegistry.WEB_PROXY_DOMAINS.filter { domain ->
            WebProxyBypassRegistry.PROTECTED_FAMILY_DNS_DOMAINS.any { protected ->
                domain == protected ||
                    domain.endsWith(".$protected") ||
                    protected.endsWith(".$domain")
            }
        }
        assertTrue("Protected family DNS domains or their parents must never be in WEB_PROXY_DOMAINS: $matches", matches.isEmpty())
    }

    @Test
    fun webProxyUrlPatterns_doNotDuplicateRootDomains() {
        val redundant = WebProxyBypassRegistry.WEB_PROXY_URL_PATTERNS.filter { pattern ->
            val host = pattern.substringBefore('/')
            host in WebProxyBypassRegistry.WEB_PROXY_DOMAINS
        }
        assertTrue("WEB_PROXY_URL_PATTERNS must not duplicate root domains already in WEB_PROXY_DOMAINS: $redundant", redundant.isEmpty())
    }

    @Test
    fun chromiumUrlBlocklistEntries_containsRootAndSubpathPatternsWithoutDuplicates() {
        val entries = WebProxyBypassRegistry.CHROMIUM_URL_BLOCKLIST_ENTRIES
        assertTrue("croxyproxy.com" in entries)
        assertTrue("proxyscrape.com/web-proxy*" in entries)
        assertEquals(entries.distinct().size, entries.size)
    }
}
