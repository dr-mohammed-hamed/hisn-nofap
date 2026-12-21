package com.drmohammed.antiporn.wordshield.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserUrlBarExtractorFallbackTest {

    @Test
    fun extractHostCandidate_parsesFullHttpsUrlAndStripsWww() {
        assertEquals(
            "reddit.com",
            BrowserUrlBarExtractor.extractHostCandidate("https://www.reddit.com/r/android?sort=top")
        )
        assertEquals(
            "example.org",
            BrowserUrlBarExtractor.extractHostCandidate("http://example.org:8080/page#top")
        )
    }

    @Test
    fun extractHostCandidate_parsesBareDomainFromViaToolbar() {
        assertEquals("reddit.com", BrowserUrlBarExtractor.extractHostCandidate("reddit.com"))
        assertEquals("facebook.com", BrowserUrlBarExtractor.extractHostCandidate("facebook.com/home"))
    }

    @Test
    fun extractHostCandidate_rejectsNormalProseSentencesWithSpaces() {
        assertNull(BrowserUrlBarExtractor.extractHostCandidate("Visit reddit.com for news"))
        assertNull(BrowserUrlBarExtractor.extractHostCandidate("hello world"))
        assertNull(BrowserUrlBarExtractor.extractHostCandidate("   "))
        assertNull(BrowserUrlBarExtractor.extractHostCandidate("127.0.0.1"))
    }

    @Test
    fun extractHostCandidate_handlesSubdomainsAndMobilePrefix() {
        assertEquals("m.facebook.com", BrowserUrlBarExtractor.extractHostCandidate("https://m.facebook.com/feed"))
        assertEquals("old.reddit.com", BrowserUrlBarExtractor.extractHostCandidate("old.reddit.com/r/all"))
    }

    @Test
    fun extractHostCandidate_handlesSpacesInQueryAndEncodedUrls() {
        assertEquals(
            "reddit.com",
            BrowserUrlBarExtractor.extractHostCandidate("https://reddit.com/search?q=hello world")
        )
        assertEquals(
            "reddit.com",
            BrowserUrlBarExtractor.extractHostCandidate("https://reddit.com/search?q=hello%20world+test")
        )
        assertEquals(
            "blocked.com",
            BrowserUrlBarExtractor.extractHostCandidate("view-source:https://www.blocked.com/path")
        )
    }

    @Test
    fun extractHostCandidate_handlesUserinfoAndPreventsSpoofing() {
        assertEquals(
            "reddit.com",
            BrowserUrlBarExtractor.extractHostCandidate("https://user:pass@reddit.com/r/all")
        )
        assertEquals(
            "good.com",
            BrowserUrlBarExtractor.extractHostCandidate("http://blocked.com:80@good.com/page")
        )
    }

    @Test
    fun extractHostCandidate_convertsIdnToAsciiPunycode() {
        assertEquals(
            "xn--bcher-kva.example",
            BrowserUrlBarExtractor.extractHostCandidate("https://bücher.example/books")
        )
    }
}
