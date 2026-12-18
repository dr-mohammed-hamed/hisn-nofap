package com.drmohammed.antiporn.ui.control.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebsiteGroupMetadataStoreTest {

    @Test
    fun `serializeGroupsJson and parseGroupsJson round-trip custom blocked and allowed groups`() {
        val groups = listOf(
            CustomWebsiteGroup(
                id = "g1",
                name = "Games",
                domains = setOf("roblox.com", "itch.io"),
                isAllowed = false
            ),
            CustomWebsiteGroup(
                id = "g2",
                name = "University",
                domains = setOf("lms.edu", "portal.edu"),
                isAllowed = true
            )
        )

        val json = WebsiteGroupMetadataStore.serializeGroupsJson(groups)
        val parsed = WebsiteGroupMetadataStore.parseGroupsJson(json)

        assertEquals(groups, parsed)
    }

    @Test
    fun `parseGroupsJson returns emptyList on corrupted JSON without throwing`() {
        val parsed = WebsiteGroupMetadataStore.parseGroupsJson("{not_valid_json_array")
        assertTrue(parsed.isEmpty())
    }

    @Test
    fun `pruneAgainstActiveDomains removes deleted domains and drops empty groups`() {
        val groups = listOf(
            CustomWebsiteGroup(
                id = "g1",
                name = "Games",
                domains = setOf("roblox.com", "itch.io"),
                isAllowed = false
            ),
            CustomWebsiteGroup(
                id = "g2",
                name = "News",
                domains = setOf("news.com"),
                isAllowed = false
            ),
            CustomWebsiteGroup(
                id = "g3",
                name = "University",
                domains = setOf("lms.edu", "portal.edu"),
                isAllowed = true
            )
        )

        val pruned = WebsiteGroupMetadataStore.pruneAgainstActiveDomains(
            groups = groups,
            blockedUrls = setOf("roblox.com"),
            allowedUrls = setOf("lms.edu", "portal.edu")
        )

        assertEquals(2, pruned.size)
        assertEquals(setOf("roblox.com"), pruned[0].domains)
        assertEquals("g3", pruned[1].id)
    }

    @Test
    fun `parseGroupsJson ignores JSON null literals and deduplicates group IDs`() {
        val raw = """
            [
              {"id": null, "name": "NullId", "isAllowed": false, "domains": ["a.com"]},
              {"id": "g1", "name": null, "isAllowed": false, "domains": ["b.com"]},
              {"id": "g1", "name": "First", "isAllowed": false, "domains": ["first.com"]},
              {"id": "g1", "name": "Duplicate", "isAllowed": false, "domains": ["dup.com"]}
            ]
        """.trimIndent()

        val parsed = WebsiteGroupMetadataStore.parseGroupsJson(raw)

        assertEquals(1, parsed.size)
        assertEquals("g1", parsed[0].id)
        assertEquals("First", parsed[0].name)
        assertEquals(setOf("first.com"), parsed[0].domains)
    }
}
