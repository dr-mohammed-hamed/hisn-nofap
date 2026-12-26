package com.drmohammed.antiporn.core.locale

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HisnNumberFormatterTest {

    @Test
    fun `usesArabicIndicDigits matches Arabic language tags and rejects others`() {
        assertTrue(HisnNumberFormatter.usesArabicIndicDigits("ar"))
        assertTrue(HisnNumberFormatter.usesArabicIndicDigits("AR"))
        assertTrue(HisnNumberFormatter.usesArabicIndicDigits("ar-EG"))
        assertTrue(HisnNumberFormatter.usesArabicIndicDigits("ar-MA"))
        assertTrue(HisnNumberFormatter.usesArabicIndicDigits("ar_AE"))

        assertFalse(HisnNumberFormatter.usesArabicIndicDigits("en"))
        assertFalse(HisnNumberFormatter.usesArabicIndicDigits("en-US"))
        assertFalse(HisnNumberFormatter.usesArabicIndicDigits("fr"))
        assertFalse(HisnNumberFormatter.usesArabicIndicDigits("argon"))
        assertFalse(HisnNumberFormatter.usesArabicIndicDigits(""))
        assertFalse(HisnNumberFormatter.usesArabicIndicDigits(null))
    }

    @Test
    fun `formatInteger handles zero multi-digit and negative values`() {
        assertEquals("٠", HisnNumberFormatter.formatInteger(0, "ar"))
        assertEquals("١٢٣٤٥٦٧٨٩٠", HisnNumberFormatter.formatInteger(1234567890, "ar-MA"))
        assertEquals("-٤٢", HisnNumberFormatter.formatInteger(-42, "ar"))
        assertEquals("٩٨٧٦٥٤٣٢١٠", HisnNumberFormatter.formatInteger(9876543210L, "ar"))

        assertEquals("0", HisnNumberFormatter.formatInteger(0, "en"))
        assertEquals("1234567890", HisnNumberFormatter.formatInteger(1234567890, "en-US"))
        assertEquals("-42", HisnNumberFormatter.formatInteger(-42, "fr"))
        assertEquals("9876543210", HisnNumberFormatter.formatInteger(9876543210L, "en"))
    }

    @Test
    fun `formatBadgeCount formats values up to max and overflows cleanly`() {
        assertEquals("٠", HisnNumberFormatter.formatBadgeCount(0, "ar"))
        assertEquals("٩", HisnNumberFormatter.formatBadgeCount(9, "ar"))
        assertEquals("٩٩", HisnNumberFormatter.formatBadgeCount(99, "ar"))
        assertEquals("٩٩+", HisnNumberFormatter.formatBadgeCount(100, "ar"))
        assertEquals("٩٩+", HisnNumberFormatter.formatBadgeCount(150, "ar"))

        assertEquals("0", HisnNumberFormatter.formatBadgeCount(0, "en"))
        assertEquals("99", HisnNumberFormatter.formatBadgeCount(99, "en"))
        assertEquals("99+", HisnNumberFormatter.formatBadgeCount(100, "en"))
        assertEquals("99+", HisnNumberFormatter.formatBadgeCount(150, "fr"))

        assertEquals("٠", HisnNumberFormatter.formatBadgeCount(-5, "ar"))
        assertEquals("0", HisnNumberFormatter.formatBadgeCount(-5, "en"))
        assertEquals("1+", HisnNumberFormatter.formatBadgeCount(3, "en", maxCount = 0))
        assertEquals("١٠+", HisnNumberFormatter.formatBadgeCount(12, "ar", maxCount = 10))
    }

    @Test
    fun `localizeDigits converts mixed strings bidirectionally including Persian digits`() {
        assertEquals(
            "٣ س ٣٢ د",
            HisnNumberFormatter.localizeDigits("3 س 32 د", "ar")
        )
        assertEquals(
            "↓ ٢٩% مقارنة بالأمس",
            HisnNumberFormatter.localizeDigits("↓ 29% مقارنة بالأمس", "ar")
        )
        assertEquals(
            "3 h 32 m",
            HisnNumberFormatter.localizeDigits("٣ h ٣٢ m", "en")
        )
        assertEquals(
            "3 س 32 د",
            HisnNumberFormatter.localizeDigits("٣ س ٣٢ د", "en")
        )
        assertEquals(
            "0123456789",
            HisnNumberFormatter.localizeDigits("۰۱۲۳۴۵۶۷۸۹", "en")
        )
        assertEquals(
            "٠١٢٣٤٥٦٧٨٩",
            HisnNumberFormatter.localizeDigits("۰۱۲۳۴۵۶۷۸۹", "ar")
        )
        assertEquals(
            "No digits here",
            HisnNumberFormatter.localizeDigits("No digits here", "ar")
        )
    }
}
