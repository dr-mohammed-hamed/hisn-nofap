package com.drmohammed.antiporn.wordshield.engine

import org.junit.Assert.assertEquals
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
}
