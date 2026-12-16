package com.drmohammed.antiporn.wordshield.engine

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import timber.log.Timber
import java.util.Locale

/**
 * Clean-room, app-agnostic semantic extractor for active/submitted search queries and URLs.
 * Works regardless of bar placement (top or bottom), orientation, split-screen, or Display Zoom.
 */
object SemanticQueryExtractor {

    private const val TAG = "AntiPorn_SemanticQuery"
    internal const val MAX_SCAN_NODES = 100
    internal const val MAX_SCAN_DEPTH = 10
    internal const val MAX_SEMANTIC_NODE_TEXT_LEN = 140
    internal const val MAX_COMBINED_CHARS = 512

    private val RESOURCE_ID_TOKENS = listOf(
        "search",
        "query",
        "url_bar",
        "omnibox",
        "address",
        "location_bar",
        "url_field",
        "url_input"
    )

    private val SEMANTIC_CUE_TOKENS = listOf(
        "search",
        "web address",
        "address bar",
        "url",
        "بحث",
        "البحث",
        "العنوان"
    )

    internal data class NodeMetadata(
        val isEditable: Boolean,
        val isShowingHint: Boolean,
        val viewIdResourceName: String?,
        val hintText: String?,
        val contentDescription: String?,
        val text: String?
    )

    fun extractQueryText(
        service: AccessibilityService,
        packageName: String,
        shouldAbort: () -> Boolean = { false }
    ): String? {
        if (packageName.isBlank() || shouldAbort()) return null

        val appWindows = try {
            service.windows
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading interactive windows")
            null
        }
        if (shouldAbort()) return null

        val windowPairs = appWindows?.mapNotNull { window ->
            if (window == null || shouldAbort()) return@mapNotNull null
            val windowType = try {
                window.type
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading window.type")
                return@mapNotNull null
            }
            if (windowType != AccessibilityWindowInfo.TYPE_APPLICATION) {
                return@mapNotNull null
            }
            val root = try {
                window.root
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading window.root")
                null
            } ?: return@mapNotNull null
            windowType to root
        }

        return extractQueryFromWindows(
            packageName = packageName,
            windows = windowPairs,
            fallbackRootProvider = {
                try {
                    service.rootInActiveWindow
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading rootInActiveWindow")
                    null
                }
            },
            rootPackageProvider = { root ->
                try {
                    root.packageName?.toString()
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading root.packageName")
                    null
                }
            },
            rootScanner = { root, out -> scanRoot(root, out, shouldAbort) },
            recycleRoot = { root -> AccessibilityTreeWalker.safeRecycle(root) },
            shouldAbort = shouldAbort
        )
    }

    internal fun <R> extractQueryFromWindows(
        packageName: String,
        windows: List<Pair<Int, R>>?,
        fallbackRootProvider: () -> R?,
        rootPackageProvider: (R) -> String?,
        rootScanner: (R, StringBuilder) -> Unit,
        recycleRoot: (R) -> Unit,
        shouldAbort: () -> Boolean = { false }
    ): String? {
        if (packageName.isBlank() || shouldAbort()) {
            windows?.forEach { (_, root) -> recycleRoot(root) }
            return null
        }

        val sb = StringBuilder()
        var scannedAnyWindow = false

        if (windows != null) {
            for ((windowType, root) in windows) {
                try {
                    if (!shouldAbort() &&
                        sb.length < MAX_COMBINED_CHARS &&
                        windowType == AccessibilityWindowInfo.TYPE_APPLICATION &&
                        rootPackageProvider(root) == packageName
                    ) {
                        scannedAnyWindow = true
                        rootScanner(root, sb)
                    }
                } finally {
                    recycleRoot(root)
                }
            }
        }

        if (!scannedAnyWindow && !shouldAbort()) {
            val root = fallbackRootProvider()
            if (root != null) {
                try {
                    if (!shouldAbort() && rootPackageProvider(root) == packageName) {
                        rootScanner(root, sb)
                    }
                } finally {
                    recycleRoot(root)
                }
            }
        }

        if (shouldAbort()) return null
        val combined = sb.toString().trim()
        return if (combined.isBlank()) null else BrowserUrlBarExtractor.normalizeUrlForMatching(combined)
    }

    private fun scanRoot(
        root: AccessibilityNodeInfo,
        out: StringBuilder,
        shouldAbort: () -> Boolean
    ) {
        AccessibilityTreeWalker.traverse(
            root = root,
            maxDepth = MAX_SCAN_DEPTH,
            maxNodes = MAX_SCAN_NODES,
            skipSensitiveNodes = true
        ) { node ->
            if (shouldAbort() || out.length >= MAX_COMBINED_CHARS) return@traverse true
            val meta = readMetadata(node)
            if (shouldAbort()) return@traverse true
            val candidate = extractCandidateFromMetadata(meta)
            if (!candidate.isNullOrBlank()) {
                AccessibilityTreeWalker.appendBounded(out, candidate, MAX_COMBINED_CHARS)
            }
            shouldAbort() || out.length >= MAX_COMBINED_CHARS
        }
    }

    private fun readMetadata(node: AccessibilityNodeInfo): NodeMetadata {
        val isShowingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && try {
            node.isShowingHintText
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading isShowingHintText")
            false
        }
        val hintText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                node.hintText?.toString()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading hintText")
                null
            }
        } else {
            null
        }
        return NodeMetadata(
            isEditable = try {
                node.isEditable
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading isEditable")
                false
            },
            isShowingHint = isShowingHint,
            viewIdResourceName = try {
                node.viewIdResourceName
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading viewIdResourceName")
                null
            },
            hintText = hintText,
            contentDescription = try {
                node.contentDescription?.toString()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading contentDescription")
                null
            },
            text = try {
                node.text?.toString()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading text")
                null
            }
        )
    }

    internal fun extractCandidateFromMetadata(meta: NodeMetadata): String? {
        if (meta.isShowingHint) return null
        val text = meta.text?.trim().orEmpty()
        if (text.isEmpty() || text.length > MAX_SEMANTIC_NODE_TEXT_LEN) return null

        if (meta.isEditable) return text
        if (hasSearchResourceId(meta.viewIdResourceName)) return text
        if (hasSemanticSearchCue(meta.hintText) || hasSemanticSearchCue(meta.contentDescription)) {
            return text
        }
        return null
    }

    internal fun hasSearchResourceId(viewId: String?): Boolean {
        if (viewId.isNullOrBlank()) return false
        val idPart = viewId.substringAfter(":id/", viewId).lowercase(Locale.ROOT)
        return RESOURCE_ID_TOKENS.any { token -> idPart.contains(token) }
    }

    internal fun hasSemanticSearchCue(label: String?): Boolean {
        if (label.isNullOrBlank()) return false
        val lower = label.lowercase(Locale.ROOT)
        return SEMANTIC_CUE_TOKENS.any { cue -> lower.contains(cue) }
    }
}
