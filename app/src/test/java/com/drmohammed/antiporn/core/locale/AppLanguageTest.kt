package com.drmohammed.antiporn.core.locale

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLanguageTest {

    @Test
    fun `fromTag resolves exact and regional BCP-47 tags`() {
        assertEquals(AppLanguage.ARABIC, AppLanguage.fromTag("ar"))
        assertEquals(AppLanguage.ARABIC, AppLanguage.fromTag("ar-EG"))
        assertEquals(AppLanguage.ARABIC, AppLanguage.fromTag("ar_EG"))
        assertEquals(AppLanguage.ARABIC, AppLanguage.fromTag("AR-eg"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromTag("en"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromTag("en-US"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromTag("en_US"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromTag("EN"))
    }

    @Test
    fun `fromTag falls back to SYSTEM for blank or unknown tags`() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag(""))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag("   "))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag("xx"))
    }

    @Test
    fun `all language tags are unique`() {
        val tags = AppLanguage.entries.map { it.languageTag.lowercase() }
        assertEquals(tags.size, tags.toSet().size)
        assertTrue(AppLanguage.entries.contains(AppLanguage.SYSTEM))
    }
}
