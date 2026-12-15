package com.drmohammed.antiporn.wordshield.engine

import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import timber.log.Timber

/**
 * Bounded, privacy-safe extractor for non-editable `TYPE_VIEW_CLICKED` targets
 * (autocomplete suggestions, search history entries, and search result cards).
 */
object WordShieldClickExtractor {

    private const val TAG = "AntiPorn_WordClickExt"
    internal const val MAX_CLICK_NODES = 24
    internal const val MAX_CLICK_DEPTH = 4
    internal const val MAX_EXTRACTED_CHARS = 512

    data class ClickExtractionResult(
        val isEditableTarget: Boolean,
        val extractedText: String
    )

    fun extract(event: AccessibilityEvent?): ClickExtractionResult {
        if (event == null) return ClickExtractionResult(isEditableTarget = false, extractedText = "")
        val isPassword = try {
            event.isPassword
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading click event.isPassword")
            true
        }
        if (isPassword) return ClickExtractionResult(isEditableTarget = false, extractedText = "")

        val source = try {
            event.source
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading click event source")
            null
        }

        val eventText = AccessibilityTreeWalker.extractSafeEventText(event)
        val eventDesc = try {
            event.contentDescription?.toString()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading click event.contentDescription")
            null
        }

        return extractFromData(
            isPassword = false,
            source = source,
            isSourceEditableOrSensitive = { node ->
                try {
                    node.isEditable || AccessibilityTreeWalker.isSensitiveInputNode(node)
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed checking click source editability/sensitivity")
                    true
                }
            },
            eventText = eventText,
            eventContentDesc = eventDesc,
            isNodeEditable = { node ->
                try {
                    node.isEditable
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading click child node.isEditable")
                    false
                }
            },
            nodeTextOf = { node ->
                try {
                    node.text?.toString()
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading click child node.text")
                    null
                }
            },
            nodeDescOf = { node ->
                try {
                    node.contentDescription?.toString()
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading click child node.contentDescription")
                    null
                }
            },
            childCountOf = { node ->
                try {
                    node.childCount
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading click node.childCount")
                    0
                }
            },
            childAt = { node, idx ->
                try {
                    node.getChild(idx)
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading click node.getChild(%d)", idx)
                    null
                }
            },
            isNodeSensitive = { AccessibilityTreeWalker.isSensitiveInputNode(it) },
            recycleNode = { AccessibilityTreeWalker.safeRecycle(it) }
        )
    }

    internal fun <N> extractFromData(
        isPassword: Boolean,
        source: N?,
        isSourceEditableOrSensitive: (N) -> Boolean,
        eventText: String?,
        eventContentDesc: String?,
        isNodeEditable: (N) -> Boolean,
        nodeTextOf: (N) -> String?,
        nodeDescOf: (N) -> String?,
        childCountOf: (N) -> Int,
        childAt: (N, Int) -> N?,
        isNodeSensitive: (N) -> Boolean,
        recycleNode: (N) -> Unit
    ): ClickExtractionResult {
        if (isPassword) {
            if (source != null) recycleNode(source)
            return ClickExtractionResult(isEditableTarget = false, extractedText = "")
        }

        if (source != null) {
            val editableOrSensitive = isSourceEditableOrSensitive(source)
            if (editableOrSensitive) {
                recycleNode(source)
                return ClickExtractionResult(isEditableTarget = true, extractedText = "")
            }
        }

        val sb = StringBuilder()
        appendBounded(sb, eventText)
        appendBounded(sb, eventContentDesc)

        if (source != null) {
            try {
                AccessibilityTreeWalker.traverseGeneric(
                    root = source,
                    maxDepth = MAX_CLICK_DEPTH,
                    maxNodes = MAX_CLICK_NODES,
                    skipSensitiveNodes = true,
                    isSensitive = isNodeSensitive,
                    childCountOf = childCountOf,
                    childAt = childAt,
                    recycle = recycleNode
                ) { node ->
                    if (sb.length >= MAX_EXTRACTED_CHARS) return@traverseGeneric true
                    if (isNodeEditable(node)) return@traverseGeneric false
                    appendBounded(sb, nodeTextOf(node))
                    appendBounded(sb, nodeDescOf(node))
                    sb.length >= MAX_EXTRACTED_CHARS
                }
            } finally {
                recycleNode(source)
            }
        }

        return ClickExtractionResult(
            isEditableTarget = false,
            extractedText = sb.toString().trim()
        )
    }

    internal fun appendBounded(sb: StringBuilder, piece: String?) {
        AccessibilityTreeWalker.appendBounded(sb, piece, MAX_EXTRACTED_CHARS)
    }
}
