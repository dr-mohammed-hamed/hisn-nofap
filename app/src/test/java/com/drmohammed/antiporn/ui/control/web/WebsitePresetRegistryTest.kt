package com.drmohammed.antiporn.ui.control.web

import com.drmohammed.antiporn.core.network.dns.DnsPolicyEvaluator
import com.drmohammed.antiporn.core.network.dns.UnprotectedSearchEnginesRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebsitePresetRegistryTest {

    @Test
    fun `telegram preset matches DnsPolicyEvaluator TELEGRAM_WEB_DOMAINS exactly`() {
        assertEquals(
            DnsPolicyEvaluator.TELEGRAM_WEB_DOMAINS,
            WebsitePresetRegistry.TELEGRAM_WEB.domains
        )
    }

    @Test
    fun `facebook preset does not inject legacy m_facebook_com but recognizes it in allRecognizedDomains`() {
        assertEquals(setOf("facebook.com"), WebsitePresetRegistry.FACEBOOK.domains)
        assertTrue(WebsitePresetRegistry.FACEBOOK.allRecognizedDomains.contains("m.facebook.com"))
        assertTrue(WebsitePresetRegistry.FACEBOOK.allRecognizedDomains.contains("facebook.com"))
    }

    @Test
    fun `isActiveIn returns true only when all canonical domains are present`() {
        assertFalse(WebsitePresetRegistry.X_TWITTER.isActiveIn(setOf("x.com")))
        assertTrue(WebsitePresetRegistry.X_TWITTER.isActiveIn(setOf("x.com", "twitter.com")))
        assertTrue(WebsitePresetRegistry.FACEBOOK.isActiveIn(setOf("facebook.com")))
    }

    @Test
    fun `unprotected search engines preset is registered and checks all domains`() {
        assertTrue(WebsitePresetRegistry.ALL_PRESETS.contains(WebsitePresetRegistry.UNPROTECTED_SEARCH_ENGINES))
        assertEquals(
            WebsitePresetRegistry.UNPROTECTED_SEARCH_ENGINES,
            WebsitePresetRegistry.findById(WebsitePresetRegistry.GROUP_ID_UNPROTECTED_SEARCH)
        )
        assertEquals(
            UnprotectedSearchEnginesRegistry.DOMAINS,
            WebsitePresetRegistry.UNPROTECTED_SEARCH_ENGINES.domains
        )
        assertFalse(WebsitePresetRegistry.UNPROTECTED_SEARCH_ENGINES.isActiveIn(setOf("search.brave.com")))
        assertTrue(
            WebsitePresetRegistry.UNPROTECTED_SEARCH_ENGINES.isActiveIn(UnprotectedSearchEnginesRegistry.DOMAINS)
        )
    }
}
