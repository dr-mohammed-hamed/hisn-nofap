package com.drmohammed.antiporn.ui.control.gate.locks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RandomSecretCodeGeneratorTest {

    @Test
    fun generatedCodesAreAlways12CharsUppercaseAndDigitsWithNoAmbiguousOrSymbolChars() {
        val forbidden = setOf('0', '1', 'O', 'I', 'l', '-', '@', '#', '%', '&', '*', '+', '=', '?', '!')
        val allowed = (RandomSecretCodeGenerator.DIGITS + RandomSecretCodeGenerator.UPPER).toSet()
        repeat(200) {
            val code = RandomSecretCodeGenerator.generate()
            assertEquals(RandomSecretCodeGenerator.CODE_LENGTH, code.length)
            assertTrue("Expected at least 4 digits in $code", code.count { it in RandomSecretCodeGenerator.DIGITS } >= 4)
            assertTrue("Expected at least 4 uppercase letters in $code", code.count { it in RandomSecretCodeGenerator.UPPER } >= 4)
            assertTrue("Unexpected char in $code", code.all { it in allowed })
            assertFalse("Forbidden char in $code", code.any { it in forbidden })
        }
    }

    @Test
    fun formatForDisplayAndNormalizeInputRoundTripCaseInsensitively() {
        val code = RandomSecretCodeGenerator.generate()
        val formatted = RandomSecretCodeGenerator.formatForDisplay(code)
        val parts = formatted.split(" - ")
        assertEquals(3, parts.size)
        assertTrue(parts.all { it.length == RandomSecretCodeGenerator.GROUP_SIZE })
        assertEquals(code, RandomSecretCodeGenerator.normalizeInput(formatted))
        assertEquals(code, RandomSecretCodeGenerator.normalizeInput(formatted.lowercase()))
    }

    @Test
    fun normalizeLegacyCaseSensitiveInputPreservesCaseAndSymbols() {
        val legacy = "Ab3#C - d5%Ef - 7@Gh9"
        assertEquals("Ab3#Cd5%Ef7@Gh9", RandomSecretCodeGenerator.normalizeLegacyCaseSensitiveInput(legacy))
    }
}
