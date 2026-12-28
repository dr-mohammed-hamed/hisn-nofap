package com.drmohammed.antiporn.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HisnAppIconsStackRendererTest {

    @Test
    fun formatNamesSummary_handlesEmptySinglePairThreeAndOverflow() {
        val more: (String, Int) -> String = { head, rem -> "$head +$rem" }
        assertEquals("None", HisnAppIconsStackRenderer.formatNamesSummary(emptyList(), ", ", "None", more))
        assertEquals("Chrome", HisnAppIconsStackRenderer.formatNamesSummary(listOf("Chrome"), ", ", "None", more))
        assertEquals("Chrome, Maps", HisnAppIconsStackRenderer.formatNamesSummary(listOf("Chrome", "Maps"), ", ", "None", more))
        assertEquals("Chrome, Maps +1", HisnAppIconsStackRenderer.formatNamesSummary(listOf("Chrome", "Maps", "Notes"), ", ", "None", more))
        assertEquals("Chrome, Maps +2", HisnAppIconsStackRenderer.formatNamesSummary(listOf("Chrome", "Maps", "Notes", "WhatsApp"), ", ", "None", more))
    }

    @Test
    fun normalizePackages_and_fallbackAppLabel_handleWhitespaceAndTrailingDots() {
        val normalized = HisnAppIconsStackRenderer.normalizePackages(
            setOf(" com.whatsapp ", "", "   ", "com.whatsapp", "com.chrome")
        )
        assertEquals(setOf("com.whatsapp", "com.chrome"), normalized)
        assertEquals("whatsapp", HisnAppIconsStackRenderer.fallbackAppLabel("com.whatsapp"))
        assertEquals("com.foo.", HisnAppIconsStackRenderer.fallbackAppLabel(" com.foo. "))
        assertEquals("", HisnAppIconsStackRenderer.fallbackAppLabel("   "))
    }

    @Test
    fun buildRenderKey_changesForInternetBadgeModeScopeAndConfig() {
        val items = listOf(
            AppIconStackItem("com.whatsapp", "WhatsApp"),
            AppIconStackItem("com.chrome", "Chrome")
        )
        val base = HisnAppIconsStackRenderer.buildRenderKey(items, isLocalMode = true)
        val withNet = HisnAppIconsStackRenderer.buildRenderKey(
            items,
            isLocalMode = true,
            internetBadgePackages = setOf(" com.whatsapp ")
        )
        val remote = HisnAppIconsStackRenderer.buildRenderKey(items, isLocalMode = false)
        val otherScope = HisnAppIconsStackRenderer.buildRenderKey(
            items,
            isLocalMode = true,
            scopeTag = "BLOCK_LIST"
        )
        val otherConfig = HisnAppIconsStackRenderer.buildRenderKey(
            items,
            isLocalMode = true,
            config = AppIconsStackConfig(tileSizeDp = 30f, cornerRadiusDp = 9f)
        )
        assertNotEquals(base, withNet)
        assertNotEquals(base, remote)
        assertNotEquals(base, otherScope)
        assertNotEquals(base, otherConfig)
    }

    @Test
    fun buildRenderKey_preventsDelimiterCollisions() {
        val literalNetName = HisnAppIconsStackRenderer.buildRenderKey(
            items = listOf(AppIconStackItem("com.a", "Foo:net")),
            isLocalMode = true,
            internetBadgePackages = emptySet()
        )
        val badgedPlainName = HisnAppIconsStackRenderer.buildRenderKey(
            items = listOf(AppIconStackItem("com.a", "Foo")),
            isLocalMode = true,
            internetBadgePackages = setOf("com.a")
        )
        assertNotEquals(literalNetName, badgedPlainName)

        val pipeScope = HisnAppIconsStackRenderer.buildRenderKey(
            items = listOf(AppIconStackItem("com.a", "A,B|C")),
            isLocalMode = true,
            scopeTag = "S|1"
        )
        val shiftedScope = HisnAppIconsStackRenderer.buildRenderKey(
            items = listOf(AppIconStackItem("com.a", "B|C")),
            isLocalMode = true,
            scopeTag = "S|1,A"
        )
        assertNotEquals(pipeScope, shiftedScope)
    }

    @Test
    fun buildRenderKey_respectsMaxVisibleCutoffAndClampsNegative() {
        val items = listOf(
            AppIconStackItem("com.a", "A"),
            AppIconStackItem("com.b", "B"),
            AppIconStackItem("com.c", "C")
        )
        val config = AppIconsStackConfig(maxVisible = 2)
        val withoutHiddenBadge = HisnAppIconsStackRenderer.buildRenderKey(
            items,
            isLocalMode = true,
            config = config,
            internetBadgePackages = emptySet()
        )
        val withHiddenBadge = HisnAppIconsStackRenderer.buildRenderKey(
            items,
            isLocalMode = true,
            config = config,
            internetBadgePackages = setOf("com.c")
        )
        assertEquals(withoutHiddenBadge, withHiddenBadge)

        val negativeMax = HisnAppIconsStackRenderer.buildRenderKey(
            items,
            isLocalMode = true,
            config = AppIconsStackConfig(maxVisible = -3)
        )
        assertEquals(0, negativeMax.config.maxVisible)
        assertTrue(negativeMax.visibleItems.isEmpty())
        assertEquals(3, negativeMax.totalCount)
    }
}
