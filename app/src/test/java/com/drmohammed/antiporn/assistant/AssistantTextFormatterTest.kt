package com.drmohammed.antiporn.assistant

import com.drmohammed.antiporn.assistant.ui.AssistantTextFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantTextFormatterTest {

    @Test
    fun `parseBoldSegments strips double asterisks and records exact ranges`() {
        val input = "أهلاً بك في **حِصن** — فعّل **درع الكلمات** الآن."
        val (plain, ranges) = AssistantTextFormatter.parseBoldSegments(input)

        assertEquals("أهلاً بك في حِصن — فعّل درع الكلمات الآن.", plain)
        assertEquals(2, ranges.size)
        assertEquals("حِصن", plain.substring(ranges[0].start, ranges[0].end))
        assertEquals("درع الكلمات", plain.substring(ranges[1].start, ranges[1].end))
    }

    @Test
    fun `parseBoldSegments returns unchanged text when no bold markers exist`() {
        val input = "وعليكم السلام، كيف أساعدك اليوم؟"
        val (plain, ranges) = AssistantTextFormatter.parseBoldSegments(input)

        assertEquals(input, plain)
        assertTrue(ranges.isEmpty())
    }

    @Test
    fun `parseMarkdownLines strips heading hashes and normalizes bullet prefixes`() {
        val input = "### خطة الحماية\n- فعّل **حارس DNS**\n* راجع `adb shell` لاحقاً"
        val doc = AssistantTextFormatter.parseStructuredLines(input)

        assertEquals("خطة الحماية\n• فعّل حارس DNS\n• راجع adb shell لاحقاً", doc.plainText)
        assertEquals(3, doc.lineRanges.size)
        assertEquals(AssistantTextFormatter.LineKind.HEADING, doc.lineRanges[0].kind)
        assertEquals(AssistantTextFormatter.LineKind.BULLET, doc.lineRanges[1].kind)
        assertEquals(AssistantTextFormatter.LineKind.BULLET, doc.lineRanges[2].kind)
        assertEquals(2, doc.inlineRanges.size)
        assertEquals(AssistantTextFormatter.InlineKind.BOLD, doc.inlineRanges[0].kind)
        assertEquals(AssistantTextFormatter.InlineKind.CODE, doc.inlineRanges[1].kind)
    }

    @Test
    fun `formatRichText preserves plain text safety with no URL spans`() {
        val input = "زر https://example.com أو استخدم *التركيز* مع **حِصن**"
        val doc = AssistantTextFormatter.parseStructuredLines(input)

        assertTrue(doc.plainText.contains("https://example.com"))
        assertFalse(doc.plainText.contains("*"))
        assertEquals(2, doc.inlineRanges.size)
        assertEquals(AssistantTextFormatter.InlineKind.ITALIC, doc.inlineRanges[0].kind)
        assertEquals(AssistantTextFormatter.InlineKind.BOLD, doc.inlineRanges[1].kind)
    }
}
