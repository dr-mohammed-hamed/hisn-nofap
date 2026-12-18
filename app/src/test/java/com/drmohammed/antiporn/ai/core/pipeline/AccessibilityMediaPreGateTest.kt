package com.drmohammed.antiporn.ai.core.pipeline

import com.drmohammed.antiporn.ai.core.pipeline.AccessibilityMediaPreGate.MediaGateDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityMediaPreGateTest {

    private class FakeGateNode(
        override val className: String,
        private val widthPx: Int = 100,
        private val heightPx: Int = 100,
        private val children: MutableList<FakeGateNode> = mutableListOf()
    ) : AccessibilityMediaPreGate.GateNode {
        var recycled: Boolean = false
            private set

        override val childCount: Int get() = children.size
        override fun getChild(index: Int): AccessibilityMediaPreGate.GateNode = children[index]
        override fun boundsWidthPx(): Int = widthPx
        override fun boundsHeightPx(): Int = heightPx
        override fun recycle() {
            recycled = true
        }
    }

    private fun allDescendantsRecycled(node: FakeGateNode): Boolean {
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) as FakeGateNode
            if (!child.recycled || !allDescendantsRecycled(child)) return false
        }
        return true
    }

    @Test
    fun testPureTextSettingsScreen_returnsTextOrUiOnly_andRecyclesAllChildNodes() {
        val gate = AccessibilityMediaPreGate(nanoTimeProvider = { 0L })
        val root = FakeGateNode(
            "android.widget.FrameLayout",
            children = mutableListOf(
                FakeGateNode("android.widget.TextView", 800, 60),
                FakeGateNode("android.widget.ImageView", 48, 48), // small icon < 120dp
                FakeGateNode("android.widget.EditText", 800, 120),
                FakeGateNode("android.widget.Switch", 120, 60)
            )
        )

        val decision = gate.evaluateRootNode(root, "com.example.chat", minVisualSizePx = 120, nowMs = 1_000L)
        assertEquals(MediaGateDecision.TEXT_OR_UI_ONLY, decision)
        assertTrue("Every inspected child node must be recycled", allDescendantsRecycled(root))
    }

    @Test
    fun testVisualMediaWidgets_triggerHasVisualMedia() {
        val gate = AccessibilityMediaPreGate(nanoTimeProvider = { 0L })
        val alwaysVisual = listOf(
            "android.webkit.WebView",
            "android.view.SurfaceView",
            "android.view.TextureView",
            "android.widget.VideoView",
            "androidx.media3.ui.PlayerView"
        )
        for ((idx, cls) in alwaysVisual.withIndex()) {
            val root = FakeGateNode(
                "android.widget.FrameLayout",
                children = mutableListOf(FakeGateNode(cls, 50, 50))
            )
            assertEquals(
                "Expected HAS_VISUAL_MEDIA for $cls",
                MediaGateDecision.HAS_VISUAL_MEDIA,
                gate.evaluateRootNode(root, "com.pkg.$idx", minVisualSizePx = 120, nowMs = 1_000L)
            )
            assertTrue(allDescendantsRecycled(root))
        }

        // Large ImageView / RecyclerView / ComposeView >= 120dp
        for (cls in listOf(
            "android.widget.ImageView",
            "androidx.recyclerview.widget.RecyclerView",
            "androidx.compose.ui.platform.ComposeView"
        )) {
            val root = FakeGateNode(
                "android.widget.FrameLayout",
                children = mutableListOf(FakeGateNode(cls, 360, 360))
            )
            assertEquals(
                MediaGateDecision.HAS_VISUAL_MEDIA,
                gate.evaluateRootNode(root, "com.pkg.media", minVisualSizePx = 360, nowMs = 2_000L)
            )
            assertTrue(allDescendantsRecycled(root))
        }
    }

    @Test
    fun testFailOpenConditions_nullRoot_nodeCap_depthCap_timeBudget_andSafetyInterval() {
        val gate = AccessibilityMediaPreGate(
            maxDepth = 2,
            maxNodes = 4,
            timeBudgetNs = 2_000_000L,
            safetyVerificationIntervalMs = 3_000L,
            nanoTimeProvider = { 0L }
        )

        assertEquals(MediaGateDecision.UNKNOWN_FAIL_OPEN, gate.evaluateRootNode(null, "pkg", 120, 1_000L))

        // Depth cap hit (> 2)
        val deepRoot = FakeGateNode(
            "LinearLayout",
            children = mutableListOf(
                FakeGateNode(
                    "LinearLayout",
                    children = mutableListOf(
                        FakeGateNode(
                            "LinearLayout",
                            children = mutableListOf(FakeGateNode("TextView"))
                        )
                    )
                )
            )
        )
        assertEquals(MediaGateDecision.UNKNOWN_FAIL_OPEN, gate.evaluateRootNode(deepRoot, "pkg", 120, 1_000L))

        // Node budget hit (> 4)
        val wideRoot = FakeGateNode(
            "LinearLayout",
            children = MutableList(6) { FakeGateNode("TextView") }
        )
        assertEquals(MediaGateDecision.UNKNOWN_FAIL_OPEN, gate.evaluateRootNode(wideRoot, "pkg", 120, 1_000L))

        // Safety verification interval (3,000ms) forces periodic fail-open
        val smallTextRoot = FakeGateNode("TextView")
        assertEquals(MediaGateDecision.TEXT_OR_UI_ONLY, gate.evaluateRootNode(smallTextRoot, "pkg.text", 120, 10_000L))
        assertEquals(MediaGateDecision.TEXT_OR_UI_ONLY, gate.evaluateRootNode(smallTextRoot, "pkg.text", 120, 12_999L))
        assertEquals(MediaGateDecision.UNKNOWN_FAIL_OPEN, gate.evaluateRootNode(smallTextRoot, "pkg.text", 120, 13_000L))
    }

    @Test
    fun testTimeBudgetExceeded_failsOpenImmediately() {
        var fakeNs = 0L
        val gate = AccessibilityMediaPreGate(
            timeBudgetNs = 1_000L,
            nanoTimeProvider = {
                fakeNs += 2_000L
                fakeNs
            }
        )
        val root = FakeGateNode("TextView")
        assertEquals(MediaGateDecision.UNKNOWN_FAIL_OPEN, gate.evaluateRootNode(root, "pkg", 120, 1_000L))
    }
}
