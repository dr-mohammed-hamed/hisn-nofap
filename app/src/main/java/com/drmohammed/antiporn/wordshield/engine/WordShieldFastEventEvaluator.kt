package com.drmohammed.antiporn.wordshield.engine

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import timber.log.Timber

/**
 * Immutable primitive snapshot copied on the Accessibility main thread so neither
 * [AccessibilityEvent] nor [AccessibilityNodeInfo] ever crosses onto a worker thread.
 */
data class WordShieldAsyncEventSnapshot(
    val packageName: String,
    val className: String?,
    val eventType: Int,
    val windowId: Int,
    val isPassword: Boolean,
    val removedCount: Int,
    val addedCount: Int,
    val eventText: String,
    val contentDescription: String?,
    val epoch: Long,
    val sourceSensitivityChecked: Boolean = false,
    val isSourceSensitiveOrEditable: Boolean = false,
    val matchedBlockedEventText: Boolean = false,
    val matchedMatcherRevision: Long = 0L,
    val hasNonBlankClickText: Boolean = false
)

internal enum class ClickSourceCheck { NOT_AVAILABLE, SAFE_NON_EDITABLE, EDITABLE_OR_SENSITIVE }

internal data class FocusedInputInspection(
    val hasNode: Boolean,
    val isSensitive: Boolean,
    val isEditable: Boolean,
    val matchesPackage: Boolean,
    val text: String?
)

internal enum class ClickEvalOutcome { IGNORED, EDITABLE_SKIPPED, OBSERVED_NO_MATCH, MATCHED }

internal enum class TextEvalOutcome { IGNORED, OBSERVED, MATCHED, UNFOCUSED_FALLBACK }

/**
 * Zero-IPC main-thread snapshot capture and background privacy-safe evaluation helpers
 * for Word Shield `TYPE_VIEW_TEXT_CHANGED` (`0x10`) and `TYPE_VIEW_CLICKED` (`0x1`) events.
 */
object WordShieldFastEventEvaluator {

    private const val TAG = "AntiPorn_WordFastEval"
    internal const val TEXT_CHANGE_COALESCE_MS = 120L

    private val EDITABLE_CLASS_SUFFIXES = listOf(
        ".EditText", ".AutoCompleteTextView", ".MultiAutoCompleteTextView",
        "SearchAutoComplete", "TextInputEditText"
    )

    private val EDITABLE_CLASS_EXACT = setOf(
        "EditText", "AutoCompleteTextView", "MultiAutoCompleteTextView",
        "SearchAutoComplete", "TextInputEditText"
    )

    /**
     * Reads parcel primitives from [event] without retaining [AccessibilityEvent] or
     * [AccessibilityNodeInfo] across threads. Performs a single main-thread `event.source`
     * sensitivity check only for non-editable clicks with text or `TYPE_VIEW_TEXT_CHANGED`
     * events whose bounded text matches [textMatcher]. Fails closed on password events or errors.
     */
    fun captureSnapshot(
        event: AccessibilityEvent?,
        epoch: Long,
        textMatcher: ((String) -> Boolean)? = null,
        matcherRevision: Long = 0L
    ): WordShieldAsyncEventSnapshot? = captureSnapshotInternal(
        event = event,
        epoch = epoch,
        eventTypeReader = { it.eventType },
        isPasswordReader = { it.isPassword },
        packageNameReader = { it.packageName?.toString() },
        classNameReader = { it.className?.toString() },
        windowIdReader = { it.windowId },
        removedCountReader = { it.removedCount },
        addedCountReader = { it.addedCount },
        eventTextReader = { AccessibilityTreeWalker.extractSafeEventText(it) },
        contentDescReader = { it.contentDescription?.toString() },
        clickSourceChecker = { inspectClickSource(it) },
        textMatcher = textMatcher,
        matcherRevision = matcherRevision,
        textSourceChecker = { inspectTextChangeSource(it) }
    )

