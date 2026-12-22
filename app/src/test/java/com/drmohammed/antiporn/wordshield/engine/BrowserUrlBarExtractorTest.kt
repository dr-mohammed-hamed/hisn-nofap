package com.drmohammed.antiporn.wordshield.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserUrlBarExtractorTest {

    @Test
    fun normalizeUrlForMatching_decodesArabicPercentEncodingAndReplacesPlusWithSpace() {
        val raw = "https://www.google.com/search?q=%D8%AA%D8%AC%D8%B1%D8%A8%D8%A9+test"
        val normalized = BrowserUrlBarExtractor.normalizeUrlForMatching(raw)
        assertEquals("https://www.google.com/search?q=تجربة test", normalized)
    }

    @Test
    fun normalizeUrlForMatching_handlesMalformedPercentEncodingSafely() {
        val raw = "https://example.com/100%+safe"
        val normalized = BrowserUrlBarExtractor.normalizeUrlForMatching(raw)
        assertEquals("https://example.com/100% safe", normalized)
    }

    @Test
    fun urlBarViewIdSuffixes_includesEdgeOperaDuckDuckGoAndOppoRealmeSuffixes() {
        val suffixes = BrowserUrlBarExtractor.URL_BAR_VIEW_ID_SUFFIXES
        assertTrue("url_bar" in suffixes)
        assertTrue("search_box_text" in suffixes)
        assertTrue("url_field" in suffixes)
        assertTrue("omniboxTextInput" in suffixes)
        assertTrue("search_url_input" in suffixes)
        assertTrue("url_input" in suffixes)
        assertTrue("address_bar_edit" in suffixes)
    }

    @Test
    fun extractUrlTargetCandidate_preservesHostAndPathStrippingQueryAndFragment() {
        assertEquals(
            "youtube.com/shorts/abc123",
            BrowserUrlBarExtractor.extractUrlTargetCandidate("https://www.youtube.com/shorts/abc123?feature=share#top")
        )
        assertEquals(
            "example.com",
            BrowserUrlBarExtractor.extractUrlTargetCandidate("https://example.com/")
        )
        assertEquals(
            "youtube.com",
            BrowserUrlBarExtractor.extractUrlTargetCandidate("https://youtube.com?next=/shorts")
        )
        assertEquals(
            "youtube.com",
            BrowserUrlBarExtractor.extractUrlTargetCandidate("https://youtube.com#tab=/shorts")
        )
        assertEquals(
            "youtube.com/shorts",
            BrowserUrlBarExtractor.extractUrlTargetCandidate("https://youtube.com//shorts/")
        )
        assertEquals(
            "youtube.com/shorts",
            BrowserUrlBarExtractor.extractUrlTargetCandidate("https://youtube.com\\shorts")
        )
    }
}
