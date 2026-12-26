package com.drmohammed.antiporn.ui.control.curfew

import org.junit.Assert.assertEquals
import org.junit.Test

class CurfewAppSelectionStateTest {

    @Test
    fun `round trip conversion preserves all 3 states when allowNetSelection is true`() {
        for (state in CurfewAppSelectionState.entries) {
            val (run, net) = CurfewAppSelectionState.toFlags(state)
            val restored = CurfewAppSelectionState.fromFlags(
                isRunAllowed = run,
                isNetAllowed = net,
                allowNetSelection = true
            )
            assertEquals(state, restored)
        }
    }

    @Test
    fun `toFlags clears net when blocked or open without internet`() {
        assertEquals(false to false, CurfewAppSelectionState.toFlags(CurfewAppSelectionState.BLOCKED))
        assertEquals(true to false, CurfewAppSelectionState.toFlags(CurfewAppSelectionState.OPEN_NO_NET))
        assertEquals(true to true, CurfewAppSelectionState.toFlags(CurfewAppSelectionState.OPEN_WITH_NET))
    }

    @Test
    fun `fromFlags maps net without run to BLOCKED`() {
        assertEquals(
            CurfewAppSelectionState.BLOCKED,
            CurfewAppSelectionState.fromFlags(isRunAllowed = false, isNetAllowed = true, allowNetSelection = true)
        )
        assertEquals(
            CurfewAppSelectionState.BLOCKED,
            CurfewAppSelectionState.fromFlags(isRunAllowed = false, isNetAllowed = true, allowNetSelection = false)
        )
    }

    @Test
    fun `fromFlags collapses OPEN_WITH_NET to OPEN_NO_NET when allowNetSelection is false`() {
        assertEquals(
            CurfewAppSelectionState.OPEN_NO_NET,
            CurfewAppSelectionState.fromFlags(isRunAllowed = true, isNetAllowed = true, allowNetSelection = false)
        )
        assertEquals(
            CurfewAppSelectionState.OPEN_NO_NET,
            CurfewAppSelectionState.fromFlags(isRunAllowed = true, isNetAllowed = false, allowNetSelection = false)
        )
        assertEquals(
            CurfewAppSelectionState.BLOCKED,
            CurfewAppSelectionState.fromFlags(isRunAllowed = false, isNetAllowed = false, allowNetSelection = false)
        )
    }

    @Test
    fun `CurfewSelectionCounts aggregates 3-state allow list accurately`() {
        val items = listOf(
            CurfewAppPickerBottomSheet.CurfewAppItem("a", "A", isRunAllowed = true, isNetAllowed = true),
            CurfewAppPickerBottomSheet.CurfewAppItem("b", "B", isRunAllowed = true, isNetAllowed = false),
            CurfewAppPickerBottomSheet.CurfewAppItem("c", "C", isRunAllowed = true, isNetAllowed = false),
            CurfewAppPickerBottomSheet.CurfewAppItem("d", "D", isRunAllowed = false, isNetAllowed = false),
            CurfewAppPickerBottomSheet.CurfewAppItem("e", "E", isRunAllowed = false, isNetAllowed = true)
        )

        val counts = CurfewSelectionCounts.fromItems(items, allowNetSelection = true, isBlockMode = false)
        assertEquals(CurfewSelectionCounts(openWithNet = 1, openNoNet = 2, blocked = 2), counts)
    }

    @Test
    fun `CurfewSelectionCounts collapses net when allowNetSelection is false`() {
        val items = listOf(
            CurfewAppPickerBottomSheet.CurfewAppItem("a", "A", isRunAllowed = true, isNetAllowed = true),
            CurfewAppPickerBottomSheet.CurfewAppItem("b", "B", isRunAllowed = true, isNetAllowed = false),
            CurfewAppPickerBottomSheet.CurfewAppItem("c", "C", isRunAllowed = false, isNetAllowed = false)
        )

        val counts = CurfewSelectionCounts.fromItems(items, allowNetSelection = false, isBlockMode = false)
        assertEquals(CurfewSelectionCounts(openWithNet = 0, openNoNet = 2, blocked = 1), counts)
    }

    @Test
    fun `CurfewSelectionCounts treats isRunAllowed as blocked in block mode`() {
        val items = listOf(
            CurfewAppPickerBottomSheet.CurfewAppItem("a", "A", isRunAllowed = true, isNetAllowed = false),
            CurfewAppPickerBottomSheet.CurfewAppItem("b", "B", isRunAllowed = true, isNetAllowed = true),
            CurfewAppPickerBottomSheet.CurfewAppItem("c", "C", isRunAllowed = false, isNetAllowed = false)
        )

        val counts = CurfewSelectionCounts.fromItems(items, allowNetSelection = false, isBlockMode = true)
        assertEquals(CurfewSelectionCounts(openWithNet = 0, openNoNet = 1, blocked = 2), counts)
    }

    @Test
    fun `CurfewSelectionCounts includes hidden preselected packages without double counting`() {
        val items = listOf(
            CurfewAppPickerBottomSheet.CurfewAppItem("a", "A", isRunAllowed = true, isNetAllowed = false),
            CurfewAppPickerBottomSheet.CurfewAppItem("b", "B", isRunAllowed = false, isNetAllowed = false)
        )

        val counts = CurfewSelectionCounts.fromItems(
            items = items,
            allowNetSelection = true,
            isBlockMode = false,
            hiddenSelectedRunPackages = setOf("a", "hidden_no_net", "hidden_net"),
            hiddenSelectedNetPackages = setOf("hidden_net", "orphan_net")
        )
        assertEquals(CurfewSelectionCounts(openWithNet = 1, openNoNet = 2, blocked = 1), counts)
    }
}
