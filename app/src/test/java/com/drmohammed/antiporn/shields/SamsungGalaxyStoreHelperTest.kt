package com.drmohammed.antiporn.shields

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SamsungGalaxyStoreHelperTest {

    @Test
    fun constants_matchSamsungKspAndGalaxyStoreSpec() {
        assertEquals("com.samsung.android.knox.kpu", SamsungGalaxyStoreHelper.KSP_PACKAGE)
        assertEquals("com.sec.android.app.samsungapps", SamsungGalaxyStoreHelper.GALAXY_STORE_PACKAGE)
        assertEquals(
            "https://play.google.com/store/apps/details?id=com.samsung.android.knox.kpu",
            SamsungGalaxyStoreHelper.KSP_PLAY_STORE_URL
        )
    }

    @Test
    fun resolveChoiceValues_matchesExactLabelsAndFallbacks() {
        val values = listOf("0", "1", "2")
        val labels = listOf("Default", "Show Galaxy Store", "Hide")

        assertEquals("1", SamsungGalaxyStoreHelper.resolveChoiceValues(values, labels, showGalaxyStore = true))
        assertEquals("2", SamsungGalaxyStoreHelper.resolveChoiceValues(values, labels, showGalaxyStore = false))
        assertEquals(
            "0",
            SamsungGalaxyStoreHelper.resolveChoiceValues(
                listOf("0", "1"),
                listOf("Default", "Show"),
                showGalaxyStore = false
            )
        )

        assertEquals("Show", SamsungGalaxyStoreHelper.resolveChoiceValues(emptyList(), emptyList(), showGalaxyStore = true))
        assertEquals("None", SamsungGalaxyStoreHelper.resolveChoiceValues(emptyList(), emptyList(), showGalaxyStore = false))
    }

    @Test
    fun isGalaxyStoreKeyOrTitle_matchesExpectedVariantsAndRejectsUnrelated() {
        assertTrue(SamsungGalaxyStoreHelper.isGalaxyStoreKeyOrTitle("showGalaxyStore"))
        assertTrue(SamsungGalaxyStoreHelper.isGalaxyStoreKeyOrTitle("Show Galaxy Store"))
        assertTrue(SamsungGalaxyStoreHelper.isGalaxyStoreKeyOrTitle("galaxy_store_policy"))
        assertTrue(SamsungGalaxyStoreHelper.isGalaxyStoreKeyOrTitle("com.sec.android.app.samsungapps"))
        assertFalse(SamsungGalaxyStoreHelper.isGalaxyStoreKeyOrTitle(""))
        assertFalse(SamsungGalaxyStoreHelper.isGalaxyStoreKeyOrTitle("enableAppManagement"))
    }
}
