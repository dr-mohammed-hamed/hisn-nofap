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
        val layoutDirs = listOf(
            File(resDir, "layout"),
            File(resDir, "layout-land"),
            File(resDir, "layout-w600dp-land")
        )
        return layoutDirs
            .filter { it.isDirectory }
            .flatMap { dir -> dir.listFiles { f -> f.isFile && f.extension == "xml" }?.toList().orEmpty() }
            .sortedBy { it.path }
    }

    private fun extractTranslatableResourceKeys(file: File, tagName: String): Set<String> {
        val doc = parseXml(file)
        val nodes = doc.getElementsByTagName(tagName)
        val keys = mutableSetOf<String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val translatable = el.getAttribute("translatable")
            if (translatable == "false") continue
            val name = el.getAttribute("name")
            if (name.isNotBlank()) keys += name
        }
        return keys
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

    @Test
    fun noHardcodedHexColorsInLayouts() {
        val hexRegex = Regex("""#[0-9A-Fa-f]{6,8}\b""")
        val violations = mutableListOf<String>()
        for (file in allLayoutFiles()) {
            file.readLines().forEachIndexed { idx, line ->
                if (hexRegex.containsMatchIn(line)) {
                    violations += "${file.parentFile?.name}/${file.name}:${idx + 1}: ${line.trim()}"
                }
            }
        }
        assertTrue(
            "Layout XMLs must not contain hardcoded hex colors (use ?attr/... or @color/...):\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun noTier1PaletteOrAdHocTextSizeOrFontInLayouts() {
        val forbiddenRegex = Regex("""hisn_palette_|android:textSize=|@font/tajawal""")
        val violations = mutableListOf<String>()
        for (file in allLayoutFiles()) {
            file.readLines().forEachIndexed { idx, line ->
                if (forbiddenRegex.containsMatchIn(line)) {
                    violations += "${file.parentFile?.name}/${file.name}:${idx + 1}: ${line.trim()}"
                }
            }
        }
        assertTrue(
            "Layout XMLs must use semantic tokens and TextAppearance.Hisn.* instead of hisn_palette_/textSize/@font/tajawal:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun noRtlLeftRightViolationsInLayouts() {
        val rtlRegex = Regex("""android:(layout_margin|padding|drawable|layout_alignParent|layout_to)(Left|Right)""")
        val violations = mutableListOf<String>()
        for (file in allLayoutFiles()) {
            file.readLines().forEachIndexed { idx, line ->
                if (rtlRegex.containsMatchIn(line)) {
                    violations += "${file.parentFile?.name}/${file.name}:${idx + 1}: ${line.trim()}"
                }
            }
        }
        assertTrue(
            "Layout XMLs must use RTL-safe start/end attributes instead of Left/Right:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun noLowContrastRadiantEmeraldTextInLayouts() {
        val badTextColorRegex = Regex("""android:textColor="@color/shield_emerald_radiant"""")
        val violations = mutableListOf<String>()
        for (file in allLayoutFiles()) {
            file.readLines().forEachIndexed { idx, line ->
                if (badTextColorRegex.containsMatchIn(line)) {
                    violations += "${file.parentFile?.name}/${file.name}:${idx + 1}: ${line.trim()}"
                }
            }
        }
        assertTrue(
            "Use ?attr/colorSuccess instead of @color/shield_emerald_radiant for textColor to maintain WCAG >=4.5:1 contrast:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun translatableStringKeysMatchAcrossDefaultArAndEn() {
        val resDir = File(resolveMainDir(), "res")
        val defaultFile = File(resDir, "values/strings.xml")
        val arFile = File(resDir, "values-ar/strings.xml")
        val enFile = File(resDir, "values-en/strings.xml")

        for (tag in listOf("string", "plurals")) {
            val defaultKeys = extractTranslatableResourceKeys(defaultFile, tag)
            val arKeys = extractTranslatableResourceKeys(arFile, tag)
            val enKeys = extractTranslatableResourceKeys(enFile, tag)

            val missingInAr = (defaultKeys - arKeys).sorted()
            val extraInAr = (arKeys - defaultKeys).sorted()
            val missingInEn = (defaultKeys - enKeys).sorted()
            val extraInEn = (enKeys - defaultKeys).sorted()

            assertTrue("Missing translatable <$tag> keys in values-ar: $missingInAr", missingInAr.isEmpty())
            assertTrue("Extra translatable <$tag> keys in values-ar: $extraInAr", extraInAr.isEmpty())
            assertTrue("Missing translatable <$tag> keys in values-en: $missingInEn", missingInEn.isEmpty())
            assertTrue("Extra translatable <$tag> keys in values-en: $extraInEn", extraInEn.isEmpty())
        }
    }

    @Test
    fun noBottomSheetLayoutsUsePlainScrollView() {
        val violations = mutableListOf<String>()
        for (file in allLayoutFiles()) {
            if (!file.name.startsWith("bottom_sheet_") && !file.name.startsWith("sheet_")) continue
            val doc = parseXml(file)
            val elements = doc.getElementsByTagName("*")
            for (i in 0 until elements.length) {
                val el = elements.item(i) as? Element ?: continue
                if (el.tagName != "ScrollView" && el.tagName != "android.widget.ScrollView") continue
                val id = el.getAttributeNS(androidNs, "id").ifBlank { "(no-id)" }
                violations += "${file.parentFile?.name}/${file.name} [${el.tagName} $id]"
            }
        }
        assertTrue(
            "Bottom sheet layouts must use androidx.core.widget.NestedScrollView instead of ScrollView:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }
}
