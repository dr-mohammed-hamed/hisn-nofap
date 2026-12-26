package com.drmohammed.antiporn.plus.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlusActionValidatorTest {

    @Test
    fun isSafeHttpsUrl_acceptsHttpsAndRejectsUnsafeSchemes() {
        assertTrue(PlusActionValidator.isSafeHttpsUrl("https://ipn.eg/S/user/instapay/code"))
        assertTrue(PlusActionValidator.isSafeHttpsUrl("  https://hisn.uk/  "))
        assertFalse(PlusActionValidator.isSafeHttpsUrl("http://hisn.uk/"))
        assertFalse(PlusActionValidator.isSafeHttpsUrl("javascript:alert(1)"))
        assertFalse(PlusActionValidator.isSafeHttpsUrl("intent://example#Intent;end"))
        assertFalse(PlusActionValidator.isSafeHttpsUrl("file:///etc/passwd"))
        assertFalse(PlusActionValidator.isSafeHttpsUrl("https://"))
        assertFalse(PlusActionValidator.isSafeHttpsUrl(""))
    }

    @Test
    fun isValidUssd_acceptsValidCodesAndRejectsMalformedInput() {
        assertTrue(PlusActionValidator.isValidUssd("*9*7*01000000000#"))
        assertTrue(PlusActionValidator.isValidUssd("  *858#  "))
        assertFalse(PlusActionValidator.isValidUssd("01000000000"))
        assertFalse(PlusActionValidator.isValidUssd("*9*7*abc#"))
        assertFalse(PlusActionValidator.isValidUssd("tel:*9*7#"))
        assertFalse(PlusActionValidator.isValidUssd(""))
    }
}
