package com.drmohammed.antiporn.ui.control.gate.locks

import org.junit.Assert.assertEquals
import org.junit.Test

class SecretCodeInputFormatterTest {

    @Test
    fun formatsProgressiveTypingWithHyphensAndCursor() {
        val result = SecretCodeInputFormatter.formatForInput("a7k9m", 5)
        assertEquals("A7K9-M", result.formattedText)
        assertEquals(5, result.cleanLength)
        assertEquals(6, result.cursorPosition)
    }

    @Test
    fun capsAt12CleanCharacters() {
        val result = SecretCodeInputFormatter.formatForInput("a7k9m2p4x8q3zzzz", 16)
        assertEquals("A7K9-M2P4-X8Q3", result.formattedText)
        assertEquals(12, result.cleanLength)
        assertEquals(14, result.cursorPosition)
    }

    @Test
    fun handlesMidStringInsertionCursor() {
        val result = SecretCodeInputFormatter.formatForInput("A7K9M2P4", 4)
        assertEquals("A7K9-M2P4", result.formattedText)
        assertEquals(8, result.cleanLength)
        assertEquals(4, result.cursorPosition)
    }

    @Test
    fun handlesEmptyAndSpacesOnly() {
        val result = SecretCodeInputFormatter.formatForInput("  -  ", 5)
        assertEquals("", result.formattedText)
        assertEquals(0, result.cleanLength)
        assertEquals(0, result.cursorPosition)
    }

    @Test
    fun stripsNonAsciiAndSurrogatesWithoutCursorDrift() {
        val result = SecretCodeInputFormatter.formatForInput("aß\uD83D\uDE007k9", 7)
        assertEquals("A7K9", result.formattedText)
        assertEquals(4, result.cleanLength)
        assertEquals(4, result.cursorPosition)
    }
}
