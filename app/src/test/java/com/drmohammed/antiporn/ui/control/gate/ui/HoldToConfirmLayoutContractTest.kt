package com.drmohammed.antiporn.ui.control.gate.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Pure-JVM XML contract regression tests preventing `HoldToConfirmButton` full-screen
 * measurement collapse inside `BottomSheetDialog` `LinearLayout` + `NestedScrollView` layouts,
 * advisory single-tap bypass, and unscrollable Guardian picker clipping.
 */
class HoldToConfirmLayoutContractTest {

    private val androidNs = "http://schemas.android.com/apk/res/android"

    private fun resolveLayoutFile(name: String): File {
        val candidates = listOf(
            File("src/main/res/layout/$name"),
            File("app/src/main/res/layout/$name")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate layout file $name from ${File(".").absolutePath}")
    }

    private fun parseLayout(name: String): Element {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(resolveLayoutFile(name)).documentElement
    }

    private fun findById(root: Element, idName: String): Element? {
        val target = "@+id/$idName"
        if (root.getAttributeNS(androidNs, "id") == target) return root
        val nodes = root.childNodes
        for (i in 0 until nodes.length) {
            val child = nodes.item(i)
            if (child is Element) {
                findById(child, idName)?.let { return it }
            }
        }
        return null
    }

    private fun findByTag(root: Element, tagName: String): Element? {
        if (root.tagName == tagName) return root
        val nodes = root.childNodes
        for (i in 0 until nodes.length) {
            val child = nodes.item(i)
            if (child is Element) {
                findByTag(child, tagName)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun holdToConfirmXml_avoidsMatchParentPlainViewInWrapContentFrameLayout() {
        val root = parseLayout("view_hold_to_confirm_button.xml")
        val fill = findById(root, "viewHoldProgressFill")
        val label = findById(root, "tvHoldLabel")

        assertNotNull("viewHoldProgressFill must exist", fill)
        assertNotNull("tvHoldLabel must exist", label)
        assertNotEquals(
            "viewHoldProgressFill must NOT use match_parent height (causes View.getDefaultSize AT_MOST collapse)",
            "match_parent",
            fill?.getAttributeNS(androidNs, "layout_height")
        )
        assertEquals("0dp", fill?.getAttributeNS(androidNs, "layout_width"))
        assertEquals("0dp", fill?.getAttributeNS(androidNs, "layout_height"))
        assertEquals("wrap_content", label?.getAttributeNS(androidNs, "layout_height"))
        val maxLines = label?.getAttributeNS(androidNs, "maxLines")?.toIntOrNull() ?: 0
        assertTrue("tvHoldLabel should allow at least 2 lines for large Arabic CTAs", maxLines >= 2)
    }

    @Test
    fun optionLockConfigSheet_usesCheckboxForSmartAdvisoryInsteadOfSingleTapButton() {
        val root = parseLayout("bottom_sheet_option_lock_config.xml")
        assertNotNull(findById(root, "btnSheetSave"))
        assertNull("btnSmartAdvisoryApply single-tap bypass must stay removed", findById(root, "btnSmartAdvisoryApply"))
        val checkbox = findById(root, "cbSmartAdvisoryApply")
        assertNotNull(checkbox)
        assertEquals("com.google.android.material.checkbox.MaterialCheckBox", checkbox?.tagName)
        assertNotNull(findByTag(root, "androidx.core.widget.NestedScrollView"))
    }

    @Test
    fun timeLockConfigSheet_keepsHoldButtonAndScrollContainer() {
        val root = parseLayout("bottom_sheet_timelock_config.xml")
        val cta = findById(root, "btnTimeLockActivate")
        assertNotNull(cta)
        assertEquals("com.drmohammed.antiporn.ui.control.gate.ui.HoldToConfirmButton", cta?.tagName)
        assertNotNull(findByTag(root, "androidx.core.widget.NestedScrollView"))
        assertNotNull(findById(root, "btnTimeLockCancel"))
    }

    @Test
    fun guardianOptionLockPicker_wrapsOptionsInNestedScrollViewWithApplyButtonOutside() {
        val root = parseLayout("bottom_sheet_guardian_option_lock_picker.xml")
        val scroll = findByTag(root, "androidx.core.widget.NestedScrollView")
        assertNotNull("Options must be inside a NestedScrollView to prevent landscape/large-font clipping", scroll)
        assertNotNull(scroll?.let { findById(it, "layoutLockModeOptions") })
        assertNull("Apply button should stay pinned outside NestedScrollView", scroll?.let { findById(it, "btnApplyLockMode") })
        assertNotNull(findById(root, "btnApplyLockMode"))
    }
}