    internal fun <E> captureSnapshotInternal(
        event: E?,
        epoch: Long,
        eventTypeReader: (E) -> Int,
        isPasswordReader: (E) -> Boolean,
        packageNameReader: (E) -> String?,
        classNameReader: (E) -> String?,
        windowIdReader: (E) -> Int,
        removedCountReader: (E) -> Int,
        addedCountReader: (E) -> Int,
        eventTextReader: (E) -> String,
        contentDescReader: (E) -> String?,
        clickSourceChecker: (E) -> ClickSourceCheck,
        textMatcher: ((String) -> Boolean)? = null,
        matcherRevision: Long = 0L,
        textSourceChecker: (E) -> ClickSourceCheck = { ClickSourceCheck.NOT_AVAILABLE }
    ): WordShieldAsyncEventSnapshot? {
        if (event == null) return null
        val eventType = safeRead("event.eventType", -1) { eventTypeReader(event) }
        if (eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED && eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) {
            return null
        }
        if (safeRead("event.isPassword", true) { isPasswordReader(event) }) return null
        val pkg = safeRead("event.packageName", null) { packageNameReader(event) }?.takeIf { it.isNotBlank() } ?: return null
        val className = try {
            classNameReader(event)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading event.className; dropping event")
            return null
        }
        val windowId = safeRead("event.windowId", -1) { windowIdReader(event) }
        val removedCount = safeRead("event.removedCount", 0) { removedCountReader(event) }
        val addedCount = safeRead("event.addedCount", 0) { addedCountReader(event) }
        val isTextChanged = eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        var eventText = ""
        var contentDesc: String? = null
        var sourceChecked = false
        var sourceSensitiveOrEditable = false
        var matchedBlocked = false
        var matchedRev = 0L
        var hasNonBlankClickText = false
        if (isTextChanged) {
            if (textMatcher != null) {
                val rawText = safeRead("text-change event.text", "") { eventTextReader(event) }
                val boundedText = if (rawText.length > WordTextNormalizer.MAX_RAW_SCAN_CHARS) {
                    var end = WordTextNormalizer.MAX_RAW_SCAN_CHARS
                    if (Character.isHighSurrogate(rawText[end - 1])) end--
                    rawText.substring(0, end)
                } else rawText
                if (boundedText.isNotBlank() && textMatcher(boundedText)) {
                    when (textSourceChecker(event)) {
                        ClickSourceCheck.EDITABLE_OR_SENSITIVE -> return null
                        ClickSourceCheck.SAFE_NON_EDITABLE -> { sourceChecked = true; matchedBlocked = true; matchedRev = matcherRevision }
                        ClickSourceCheck.NOT_AVAILABLE -> { sourceChecked = false; matchedBlocked = true; matchedRev = matcherRevision }
                    }
                }
            }
        } else if (!isEditableInputClass(className)) {
            val rawClickText = safeRead("event.text", "") { eventTextReader(event) }
            val rawContentDesc = safeRead("event.contentDescription", null) { contentDescReader(event) }
            val candidateText = StringBuilder().apply {
                WordShieldClickExtractor.appendBounded(this, rawClickText)
                WordShieldClickExtractor.appendBounded(this, rawContentDesc)
            }.toString().trim()
            hasNonBlankClickText = candidateText.isNotBlank()
            if (hasNonBlankClickText && (textMatcher == null || textMatcher(candidateText))) {
                eventText = rawClickText
                contentDesc = rawContentDesc
                when (clickSourceChecker(event)) {
                    ClickSourceCheck.EDITABLE_OR_SENSITIVE -> {
                        eventText = ""; contentDesc = null; sourceChecked = true; sourceSensitiveOrEditable = true
                    }
                    ClickSourceCheck.SAFE_NON_EDITABLE -> {
                        sourceChecked = true
                        if (textMatcher != null) { matchedBlocked = true; matchedRev = matcherRevision }
                    }
                    ClickSourceCheck.NOT_AVAILABLE -> {
                        sourceChecked = false
                        if (textMatcher != null) { matchedBlocked = true; matchedRev = matcherRevision }
                    }
                }
            }
        }
        return captureFromPrimitives(
            eventType, pkg, className, windowId, false, removedCount, addedCount,
            eventText, contentDesc, epoch, sourceChecked, sourceSensitiveOrEditable,
            matchedBlocked, matchedRev, hasNonBlankClickText
        )
    }

    private inline fun <T> safeRead(label: String, fallback: T, block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading %s", label)
        fallback
    }

    private fun inspectClickSource(event: AccessibilityEvent): ClickSourceCheck =
        inspectEventSource(event, rejectEditable = true)

    private fun inspectTextChangeSource(event: AccessibilityEvent): ClickSourceCheck =
        inspectEventSource(event, rejectEditable = false)

