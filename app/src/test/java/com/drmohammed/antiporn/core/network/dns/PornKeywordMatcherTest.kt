package com.drmohammed.antiporn.core.network.dns

import org.junit.Assert.*
import org.junit.Test

class PornKeywordMatcherTest {

    @Test
    fun testAdultDomainsDetection() {
        val adultDomains = listOf(
            "pornhub.com",
            "www.xvideos.com",
            "m.redtube.com",
            "sub.xnxx.com",
            "xhamster.com",
            "youporn.com",
            "chaturbate.com",
            "onlyfans.com",
            "stripchat.com",
            "livejasmin.com",
            "cam4.com",
            "bongacams.com",
            "brazzers.com",
            "spankbang.com",
            "eporner.com",
            "beeg.com",
            "erome.com",
            "m.erome.com",
            "www.cam4.com",
            "free-erome-pics.com",
            "123cam4.net",
            "jable.tv",
            "hentaihaven.xxx",
            "free-xxx-videos.net"
        )

        for (domain in adultDomains) {
            assertTrue("Domain $domain must be detected as adult", PornKeywordMatcher.isAdultDomain(domain))
        }
    }

    @Test
    fun testZeroFalsePositivesForLegitimateDomains() {
        // Scunthorpe problem prevention & legitimate common sites
        val legitimateDomains = listOf(
            "sussex.ac.uk",
            "essex.gov.uk",
            "middlesex.ac.uk",
            "google.com",
            "google-analytics.com",
            "classroom.google.com",
            "analytics.twitter.com",
            "facebook.com",
            "wikipedia.org",
            "github.com",
            "stackoverflow.com",
            "microsoft.com",
            "apple.com",
            "cloudflare.com",
            "amazon.com",
            "scunthorpe.gov.uk",
            "pass.gov.eg",
            "classic.autotrader.co.uk",
            "stjerome.edu",
            "jerome.org",
            "beegarden.com",
            "beegees.com",
            "webcam4k.com",
            "manejable.es",
            "trabajable.es",
            "heteromeric.org"
        )

        for (domain in legitimateDomains) {
            assertFalse("Domain $domain must NOT be false-flagged as adult!", PornKeywordMatcher.isAdultDomain(domain))
        }
    }

