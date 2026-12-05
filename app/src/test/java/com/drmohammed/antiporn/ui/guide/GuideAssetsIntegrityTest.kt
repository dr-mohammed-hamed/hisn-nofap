package com.drmohammed.antiporn.ui.guide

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
}
