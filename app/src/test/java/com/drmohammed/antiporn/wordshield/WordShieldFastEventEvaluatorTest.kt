package com.drmohammed.antiporn.wordshield

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.drmohammed.antiporn.wordshield.engine.ClickEvalOutcome
import com.drmohammed.antiporn.wordshield.engine.ClickSourceCheck
import com.drmohammed.antiporn.wordshield.engine.FocusedInputInspection
import com.drmohammed.antiporn.wordshield.engine.TextEvalOutcome
import com.drmohammed.antiporn.wordshield.engine.WordAhoCorasickMatcher
import com.drmohammed.antiporn.wordshield.engine.WordShieldFastEventEvaluator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WordShieldFastEventEvaluatorTest {

    private val matcher = WordAhoCorasickMatcher(listOf("xnxx", "facebook"))

    @Test
    fun captureFromPrimitives_returnsNullForPasswordBlankPkgOrUnsupportedEvent() {
        assertNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = true,
                removedCount = 0,
                addedCount = 4,
                eventText = "xnxx",
                contentDescription = null,
                epoch = 5L
            )
        )
        assertNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                packageName = "  ",
                className = "android.widget.TextView",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 0,
                eventText = "xnxx",
                contentDescription = null,
                epoch = 5L
            )
        )
        assertNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_SCROLLED,
                packageName = "com.android.chrome",
                className = "android.widget.ScrollView",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 0,
                eventText = "xnxx",
                contentDescription = null,
                epoch = 5L
            )
        )
    }

    @Test
    fun evaluateClickAsync_matchesNonEditableSuggestionWithoutNodeSource() {
        val snapshot = WordShieldFastEventEvaluator.captureFromPrimitives(
            eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
            packageName = "com.android.chrome",
            className = "android.widget.TextView",
            windowId = 12,
            isPassword = false,
            removedCount = 0,
            addedCount = 0,
            eventText = "open",
            contentDescription = "facebook suggestion",
            epoch = 3L
        )
        assertNotNull(snapshot)

        val outcome = WordShieldFastEventEvaluator.evaluateClickAsync(
            snapshot = requireNotNull(snapshot),
            matcher = matcher,
            shouldAbort = { false },
            isFocusedSensitive = { false }
        )

        assertEquals(ClickEvalOutcome.MATCHED, outcome)
        assertEquals("open facebook suggestion", WordShieldFastEventEvaluator.extractClickText(snapshot))
    }

    @Test
    fun evaluateClickAsync_skipsEditableInputClassesAndSensitiveFocus() {
        val editableClasses = listOf(
            "android.widget.EditText",
            "androidx.appcompat.widget.AppCompatEditText",
            "android.widget.AutoCompleteTextView",
            "android.widget.MultiAutoCompleteTextView",
            "androidx.appcompat.widget.SearchView\$SearchAutoComplete",
            "com.google.android.material.textfield.TextInputEditText"
        )
        editableClasses.forEach { cls ->
            var sensitiveChecked = false
            val snapshot = requireNotNull(
                WordShieldFastEventEvaluator.captureFromPrimitives(
                    eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                    packageName = "com.android.chrome",
                    className = cls,
                    windowId = 7,
                    isPassword = false,
                    removedCount = 0,
                    addedCount = 0,
                    eventText = "xnxx",
                    contentDescription = null,
                    epoch = 1L
                )
            )
            assertTrue("Expected editable class: $cls", WordShieldFastEventEvaluator.isEditableInputClass(cls))
            val outcome = WordShieldFastEventEvaluator.evaluateClickAsync(
                snapshot = snapshot,
                matcher = matcher,
                shouldAbort = { false },
                isFocusedSensitive = {
                    sensitiveChecked = true
                    false
                }
            )
            assertEquals(ClickEvalOutcome.EDITABLE_SKIPPED, outcome)
            assertFalse("Editable skip should not query focus sensitivity", sensitiveChecked)
        }

        val nonEditableClick = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                packageName = "com.android.chrome",
                className = "android.view.View",
                windowId = 7,
                isPassword = false,
                removedCount = 0,
                addedCount = 0,
                eventText = "xnxx",
                contentDescription = null,
                epoch = 1L
            )
        )
        assertEquals(
            ClickEvalOutcome.IGNORED,
            WordShieldFastEventEvaluator.evaluateClickAsync(
                snapshot = nonEditableClick,
                matcher = matcher,
                shouldAbort = { false },
                isFocusedSensitive = { true }
            )
        )
    }

    @Test
    fun evaluateTextChangeAsync_abortsWhenShouldAbortOrSensitiveInputNodeIsTrue() {
        val snapshot = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 9,
                isPassword = false,
                removedCount = 0,
                addedCount = 4,
                eventText = "xnxx",
                contentDescription = null,
                epoch = 2L
            )
        )

        var inspectCalls = 0
        var observedCalls = 0
        assertEquals(
            TextEvalOutcome.IGNORED,
            WordShieldFastEventEvaluator.evaluateTextChangeAsync(
                snapshot = snapshot,
                matcher = matcher,
                shouldAbort = { true },
                inspectFocus = {
                    inspectCalls++
                    FocusedInputInspection(true, false, true, true, "xnxx")
                },
                onInputObserved = { _, _ -> observedCalls++ }
            )
        )
        assertEquals(0, inspectCalls)
        assertEquals(0, observedCalls)

        // Sensitive inputType/isPassword node must abort without ever matching snapshot.eventText
        assertEquals(
            TextEvalOutcome.IGNORED,
            WordShieldFastEventEvaluator.evaluateTextChangeAsync(
                snapshot = snapshot,
                matcher = matcher,
                shouldAbort = { false },
                inspectFocus = {
                    FocusedInputInspection(
                        hasNode = true,
                        isSensitive = true,
                        isEditable = false,
                        matchesPackage = false,
                        text = null
                    )
                },
                onInputObserved = { _, _ -> observedCalls++ }
            )
        )
        assertEquals(0, observedCalls)
    }

    @Test
    fun captureFromPrimitives_stripsRawTextAndDescriptionForTextChangedEvents() {
        val textSnapshot = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 9,
                isPassword = false,
                removedCount = 0,
                addedCount = 4,
                eventText = "SecretPin123",
                contentDescription = "OTP field",
                epoch = 2L
            )
        )
        assertEquals("", textSnapshot.eventText)
        assertNull(textSnapshot.contentDescription)
    }

    @Test
    fun evaluateTextChangeAsync_neverFallsBackToRawEventTextBeforeSensitivityCheck() {
        val snapshot = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 9,
                isPassword = false,
                removedCount = 0,
                addedCount = 4,
                eventText = "xnxx",
                contentDescription = null,
                epoch = 2L
            )
        )

        val observed = mutableListOf<Pair<String, Boolean>>()
        // Missing focused node -> cannot verify inputType, so must delegate to unfocused URL/semantic fallback
        assertEquals(
            TextEvalOutcome.UNFOCUSED_FALLBACK,
            WordShieldFastEventEvaluator.evaluateTextChangeAsync(
                snapshot = snapshot,
                matcher = matcher,
                shouldAbort = { false },
                inspectFocus = { FocusedInputInspection(false, false, false, false, null) },
                onInputObserved = { t, f -> observed.add(t to f) }
            )
        )
        assertTrue(observed.isEmpty())

        // Verified non-sensitive node with blank text -> observes "" and NEVER falls back to unverified eventText
        assertEquals(
            TextEvalOutcome.OBSERVED,
            WordShieldFastEventEvaluator.evaluateTextChangeAsync(
                snapshot = snapshot,
                matcher = matcher,
                shouldAbort = { false },
                inspectFocus = { FocusedInputInspection(true, false, true, true, null) },
                onInputObserved = { t, f -> observed.add(t to f) }
            )
        )
        assertEquals(listOf("" to true), observed)

        // Verified non-sensitive node with blocked text -> matches cleanly
        assertEquals(
            TextEvalOutcome.MATCHED,
            WordShieldFastEventEvaluator.evaluateTextChangeAsync(
                snapshot = snapshot,
                matcher = matcher,
                shouldAbort = { false },
                inspectFocus = { FocusedInputInspection(true, false, true, true, "xnxx") },
                onInputObserved = { t, f -> observed.add(t to f) }
            )
        )
        assertEquals(listOf("" to true, "xnxx" to true), observed)
    }

    @Test
    fun mergePendingTextChange_keepsLatestCountsWithoutRetainingRawText() {
        val typed = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 4,
                eventText = "xnxx",
                contentDescription = null,
                epoch = 10L
            )
        )
        val bulkClear = typed.copy(removedCount = 4, addedCount = 0)
        val mergedClear = WordShieldFastEventEvaluator.mergePendingTextChange(typed, bulkClear)
        assertEquals("", mergedClear.eventText)
        assertEquals(4, mergedClear.removedCount)

        val nextTyped = typed.copy(removedCount = 0, addedCount = 5)
        val mergedNext = WordShieldFastEventEvaluator.mergePendingTextChange(typed, nextTyped)
        assertEquals("", mergedNext.eventText)
        assertEquals(5, mergedNext.addedCount)
    }

    @Test
    fun captureSnapshotInternal_failsClosedWhenClassNameThrows() {
        val snapshot = WordShieldFastEventEvaluator.captureSnapshotInternal(
            event = "evt",
            epoch = 4L,
            eventTypeReader = { AccessibilityEvent.TYPE_VIEW_CLICKED },
            isPasswordReader = { false },
            packageNameReader = { "com.android.chrome" },
            classNameReader = { throw RuntimeException("Parcel corrupt") },
            windowIdReader = { 1 },
            removedCountReader = { 0 },
            addedCountReader = { 0 },
            eventTextReader = { "xnxx" },
            contentDescReader = { null },
            clickSourceChecker = { ClickSourceCheck.SAFE_NON_EDITABLE }
        )
        assertNull(snapshot)
    }

    @Test
    fun captureSnapshotInternal_dropsTextForSensitiveOrEditableClickSourceAndSkipsBlankSourceCheck() {
        var sourceChecks = 0
        val sensitiveClick = requireNotNull(
            WordShieldFastEventEvaluator.captureSnapshotInternal(
                event = "evt",
                epoch = 1L,
                eventTypeReader = { AccessibilityEvent.TYPE_VIEW_CLICKED },
                isPasswordReader = { false },
                packageNameReader = { "com.example.app" },
                classNameReader = { "android.view.View" },
                windowIdReader = { 2 },
                removedCountReader = { 0 },
                addedCountReader = { 0 },
                eventTextReader = { "secret-pin" },
                contentDescReader = { "PIN" },
                clickSourceChecker = {
                    sourceChecks++
                    ClickSourceCheck.EDITABLE_OR_SENSITIVE
                }
            )
        )
        assertEquals(1, sourceChecks)
        assertEquals("", sensitiveClick.eventText)
        assertNull(sensitiveClick.contentDescription)
        assertTrue(sensitiveClick.sourceSensitivityChecked)
        assertTrue(sensitiveClick.isSourceSensitiveOrEditable)
        assertEquals(
            ClickEvalOutcome.EDITABLE_SKIPPED,
            WordShieldFastEventEvaluator.evaluateClickAsync(
                snapshot = sensitiveClick,
                matcher = matcher,
                shouldAbort = { false },
                isFocusedSensitive = { false }
            )
        )

        // Blank click text skips event.source lookup entirely to stay lightweight
        val blankClick = requireNotNull(
            WordShieldFastEventEvaluator.captureSnapshotInternal(
                event = "evt",
                epoch = 1L,
                eventTypeReader = { AccessibilityEvent.TYPE_VIEW_CLICKED },
                isPasswordReader = { false },
                packageNameReader = { "com.example.app" },
                classNameReader = { "android.view.View" },
                windowIdReader = { 3 },
                removedCountReader = { 0 },
                addedCountReader = { 0 },
                eventTextReader = { "  " },
                contentDescReader = { "" },
                clickSourceChecker = {
                    sourceChecks++
                    ClickSourceCheck.SAFE_NON_EDITABLE
                }
            )
        )
        assertEquals(1, sourceChecks)
        assertFalse(blankClick.sourceSensitivityChecked)
    }

    @Test
    fun evaluateClickAsync_verifiedNonSensitiveSourceIsNotSuppressedByUnrelatedFocusedPassword() {
        val verifiedLinkClick = requireNotNull(
            WordShieldFastEventEvaluator.captureSnapshotInternal(
                event = "evt",
                epoch = 1L,
                eventTypeReader = { AccessibilityEvent.TYPE_VIEW_CLICKED },
                isPasswordReader = { false },
                packageNameReader = { "com.android.chrome" },
                classNameReader = { "android.widget.TextView" },
                windowIdReader = { 4 },
                removedCountReader = { 0 },
                addedCountReader = { 0 },
                eventTextReader = { "open facebook" },
                contentDescReader = { null },
                clickSourceChecker = { ClickSourceCheck.SAFE_NON_EDITABLE }
            )
        )
        var focusChecked = false
        val outcome = WordShieldFastEventEvaluator.evaluateClickAsync(
            snapshot = verifiedLinkClick,
            matcher = matcher,
            shouldAbort = { false },
            isFocusedSensitive = {
                focusChecked = true
                true
            }
        )
        assertEquals(ClickEvalOutcome.MATCHED, outcome)
        assertFalse(focusChecked)
    }

    @Test
    fun isFocusedInputSensitive_failsClosedWhenFindFocusThrowsAndReturnsFalseWhenNull() {
        val throwingService = object : AccessibilityService() {
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
            override fun findFocus(focus: Int): AccessibilityNodeInfo? {
                throw SecurityException("focus lookup failed")
            }
        }
        val nullFocusService = object : AccessibilityService() {
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
            override fun findFocus(focus: Int): AccessibilityNodeInfo? = null
        }
        assertTrue(WordShieldFastEventEvaluator.isFocusedInputSensitive(throwingService))
        assertFalse(WordShieldFastEventEvaluator.isFocusedInputSensitive(nullFocusService))
    }

    @Test
    fun captureSnapshotInternal_textChangeMatchGated_zeroSourceChecksOnBenignAndStripsRawText() {
        var sourceChecks = 0
        var textReads = 0
        var matcherCalls = 0

        // Benign text: zero source checks (0 IPC)
        val benign = requireNotNull(
            WordShieldFastEventEvaluator.captureSnapshotInternal(
                event = "evt",
                epoch = 10L,
                eventTypeReader = { AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED },
                isPasswordReader = { false },
                packageNameReader = { "com.android.chrome" },
                classNameReader = { "android.widget.EditText" },
                windowIdReader = { 1 },
                removedCountReader = { 0 },
                addedCountReader = { 5 },
                eventTextReader = { textReads++; "hello" },
                contentDescReader = { "search" },
                clickSourceChecker = { ClickSourceCheck.NOT_AVAILABLE },
                textMatcher = { matcherCalls++; matcher.containsBlockedWord(it) },
                matcherRevision = 7L,
                textSourceChecker = { sourceChecks++; ClickSourceCheck.SAFE_NON_EDITABLE }
            )
        )
        assertEquals(1, textReads)
        assertEquals(1, matcherCalls)
        assertEquals(0, sourceChecks)
        assertFalse(benign.matchedBlockedEventText)
        assertEquals(0L, benign.matchedMatcherRevision)
        assertEquals("", benign.eventText)
        assertNull(benign.contentDescription)

        // Password event returns null BEFORE reading eventText or calling matcher/sourceChecker
        val pwd = WordShieldFastEventEvaluator.captureSnapshotInternal(
            event = "evt",
            epoch = 10L,
            eventTypeReader = { AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED },
            isPasswordReader = { true },
            packageNameReader = { "com.android.chrome" },
            classNameReader = { "android.widget.EditText" },
            windowIdReader = { 1 },
            removedCountReader = { 0 },
            addedCountReader = { 4 },
            eventTextReader = { textReads++; "xnxx" },
            contentDescReader = { null },
            clickSourceChecker = { ClickSourceCheck.NOT_AVAILABLE },
            textMatcher = { matcherCalls++; matcher.containsBlockedWord(it) },
            matcherRevision = 7L,
            textSourceChecker = { sourceChecks++; ClickSourceCheck.SAFE_NON_EDITABLE }
        )
        assertNull(pwd)
        assertEquals(1, textReads)
        assertEquals(1, matcherCalls)
        assertEquals(0, sourceChecks)

        // Blocked text with verified non-sensitive source: sets pre-match flags, keeps raw text empty
        val verifiedMatch = requireNotNull(
            WordShieldFastEventEvaluator.captureSnapshotInternal(
                event = "evt",
                epoch = 10L,
                eventTypeReader = { AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED },
                isPasswordReader = { false },
                packageNameReader = { "com.android.chrome" },
                classNameReader = { "android.widget.EditText" },
                windowIdReader = { 1 },
                removedCountReader = { 0 },
                addedCountReader = { 4 },
                eventTextReader = { "xnxx" },
                contentDescReader = { "input" },
                clickSourceChecker = { ClickSourceCheck.NOT_AVAILABLE },
                textMatcher = { matcher.containsBlockedWord(it) },
                matcherRevision = 7L,
                textSourceChecker = { sourceChecks++; ClickSourceCheck.SAFE_NON_EDITABLE }
            )
        )
        assertEquals(1, sourceChecks)
        assertTrue(verifiedMatch.matchedBlockedEventText)
        assertEquals(7L, verifiedMatch.matchedMatcherRevision)
        assertTrue(verifiedMatch.sourceSensitivityChecked)
        assertFalse(verifiedMatch.isSourceSensitiveOrEditable)
        assertEquals("", verifiedMatch.eventText)
        assertNull(verifiedMatch.contentDescription)

        // Blocked text with unavailable source: marks pre-match unverified, keeps raw text empty
        val unverifiedMatch = requireNotNull(
            WordShieldFastEventEvaluator.captureSnapshotInternal(
                event = "evt",
                epoch = 10L,
                eventTypeReader = { AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED },
                isPasswordReader = { false },
                packageNameReader = { "com.android.chrome" },
                classNameReader = { "android.widget.EditText" },
                windowIdReader = { 1 },
                removedCountReader = { 0 },
                addedCountReader = { 4 },
                eventTextReader = { "xnxx" },
                contentDescReader = { null },
                clickSourceChecker = { ClickSourceCheck.NOT_AVAILABLE },
                textMatcher = { matcher.containsBlockedWord(it) },
                matcherRevision = 7L,
                textSourceChecker = { sourceChecks++; ClickSourceCheck.NOT_AVAILABLE }
            )
        )
        assertEquals(2, sourceChecks)
        assertTrue(unverifiedMatch.matchedBlockedEventText)
        assertEquals(7L, unverifiedMatch.matchedMatcherRevision)
        assertFalse(unverifiedMatch.sourceSensitivityChecked)
        assertEquals("", unverifiedMatch.eventText)
    }

    @Test
    fun captureSnapshotInternal_textChangeSensitiveSourceFailsClosedReturnsNull() {
        var sourceChecks = 0
        val sensitive = WordShieldFastEventEvaluator.captureSnapshotInternal(
            event = "evt",
            epoch = 10L,
            eventTypeReader = { AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED },
            isPasswordReader = { false },
            packageNameReader = { "com.example.app" },
            classNameReader = { "android.widget.EditText" },
            windowIdReader = { 1 },
            removedCountReader = { 0 },
            addedCountReader = { 4 },
            eventTextReader = { "xnxx" },
            contentDescReader = { null },
            clickSourceChecker = { ClickSourceCheck.NOT_AVAILABLE },
            textMatcher = { matcher.containsBlockedWord(it) },
            matcherRevision = 3L,
            textSourceChecker = { sourceChecks++; ClickSourceCheck.EDITABLE_OR_SENSITIVE }
        )
        assertEquals(1, sourceChecks)
        assertNull(sensitive)
    }

    @Test
    fun evaluateTextChangeAsync_preMatchedVerifiedSource_matchesImmediatelyEvenIfClearedOrUnfocused() {
        val verifiedPreMatch = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 4,
                addedCount = 0,
                eventText = "",
                contentDescription = null,
                epoch = 1L,
                sourceSensitivityChecked = true,
                isSourceSensitiveOrEditable = false,
                matchedBlockedEventText = true,
                matchedMatcherRevision = 5L
            )
        )
        var inspectCalls = 0
        val outcome = WordShieldFastEventEvaluator.evaluateTextChangeAsync(
            snapshot = verifiedPreMatch,
            matcher = matcher,
            shouldAbort = { false },
            inspectFocus = {
                inspectCalls++
                FocusedInputInspection(false, false, false, false, null)
            },
            onInputObserved = { _, _ -> },
            expectedMatcherRevision = 5L
        )
        assertEquals(TextEvalOutcome.MATCHED, outcome)
        assertEquals(0, inspectCalls)
    }

    @Test
    fun evaluateTextChangeAsync_preMatchedUnverifiedSource_enforcesFocusSensitivityProof() {
        val unverifiedPreMatch = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 4,
                addedCount = 0,
                eventText = "",
                contentDescription = null,
                epoch = 1L,
                sourceSensitivityChecked = false,
                isSourceSensitiveOrEditable = false,
                matchedBlockedEventText = true,
                matchedMatcherRevision = 5L
            )
        )

        // Sensitive focused node -> IGNORED (fail-closed)
        assertEquals(
            TextEvalOutcome.IGNORED,
            WordShieldFastEventEvaluator.evaluateTextChangeAsync(
                snapshot = unverifiedPreMatch,
                matcher = matcher,
                shouldAbort = { false },
                inspectFocus = { FocusedInputInspection(true, true, false, false, null) },
                onInputObserved = { _, _ -> },
                expectedMatcherRevision = 5L
            )
        )

        // Unfocused -> UNFOCUSED_FALLBACK (fail-closed without sensitivity proof)
        assertEquals(
            TextEvalOutcome.UNFOCUSED_FALLBACK,
            WordShieldFastEventEvaluator.evaluateTextChangeAsync(
                snapshot = unverifiedPreMatch,
                matcher = matcher,
                shouldAbort = { false },
                inspectFocus = { FocusedInputInspection(false, false, false, false, null) },
                onInputObserved = { _, _ -> },
                expectedMatcherRevision = 5L
            )
        )

        // Verified non-sensitive & empty after rapid Send/clear -> MATCHED
        val observed = mutableListOf<Pair<String, Boolean>>()
        assertEquals(
            TextEvalOutcome.MATCHED,
            WordShieldFastEventEvaluator.evaluateTextChangeAsync(
                snapshot = unverifiedPreMatch,
                matcher = matcher,
                shouldAbort = { false },
                inspectFocus = { FocusedInputInspection(true, false, true, true, null) },
                onInputObserved = { t, e -> observed.add(t to e) },
                expectedMatcherRevision = 5L
            )
        )
        assertEquals(listOf("" to true), observed)
    }

    @Test
    fun evaluateTextChangeAsync_staleMatcherRevision_doesNotTriggerAfterPolicyChange() {
        val stalePreMatch = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 4,
                eventText = "",
                contentDescription = null,
                epoch = 1L,
                sourceSensitivityChecked = true,
                isSourceSensitiveOrEditable = false,
                matchedBlockedEventText = true,
                matchedMatcherRevision = 1L
            )
        )
        val updatedMatcher = WordAhoCorasickMatcher(listOf("differentword"))

        assertEquals(
            TextEvalOutcome.OBSERVED,
            WordShieldFastEventEvaluator.evaluateTextChangeAsync(
                snapshot = stalePreMatch,
                matcher = updatedMatcher,
                shouldAbort = { false },
                inspectFocus = { FocusedInputInspection(true, false, true, true, null) },
                onInputObserved = { _, _ -> },
                expectedMatcherRevision = 2L
            )
        )
        assertEquals(
            TextEvalOutcome.OBSERVED,
            WordShieldFastEventEvaluator.evaluateTextChangeAsync(
                snapshot = stalePreMatch,
                matcher = updatedMatcher,
                shouldAbort = { false },
                inspectFocus = { FocusedInputInspection(true, false, true, true, "xnxx") },
                onInputObserved = { _, _ -> },
                expectedMatcherRevision = 2L
            )
        )
    }

    @Test
    fun mergePendingTextChange_preservesBlockedPreMatchAcrossRapidClearAndRetainsVerification() {
        val verifiedBlocked = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 0,
                addedCount = 4,
                eventText = "",
                contentDescription = null,
                epoch = 10L,
                sourceSensitivityChecked = true,
                matchedBlockedEventText = true,
                matchedMatcherRevision = 4L
            )
        )
        val rapidClear = requireNotNull(
            WordShieldFastEventEvaluator.captureFromPrimitives(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                windowId = 1,
                isPassword = false,
                removedCount = 4,
                addedCount = 0,
                eventText = "",
                contentDescription = null,
                epoch = 10L
            )
        )
        val mergedClear = WordShieldFastEventEvaluator.mergePendingTextChange(verifiedBlocked, rapidClear)
        assertTrue(mergedClear.matchedBlockedEventText)
        assertEquals(4L, mergedClear.matchedMatcherRevision)
        assertTrue(mergedClear.sourceSensitivityChecked)
        assertEquals(4, mergedClear.removedCount)
        assertEquals("", mergedClear.eventText)

        // Incoming unverified match with same revision keeps existing verified proof
        val incomingUnverified = verifiedBlocked.copy(sourceSensitivityChecked = false, addedCount = 5)
        val mergedMatch = WordShieldFastEventEvaluator.mergePendingTextChange(verifiedBlocked, incomingUnverified)
        assertTrue(mergedMatch.matchedBlockedEventText)
        assertTrue(mergedMatch.sourceSensitivityChecked)
        assertEquals(5, mergedMatch.addedCount)
    }

    @Test
    fun captureSnapshotInternal_clickMatchGated_zeroSourceChecksAndStripsRawTextOnBenignClick() {
        var sourceChecks = 0
        var matcherCalls = 0
        var focusChecks = 0

        val benignClick = requireNotNull(
            WordShieldFastEventEvaluator.captureSnapshotInternal(
                event = "evt",
                epoch = 12L,
                eventTypeReader = { AccessibilityEvent.TYPE_VIEW_CLICKED },
                isPasswordReader = { false },
                packageNameReader = { "com.android.chrome" },
                classNameReader = { "android.widget.TextView" },
                windowIdReader = { 4 },
                removedCountReader = { 0 },
                addedCountReader = { 0 },
                eventTextReader = { "Weather forecast" },
                contentDescReader = { "Open card" },
                clickSourceChecker = {
                    sourceChecks++
                    ClickSourceCheck.SAFE_NON_EDITABLE
                },
                textMatcher = {
                    matcherCalls++
                    matcher.containsBlockedWord(it)
                },
                matcherRevision = 9L
            )
        )

        assertEquals(1, matcherCalls)
        assertEquals(0, sourceChecks)
        assertTrue(benignClick.hasNonBlankClickText)
        assertEquals("", benignClick.eventText)
        assertNull(benignClick.contentDescription)
        assertFalse(benignClick.sourceSensitivityChecked)
        assertFalse(benignClick.isSourceSensitiveOrEditable)
        assertFalse(benignClick.matchedBlockedEventText)
        assertEquals(0L, benignClick.matchedMatcherRevision)

        // Non-matching click also performs 0 FOCUS_INPUT Binder IPC
        val outcome = WordShieldFastEventEvaluator.evaluateClickAsync(
            snapshot = benignClick,
            matcher = matcher,
            shouldAbort = { false },
            isFocusedSensitive = {
                focusChecks++
                true
            }
        )
        assertEquals(ClickEvalOutcome.OBSERVED_NO_MATCH, outcome)
        assertEquals(0, focusChecks)
    }

    @Test
    fun captureSnapshotInternal_clickMatchGated_checksSourceAndMatchesOnBlockedClick() {
        var sourceChecks = 0
        val blockedClick = requireNotNull(
            WordShieldFastEventEvaluator.captureSnapshotInternal(
                event = "evt",
                epoch = 12L,
                eventTypeReader = { AccessibilityEvent.TYPE_VIEW_CLICKED },
                isPasswordReader = { false },
                packageNameReader = { "com.android.chrome" },
                classNameReader = { "android.widget.TextView" },
                windowIdReader = { 5 },
                removedCountReader = { 0 },
                addedCountReader = { 0 },
                eventTextReader = { "open" },
                contentDescReader = { "facebook suggestion" },
                clickSourceChecker = {
                    sourceChecks++
                    ClickSourceCheck.SAFE_NON_EDITABLE
                },
                textMatcher = { matcher.containsBlockedWord(it) },
                matcherRevision = 9L
            )
        )

        assertEquals(1, sourceChecks)
        assertTrue(blockedClick.hasNonBlankClickText)
        assertTrue(blockedClick.sourceSensitivityChecked)
        assertFalse(blockedClick.isSourceSensitiveOrEditable)
        assertTrue(blockedClick.matchedBlockedEventText)
        assertEquals(9L, blockedClick.matchedMatcherRevision)
        assertEquals("open", blockedClick.eventText)
        assertEquals("facebook suggestion", blockedClick.contentDescription)
        assertEquals(
            ClickEvalOutcome.MATCHED,
            WordShieldFastEventEvaluator.evaluateClickAsync(
                snapshot = blockedClick,
                matcher = matcher,
                shouldAbort = { false },
                isFocusedSensitive = { true }
            )
        )

        // Unavailable source still sets matchedBlockedEventText when matcher hits
        val unverifiedBlocked = requireNotNull(
            WordShieldFastEventEvaluator.captureSnapshotInternal(
                event = "evt",
                epoch = 12L,
                eventTypeReader = { AccessibilityEvent.TYPE_VIEW_CLICKED },
                isPasswordReader = { false },
                packageNameReader = { "com.android.chrome" },
                classNameReader = { "android.widget.TextView" },
                windowIdReader = { 6 },
                removedCountReader = { 0 },
                addedCountReader = { 0 },
                eventTextReader = { "xnxx" },
                contentDescReader = { null },
                clickSourceChecker = {
                    sourceChecks++
                    ClickSourceCheck.NOT_AVAILABLE
                },
                textMatcher = { matcher.containsBlockedWord(it) },
                matcherRevision = 9L
            )
        )
        assertEquals(2, sourceChecks)
        assertTrue(unverifiedBlocked.hasNonBlankClickText)
        assertFalse(unverifiedBlocked.sourceSensitivityChecked)
        assertTrue(unverifiedBlocked.matchedBlockedEventText)
        assertEquals(9L, unverifiedBlocked.matchedMatcherRevision)
    }

    @Test
    fun captureSnapshotInternal_clickMatchGated_sensitiveBlockedClickFailsClosed() {
        var sourceChecks = 0
        val sensitiveBlocked = requireNotNull(
            WordShieldFastEventEvaluator.captureSnapshotInternal(
                event = "evt",
                epoch = 12L,
                eventTypeReader = { AccessibilityEvent.TYPE_VIEW_CLICKED },
                isPasswordReader = { false },
                packageNameReader = { "com.example.app" },
                classNameReader = { "android.view.View" },
                windowIdReader = { 7 },
                removedCountReader = { 0 },
                addedCountReader = { 0 },
                eventTextReader = { "xnxx" },
                contentDescReader = { "password hint" },
                clickSourceChecker = {
                    sourceChecks++
                    ClickSourceCheck.EDITABLE_OR_SENSITIVE
                },
                textMatcher = { matcher.containsBlockedWord(it) },
                matcherRevision = 9L
            )
        )

        assertEquals(1, sourceChecks)
        assertTrue(sensitiveBlocked.hasNonBlankClickText)
        assertTrue(sensitiveBlocked.sourceSensitivityChecked)
        assertTrue(sensitiveBlocked.isSourceSensitiveOrEditable)
        assertFalse(sensitiveBlocked.matchedBlockedEventText)
        assertEquals(0L, sensitiveBlocked.matchedMatcherRevision)
        assertEquals("", sensitiveBlocked.eventText)
        assertNull(sensitiveBlocked.contentDescription)
        assertEquals(
            ClickEvalOutcome.EDITABLE_SKIPPED,
            WordShieldFastEventEvaluator.evaluateClickAsync(
                snapshot = sensitiveBlocked,
                matcher = matcher,
                shouldAbort = { false },
                isFocusedSensitive = { false }
            )
        )
    }
}
