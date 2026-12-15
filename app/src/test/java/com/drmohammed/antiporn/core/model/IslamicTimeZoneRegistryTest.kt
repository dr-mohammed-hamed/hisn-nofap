package com.drmohammed.antiporn.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class IslamicTimeZoneRegistryTest {

    @Test
    fun testCuratedOptions_containsAllRequiredTimeZones() {
        val options = IslamicTimeZoneRegistry.getAllOptions()
        assertEquals(11, options.size)

        val defaultOption = IslamicTimeZoneRegistry.getDefaultOption()
        assertEquals("Africa/Cairo", defaultOption.ianaTimeZoneId)
        assertEquals("GMT+2", defaultOption.gmtOffsetLabel)
        assertTrue(defaultOption.majorCities.contains("القاهرة"))
        assertTrue(defaultOption.majorCities.contains("القدس الشريف"))
    }

    @Test
    fun testDisplayText_formatting() {
        val originalLocale = java.util.Locale.getDefault()
        try {
            val options = IslamicTimeZoneRegistry.getAllOptions()
            val localeCases = listOf(
                java.util.Locale.forLanguageTag("ar") to false,
                java.util.Locale.US to true,
                java.util.Locale.UK to true
            )
            for ((locale, useEnglish) in localeCases) {
                java.util.Locale.setDefault(locale)
                for (option in options) {
                    assertTrue(option.majorCitiesEn.isNotBlank())
                    val expectedCities = if (useEnglish) option.majorCitiesEn else option.majorCities
                    val expectedDisplay = "${option.getLiveOffsetLabel()} ($expectedCities)"
                    assertEquals(expectedDisplay, option.displayText)
                    assertEquals(expectedDisplay, option.toString())
                }
            }
        } finally {
            java.util.Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun displayText_andPrimaryCity_returnEnglishWhenRequestedAndArabicByDefault() {
        val cairo = IslamicTimeZoneRegistry.findByIanaId("Africa/Cairo")
        assertTrue(cairo.displayText(useEnglish = true).contains("Cairo"))
        assertFalse(cairo.displayText(useEnglish = true).contains("القاهرة"))
        assertTrue(cairo.displayText(useEnglish = false).contains("القاهرة"))
        assertEquals("Cairo", cairo.primaryCity(useEnglish = true))
        assertEquals("القاهرة", cairo.primaryCity(useEnglish = false))
    }

    @Test
    fun testDetectCurrentDeviceOption() {
        val detected = IslamicTimeZoneRegistry.detectCurrentDeviceOption()
        assertNotNull(detected)
        assertTrue(IslamicTimeZoneRegistry.getAllOptions().contains(detected))
    }

    @Test
    fun testFindByIanaId_exactAndCaseInsensitive() {
        val cairo = IslamicTimeZoneRegistry.findByIanaId("Africa/Cairo")
        assertEquals("Africa/Cairo", cairo.ianaTimeZoneId)
        assertEquals("GMT+2", cairo.gmtOffsetLabel)

        val cairoLower = IslamicTimeZoneRegistry.findByIanaId("africa/cairo")
        assertEquals("Africa/Cairo", cairoLower.ianaTimeZoneId)

        val ny = IslamicTimeZoneRegistry.findByIanaId("America/New_York")
        assertEquals("GMT-5", ny.gmtOffsetLabel)
    }

    @Test
    fun testFindByIanaId_nullOrBlankOrInvalid_fallsBackToDefault() {
        val defaultTz = IslamicTimeZoneRegistry.getDefaultOption()

        assertEquals(defaultTz, IslamicTimeZoneRegistry.findByIanaId(null))
        assertEquals(defaultTz, IslamicTimeZoneRegistry.findByIanaId(""))
        assertEquals(defaultTz, IslamicTimeZoneRegistry.findByIanaId("   "))
        assertEquals(defaultTz, IslamicTimeZoneRegistry.findByIanaId("Invalid/Time_Zone"))
    }

    @Test
    fun testIsValidIanaId() {
        assertTrue(IslamicTimeZoneRegistry.isValidIanaId("Asia/Riyadh"))
        assertTrue(IslamicTimeZoneRegistry.isValidIanaId("Africa/Cairo"))
        assertTrue(IslamicTimeZoneRegistry.isValidIanaId("UTC"))
        assertTrue(IslamicTimeZoneRegistry.isValidIanaId("GMT"))

        assertFalse(IslamicTimeZoneRegistry.isValidIanaId(""))
        assertFalse(IslamicTimeZoneRegistry.isValidIanaId("   "))
        assertFalse(IslamicTimeZoneRegistry.isValidIanaId("Fake/NonExistent_Zone"))
    }

    @Test
    fun testAllCuratedIanaIds_areRecognizedByJavaTimeZone() {
        val available = TimeZone.getAvailableIDs().toSet()
        for (option in IslamicTimeZoneRegistry.getAllOptions()) {
            assertTrue("Expected ${option.ianaTimeZoneId} to be recognized by TimeZone", available.contains(option.ianaTimeZoneId))
            val tz = TimeZone.getTimeZone(option.ianaTimeZoneId)
            assertNotNull(tz)
        }
    }
}
