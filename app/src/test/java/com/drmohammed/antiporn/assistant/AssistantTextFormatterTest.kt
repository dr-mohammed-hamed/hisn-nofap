package com.drmohammed.antiporn.assistant

import com.drmohammed.antiporn.assistant.ui.AssistantTextFormatter
import org.junit.Assert.assertEquals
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
}