    @Test
    fun testAhoCorasickEquivalenceAgainstReferenceAcrossEdgeCases() {
        val edgeCases = mutableListOf(
            "",
            "   ",
            ".",
            "...",
            "www.",
            "www.   ",
            "www.www.pornhub.com",
            "  WWW.PorNHub.CoM.  ",
            "www.xvideos.com..",
            "sussex-pornhub.com",
            "porn-sussex.com",
            "myanalyticsxvideos.net",
            "beegarden.com",
            "beegarden-beeg.com",
            "free-beeg-18.com",
            "123cam4.net",
            "12cam4.net",
            "12cam456.net",
            "cam4123.net",
            "webcam4k.com",
            "webcam4k-cam4.net",
            "pass.gov.eg",
            "sex18.example.com",
            "18sex.example.com",
            "18sex24.example.com",
            "sussex_porn.com",
            "porn_sussex.com",
            "a--porn--b.com",
            "-porn.com",
            "porn-.com",
            "jerome-erome.net",
            "stjerome.edu",
            "noterome.com",
            "erome.com.",
            "a.b.c.jable.tv",
            "notjable.tv",
            "notbeeg.com",
            "beeg.com.evil.org",
            "heavy-r.com",
            "sub.heavy-r.net",
            "rec-tube.org",
            "heavy_r.com",
            "rec_tube.org",
            "nhentai.net",
            "hentai.example.com",
            "myrule34site.org",
            "7mmtv.sx",
            "clips4sale.com",
            "flirt4free.com",
            "avgle.com",
            "missav.ws",
            "netflav.com",
            "supjav.com",
            "classroomiddlesex.org",
            "classroomiddlesexpornhub.org",
            "jeromessex.org",
            "manejable-jable.es",
            "trabajable-jable.es",
            "heteromeric-erome.org",
            "analytics-xnxx.com",
            "document-stripchat.net",
            "assessment-onlyfans.io",
            "expression-brazzers.org",
            "possession-spankbang.com",
            "obsession-redtube.com",
            "intersex.org",
            "intersex-sex.org",
            "123.456.789",
            "a.b.c",
            "xn--bcher-kva.example",
            "xn--nxasmq6b.com",
            "münchen.de",
            "موقع.شبكة",
            "pornhub.مصر",
            "café-porn.fr",
            "İ.porn.com",
            "İSTANBUL.COM",
            "İSTANBUL-PORN.COM",
            "PORNHUB.İSTANBUL",
            ".pornhub.com",
            "a..pornhub.com",
            "..porn..com",
            ".erome.com",
            "sussex18",
            "12sussex34",
            "sussex18.com",
            "12sussex34.com",
            "pornhub\t.com",
            "a\tpornhub.com",
            "PORN.COM",
            "FREE_XXX_24.ORG",
            "sub.milf99.example",
            "12nude34.example",
            "nsfw-guide.net",
            "pussycat.com",
            "pussy-cat.com",
            "incestuous.example",
            "incest-story.example",
            "boobs-art.example",
            "tits-99.example",
            "bdsm.example",
            "slut.example",
            "slutload.example",
            "porn.sussex.ac.uk",
            "sussex.analytics.classroom.com",
            "beegees-fans.com",
            "middlesex-university.ac.uk",
            "essex-county.gov.uk",
            "api.github.com",
            "connectivitycheck.gstatic.com",
            "play.googleapis.com",
            "cdn.cloudflare.net",
            "sub.domain.co.uk"
        )

        // Add every root token wrapped in benign prefix/suffix and every short token with delimiters/digits
        for (token in PornKeywordMatcher.UNAMBIGUOUS_ROOT_TOKENS) {
            edgeCases.add("$token.com")
            edgeCases.add("www.$token.org")
            edgeCases.add("pre${token}post.net")
            edgeCases.add("sussex-$token.net")
            edgeCases.add("analytics${token}classroom.org")
            edgeCases.add("sub.${token.uppercase()}.COM.")
        }
        for (short in PornKeywordMatcher.BOUNDARY_STRICT_SHORT_TOKENS) {
            edgeCases.add("$short.com")
            edgeCases.add("free-$short-hd.org")
            edgeCases.add("free_${short}_hd.org")
            edgeCases.add("${short}18.net")
            edgeCases.add("99${short}.net")
            edgeCases.add("12${short}34.net")
            edgeCases.add("alpha${short}beta.com")
            edgeCases.add("sussex-${short}.ac.uk")
        }
        for (exact in PornKeywordMatcher.EXACT_ADULT_DOMAINS) {
            edgeCases.add(exact)
            edgeCases.add("www.$exact")
            edgeCases.add("m.cdn.$exact")
            edgeCases.add("prefix$exact")
            edgeCases.add("$exact.example.org")
        }

        // Deterministic combinatorial matrix (safe word + separator + token)
        for (safe in PornKeywordMatcher.SAFE_WORD_ALLOWLIST) {
            edgeCases.add("$safe.com")
            edgeCases.add("my$safe.com")
            edgeCases.add("$safe-site.org")
            edgeCases.add("${safe}pornhub.com")
            edgeCases.add("${safe}123.com")
        }

        assertFalse(PornKeywordMatcher.isAdultDomain("sussex18"))
        assertFalse(PornKeywordMatcher.isAdultDomain("12sussex34"))

        assertTrue("Expected > 200 edge cases, got ${edgeCases.size}", edgeCases.size > 200)
        for (domain in edgeCases) {
            val expected = referenceIsAdultDomain(domain)
            val actual = PornKeywordMatcher.isAdultDomain(domain)
            assertEquals("Mismatch for domain='$domain'", expected, actual)
        }
    }

    private fun referenceIsAdultDomain(rawDomain: String): Boolean {
        val safeWordAllowlist = PornKeywordMatcher.SAFE_WORD_ALLOWLIST
        var domain = rawDomain.trim().lowercase().trimEnd('.')
        if (domain.startsWith("www.")) {
            domain = domain.substring(4)
        }
        if (domain.isBlank()) return false

        for (exact in PornKeywordMatcher.EXACT_ADULT_DOMAINS) {
            if (domain == exact || domain.endsWith(".$exact")) {
                return true
            }
        }

        val labels = domain.split('.')
        if (labels.isEmpty()) return false

        for (label in labels) {
            if (safeWordAllowlist.contains(label)) continue
            var maskedLabel = label
            for (safe in safeWordAllowlist) {
                if (maskedLabel.contains(safe)) {
                    maskedLabel = maskedLabel.replace(safe, " ")
                }
            }
            for (token in PornKeywordMatcher.UNAMBIGUOUS_ROOT_TOKENS) {
                if (maskedLabel.contains(token)) {
                    return true
                }
            }
        }

        for (label in labels) {
            if (safeWordAllowlist.contains(label)) continue
            val segments = label.split('-', '_')
            for (segment in segments) {
                if (safeWordAllowlist.contains(segment)) continue
                if (PornKeywordMatcher.BOUNDARY_STRICT_SHORT_TOKENS.contains(segment)) {
                    return true
                }
                val strippedBoth = segment.trim { it.isDigit() }
                val strippedLeading = segment.trimStart { it.isDigit() }
                val strippedTrailing = segment.trimEnd { it.isDigit() }
                if (PornKeywordMatcher.BOUNDARY_STRICT_SHORT_TOKENS.contains(strippedBoth) ||
                    PornKeywordMatcher.BOUNDARY_STRICT_SHORT_TOKENS.contains(strippedLeading) ||
                    PornKeywordMatcher.BOUNDARY_STRICT_SHORT_TOKENS.contains(strippedTrailing)
                ) {
                    return true
                }
            }
        }
        return false
    }
}
