package com.drmohammed.antiporn.ui.guide

import java.io.DataInputStream
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideAssetsIntegrityTest {

    @Test
    fun guideAssetsDirectory_containsValidNonEmptySequentialSlides() {
        val candidates = listOf(
            File("src/main/assets/guide"),
            File("app/src/main/assets/guide")
        )
        val guideDir = candidates.firstOrNull { it.exists() && it.isDirectory }
        assertTrue("Expected guide assets directory to exist", guideDir != null)
        val dir = guideDir ?: return

        val files = dir.listFiles()?.map { it.name }?.toTypedArray()
        val sortedPaths = GuideZoomMath.sortGuideSlideAssetNames(files)
        assertTrue("Expected at least 1 guide slide in assets/guide", sortedPaths.isNotEmpty())

        val slideNumbers = sortedPaths.mapIndexed { index, assetPath ->
            val fileName = assetPath.removePrefix("guide/")
            val slideFile = File(dir, fileName)
            assertTrue("Missing slide file: $fileName", slideFile.exists())
            assertTrue("Slide file is unexpectedly tiny (< 5KB): $fileName", slideFile.length() >= 5_000L)
            val number = Regex("^slide_(\\d+)\\.", RegexOption.IGNORE_CASE)
                .find(fileName)?.groupValues?.get(1)?.toIntOrNull()
            assertTrue("Expected numeric index in $fileName", number == index + 1)
            number
        }
        assertTrue("Expected contiguous slide numbering starting at 1", slideNumbers.size == sortedPaths.size)
    }

    @Test
    fun rawFeatureGuideGifs_existAreValidGifAndStayWithinSizeBudget() {
        val candidates = listOf(
            File("src/main/res/raw"),
            File("app/src/main/res/raw")
        )
        val rawDir = candidates.firstOrNull { it.exists() && it.isDirectory }
        assertTrue("Expected res/raw directory to exist", rawDir != null)
        val dir = rawDir ?: return

        val expectedFiles = listOf(
            "guide_recents_lock_guard.gif",
            "guide_android13_restricted_settings.gif",
            "guide_split_screen_pairing.gif",
            "guide_battery_unrestricted.gif",
            "guide_network_access_unrestricted.gif",
            "guide_waqfa_how_it_works.gif"
        )
        val maxBytes = 260_000L // 260 KB hard budget per GIF

        for (name in expectedFiles) {
            val file = File(dir, name)
            assertTrue("Missing raw guide GIF: $name", file.isFile)
            assertTrue("GIF is unexpectedly tiny (< 5KB): $name", file.length() >= 5_000L)
            assertTrue(
                "GIF exceeds 260KB APK budget ($name = ${file.length()} bytes)",
                file.length() <= maxBytes
            )
            val header = file.inputStream().use { input ->
                val buf = ByteArray(6)
                DataInputStream(input).readFully(buf)
                String(buf, Charsets.US_ASCII)
            }
            assertTrue("Invalid GIF header in $name: $header", header == "GIF89a" || header == "GIF87a")
        }
    }
}
