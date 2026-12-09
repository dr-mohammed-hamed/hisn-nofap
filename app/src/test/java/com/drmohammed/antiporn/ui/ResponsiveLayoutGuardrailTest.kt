package com.drmohammed.antiporn.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ResponsiveLayoutGuardrailTest {

    private val androidNs = "http://schemas.android.com/apk/res/android"
    private val appNs = "http://schemas.android.com/apk/res-auto"

    private fun resolveMainDir(): File {
        val candidates = listOf(File("src/main"), File("app/src/main"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Unable to locate src/main from working dir: ${File(".").absolutePath}")
    }

    private fun allLayoutFiles(): List<File> {
        val resDir = File(resolveMainDir(), "res")
        val layoutDirs = listOf(File(resDir, "layout"), File(resDir, "layout-land"))
        return layoutDirs
            .filter { it.isDirectory }
            .flatMap { dir -> dir.listFiles { f -> f.isFile && f.extension == "xml" }?.toList().orEmpty() }
            .sortedBy { it.path }
    }

    private fun parseXml(file: File) = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder().parse(file)

    @Test
    fun noButtonsOrChipsUseFixedDpHeight() {
        val fixedDpRegex = Regex("""^\d+(\.\d+)?dp$""")
        val violations = mutableListOf<String>()

        for (file in allLayoutFiles()) {
            val doc = parseXml(file)
            val nodes = doc.getElementsByTagName("*")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                val tag = el.localName ?: el.nodeName
                if (!tag.endsWith("Button") && !tag.endsWith("Chip")) continue

                val height = el.getAttributeNS(androidNs, "layout_height")
                val text = el.getAttributeNS(androidNs, "text")
                // Allow icon-only buttons with no android:text attribute
                if (text.isBlank()) continue

                if (fixedDpRegex.matches(height)) {
                    val id = el.getAttributeNS(androidNs, "id").ifBlank { "(no-id)" }
                    violations += "${file.parentFile?.name}/${file.name} [$tag $id]: layout_height=$height"
                }
            }
        }

        assertTrue(
            "Buttons/Chips with text must not use fixed dp layout_height:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun noTextWidgetsUseDpForTextSize() {
        val violations = mutableListOf<String>()

        for (file in allLayoutFiles()) {
            val doc = parseXml(file)
            val nodes = doc.getElementsByTagName("*")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                val textSize = el.getAttributeNS(androidNs, "textSize")
                if (textSize.endsWith("dp")) {
                    val id = el.getAttributeNS(androidNs, "id").ifBlank { "(no-id)" }
                    violations += "${file.parentFile?.name}/${file.name} [${el.nodeName} $id]: textSize=$textSize"
                }
            }
        }

        assertTrue(
            "Text widgets must use sp (not dp) for textSize:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun noNavigationTilesUseFixedTileHeight() {
        val violations = mutableListOf<String>()

        for (file in allLayoutFiles()) {
            val doc = parseXml(file)
            val nodes = doc.getElementsByTagName("*")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                val height = el.getAttributeNS(androidNs, "layout_height")
                if (height == "@dimen/hisn_tile_height") {
                    val id = el.getAttributeNS(androidNs, "id").ifBlank { "(no-id)" }
                    violations += "${file.parentFile?.name}/${file.name} [${el.nodeName} $id]: layout_height=$height"
                }
            }
        }

        assertTrue(
            "Navigation tiles must use wrap_content + minHeight=@dimen/hisn_tile_height:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun noFixedModeTabLayouts() {
        val violations = mutableListOf<String>()

        for (file in allLayoutFiles()) {
            val doc = parseXml(file)
            val nodes = doc.getElementsByTagName("*")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                val tag = el.localName ?: el.nodeName
                if (!tag.endsWith("TabLayout")) continue
                val tabMode = el.getAttributeNS(appNs, "tabMode")
                if (tabMode == "fixed") {
                    val id = el.getAttributeNS(androidNs, "id").ifBlank { "(no-id)" }
                    violations += "${file.parentFile?.name}/${file.name} [$tag $id]: app:tabMode=\"fixed\""
                }
            }
        }

        assertTrue(
            "TabLayouts must not use app:tabMode=\"fixed\" (use auto or scrollable):\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun manifestDoesNotSuppressDensityOrFontScale() {
        val manifestFile = File(resolveMainDir(), "AndroidManifest.xml")
        assertTrue("AndroidManifest.xml must exist", manifestFile.isFile)

        val doc = parseXml(manifestFile)
        val activities = doc.getElementsByTagName("activity")
        val violations = mutableListOf<String>()

        for (i in 0 until activities.length) {
            val el = activities.item(i) as? Element ?: continue
            val configChanges = el.getAttributeNS(androidNs, "configChanges")
            if (configChanges.isBlank()) continue
            val tokens = configChanges.split("|").map { it.trim() }
            if ("density" in tokens || "fontScale" in tokens) {
                val name = el.getAttributeNS(androidNs, "name")
                violations += "$name: configChanges=\"$configChanges\""
            }
        }

        assertTrue(
            "Activities must not suppress density or fontScale in android:configChanges:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun sw360dpDimensResourceExistsAndSw320dpIsRemoved() {
        val mainDir = resolveMainDir()
        val legacySw320 = File(mainDir, "res/values-sw320dp/dimens.xml")
        assertTrue("src/main/res/values-sw320dp/dimens.xml must not shadow values/dimens.xml", !legacySw320.exists())

        val dimensFile = File(mainDir, "res/values-sw360dp/dimens.xml")
        assertTrue("src/main/res/values-sw360dp/dimens.xml must exist", dimensFile.isFile)
        val doc = parseXml(dimensFile)
        val dimens = doc.getElementsByTagName("dimen")
        assertTrue("values-sw360dp/dimens.xml must declare at least one <dimen>", dimens.length > 0)
    }
}