    private fun inspectEventSource(
        event: AccessibilityEvent,
        rejectEditable: Boolean
    ): ClickSourceCheck {
        val source = try {
            event.source
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading event.source; failing closed")
            return ClickSourceCheck.EDITABLE_OR_SENSITIVE
        } ?: return ClickSourceCheck.NOT_AVAILABLE
        return try {
            val isRejected = (rejectEditable && source.isEditable) ||
                AccessibilityTreeWalker.isSensitiveInputNode(source)
            if (isRejected) ClickSourceCheck.EDITABLE_OR_SENSITIVE
            else ClickSourceCheck.SAFE_NON_EDITABLE
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed checking source sensitivity; failing closed")
            ClickSourceCheck.EDITABLE_OR_SENSITIVE
        } finally {
            AccessibilityTreeWalker.safeRecycle(source)
        }
    }

    internal fun captureFromPrimitives(
        eventType: Int,
        packageName: String?,
        className: String?,
        windowId: Int,
        isPassword: Boolean,
        removedCount: Int,
        addedCount: Int,
        eventText: String,
        contentDescription: String?,
        epoch: Long,
        sourceSensitivityChecked: Boolean = false,
        isSourceSensitiveOrEditable: Boolean = false,
        matchedBlockedEventText: Boolean = false,
        matchedMatcherRevision: Long = 0L,
        hasNonBlankClickText: Boolean = false
    ): WordShieldAsyncEventSnapshot? {
        if (isPassword || packageName.isNullOrBlank()) return null
        if (eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED && eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) return null
        val stripText = eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED || isSourceSensitiveOrEditable
        val safeMatched = matchedBlockedEventText && !isSourceSensitiveOrEditable
        return WordShieldAsyncEventSnapshot(
            packageName = packageName, className = className, eventType = eventType,
            windowId = windowId, isPassword = false, removedCount = removedCount, addedCount = addedCount,
            eventText = if (stripText) "" else eventText,
            contentDescription = if (stripText) null else contentDescription,
            epoch = epoch, sourceSensitivityChecked = sourceSensitivityChecked,
            isSourceSensitiveOrEditable = isSourceSensitiveOrEditable,
            matchedBlockedEventText = safeMatched,
            matchedMatcherRevision = if (safeMatched) matchedMatcherRevision else 0L,
            hasNonBlankClickText = hasNonBlankClickText
        )
    }

    internal fun isEditableInputClass(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        if (className in EDITABLE_CLASS_EXACT) return true
        if (className.contains("EditText", ignoreCase = true)) return true
        return EDITABLE_CLASS_SUFFIXES.any { className.endsWith(it, ignoreCase = true) }
    }

    internal fun mergePendingTextChange(
        existing: WordShieldAsyncEventSnapshot,
        incoming: WordShieldAsyncEventSnapshot
    ): WordShieldAsyncEventSnapshot {
        if (incoming.matchedBlockedEventText) {
            return if (existing.matchedBlockedEventText &&
                existing.sourceSensitivityChecked &&
                !incoming.sourceSensitivityChecked &&
                existing.matchedMatcherRevision == incoming.matchedMatcherRevision
            ) {
                incoming.copy(sourceSensitivityChecked = true)
            } else {
                incoming
            }
        }
        if (existing.matchedBlockedEventText) {
            return incoming.copy(
                matchedBlockedEventText = true,
                matchedMatcherRevision = existing.matchedMatcherRevision,
                sourceSensitivityChecked = existing.sourceSensitivityChecked,
                isSourceSensitiveOrEditable = existing.isSourceSensitiveOrEditable
            )
        }
        return incoming
    }

    /** Zero-IPC click text extraction from parcel primitives only. */
    internal fun extractClickText(snapshot: WordShieldAsyncEventSnapshot): String {
        if (snapshot.isPassword || isEditableInputClass(snapshot.className)) return ""
        val sb = StringBuilder()
        WordShieldClickExtractor.appendBounded(sb, snapshot.eventText)
        WordShieldClickExtractor.appendBounded(sb, snapshot.contentDescription)
        return sb.toString().trim()
    }

