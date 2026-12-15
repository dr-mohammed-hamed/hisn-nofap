package com.drmohammed.antiporn.wordshield

import com.drmohammed.antiporn.wordshield.engine.WordShieldClickExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WordShieldClickExtractorTest {

    @Test
    fun extract_nullEvent_returnsEmptyNonEditable() {
        val result = WordShieldClickExtractor.extract(null)
        assertFalse(result.isEditableTarget)
        assertEquals("", result.extractedText)
    }

    @Test
    fun appendBounded_respectsMaxCharsAndTrimsBlankInputs() {
        val sb = StringBuilder()
        WordShieldClickExtractor.appendBounded(sb, null)
        WordShieldClickExtractor.appendBounded(sb, "   ")
        assertEquals("", sb.toString())

        val oversized = "a".repeat(WordShieldClickExtractor.MAX_EXTRACTED_CHARS + 50)
        WordShieldClickExtractor.appendBounded(sb, oversized)
        assertEquals(WordShieldClickExtractor.MAX_EXTRACTED_CHARS, sb.length)

        WordShieldClickExtractor.appendBounded(sb, "ignored_after_cap")
        assertEquals(WordShieldClickExtractor.MAX_EXTRACTED_CHARS, sb.length)
    }

    @Test
    fun appendBounded_joinsMultipleSegmentsWithSingleSpace() {
        val sb = StringBuilder()
        WordShieldClickExtractor.appendBounded(sb, "  first ")
        WordShieldClickExtractor.appendBounded(sb, "second  ")
        WordShieldClickExtractor.appendBounded(sb, "\tthird\n")
        assertEquals("first second third", sb.toString())
    }

    private class FakeClickNode(
        val text: String? = null,
        val desc: String? = null,
        val editable: Boolean = false,
        val sensitive: Boolean = false,
        val children: List<FakeClickNode> = emptyList(),
        var recycled: Boolean = false
    )

    @Test
    fun extractFromData_rejectsPasswordAndEditableSourcesAndSkipsEditableChildren() {
        val passwordSource = FakeClickNode(text = "secret")
        val passwordRes = WordShieldClickExtractor.extractFromData(
            isPassword = true,
            source = passwordSource,
            isSourceEditableOrSensitive = { false },
            eventText = "secret",
            eventContentDesc = "secret",
            isNodeEditable = { it.editable },
            nodeTextOf = { it.text },
            nodeDescOf = { it.desc },
            childCountOf = { it.children.size },
            childAt = { node, i -> node.children[i] },
            isNodeSensitive = { it.sensitive },
            recycleNode = { it.recycled = true }
        )
        assertFalse(passwordRes.isEditableTarget)
        assertEquals("", passwordRes.extractedText)
        assertTrue(passwordSource.recycled)

        val editableSource = FakeClickNode(text = "typed", editable = true)
        val editableRes = WordShieldClickExtractor.extractFromData(
            isPassword = false,
            source = editableSource,
            isSourceEditableOrSensitive = { it.editable || it.sensitive },
            eventText = "typed",
            eventContentDesc = null,
            isNodeEditable = { it.editable },
            nodeTextOf = { it.text },
            nodeDescOf = { it.desc },
            childCountOf = { it.children.size },
            childAt = { node, i -> node.children[i] },
            isNodeSensitive = { it.sensitive },
            recycleNode = { it.recycled = true }
        )
        assertTrue(editableRes.isEditableTarget)
        assertEquals("", editableRes.extractedText)
        assertTrue(editableSource.recycled)

        val editableChild = FakeClickNode(text = "ignored_editable", editable = true)
        val suggestionChild = FakeClickNode(text = "facebook", desc = "Search suggestion")
        val container = FakeClickNode(children = listOf(editableChild, suggestionChild))
        val clickRes = WordShieldClickExtractor.extractFromData(
            isPassword = false,
            source = container,
            isSourceEditableOrSensitive = { it.editable || it.sensitive },
            eventText = "Tap",
            eventContentDesc = null,
            isNodeEditable = { it.editable },
            nodeTextOf = { it.text },
            nodeDescOf = { it.desc },
            childCountOf = { it.children.size },
            childAt = { node, i -> node.children[i] },
            isNodeSensitive = { it.sensitive },
            recycleNode = { it.recycled = true }
        )
        assertFalse(clickRes.isEditableTarget)
        assertEquals("Tap facebook Search suggestion", clickRes.extractedText)
        assertTrue(container.recycled)
        assertTrue(editableChild.recycled)
        assertTrue(suggestionChild.recycled)
    }
}
