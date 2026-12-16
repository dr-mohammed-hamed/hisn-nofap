package com.drmohammed.antiporn.ui.control.gate.locks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RandomSecretCodeGeneratorTest {

    @Test
    fun generatedCodesAreAlways15CharsWithAllCharacterClassesAndNoAmbiguousChars() {
        val forbidden = setOf('0', '1', 'O', 'I', 'l', '-')
        repeat(200) {
            val code = RandomSecretCodeGenerator.generate()
            assertEquals(RandomSecretCodeGenerator.CODE_LENGTH, code.length)
            assertTrue("Missing digit in $code", code.any { it in RandomSecretCodeGenerator.DIGITS })
            assertTrue("Missing upper in $code", code.any { it in RandomSecretCodeGenerator.UPPER })
            assertTrue("Missing lower in $code", code.any { it in RandomSecretCodeGenerator.LOWER })
            assertTrue("Missing symbol in $code", code.any { it in RandomSecretCodeGenerator.SYMBOLS })
            assertFalse("Forbidden char in $code", code.any { it in forbidden })
        }
    }

    @Test
    fun formatForDisplayAndNormalizeInputRoundTrip() {
        val code = RandomSecretCodeGenerator.generate()
        val formatted = RandomSecretCodeGenerator.formatForDisplay(code)
        val parts = formatted.split(" - ")
        assertEquals(3, parts.size)
        assertTrue(parts.all { it.length == 5 })
        assertEquals(code, RandomSecretCodeGenerator.normalizeInput(formatted))
    }
}
