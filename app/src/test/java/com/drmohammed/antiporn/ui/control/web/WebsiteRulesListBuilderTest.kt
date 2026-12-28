package com.drmohammed.antiporn.ui.control.web

import com.drmohammed.antiporn.core.network.dns.DnsPolicyEvaluator
import com.drmohammed.antiporn.core.network.dns.UnprotectedSearchEnginesRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebsiteRulesListBuilderTest {

    @Test
    fun `groups Telegram Web domains automatically under single collapsed GroupHeader`() {
        val rows = WebsiteRulesListBuilder.buildRows(
            activeDomains = DnsPolicyEvaluator.TELEGRAM_WEB_DOMAINS,
            isAllowed = false,
            customGroups = emptyList(),
            expandedGroupIds = emptySet(),
            searchQuery = ""
        )

        assertEquals(1, rows.size)
        val header = rows.first() as WebsiteListRow.GroupHeader
        assertEquals(WebsitePresetRegistry.GROUP_ID_TELEGRAM, header.groupId)
        assertEquals(DnsPolicyEvaluator.TELEGRAM_WEB_DOMAINS.size, header.memberDomains.size)
        assertFalse(header.isExpanded)
    }

    @Test
    fun `groups Facebook when legacy m_facebook_com is present alongside facebook_com`() {
        val rows = WebsiteRulesListBuilder.buildRows(
            activeDomains = setOf("facebook.com", "m.facebook.com"),
            isAllowed = false,
            customGroups = emptyList(),
            expandedGroupIds = emptySet(),
            searchQuery = ""
        )

        assertEquals(1, rows.size)
        val header = rows.first() as WebsiteListRow.GroupHeader
        assertEquals(WebsitePresetRegistry.GROUP_ID_FACEBOOK, header.groupId)
        assertEquals(listOf("facebook.com", "m.facebook.com"), header.memberDomains)
    }

    @Test
    fun `keeps single-domain preset like reddit_com as StandaloneDomain`() {
        val rows = WebsiteRulesListBuilder.buildRows(
            activeDomains = setOf("reddit.com"),
            isAllowed = false,
            customGroups = emptyList(),
            expandedGroupIds = emptySet(),
            searchQuery = ""
        )

        assertEquals(1, rows.size)
        val row = rows.first() as WebsiteListRow.StandaloneDomain
        assertEquals("reddit.com", row.domain)
    }

    @Test
    fun `auto-expands collapsed group when searchQuery matches a member domain`() {
        val rows = WebsiteRulesListBuilder.buildRows(
            activeDomains = DnsPolicyEvaluator.TELEGRAM_WEB_DOMAINS,
            isAllowed = false,
            customGroups = emptyList(),
            expandedGroupIds = emptySet(),
            searchQuery = "graph.org"
        )

        assertEquals(2, rows.size)
        val header = rows[0] as WebsiteListRow.GroupHeader
        val member = rows[1] as WebsiteListRow.GroupMember
        assertTrue(header.isExpanded)
        assertEquals("graph.org", member.domain)
    }

    @Test
    fun `tags path-based block rules like youtube_com_shorts with isBrowserOnlyPath true`() {
        val rows = WebsiteRulesListBuilder.buildRows(
            activeDomains = setOf("youtube.com/shorts", "example.com"),
            isAllowed = false,
            customGroups = emptyList(),
            expandedGroupIds = emptySet(),
            searchQuery = ""
        )

        val shortsRow = rows.filterIsInstance<WebsiteListRow.StandaloneDomain>()
            .first { it.domain == "youtube.com/shorts" }
        val exampleRow = rows.filterIsInstance<WebsiteListRow.StandaloneDomain>()
            .first { it.domain == "example.com" }
        assertTrue(shortsRow.isBrowserOnlyPath)
        assertFalse(exampleRow.isBrowserOnlyPath)
    }

    @Test
    fun `tokenizeInput handles spaces commas and newlines cleanly`() {
        val tokens = WebsiteRulesListBuilder.tokenizeInput("example.com,  foo.org;\nbar.net\r\nbaz.io")
        assertEquals(listOf("example.com", "foo.org", "bar.net", "baz.io"), tokens)
    }

    @Test
    fun `groups Unprotected Search Engines domains under single collapsed GroupHeader`() {
        val rows = WebsiteRulesListBuilder.buildRows(
            activeDomains = UnprotectedSearchEnginesRegistry.DOMAINS,
            isAllowed = false,
            customGroups = emptyList(),
            expandedGroupIds = emptySet(),
            searchQuery = ""
        )

        assertEquals(1, rows.size)
        val header = rows.first() as WebsiteListRow.GroupHeader
        assertEquals(WebsitePresetRegistry.GROUP_ID_UNPROTECTED_SEARCH, header.groupId)
        assertEquals(UnprotectedSearchEnginesRegistry.DOMAINS.size, header.memberDomains.size)
        assertFalse(header.isExpanded)
    }

    @Test
    fun `groups even a single remaining Unprotected Search Engine domain`() {
        val rows = WebsiteRulesListBuilder.buildRows(
            activeDomains = setOf("search.brave.com"),
            isAllowed = false,
            customGroups = emptyList(),
            expandedGroupIds = emptySet(),
            searchQuery = ""
        )

        assertEquals(1, rows.size)
        val header = rows.first() as WebsiteListRow.GroupHeader
        assertEquals(WebsitePresetRegistry.GROUP_ID_UNPROTECTED_SEARCH, header.groupId)
        assertEquals(listOf("search.brave.com"), header.memberDomains)
    }

    @Test
    fun `resolveBrandMonogram maps known domains subdomains and paths and returns null for custom`() {
        assertEquals("YT", WebsiteRulesAdapter.resolveBrandMonogram("youtube.com")?.label)
        assertEquals("YT", WebsiteRulesAdapter.resolveBrandMonogram("m.youtube.com/shorts")?.label)
        assertEquals("X", WebsiteRulesAdapter.resolveBrandMonogram("x.com")?.label)
        assertEquals("X", WebsiteRulesAdapter.resolveBrandMonogram("twitter.com")?.label)
        assertEquals("TT", WebsiteRulesAdapter.resolveBrandMonogram("www.tiktok.com")?.label)
        assertEquals("IG", WebsiteRulesAdapter.resolveBrandMonogram("instagram.com")?.label)
        assertEquals("FB", WebsiteRulesAdapter.resolveBrandMonogram("m.facebook.com")?.label)
        assertEquals("R", WebsiteRulesAdapter.resolveBrandMonogram("old.reddit.com")?.label)
        assertEquals("TG", WebsiteRulesAdapter.resolveBrandMonogram("t.me/channel")?.label)
        assertEquals("TG", WebsiteRulesAdapter.resolveBrandMonogram("web.telegram.org")?.label)
        assertEquals("YT", WebsiteRulesAdapter.resolveBrandMonogram("youtube.com.")?.label)
        assertEquals(null, WebsiteRulesAdapter.resolveBrandMonogram("example.com"))
        assertEquals(null, WebsiteRulesAdapter.resolveBrandMonogram("notyoutube.com"))
        assertEquals(null, WebsiteRulesAdapter.resolveBrandMonogram("myx.com"))
        assertEquals(null, WebsiteRulesAdapter.resolveBrandMonogram("evil-facebook.com"))
    }

    @Test
    fun `sanitizeTokens_extractsCleanDomainFromCopiedUrlWithQueryAndWhitespace`() {
        val tokens = WebsiteRulesListBuilder.tokenizeInput("  https://m.example.com/watch?v=123&t=10s  ")
        val (valid, invalid) = WebsiteRulesListBuilder.sanitizeTokens(tokens, isAllowed = false)
        assertTrue(valid.isNotEmpty())
        assertTrue(valid.first().startsWith("m.example.com"))
        assertTrue(invalid.isEmpty())
    }
}