    /** Background `FOCUS_INPUT` lookup checking sensitivity before reading text. Always recycles in `finally`. */
    internal fun inspectFocusedInput(
        service: AccessibilityService,
        expectedPackage: String
    ): FocusedInputInspection {
        val focused = safeRead("FOCUS_INPUT", null) { service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
            ?: return FocusedInputInspection(hasNode = false, isSensitive = false, isEditable = false, matchesPackage = false, text = null)
        return try {
            if (AccessibilityTreeWalker.isSensitiveInputNode(focused)) {
                return FocusedInputInspection(hasNode = true, isSensitive = true, isEditable = false, matchesPackage = false, text = null)
            }
            val focusedPkg = safeRead("focused.packageName", null) { focused.packageName?.toString() }
            if (focusedPkg != null && focusedPkg != expectedPackage) {
                return FocusedInputInspection(hasNode = true, isSensitive = false, isEditable = false, matchesPackage = false, text = null)
            }
            val isEditable = safeRead("focused.isEditable", false) { focused.isEditable && focusedPkg == expectedPackage }
            val text = safeRead("focused.text", null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focused.isShowingHintText) null
                else focused.text?.toString()?.takeIf { it.isNotBlank() }
            }
            FocusedInputInspection(hasNode = true, isSensitive = false, isEditable = isEditable, matchesPackage = true, text = text)
        } finally {
            AccessibilityTreeWalker.safeRecycle(focused)
        }
    }

    internal fun isFocusedInputSensitive(service: AccessibilityService): Boolean {
        val focused = try {
            service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed finding FOCUS_INPUT for click sensitivity check; failing closed")
            return true
        } ?: return false
        return try {
            AccessibilityTreeWalker.isSensitiveInputNode(focused)
        } finally {
            AccessibilityTreeWalker.safeRecycle(focused)
        }
    }

    internal fun evaluateClickAsync(
        snapshot: WordShieldAsyncEventSnapshot,
        matcher: WordAhoCorasickMatcher,
        shouldAbort: () -> Boolean,
        isFocusedSensitive: () -> Boolean
    ): ClickEvalOutcome {
        if (shouldAbort() || snapshot.isPassword) return ClickEvalOutcome.IGNORED
        if (isEditableInputClass(snapshot.className) || snapshot.isSourceSensitiveOrEditable) {
            return ClickEvalOutcome.EDITABLE_SKIPPED
        }
        val text = extractClickText(snapshot)
        if (text.isBlank() || !matcher.containsBlockedWord(text)) {
            return ClickEvalOutcome.OBSERVED_NO_MATCH
        }
        // Only fall back to FOCUS_INPUT when clicked source was unavailable and text matched a blocked word;
        // positively verified non-sensitive clicks must not be suppressed by an unrelated focused password field.
        if (!snapshot.sourceSensitivityChecked && isFocusedSensitive()) return ClickEvalOutcome.IGNORED
        return if (shouldAbort()) ClickEvalOutcome.IGNORED else ClickEvalOutcome.MATCHED
    }

    internal fun evaluateTextChangeAsync(
        snapshot: WordShieldAsyncEventSnapshot,
        matcher: WordAhoCorasickMatcher,
        shouldAbort: () -> Boolean,
        inspectFocus: () -> FocusedInputInspection,
        onInputObserved: (text: String, hasEditableFocus: Boolean) -> Unit,
        expectedMatcherRevision: Long = 0L
    ): TextEvalOutcome {
        if (shouldAbort() || snapshot.isPassword || snapshot.isSourceSensitiveOrEditable) {
            return TextEvalOutcome.IGNORED
        }
        val hasValidPreMatch = snapshot.matchedBlockedEventText &&
            snapshot.matchedMatcherRevision == expectedMatcherRevision
        if (hasValidPreMatch && snapshot.sourceSensitivityChecked) {
            return if (shouldAbort()) TextEvalOutcome.IGNORED else TextEvalOutcome.MATCHED
        }
        val inspection = inspectFocus()
        if (shouldAbort() || inspection.isSensitive) return TextEvalOutcome.IGNORED
        if (!inspection.hasNode || !inspection.matchesPackage) {
            return TextEvalOutcome.UNFOCUSED_FALLBACK
        }
        if (hasValidPreMatch) {
            onInputObserved(inspection.text.orEmpty(), inspection.isEditable)
            return if (shouldAbort()) TextEvalOutcome.IGNORED else TextEvalOutcome.MATCHED
        }
        val text = inspection.text?.takeIf { it.isNotBlank() }
        if (text.isNullOrBlank()) {
            onInputObserved("", inspection.isEditable)
            return TextEvalOutcome.OBSERVED
        }
        onInputObserved(text, inspection.isEditable)
        if (!matcher.containsBlockedWord(text)) return TextEvalOutcome.OBSERVED
        return if (shouldAbort()) TextEvalOutcome.IGNORED else TextEvalOutcome.MATCHED
    }
}
