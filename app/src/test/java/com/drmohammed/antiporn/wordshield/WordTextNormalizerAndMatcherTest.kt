package com.drmohammed.antiporn.wordshield

import com.drmohammed.antiporn.wordshield.engine.WordAhoCorasickMatcher
import com.drmohammed.antiporn.wordshield.engine.WordTextNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WordTextNormalizerAndMatcherTest {

    @Test
    fun arabicNormalization_stripsDiacriticsTatweelZeroWidthAndNormalizesLetters() {
        val matcher = WordAhoCorasickMatcher(listOf("تجربة", "إباحة"))

        // Diacritics + Tatweel + Ta Marbuta / Ha
        assertTrue(matcher.containsBlockedWord("تَـجْـرِبَـة"))
        assertTrue(matcher.containsBlockedWord("تجربه"))
        // Zero-width characters
        assertTrue(matcher.containsBlockedWord("ت\u200Bج\u200Dر\uFEFFب\u2060ة"))
        // Alef variants
        assertTrue(matcher.containsBlockedWord("اباحه"))
        assertTrue(matcher.containsBlockedWord("أباحة"))
        assertTrue(matcher.containsBlockedWord("آباحه"))
    }

    @Test
    fun latinObfuscation_catchesDotsSpacesDashesAndMixedCase() {
        val matcher = WordAhoCorasickMatcher(listOf("xnxx", "pornhub"))

        assertTrue(matcher.containsBlockedWord("XNXX"))
        assertTrue(matcher.containsBlockedWord("x.n.x.x"))
        assertTrue(matcher.containsBlockedWord("x n x x"))
        assertTrue(matcher.containsBlockedWord("x-n_x*x"))
        assertTrue(matcher.containsBlockedWord("visit p.o.r.n.h.u.b now"))
        assertTrue(matcher.containsBlockedWord("p o r n h u b"))
    }

    @Test
    fun scunthorpeSafety_protectsBenignWordsContainingShortTokens() {
        val matcher = WordAhoCorasickMatcher(listOf("sex", "xxx", "سكس"))

        // Benign words containing short token must NOT match
        assertFalse(matcher.containsBlockedWord("essex"))
        assertFalse(matcher.containsBlockedWord("sussex county"))
        assertFalse(matcher.containsBlockedWord("as example"))
        assertFalse(matcher.containsBlockedWord("axxxb"))
        assertFalse(matcher.containsBlockedWord("كسكس مغربي"))

        // Exact or standalone obfuscated short tokens MUST match
        assertTrue(matcher.containsBlockedWord("sex"))
        assertTrue(matcher.containsBlockedWord("hello sex world"))
        assertTrue(matcher.containsBlockedWord("hello s.e.x world"))
        assertTrue(matcher.containsBlockedWord("hello s e x world"))
        assertTrue(matcher.containsBlockedWord("س.ك.س"))
        assertTrue(matcher.containsBlockedWord("س ك س"))
    }

    @Test
    fun multiWordPhrase_matchesNormalAndCollapsed() {
        val matcher = WordAhoCorasickMatcher(listOf("bad phrase"))

        assertTrue(matcher.containsBlockedWord("this is a BAD PHRASE here"))
        assertTrue(matcher.containsBlockedWord("bad.phrase"))
        assertFalse(matcher.containsBlockedWord("this is a good phrase"))
    }

    @Test
    fun normalizer_producesExpectedForms() {
        val input = WordTextNormalizer.normalizeInput("  Hello   S.E.X  أَبَا\u0640ة\u200B ")
        assertEquals("hello s e x اباه", input.normalizedText)
        assertEquals("hellosexاباه", input.collapsedText)
        assertTrue(input.standaloneCollapsedTokens.contains("sex"))
    }

    @Test
    fun largeWordList_buildsAndMatchesQuickly() {
        val words = (1..5_000).map { "blockedword$it" }
        val startBuildMs = System.currentTimeMillis()
        val matcher = WordAhoCorasickMatcher(words)
        val buildElapsedMs = System.currentTimeMillis() - startBuildMs

        val startQueryMs = System.currentTimeMillis()
        repeat(1_000) { idx ->
            assertFalse(matcher.containsBlockedWord("completely benign sentence number $idx"))
        }
        assertTrue(matcher.containsBlockedWord("typing blockedword4999 in browser"))
        val queryElapsedMs = System.currentTimeMillis() - startQueryMs

        assertTrue("Build took too long: ${buildElapsedMs}ms", buildElapsedMs < 2_000L)
        assertTrue("1000 queries took too long: ${queryElapsedMs}ms", queryElapsedMs < 1_000L)
    }
}
