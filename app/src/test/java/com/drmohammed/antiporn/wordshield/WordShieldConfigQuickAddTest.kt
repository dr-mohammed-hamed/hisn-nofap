package com.drmohammed.antiporn.wordshield

import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the "quick add" helpers in [WordShieldConfig]
 * ([WordShieldConfig.parseQuickAddWords], [WordShieldConfig.withQuickAddedWords],
 * and [WordShieldConfig.containsAllWordsIgnoreCase]).
 */
class WordShieldConfigQuickAddTest {

    private fun quickAdd(config: WordShieldConfig, raw: String): WordShieldConfig =
        config.withQuickAddedWords(raw)

    @Test
    fun quickAdd_arabicComma_splitsAndAppendsAllWords() {
        val config = WordShieldConfig(isEnabled = true)
        val result = quickAdd(config, "كلمة١،كلمة٢،كلمة٣")
        assertEquals(listOf("كلمة١", "كلمة٢", "كلمة٣"), result.blockedWords)
    }

    @Test
    fun quickAdd_englishComma_splitsAndAppendsAllWords() {
        val config = WordShieldConfig(isEnabled = true)
        val result = quickAdd(config, "alpha,beta,gamma")
        assertEquals(listOf("alpha", "beta", "gamma"), result.blockedWords)
    }

    @Test
    fun quickAdd_newlinesAndCarriageReturns_splitAndDropEmptySegments() {
        val config = WordShieldConfig(isEnabled = true)
        val result = quickAdd(config, "one\ntwo\rthree\r\nfour")
        assertEquals(listOf("one", "two", "three", "four"), result.blockedWords)
    }

    @Test
    fun quickAdd_mixedSeparators_splitOnAllFourDelimiters() {
        val config = WordShieldConfig(isEnabled = true, blockedWords = listOf("existing"))
        val result = quickAdd(config, "aa,bb\ncc\rdd،ee")
        assertEquals(listOf("existing", "aa", "bb", "cc", "dd", "ee"), result.blockedWords)
    }

    @Test
    fun quickAdd_whitespaceAroundTokens_isTrimmed() {
        val config = WordShieldConfig(isEnabled = true)
        val result = quickAdd(config, "  alpha  ,\tbeta\t,\n gamma \n")
        assertEquals(listOf("alpha", "beta", "gamma"), result.blockedWords)
    }

    @Test
    fun quickAdd_repeatedSeparatorsAndBlankTokens_areIgnored() {
        val config = WordShieldConfig(isEnabled = true, blockedWords = listOf("keep"))
        val result = quickAdd(config, ",,،،\n\r ,   ,")
        assertEquals(listOf("keep"), result.blockedWords)
    }

    @Test
    fun quickAdd_emptyOrWhitespaceOnlyInput_addsNothing() {
        val config = WordShieldConfig(isEnabled = true, blockedWords = listOf("keep"))
        assertEquals(listOf("keep"), quickAdd(config, "").blockedWords)
        assertEquals(listOf("keep"), quickAdd(config, "   \t\n\r ").blockedWords)
    }

    @Test
    fun quickAdd_caseInsensitiveDuplicateOfExistingWord_isNotAddedAgain() {
        val config = WordShieldConfig(isEnabled = true, blockedWords = listOf("BadWord"))
        val result = quickAdd(config, "badword,BADWORD")
        assertEquals(listOf("BadWord"), result.blockedWords)
    }

    @Test
    fun quickAdd_caseInsensitiveDuplicatesWithinInput_keepFirstOccurrence() {
        val config = WordShieldConfig(isEnabled = true)
        val result = quickAdd(config, "Alpha،alpha,ALPHA")
        assertEquals(listOf("Alpha"), result.blockedWords)
    }

    @Test
    fun quickAdd_preservesEnabledReactionAndFreezeDuration() {
        val config = WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("base"),
            reaction = WordShieldReaction.EXIT_AND_FREEZE,
            freezeDurationMinutes = 17,
            targetFortressId = "fortress_1"
        )
        val result = quickAdd(config, "new,words")

