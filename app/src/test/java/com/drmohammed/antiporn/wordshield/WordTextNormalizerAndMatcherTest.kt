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

    @Test
    fun elongationObfuscation_catchesArabicAndLatinRepeatedChars() {
        val matcher = WordAhoCorasickMatcher(listOf("facebook", "porn", "xnxx", "سكس"))

        assertTrue(matcher.containsBlockedWord("facebooooook"))
        assertTrue(matcher.containsBlockedWord("pooooorn"))
        assertTrue(matcher.containsBlockedWord("xnxxxx"))
        assertTrue(matcher.containsBlockedWord("سكسسسس"))
        assertFalse(matcher.containsBlockedWord("xnx"))
        assertFalse(matcher.containsBlockedWord("كسكس مغربي"))

        val input = WordTextNormalizer.normalizeInput("f4ceb0000k 1000")
        assertEquals("f4ceb0000k1000", input.collapsedText)
        assertEquals("facebok10", input.deduplicatedCollapsedText)
        assertEquals("facebook100", input.maxTwoDecodedCollapsedText)
        assertTrue("facebook" in input.deobfuscatedStandaloneTokens)
        assertTrue("1000" in input.deobfuscatedStandaloneTokens)
        assertFalse("iooo" in input.deobfuscatedStandaloneTokens)
    }

    @Test
    fun dedupAndUnicodeHardening_preventsBenignFalsePositivesAndEmojiBidiNbspBypasses() {
        val matcher = WordAhoCorasickMatcher(listOf("nigger", "sex", "facebook", "سكس"))

        // Double-letter root collapse must not match benign words
        assertFalse(matcher.containsBlockedWord("Nigeria"))
        assertFalse(matcher.containsBlockedWord("Nigerian history"))
        assertTrue(matcher.containsBlockedWord("niggggger"))
        assertTrue(matcher.containsBlockedWord("visitfacebooooook"))

        // Emoji / surrogate, NBSP, and bidi directional isolate/override bypasses must be caught
        assertTrue(matcher.containsBlockedWord("🔥sex🔥"))
        assertTrue(matcher.containsBlockedWord("hello\u00A0sex\u00A0world"))
        assertTrue(matcher.containsBlockedWord("f\u2066ace\u202Ebook"))
        assertTrue(matcher.containsBlockedWord("س\u2066ك\u202Eس"))
    }

    @Test
    fun leetspeakObfuscation_catchesMixedTokensWithoutTriggeringOnPureNumbers() {
        val matcher = WordAhoCorasickMatcher(listOf("facebook", "porn", "sex", "east", "io"))

        assertTrue(matcher.containsBlockedWord("f4ceb00k"))
        assertTrue(matcher.containsBlockedWord("p0rn"))
        assertTrue(matcher.containsBlockedWord("s3x"))
        assertTrue(matcher.containsBlockedWord("f@cebook"))

        assertFalse(matcher.containsBlockedWord("1000"))
        assertFalse(matcher.containsBlockedWord("3457"))
        assertFalse(matcher.containsBlockedWord("essex"))
        assertFalse(matcher.containsBlockedWord("sussex"))
    }

    @Test
    fun largeWordList_remainsFastWithDeobfuscationEnabled() {
        val words = (1..5_000).map { "blockedword$it" }
        val startBuildMs = System.currentTimeMillis()
        val matcher = WordAhoCorasickMatcher(words)
        val buildElapsedMs = System.currentTimeMillis() - startBuildMs

        val startQueryMs = System.currentTimeMillis()
        repeat(1_000) { idx ->
            assertFalse(matcher.containsBlockedWord("completely benign sentence number $idx with 2026"))
        }
        assertTrue(matcher.containsBlockedWord("typing blockedword4999 in browser"))
        assertTrue(matcher.containsBlockedWord("typing bl0ck3dwoooord2888 in browser"))
        val queryElapsedMs = System.currentTimeMillis() - startQueryMs

        assertTrue("Build took too long: ${buildElapsedMs}ms", buildElapsedMs < 2_000L)
        assertTrue("1000 queries took too long: ${queryElapsedMs}ms", queryElapsedMs < 1_000L)
    }

    @Test
    fun leetspeakWithSeparatorsSpacesNbspAndIgnorableControls_isCaughtSafely() {
        val matcher = WordAhoCorasickMatcher(listOf("porn", "sex", "pornhub", "xvideos", "سكس"))

        // Short tokens with Leet + separator / NBSP
        assertTrue(matcher.containsBlockedWord("p0rn.com"))
        assertTrue(matcher.containsBlockedWord("s3x-video"))
        assertTrue(matcher.containsBlockedWord("hello\u00A0s3x\u00A0world"))
        assertTrue(matcher.containsBlockedWord("hello\u00A0p0rn\u00A0world"))
        assertFalse(matcher.containsBlockedWord("hello\u00A01000"))

        // Space-separated Leet on non-dedup long words
        assertTrue(matcher.containsBlockedWord("p 0 r n h u b"))
        assertTrue(matcher.containsBlockedWord("visit x v 1 d e 0 s"))

        // Arabic Letter Mark (U+061C) and Combining Grapheme Joiner (U+034F)
        assertTrue(matcher.containsBlockedWord("س\u061Cك\u034Fس"))

        // Surrogate-safe truncation at MAX_INPUT_SCAN_CHARS
        val prefix = "a".repeat(WordTextNormalizer.MAX_INPUT_SCAN_CHARS - 1)
        val inputWithSplitEmoji = "$prefix🔥"
        val normalized = WordTextNormalizer.normalizeInput(inputWithSplitEmoji)
        assertEquals(prefix, normalized.collapsedText)
    }

    @Test
    fun arabicFourCharSmartMatching_matchesDefinitePrefixDigitsAndUrlWithoutBreakingShortBoundaries() {
        val matcher = WordAhoCorasickMatcher(listOf("خالد", "جنس", "sex"))

        // 4-letter Arabic pattern matches exact, definite article, trailing digits, and URL path
        assertTrue(matcher.containsBlockedWord("خالد"))
        assertTrue(matcher.containsBlockedWord("الخالد"))
        assertTrue(matcher.containsBlockedWord("خالد1"))
        assertTrue(matcher.containsBlockedWord("site.com/خالد"))

        // 3-letter Arabic pattern remains exact-word boundary matched
        assertTrue(matcher.containsBlockedWord("جنس"))
        assertFalse(matcher.containsBlockedWord("جنسية"))

        // Short Latin token <= 4 chars remains exact-word boundary matched
        assertTrue(matcher.containsBlockedWord("sex"))
        assertFalse(matcher.containsBlockedWord("Essex"))
    }

    @Test
    fun arabicFourCharSmartMatching_preventsCrossWordAndIntraWordFalsePositives() {
        val matcher = WordAhoCorasickMatcher(listOf("خالد", "عاري", "مثلي"))

        // Arabic-Indic trailing digit still matches
        assertTrue(matcher.containsBlockedWord("خالد١"))

        // Cross-word collapsed collision ("تاريخالدواء" contains "خالد") must NOT match
        assertFalse(matcher.containsBlockedWord("تاريخ الدواء"))
        assertFalse(matcher.containsBlockedWord("تاريخ الدولة"))

        // Intra-word benign Arabic words must NOT match
        assertFalse(matcher.containsBlockedWord("تعاريف"))
        assertFalse(matcher.containsBlockedWord("معارف"))
        assertFalse(matcher.containsBlockedWord("ممثلين"))
        assertFalse(matcher.containsBlockedWord("الممثلة"))
    }

    @Test
    fun persianUrduLookalikes_areNormalizedToCanonicalArabicLetters() {
        val matcher = WordAhoCorasickMatcher(listOf("سكس", "اباحة", "عاري"))

        // Persian/Urdu Kaf (\u06A9, \u06AA, \u06AF) -> ك
        assertTrue(matcher.containsBlockedWord("س\u06A9س"))
        assertTrue(matcher.containsBlockedWord("س\u06AAس"))
        assertTrue(matcher.containsBlockedWord("س\u06AFس"))

        // Persian/Urdu Heh (\u06C0, \u06C1, \u06D5) -> ه
        assertTrue(matcher.containsBlockedWord("اباح\u06C0"))
        assertTrue(matcher.containsBlockedWord("اباح\u06C1"))
        assertTrue(matcher.containsBlockedWord("اباح\u06D5"))

        // Persian/Urdu Yeh (\u06CC, \u06D0, \u06D2) -> ي
        assertTrue(matcher.containsBlockedWord("عار\u06CC"))
        assertTrue(matcher.containsBlockedWord("عار\u06D0"))
        assertTrue(matcher.containsBlockedWord("عار\u06D2"))
    }

    @Test
    fun leadingWhitespaceAndIgnorablePadding_doesNotBypassScanLimitWhileRespectingRawCap() {
        val matcher = WordAhoCorasickMatcher(listOf("pornhub", "سكس"))

        // 8,000 leading spaces (> 4,096 old raw truncation, < 32,768 raw cap) must still match
        assertTrue(matcher.containsBlockedWord(" ".repeat(8_000) + "pornhub"))
        // 8,000 leading zero-width ignorables must still match
        assertTrue(matcher.containsBlockedWord("\u200B".repeat(8_000) + "سكس"))

        // Input beyond MAX_RAW_SCAN_CHARS (32,768) is bounded for DoS safety
        val beyondRawCap = " ".repeat(WordTextNormalizer.MAX_RAW_SCAN_CHARS + 100) + "pornhub"
        assertFalse(matcher.containsBlockedWord(beyondRawCap))
    }
}
