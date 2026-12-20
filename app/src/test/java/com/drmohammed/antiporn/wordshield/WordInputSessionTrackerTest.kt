package com.drmohammed.antiporn.wordshield

import com.drmohammed.antiporn.wordshield.engine.WordInputSessionTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WordInputSessionTrackerTest {

    @Test
    fun manualBackspace_clearsBufferWhenSmallDelete() {
        val tracker = WordInputSessionTracker()
        tracker.onInputObserved(pkg = "com.android.chrome", text = "ab", removedCount = 0, addedCount = 2)
        tracker.onInputObserved(pkg = "com.android.chrome", text = "", removedCount = 1, addedCount = 0)
        assertEquals("", tracker.consumeBufferedTextIfPackageMatches("com.android.chrome"))

        tracker.onInputObserved(pkg = "com.android.chrome", text = "blocked", removedCount = 0, addedCount = 7)
        tracker.onInputObserved(pkg = "com.android.chrome", text = "", removedCount = 1, addedCount = 0)
        assertEquals("", tracker.consumeBufferedTextIfPackageMatches("com.android.chrome"))
    }

    @Test
    fun programmaticBulkClear_preservesBufferedTextForSubmitCheck() {
        val tracker = WordInputSessionTracker()
        tracker.onInputObserved(pkg = "com.google.android.youtube", text = "blockedword", removedCount = 0, addedCount = 11)
        // App programmatically clears the box on submit (removedCount = 11)
        tracker.onInputObserved(pkg = "com.google.android.youtube", text = "", removedCount = 11, addedCount = 0)

        assertEquals("blockedword", tracker.onSessionEnded("com.google.android.youtube", nowMs = 1_000L))
    }

    @Test
    fun submitUrlReplacement_preservesOriginalTypedQuery() {
        val tracker = WordInputSessionTracker()
        tracker.onInputObserved(pkg = "com.android.chrome", text = "blockedword", removedCount = 0, addedCount = 1)
        // Omnibox replaces typed query with search engine URL
        tracker.onInputObserved(
            pkg = "com.android.chrome",
            text = "https://www.google.com/search?q=redacted",
            removedCount = 11,
            addedCount = 38
        )

        assertEquals("blockedword", tracker.consumeBufferedTextIfPackageMatches("com.android.chrome"))
    }

    @Test
    fun onSessionEnded_opensBoundedPostSubmitWindowAndExpiresCleanly() {
        val tracker = WordInputSessionTracker(postSubmitWindowMs = 1_500L)
        tracker.onInputObserved(pkg = "com.instagram.android", text = "face", hasEditableFocus = true, isImeVisible = true)
        val buffered = tracker.onSessionEnded("com.instagram.android", nowMs = 10_000L)
        assertEquals("face", buffered)

        assertTrue(tracker.isInPostSubmitWindow("com.instagram.android", nowMs = 10_500L))
        assertTrue(tracker.isInPostSubmitWindow("com.instagram.android", nowMs = 11_500L))
        assertFalse(tracker.isInPostSubmitWindow("com.instagram.android", nowMs = 11_501L))
        // Once expired, stays closed
        assertFalse(tracker.isInPostSubmitWindow("com.instagram.android", nowMs = 11_000L))
    }

    @Test
    fun onPackageChanged_clearsPreviousSessionAndPostSubmitWindow() {
        val tracker = WordInputSessionTracker(postSubmitWindowMs = 1_500L)
        tracker.onInputObserved(pkg = "com.android.chrome", text = "query")
        tracker.onSessionEnded("com.android.chrome", nowMs = 1_000L)
        assertTrue(tracker.isInPostSubmitWindow("com.android.chrome", nowMs = 1_100L))

        tracker.onPackageChanged("com.google.android.youtube")
        assertFalse(tracker.isInPostSubmitWindow("com.android.chrome", nowMs = 1_100L))
        assertNull(tracker.currentActivePackage)

        tracker.onInputObserved(pkg = "com.google.android.youtube", text = "ytquery")
        assertEquals("com.google.android.youtube", tracker.currentActivePackage)
        tracker.onPackageChanged("com.android.chrome")
        assertNull(tracker.currentActivePackage)
        assertEquals("", tracker.consumeBufferedTextIfPackageMatches("com.google.android.youtube"))
    }

    @Test
    fun hasEndedSession_detectsImeClosedOrFocusLost() {
        val tracker = WordInputSessionTracker()
        tracker.onInputObserved(
            pkg = "com.instagram.android",
            text = "face",
            hasEditableFocus = true,
            isImeVisible = true
        )
        assertFalse(tracker.hasEndedSession("com.instagram.android", hasEditableFocus = true, isImeVisible = true))
        assertTrue(tracker.hasEndedSession("com.instagram.android", hasEditableFocus = true, isImeVisible = false))
        assertTrue(tracker.hasEndedSession("com.instagram.android", hasEditableFocus = false, isImeVisible = true))
    }

    @Test
    fun bulkClearFollowedByFocusedPaste_updatesBufferedTextInsteadOfKeepingStaleBuffer() {
        val tracker = WordInputSessionTracker()
        tracker.onInputObserved(pkg = "com.android.chrome", text = "face", hasEditableFocus = true, isImeVisible = true)
        tracker.onInputObserved(pkg = "com.android.chrome", text = "", removedCount = 4, addedCount = 0, hasEditableFocus = true, isImeVisible = true)
        tracker.onInputObserved(pkg = "com.android.chrome", text = "weather", removedCount = 0, addedCount = 7, hasEditableFocus = true, isImeVisible = true)

        assertEquals("weather", tracker.consumeBufferedTextIfPackageMatches("com.android.chrome"))
    }

    @Test
    fun bulkClearFollowedByFocusedPasteWithHardwareKeyboard_updatesBufferedText() {
        val tracker = WordInputSessionTracker()
        tracker.onInputObserved(pkg = "com.android.chrome", text = "face", hasEditableFocus = true, isImeVisible = false)
        tracker.onInputObserved(pkg = "com.android.chrome", text = "", removedCount = 4, addedCount = 0, hasEditableFocus = true, isImeVisible = false)
        tracker.onInputObserved(pkg = "com.android.chrome", text = "weather", removedCount = 0, addedCount = 7, hasEditableFocus = true, isImeVisible = false)

        assertEquals("weather", tracker.consumeBufferedTextIfPackageMatches("com.android.chrome"))
    }

    @Test
    fun leadingWhitespaceAndIgnorablePadding_doesNotPushTypedTextOutOfBuffer() {
        val tracker = WordInputSessionTracker()
        val paddedSpaces = " ".repeat(6_000) + "pornhub"
        tracker.onInputObserved(pkg = "com.android.chrome", text = paddedSpaces, hasEditableFocus = true, isImeVisible = true)
        assertEquals("pornhub", tracker.consumeBufferedTextIfPackageMatches("com.android.chrome"))

        val paddedIgnorables = "\u200B".repeat(6_000) + "x   n   x   x"
        tracker.onInputObserved(pkg = "com.android.chrome", text = paddedIgnorables, hasEditableFocus = true, isImeVisible = true)
        assertEquals("x n x x", tracker.consumeBufferedTextIfPackageMatches("com.android.chrome"))
    }
}
