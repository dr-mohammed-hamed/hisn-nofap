package com.drmohammed.antiporn.wordshield.engine

import androidx.annotation.VisibleForTesting

/**
 * Pure state machine tracking active text-input sessions per package:
 * - Protects the buffered typed text against bulk programmatic clears or URL replacements on submit.
 * - Opens a short post-submit verification window when editable focus or IME visibility ends so
 *   delayed Compose/WebView search headers can be inspected semantically.
 */
internal class WordInputSessionTracker(
    private val postSubmitWindowMs: Long = DEFAULT_POST_SUBMIT_WINDOW_MS
) {
    private var activePackage: String? = null
    private var lastTypedText: String = ""
    private var sawEditableFocus: Boolean = false
    private var sawImeVisible: Boolean = false
    private var clearedInUi: Boolean = false
    private var postSubmitPackage: String? = null
    private var postSubmitUntilMs: Long = 0L

    val currentActivePackage: String? get() = activePackage

    fun reset() {
        clearActiveSession()
        clearPostSubmitWindow()
    }

    fun onPackageChanged(pkg: String) {
        if (activePackage != null && activePackage != pkg) {
            clearActiveSession()
        }
        if (postSubmitPackage != null && postSubmitPackage != pkg) {
            clearPostSubmitWindow()
        }
    }

    fun onInputObserved(
        pkg: String,
        text: String,
        removedCount: Int = 0,
        addedCount: Int = 0,
        hasEditableFocus: Boolean = true,
        isImeVisible: Boolean = false
    ) {
        onPackageChanged(pkg)
        clearPostSubmitWindow()
        activePackage = pkg
        if (hasEditableFocus) sawEditableFocus = true
        if (isImeVisible) sawImeVisible = true
        val boundedText = compactAndBoundInput(text)
        updateBufferedText(boundedText, removedCount, addedCount, hasEditableFocus, isImeVisible)
    }

    private fun compactAndBoundInput(text: String): String {
        if (text.isEmpty()) return ""
        val rawLimit = if (text.length > WordTextNormalizer.MAX_RAW_SCAN_CHARS) {
            var end = WordTextNormalizer.MAX_RAW_SCAN_CHARS
            if (Character.isHighSurrogate(text[end - 1])) end--
            end
        } else {
            text.length
        }
        val sb = StringBuilder(minOf(rawLimit, WordTextNormalizer.MAX_INPUT_SCAN_CHARS))
        var lastWasSpace = true
        var i = 0
        while (i < rawLimit && sb.length < WordTextNormalizer.MAX_INPUT_SCAN_CHARS) {
            val ch = text[i]
            if (WordTextNormalizer.isIgnorableChar(ch)) {
                i++
                continue
            }
            if (WordTextNormalizer.isWordWhitespace(ch)) {
                if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
                i++
                continue
            }
            if (Character.isHighSurrogate(ch) && i + 1 < rawLimit && Character.isLowSurrogate(text[i + 1])) {
                if (sb.length + 2 > WordTextNormalizer.MAX_INPUT_SCAN_CHARS) break
                sb.append(ch)
                sb.append(text[i + 1])
                lastWasSpace = false
                i += 2
                continue
            }
            sb.append(ch)
            lastWasSpace = false
            i++
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
            sb.setLength(sb.length - 1)
        }
        return sb.toString()
    }

    @VisibleForTesting
    fun consumeBufferedTextIfPackageMatches(pkg: String): String {
        if (activePackage != pkg) return ""
        val snapshot = lastTypedText
        lastTypedText = ""
        return snapshot
    }

    /**
     * Marks that focus/IME has left the active input for [pkg], returning any buffered text
     * to evaluate immediately and opening the bounded post-submit window.
     */
    fun onSessionEnded(pkg: String, nowMs: Long): String {
        val buffered = if (activePackage == pkg) lastTypedText else ""
        val hadSession = activePackage == pkg
        if (hadSession) {
            clearActiveSession()
            if (postSubmitWindowMs > 0L) {
                postSubmitPackage = pkg
                postSubmitUntilMs = nowMs + postSubmitWindowMs
            }
        }
        return buffered
    }

    fun isInPostSubmitWindow(pkg: String, nowMs: Long): Boolean {
        if (postSubmitPackage != pkg) return false
        if (nowMs > postSubmitUntilMs) {
            clearPostSubmitWindow()
            return false
        }
        return true
    }

    fun hasEndedSession(pkg: String, hasEditableFocus: Boolean, isImeVisible: Boolean): Boolean {
        if (activePackage != pkg) return false
        val keyboardClosed = sawImeVisible && !isImeVisible
        val focusLost = sawEditableFocus && !hasEditableFocus
        return keyboardClosed || focusLost || (!hasEditableFocus && !isImeVisible)
    }

    fun clearAfterTrigger() {
        reset()
    }

    private fun clearActiveSession() {
        activePackage = null
        lastTypedText = ""
        sawEditableFocus = false
        sawImeVisible = false
        clearedInUi = false
    }

    private fun clearPostSubmitWindow() {
        postSubmitPackage = null
        postSubmitUntilMs = 0L
    }

    private fun updateBufferedText(
        newText: String,
        removedCount: Int,
        addedCount: Int,
        hasEditableFocus: Boolean,
        isImeVisible: Boolean
    ) {
        if (newText.isBlank()) {
            val isManualSmallDelete = lastTypedText.length <= 2 ||
                (removedCount in 1..2 && addedCount == 0)
            if (isManualSmallDelete) {
                lastTypedText = ""
                clearedInUi = false
            } else if (lastTypedText.isNotBlank()) {
                clearedInUi = true
            }
            return
        }
        if (lastTypedText.isNotBlank() &&
            isLikelySubmitReplacement(lastTypedText, newText, addedCount, hasEditableFocus, isImeVisible, clearedInUi)
        ) {
            return
        }
        lastTypedText = newText
        clearedInUi = false
    }

    internal fun isLikelySubmitReplacement(
        previous: String,
        current: String,
        addedCount: Int,
        hasEditableFocus: Boolean = true,
        isImeVisible: Boolean = false,
        afterBulkClear: Boolean = false
    ): Boolean {
        if (current.contains(previous, ignoreCase = true) || previous.contains(current, ignoreCase = true)) {
            return false
        }
        if (previous.commonPrefixWith(current, ignoreCase = true).length >= 2) {
            return false
        }
        val looksLikeUrl = current.startsWith("http://", ignoreCase = true) ||
            current.startsWith("https://", ignoreCase = true) ||
            current.startsWith("www.", ignoreCase = true)
        if (looksLikeUrl) return true
        if (afterBulkClear && hasEditableFocus) {
            return false
        }
        return addedCount >= 5 && (!hasEditableFocus || !isImeVisible)
    }

    companion object {
        const val DEFAULT_POST_SUBMIT_WINDOW_MS = 1_500L
    }
}
