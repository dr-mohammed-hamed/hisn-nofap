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

    @Test
    fun resolveUrlFilterLists_blocklist_capsAt1000AndPrioritizesCustomBlockedOverWordShield() {
        val customBlocked = (1..900).map { "custom$it.example" }.toSet()
        val wordShieldDomains = (1..200).map { "word$it.example" }
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            isTelegramWebBlocked = true,
            customBlockedUrls = customBlocked,
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = wordShieldDomains
            )
        )

        val (blocklist, allowlist) = BrowserShield.resolveUrlFilterLists(policy)

        assertEquals(BrowserUrlFilterBuilder.MAX_CHROMIUM_URL_ENTRIES, blocklist.size)
        assertEquals(0, allowlist.size)
        assertTrue(blocklist.containsAllSafe(customBlocked))
        assertTrue(blocklist.contains("web.telegram.org"))
        assertFalse(blocklist.contains("word150.example"))
    }

    @Test
    fun resolveUrlFilterLists_whitelistOnly_capsAt1000AndPreservesHelpersAndCustomAllowed() {
        val customAllowed = (1..980).map { "allowed$it.example" }.toSet()
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            customAllowedUrls = customAllowed
        )

        val (_, allowlist) = BrowserShield.resolveUrlFilterLists(policy)

        assertEquals(BrowserUrlFilterBuilder.MAX_CHROMIUM_URL_ENTRIES, allowlist.size)
        assertTrue(allowlist.contains("blob:*"))
        assertTrue(allowlist.contains("connectivitycheck.gstatic.com"))
        assertTrue(allowlist.contains("allowed1.example"))
        assertTrue(allowlist.contains("allowed980.example"))
    }

    @Test
    fun resolveUrlFilterLists_whitelistOnly_samsungInternetUsesInternetScheme() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            customAllowedUrls = setOf("wikipedia.org")
        )

        val (blocklist, allowlist) = BrowserShield.resolveUrlFilterLists(policy, isSamsungInternet = true)

        assertArrayEquals(arrayOf("*", "internet://flags*"), blocklist)
        assertTrue(allowlist.contains("internet://newtab*"))
        assertTrue(allowlist.contains("internet://downloads*"))
        assertFalse(allowlist.contains("chrome://newtab*"))
    }

    @Test
    fun hasUrlFilterDrift_returnsFalseWhenListsMatchPolicy() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            customBlockedUrls = setOf("example.com")
        )
        val (expectedBlocklist, expectedAllowlist) = BrowserShield.resolveUrlFilterLists(policy)
        assertFalse(BrowserUrlFilterBuilder.hasUrlFilterDrift(policy, expectedBlocklist, expectedAllowlist))
    }

    @Test
    fun hasUrlFilterDrift_returnsTrueWhenBlocklistClearedOrMissingEntry() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            customBlockedUrls = setOf("example.com")
        )
        val (expectedBlocklist, expectedAllowlist) = BrowserShield.resolveUrlFilterLists(policy)
        assertTrue(BrowserUrlFilterBuilder.hasUrlFilterDrift(policy, null, expectedAllowlist))
        val missingExample = expectedBlocklist.filterNot { it == "example.com" }.toTypedArray()
        assertTrue(BrowserUrlFilterBuilder.hasUrlFilterDrift(policy, missingExample, expectedAllowlist))
    }

    @Test
    fun hasUrlFilterDrift_returnsTrueWhenWhitelistWildcardMissing() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            customAllowedUrls = setOf("wikipedia.org")
        )
        val (_, expectedAllowlist) = BrowserShield.resolveUrlFilterLists(policy)
        assertTrue(BrowserUrlFilterBuilder.hasUrlFilterDrift(policy, emptyArray(), expectedAllowlist))
    }

    @Test
    fun hasUrlFilterDrift_samsungInternetDetectsChromiumBundleAsDrift() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            customAllowedUrls = setOf("wikipedia.org")
        )
        val (chromeBlocklist, chromeAllowlist) = BrowserShield.resolveUrlFilterLists(policy, isSamsungInternet = false)
        val (samsungBlocklist, samsungAllowlist) = BrowserShield.resolveUrlFilterLists(policy, isSamsungInternet = true)

        assertTrue(BrowserUrlFilterBuilder.hasUrlFilterDrift(policy, chromeBlocklist, chromeAllowlist, isSamsungInternet = true))
        assertFalse(BrowserUrlFilterBuilder.hasUrlFilterDrift(policy, samsungBlocklist, samsungAllowlist, isSamsungInternet = true))
    }

    @Test
    fun isSamsungInternetPackage_matchesExactAndSubpackagesOnly() {
        assertTrue(BrowserShield.isSamsungInternetPackage("com.sec.android.app.sbrowser"))
        assertTrue(BrowserShield.isSamsungInternetPackage("com.sec.android.app.sbrowser.beta"))
        assertFalse(BrowserShield.isSamsungInternetPackage("com.sec.android.app.sbrowserx"))
    }

    @Test
    fun findCorePolicyDriftKey_returnsNullWhenAllSecurityKeysMatch() {
        val drift = BrowserPolicyDriftChecker.findCorePolicyDriftKey(
            incognitoModeAvailability = 1,
            forceGoogleSafeSearch = true,
            safeSitesFilterBehavior = 1,
            builtInDnsClientEnabled = false,
            dnsOverHttpsMode = "off",
            forceYouTubeRestrict = 0,
            defaultSearchProviderEnabled = true,
            isIncognitoBlocked = true,
            isForceGoogleSearchEnabled = true,
            isYouTubeRestrictedModeEnabled = false
        )
        assertEquals(null, drift)
        val ytStrictMatch = BrowserPolicyDriftChecker.findCorePolicyDriftKey(
            incognitoModeAvailability = 0,
            forceGoogleSafeSearch = true,
            safeSitesFilterBehavior = 1,
            builtInDnsClientEnabled = false,
            dnsOverHttpsMode = "off",
            forceYouTubeRestrict = 2,
            defaultSearchProviderEnabled = null,
            isIncognitoBlocked = false,
            isForceGoogleSearchEnabled = false,
            isYouTubeRestrictedModeEnabled = true
        )
        assertEquals(null, ytStrictMatch)
    }

    @Test
    fun findCorePolicyDriftKey_detectsMissingOrDriftedSafeSearchAndDnsKeys() {
        assertEquals(
            "IncognitoModeAvailability",
            BrowserPolicyDriftChecker.findCorePolicyDriftKey(
                incognitoModeAvailability = 0,
                forceGoogleSafeSearch = true,
                safeSitesFilterBehavior = 1,
                builtInDnsClientEnabled = false,
                dnsOverHttpsMode = "off",
                forceYouTubeRestrict = 0,
                defaultSearchProviderEnabled = true,
                isIncognitoBlocked = true,
                isForceGoogleSearchEnabled = true,
                isYouTubeRestrictedModeEnabled = false
            )
        )
        assertEquals(
            "IncognitoModeAvailability",
            BrowserPolicyDriftChecker.findCorePolicyDriftKey(
                incognitoModeAvailability = 1,
                forceGoogleSafeSearch = true,
                safeSitesFilterBehavior = 1,
                builtInDnsClientEnabled = false,
                dnsOverHttpsMode = "off",
                forceYouTubeRestrict = 0,
                defaultSearchProviderEnabled = true,
                isIncognitoBlocked = false,
                isForceGoogleSearchEnabled = true,
                isYouTubeRestrictedModeEnabled = false
            )
        )
        assertEquals(
            "ForceGoogleSafeSearch",
            BrowserPolicyDriftChecker.findCorePolicyDriftKey(
                incognitoModeAvailability = 1,
                forceGoogleSafeSearch = null,
                safeSitesFilterBehavior = 1,
                builtInDnsClientEnabled = false,
                dnsOverHttpsMode = "off",
                forceYouTubeRestrict = 0,
                defaultSearchProviderEnabled = true,
                isIncognitoBlocked = true,
                isForceGoogleSearchEnabled = true,
                isYouTubeRestrictedModeEnabled = false
            )
        )
        assertEquals(
            "SafeSitesFilterBehavior",
            BrowserPolicyDriftChecker.findCorePolicyDriftKey(
                incognitoModeAvailability = 1,
                forceGoogleSafeSearch = true,
                safeSitesFilterBehavior = 0,
                builtInDnsClientEnabled = false,
                dnsOverHttpsMode = "off",
                forceYouTubeRestrict = 0,
                defaultSearchProviderEnabled = true,
                isIncognitoBlocked = true,
                isForceGoogleSearchEnabled = true,
                isYouTubeRestrictedModeEnabled = false
            )
        )
        assertEquals(
            "BuiltInDnsClientEnabled",
            BrowserPolicyDriftChecker.findCorePolicyDriftKey(
                incognitoModeAvailability = 1,
                forceGoogleSafeSearch = true,
                safeSitesFilterBehavior = 1,
                builtInDnsClientEnabled = null,
                dnsOverHttpsMode = "off",
                forceYouTubeRestrict = 0,
                defaultSearchProviderEnabled = true,
                isIncognitoBlocked = true,
                isForceGoogleSearchEnabled = true,
                isYouTubeRestrictedModeEnabled = false
            )
        )
        assertEquals(
            "DnsOverHttpsMode",
            BrowserPolicyDriftChecker.findCorePolicyDriftKey(
                incognitoModeAvailability = 1,
                forceGoogleSafeSearch = true,
                safeSitesFilterBehavior = 1,
                builtInDnsClientEnabled = false,
                dnsOverHttpsMode = "automatic",
                forceYouTubeRestrict = 0,
                defaultSearchProviderEnabled = true,
                isIncognitoBlocked = true,
                isForceGoogleSearchEnabled = true,
                isYouTubeRestrictedModeEnabled = false
            )
        )
        assertEquals(
            "ForceYouTubeRestrict",
            BrowserPolicyDriftChecker.findCorePolicyDriftKey(
                incognitoModeAvailability = 1,
                forceGoogleSafeSearch = true,
                safeSitesFilterBehavior = 1,
                builtInDnsClientEnabled = false,
                dnsOverHttpsMode = "off",
                forceYouTubeRestrict = 0,
                defaultSearchProviderEnabled = true,
                isIncognitoBlocked = true,
                isForceGoogleSearchEnabled = true,
                isYouTubeRestrictedModeEnabled = true
            )
        )
        assertEquals(
            "DefaultSearchProviderEnabled",
            BrowserPolicyDriftChecker.findCorePolicyDriftKey(
                incognitoModeAvailability = 1,
                forceGoogleSafeSearch = true,
                safeSitesFilterBehavior = 1,
                builtInDnsClientEnabled = false,
                dnsOverHttpsMode = "off",
                forceYouTubeRestrict = 0,
                defaultSearchProviderEnabled = null,
                isIncognitoBlocked = true,
                isForceGoogleSearchEnabled = true,
                isYouTubeRestrictedModeEnabled = false
            )
        )
    }

    @Test
    fun buildBrowserRestrictionsEntries_alwaysEnablesSafeSitesFilter() {
        val offPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isForceGoogleSearchEnabled = false,
            isYouTubeRestrictedModeEnabled = false
        )
        val entries = BrowserShield.buildBrowserRestrictionsEntries(offPolicy)
        assertEquals(1, entries["SafeSitesFilterBehavior"])
        assertEquals(true, entries["ForceGoogleSafeSearch"])
        assertEquals(false, entries["BuiltInDnsClientEnabled"])
        assertEquals("off", entries["DnsOverHttpsMode"])
        assertEquals(0, entries["ForceYouTubeRestrict"])
    }

    @Test
    fun resolveUrlFilterLists_blocklist_preservesBuiltInsWhenCustomExceeds1000AndDedupesCaseInsensitively() {
        val customBlocked = (1..1050).map { "custom$it.example" }.toSet() + setOf("CUSTOM1.EXAMPLE")
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            isTelegramWebBlocked = true,
            customBlockedUrls = customBlocked
        )

        val (blocklist, _) = BrowserShield.resolveUrlFilterLists(policy)

        assertEquals(BrowserUrlFilterBuilder.MAX_CHROMIUM_URL_ENTRIES, blocklist.size)
        assertTrue(blocklist.contains("web.telegram.org"))
        assertFalse(blocklist.contains("CUSTOM1.EXAMPLE") && blocklist.contains("custom1.example"))
    }

    private fun Array<String>.containsAllSafe(expected: Collection<String>): Boolean {
        val set = toHashSet()
        return expected.all { it in set }
    }
}
