package com.drmohammed.antiporn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory

class StringResourcesIntegrityTest {

    private data class StringEntry(
        val value: String,
        val translatable: Boolean,
        val formatted: Boolean
    )

    private fun resolveResFile(relativePath: String): File {
        var current: File? = File(".").canonicalFile
        while (current != null) {
            val direct = File(current, relativePath)
            if (direct.isFile) return direct
            val fromApp = File(current, "app/$relativePath")
            if (fromApp.isFile) return fromApp
            current = current.parentFile
        }
        error("Could not locate resource file: $relativePath (cwd=${File(".").canonicalPath})")
    }

    private fun newSecureDocumentBuilder(): DocumentBuilder {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        return factory.newDocumentBuilder()
    }

    private fun parseStrings(file: File): Map<String, StringEntry> {
        val doc = newSecureDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val result = linkedMapOf<String, StringEntry>()
        val duplicates = mutableListOf<String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            val name = el.getAttribute("name")
            assertTrue("Blank string resource name in ${file.path}", name.isNotBlank())
            if (result.containsKey(name)) {
                duplicates.add(name)
            }
            val translatable = el.getAttribute("translatable") != "false"
            val formatted = el.getAttribute("formatted") != "false"
            result[name] = StringEntry(el.textContent, translatable, formatted)
        }
        assertEquals(
            "Duplicate <string> keys found in ${file.parentFile?.name}/${file.name}",
            emptyList<String>(),
            duplicates
        )
        return result
    }

    private fun parsePlurals(file: File): Map<String, Map<String, String>> {
        val doc = newSecureDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("plurals")
        val result = linkedMapOf<String, Map<String, String>>()
        val duplicates = mutableListOf<String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            val name = el.getAttribute("name")
            assertTrue("Blank plurals resource name in ${file.path}", name.isNotBlank())
            if (result.containsKey(name)) {
                duplicates.add(name)
            }
            val items = linkedMapOf<String, String>()
            val itemNodes = el.getElementsByTagName("item")
            for (j in 0 until itemNodes.length) {
                val itemEl = itemNodes.item(j) as Element
                val quantity = itemEl.getAttribute("quantity")
                assertTrue("Blank quantity in plurals '$name'", quantity.isNotBlank())
                items[quantity] = itemEl.textContent
            }
            result[name] = items
        }
        assertEquals(
            "Duplicate <plurals> keys found in ${file.parentFile?.name}/${file.name}",
            emptyList<String>(),
            duplicates
        )
        return result
    }

    private fun extractFormatSpecifiers(key: String, text: String, formatted: Boolean): List<String> {
        if (!formatted) return emptyList()
        val formatterRegex = Regex("""%(?:(\d+)\$)?([+\-# 0,(]*\d*(?:\.\d+)?(?:[bBhHsScCdoxXeEfgGaA%]|[tT][a-zA-Z]))""")
        val matchedRanges = formatterRegex.findAll(text).map { it.range to it.value }.toList()
        val coveredIndices = matchedRanges.flatMap { it.first.toList() }.toSet()
        for (idx in text.indices) {
            if (text[idx] == '%' && idx !in coveredIndices) {
                error("Unescaped '%' in formatted string '$key': \"$text\"")
            }
        }
        val specs = matchedRanges.map { it.second }.filter { it != "%%" }
        val positionalCount = specs.count { Regex("""^%\d+\$""").containsMatchIn(it) }
        if (positionalCount > 0 && positionalCount < specs.size) {
            error("Mixed positional and non-positional format specifiers in '$key': $specs")
        }
        if (positionalCount == 0 && specs.size > 1) {
            error("Multiple non-positional format specifiers in '$key' (must be numbered %1\$s, %2\$s, ...): $specs")
        }
        return if (positionalCount > 0) specs.sorted() else specs
    }

    @Test
    fun valuesAndValuesArMustBeIdentical() {
        val defaultStrings = parseStrings(resolveResFile("src/main/res/values/strings.xml"))
        val arStrings = parseStrings(resolveResFile("src/main/res/values-ar/strings.xml"))

        val missingInAr = defaultStrings.keys - arStrings.keys
        val extraInAr = arStrings.keys - defaultStrings.keys
        assertTrue("Keys missing in values-ar/strings.xml: $missingInAr", missingInAr.isEmpty())
        assertTrue("Extra keys in values-ar/strings.xml: $extraInAr", extraInAr.isEmpty())

        val drifted = defaultStrings.keys.filter { defaultStrings[it] != arStrings[it] }
        assertTrue("Drifted values or attributes between values/ and values-ar/: $drifted", drifted.isEmpty())

        val defaultPlurals = parsePlurals(resolveResFile("src/main/res/values/strings.xml"))
        val arPlurals = parsePlurals(resolveResFile("src/main/res/values-ar/strings.xml"))
        assertEquals("Plurals drifted between values/ and values-ar/", defaultPlurals, arPlurals)
    }

    @Test
    fun allTranslatableKeysExistInEnglishWithMatchingFormatSpecifiers() {
        val arStrings = parseStrings(resolveResFile("src/main/res/values/strings.xml"))
        val enStrings = parseStrings(resolveResFile("src/main/res/values-en/strings.xml"))

        val translatableKeys = arStrings.filterValues { it.translatable }.keys
        val nonTranslatableKeys = arStrings.filterValues { !it.translatable }.keys
        val missingInEn = translatableKeys - enStrings.keys
        val orphanInEn = enStrings.keys - arStrings.keys
        val nonTranslatableInEn = enStrings.keys.intersect(nonTranslatableKeys)
        assertTrue("Translatable keys missing in values-en/strings.xml: $missingInEn", missingInEn.isEmpty())
        assertTrue("Orphan keys in values-en/strings.xml not in values/strings.xml: $orphanInEn", orphanInEn.isEmpty())
        assertTrue("Non-translatable keys duplicated in values-en/strings.xml: $nonTranslatableInEn", nonTranslatableInEn.isEmpty())

        val mismatchedPlaceholders = mutableListOf<String>()
        for ((key, arEntry) in arStrings) {
            val enEntry = enStrings[key] ?: continue
            if (arEntry.formatted != enEntry.formatted) {
                mismatchedPlaceholders.add("$key (formatted attribute AR=${arEntry.formatted} vs EN=${enEntry.formatted})")
                continue
            }
            val arSpecs = extractFormatSpecifiers(key, arEntry.value, arEntry.formatted)
            val enSpecs = extractFormatSpecifiers(key, enEntry.value, enEntry.formatted)
            if (arSpecs != enSpecs) {
                mismatchedPlaceholders.add("$key (AR=$arSpecs vs EN=$enSpecs)")
            }
        }
        assertTrue(
            "Format specifier mismatch between AR and EN: $mismatchedPlaceholders",
            mismatchedPlaceholders.isEmpty()
        )

        val arPlurals = parsePlurals(resolveResFile("src/main/res/values/strings.xml"))
        val enPlurals = parsePlurals(resolveResFile("src/main/res/values-en/strings.xml"))
        assertEquals("Plurals key mismatch between AR and EN", arPlurals.keys, enPlurals.keys)
        for ((pluralKey, arItems) in arPlurals) {
            val enItems = enPlurals[pluralKey].orEmpty()
            assertTrue("EN plurals '$pluralKey' missing quantity='other'", enItems.containsKey("other"))
            val arOther = arItems["other"].orEmpty()
            val enOther = enItems["other"].orEmpty()
            assertEquals(
                "Plurals '$pluralKey' format specifier mismatch on quantity='other'",
                extractFormatSpecifiers(pluralKey, arOther, formatted = true),
                extractFormatSpecifiers(pluralKey, enOther, formatted = true)
            )
        }
    }

    @Test
    fun noBannedLegacyOrLeakedTermsRemain() {
        val files = listOf(
            resolveResFile("src/main/res/values/strings.xml"),
            resolveResFile("src/main/res/values-ar/strings.xml"),
            resolveResFile("src/main/res/values-en/strings.xml")
        )
        val bannedCaseInsensitive = listOf(
            "antiporn",
            "disallow_config_vpn",
            "أوراق الزمالة",
            "0ms",
            "ركن البنوك",
            "banking corner",
            "offline since",
            "shorts والريلز",
            "shorts & reels",
            "blackhole",
            "yolo"
        )

        val violations = mutableListOf<String>()
        for (file in files) {
            val entries = parseStrings(file)
            for ((key, entry) in entries) {
                if (key == "card_adb_help_cmd") continue // Real package ID: com.drmohammed.antiporn
                val lower = entry.value.lowercase()
                for (term in bannedCaseInsensitive) {
                    if (lower.contains(term)) {
                        violations.add("${file.parentFile?.name}/${file.name}::$key contains '$term'")
                    }
                }
            }
        }
        assertEquals("Banned UX copy leaks found", emptyList<String>(), violations)
    }
}
