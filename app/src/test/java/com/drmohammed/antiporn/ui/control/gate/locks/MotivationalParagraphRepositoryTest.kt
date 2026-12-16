package com.drmohammed.antiporn.ui.control.gate.locks

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MotivationalParagraphRepositoryTest {

    private fun createRepo(): MotivationalParagraphRepository {
        val candidates = listOf(
            File("app/src/main/assets/${MotivationalParagraphRepository.ASSET_FILE_NAME}"),
            File("src/main/assets/${MotivationalParagraphRepository.ASSET_FILE_NAME}")
        )
        val assetFile = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate ${MotivationalParagraphRepository.ASSET_FILE_NAME}")
        return MotivationalParagraphRepository { assetFile.inputStream() }
    }

    @Test
    fun assetContainsAtLeast15ValidArabicAndEnglishParagraphs() = runBlocking {
        val repo = createRepo()
        val items = repo.loadParagraphs()
        assertTrue("Expected >= 15 paragraphs, got ${items.size}", items.size >= 15)
        items.forEach { item ->
            assertTrue("Arabic too short for ${item.id}", item.arabic.length >= 120)
            assertTrue("English too short for ${item.id}", item.english.length >= 120)
        }
    }

    @Test
    fun normalizeForComparisonHandlesArabicDiacriticsAlefAndWhitespace() {
        val repo = createRepo()
        val a = repo.normalizeForComparison("أَنَا أَخْتَارُ  حَيَاةً نَقِيَّةً")
        val b = repo.normalizeForComparison("انا اختار حياه نقيه")
        assertEquals(a, b)
        assertNotEquals(a, repo.normalizeForComparison("انا اختار"))
    }

    @Test
    fun pickRandomParagraphAvoidsExcludedId() = runBlocking {
        val repo = createRepo()
        val items = repo.loadParagraphs()
        val excluded = items.first().id
        repeat(20) {
            val picked = repo.pickRandomParagraph("ar", excludeId = excluded)
            assertNotEquals(excluded, picked.id)
        }
    }

    @Test
    fun malformedJsonFallsBackAndCachesFallbackItem() = runBlocking {
        var reads = 0
        val brokenRepo = MotivationalParagraphRepository {
            reads++
            "{invalid-json".byteInputStream()
        }
        val first = brokenRepo.loadParagraphs()
        val second = brokenRepo.loadParagraphs()
        assertEquals(1, first.size)
        assertEquals("fallback", first.first().id)
        assertEquals(first, second)
        assertEquals(1, reads)
    }

    @Test
    fun normalizeForComparisonStripsArabicAndEnglishPunctuation() {
        val repo = createRepo()
        val withPunctuation = repo.normalizeForComparison("الثبات، قوة؛ والإرادة! طريق؟ للنجاح, always. steady!")
        val withoutPunctuation = repo.normalizeForComparison("الثبات قوه والاراده طريق للنجاح always steady")
        assertEquals(withoutPunctuation, withPunctuation)
    }
}
