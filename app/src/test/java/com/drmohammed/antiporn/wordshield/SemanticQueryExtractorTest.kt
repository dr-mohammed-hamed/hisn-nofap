package com.drmohammed.antiporn.wordshield

import android.view.accessibility.AccessibilityWindowInfo
import com.drmohammed.antiporn.wordshield.engine.SemanticQueryExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SemanticQueryExtractorTest {

    @Test
    fun extractCandidate_acceptsEditableNonHintText() {
        val meta = SemanticQueryExtractor.NodeMetadata(
            isEditable = true,
            isShowingHint = false,
            viewIdResourceName = null,
            hintText = null,
            contentDescription = null,
            text = "  facebook.com/watch  "
        )
        assertEquals("facebook.com/watch", SemanticQueryExtractor.extractCandidateFromMetadata(meta))
    }

    @Test
    fun extractCandidate_ignoresShowingHintText() {
        val meta = SemanticQueryExtractor.NodeMetadata(
            isEditable = true,
            isShowingHint = true,
            viewIdResourceName = "com.android.chrome:id/url_bar",
            hintText = "Search or type web address",
            contentDescription = "Search",
            text = "Search or type web address"
        )
        assertNull(SemanticQueryExtractor.extractCandidateFromMetadata(meta))
    }

    @Test
    fun extractCandidate_acceptsSemanticResourceIdAcrossApps() {
        val ids = listOf(
            "com.google.android.youtube:id/search_query",
            "com.instagram.android:id/action_bar_search_edit_text",
            "com.zhiliaoapp.musically:id/et_search_kw"
        )
        for (id in ids) {
            val meta = SemanticQueryExtractor.NodeMetadata(
                isEditable = false,
                isShowingHint = false,
                viewIdResourceName = id,
                hintText = null,
                contentDescription = null,
                text = "blocked query"
            )
            assertEquals("blocked query", SemanticQueryExtractor.extractCandidateFromMetadata(meta))
        }
    }

    @Test
    fun extractCandidate_acceptsComposeHintOrContentDescriptionCue() {
        val arabicCue = SemanticQueryExtractor.NodeMetadata(
            isEditable = false,
            isShowingHint = false,
            viewIdResourceName = null,
            hintText = "بحث في التطبيق",
            contentDescription = null,
            text = "استعلام"
        )
        val englishCue = SemanticQueryExtractor.NodeMetadata(
            isEditable = false,
            isShowingHint = false,
            viewIdResourceName = null,
            hintText = null,
            contentDescription = "Search Reddit",
            text = "facebook"
        )
        assertEquals("استعلام", SemanticQueryExtractor.extractCandidateFromMetadata(arabicCue))
        assertEquals("facebook", SemanticQueryExtractor.extractCandidateFromMetadata(englishCue))
    }

    @Test
    fun extractCandidate_rejectsUnrelatedFeedTextWithoutSemanticCue() {
        val meta = SemanticQueryExtractor.NodeMetadata(
            isEditable = false,
            isShowingHint = false,
            viewIdResourceName = "com.example.app:id/post_title",
            hintText = null,
            contentDescription = "Post card",
            text = "Normal timeline item"
        )
        assertNull(SemanticQueryExtractor.extractCandidateFromMetadata(meta))
    }

    @Test
    fun extractCandidate_rejectsLongParagraphExceedingMaxLen() {
        val longText = "a".repeat(SemanticQueryExtractor.MAX_SEMANTIC_NODE_TEXT_LEN + 1)
        val meta = SemanticQueryExtractor.NodeMetadata(
            isEditable = true,
            isShowingHint = false,
            viewIdResourceName = "com.android.chrome:id/url_bar",
            hintText = "Search",
            contentDescription = "Search",
            text = longText
        )
        assertNull(SemanticQueryExtractor.extractCandidateFromMetadata(meta))
    }

    private data class FakeWindowRoot(
        val pkg: String?,
        val extracted: String?,
        var recycled: Boolean = false
    )

    @Test
    fun extractQueryFromWindows_filtersByApplicationWindowAndPackageAndNormalizesUrl() {
        val imeRoot = FakeWindowRoot("com.google.android.inputmethod.latin", "ignored")
        val targetRoot = FakeWindowRoot("com.android.chrome", "https://google.com/search?q=bad+word%20here")
        val fallbackRoot = FakeWindowRoot("com.android.chrome", "fallback")

        val result = SemanticQueryExtractor.extractQueryFromWindows(
            packageName = "com.android.chrome",
            windows = listOf(
                AccessibilityWindowInfo.TYPE_INPUT_METHOD to imeRoot,
                AccessibilityWindowInfo.TYPE_APPLICATION to targetRoot
            ),
            fallbackRootProvider = { fallbackRoot },
            rootPackageProvider = { it.pkg },
            rootScanner = { root, out -> out.append(root.extracted) },
            recycleRoot = { it.recycled = true }
        )

        assertEquals("https://google.com/search?q=bad word here", result)
        assertTrue(imeRoot.recycled)
        assertTrue(targetRoot.recycled)
        assertFalseFallbackNotUsed(fallbackRoot)
    }

    @Test
    fun extractQueryFromWindows_usesFallbackRootWhenNoMatchingAppWindowScanned() {
        val otherWindow = FakeWindowRoot("com.other.app", "other")
        val fallbackRoot = FakeWindowRoot("com.instagram.android", "blocked query")

        val result = SemanticQueryExtractor.extractQueryFromWindows(
            packageName = "com.instagram.android",
            windows = listOf(AccessibilityWindowInfo.TYPE_APPLICATION to otherWindow),
            fallbackRootProvider = { fallbackRoot },
            rootPackageProvider = { it.pkg },
            rootScanner = { root, out -> out.append(root.extracted) },
            recycleRoot = { it.recycled = true }
        )

        assertEquals("blocked query", result)
        assertTrue(otherWindow.recycled)
        assertTrue(fallbackRoot.recycled)
    }

    @Test
    fun extractQueryFromWindows_scansKnownBrowserWindowForCustomTabAndSkipsOwnAndBanking() {
        val ownRoot = FakeWindowRoot("com.drmohammed.antiporn", "own_secret")
        val bankRoot = FakeWindowRoot("com.cib.mobilebanking", "bank_secret")
        val customTabRoot = FakeWindowRoot("com.android.chrome", "https://bad.example/search?q=test")
        val fallbackRoot = FakeWindowRoot("com.twitter.android", "fallback")

        val result = SemanticQueryExtractor.extractQueryFromWindows(
            packageName = "com.twitter.android",
            windows = listOf(
                AccessibilityWindowInfo.TYPE_APPLICATION to ownRoot,
                AccessibilityWindowInfo.TYPE_APPLICATION to bankRoot,
                AccessibilityWindowInfo.TYPE_APPLICATION to customTabRoot
            ),
            fallbackRootProvider = { fallbackRoot },
            rootPackageProvider = { it.pkg },
            rootScanner = { root, out -> out.append(root.extracted) },
            recycleRoot = { it.recycled = true }
        )

        assertEquals("https://bad.example/search?q=test", result)
        assertTrue(ownRoot.recycled)
        assertTrue(bankRoot.recycled)
        assertTrue(customTabRoot.recycled)
        assertFalseFallbackNotUsed(fallbackRoot)
    }

    @Test
    fun extractQueryFromWindows_skipsInactiveBrowserWindowAndDoesNotConcatenateDifferentPackages() {
        val targetRoot = FakeWindowRoot("com.twitter.android", "safe query")
        val inactiveBrowserRoot = FakeWindowRoot("com.android.chrome", "https://bad.example")
        val fallbackRoot = FakeWindowRoot("com.twitter.android", "fallback")

        val result = SemanticQueryExtractor.extractQueryFromWindows(
            packageName = "com.twitter.android",
            windows = listOf(
                AccessibilityWindowInfo.TYPE_APPLICATION to targetRoot,
                AccessibilityWindowInfo.TYPE_APPLICATION to inactiveBrowserRoot
            ),
            fallbackRootProvider = { fallbackRoot },
            rootPackageProvider = { it.pkg },
            rootScanner = { root, out -> out.append(root.extracted) },
            recycleRoot = { it.recycled = true },
            isWindowActiveProvider = { it !== inactiveBrowserRoot }
        )

        assertEquals("safe query", result)
        assertTrue(targetRoot.recycled)
        assertTrue(inactiveBrowserRoot.recycled)
        assertFalseFallbackNotUsed(fallbackRoot)
    }

    private fun assertFalseFallbackNotUsed(fallbackRoot: FakeWindowRoot) {
        org.junit.Assert.assertFalse(fallbackRoot.recycled)
    }
}