        assertTrue(result.isEnabled)
        assertEquals(WordShieldReaction.EXIT_AND_FREEZE, result.reaction)
        assertEquals(17, result.freezeDurationMinutes)
        assertEquals("fortress_1", result.targetFortressId)
        assertEquals(listOf("base", "new", "words"), result.blockedWords)
    }

    @Test
    fun quickAdd_disabledConfig_remainsDisabledAfterAdding() {
        val config = WordShieldConfig(isEnabled = false, blockedWords = listOf("base"))
        val result = quickAdd(config, "extra")
        assertFalse(result.isEnabled)
        assertEquals(listOf("base", "extra"), result.blockedWords)
    }

    @Test
    fun containsAllWordsIgnoreCase_matchesCaseInsensitiveDuplicates() {
        val config = WordShieldConfig(isEnabled = true, blockedWords = listOf("BadWord", "Another"))
        assertTrue(config.containsAllWordsIgnoreCase(listOf("badword", "ANOTHER")))
        assertFalse(config.containsAllWordsIgnoreCase(listOf("badword", "missing")))
    }

    @Test
    fun normalized_arabicDiacriticsAlefAndTaMarbuta_deduplicateToSingleEntry() {
        val config = WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("إباحة", "اباحه", "إِبَاحَةٌ", "ابـاحـة")
        ).normalized()
        assertEquals(listOf("إباحة"), config.blockedWords)
    }

    @Test
    fun normalized_andIsEffectivelyActive_rejectPunctuationAndSingleCharTokens() {
        val invalidOnly = WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("---", "!!!", "a", "و", "  ", "-x-")
        )
        assertFalse(invalidOnly.isEffectivelyActive())
        assertTrue(invalidOnly.normalized().blockedWords.isEmpty())
    }

    @Test
    fun normalized_preservesValidArabicAndEnglishWordsInOrder() {
        val config = WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("  إباحة ", "a", "---", "Alpha", "اباحه", "كلمة", "و", "beta")
        ).normalized()
        assertTrue(config.isEffectivelyActive())
        assertEquals(listOf("إباحة", "Alpha", "كلمة", "beta"), config.blockedWords)
    }

    @Test
    fun containsAllWordsIgnoreCase_matchesArabicNormalizationVariants() {
        val config = WordShieldConfig(isEnabled = true, blockedWords = listOf("  إباحة "))
        assertTrue(config.containsAllWordsIgnoreCase(listOf("اباحه", "إِبَاحَةٌ")))
        assertFalse(config.containsAllWordsIgnoreCase(listOf("اباحه", "مفقودة")))
    }

    @Test
    fun containsAllWordsIgnoreCase_ignoresInvalidAndSingleCharTokens() {
        val config = WordShieldConfig(isEnabled = true, blockedWords = listOf("a", "alpha"))
        assertTrue(config.containsAllWordsIgnoreCase(listOf("alpha", "---", "  ", "x")))
        assertFalse(config.containsAllWordsIgnoreCase(listOf("alpha", "beta")))
        assertTrue(WordShieldConfig(isEnabled = true, blockedWords = listOf("a")).containsAllWordsIgnoreCase(listOf("a")))
    }

    @Test
    fun normalized_preservesExcludedOverlapInAllAppsMode_andFiltersInSmartAutoMode() {
        val pkg = "com.example.chat"
        val allApps = WordShieldConfig(
            isEnabled = true,
            scopeMode = com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode.ALL_APPS,
            targetPackages = listOf(pkg),
            excludedPackages = listOf(pkg)
        ).normalized()
        assertEquals(listOf(pkg), allApps.excludedPackages)

        val smartAuto = allApps.copy(
            scopeMode = com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode.SMART_AUTO
        ).normalized()
        assertTrue(smartAuto.excludedPackages.isEmpty())
    }
}
