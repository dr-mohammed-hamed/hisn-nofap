package com.drmohammed.antiporn.wordshield.engine

import android.accessibilityservice.AccessibilityService
import android.net.Uri
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import timber.log.Timber
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Extracts and normalizes address bar (`url_bar`) text from supported Android browsers
 * without scanning the entire web page node tree.
 */
object BrowserUrlBarExtractor {

    private const val TAG = "AntiPorn_UrlBarExt"

    @VisibleForTesting
    internal val URL_BAR_VIEW_ID_SUFFIXES = listOf(
        "url_bar",
        "search_box_text",
        "mozac_browser_toolbar_url_view",
        "location_bar_edit_text",
        "omnibox_text_input",
        "omniboxTextInput",
        "url_field",
        "search_url_input",
        "url_input",
        "address_bar_edit"
    )

    fun extractUrlBarText(
        service: AccessibilityService,
        packageName: String,
        shouldAbort: () -> Boolean = { false }
    ): String? {
        if (packageName.isBlank() || shouldAbort()) return null
        val root = try {
            service.rootInActiveWindow
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading rootInActiveWindow")
            null
        } ?: return null

        return try {
            for (suffix in URL_BAR_VIEW_ID_SUFFIXES) {
                if (shouldAbort()) return null
                val viewId = "$packageName:id/$suffix"
                val nodes = try {
                    root.findAccessibilityNodeInfosByViewId(viewId)
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed finding nodes by viewId=%s", viewId)
                    null
                }
                if (nodes.isNullOrEmpty()) continue

                val extracted = extractFromNodes(nodes)
                if (!extracted.isNullOrBlank()) {
                    return normalizeUrlForMatching(extracted)
                }
            }
            null
        } finally {
            AccessibilityTreeWalker.safeRecycle(root)
        }
    }

    private fun extractFromNodes(nodes: List<AccessibilityNodeInfo>): String? {
        return try {
            for (node in nodes) {
                if (AccessibilityTreeWalker.isSensitiveInputNode(node)) continue
                val isHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && try {
                    node.isShowingHintText
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading isShowingHintText")
                    false
                }
                if (isHint) continue

                val text = try {
                    node.text?.toString()
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading url bar node.text")
                    null
                }
                if (!text.isNullOrBlank()) {
                    return text
                }
            }
            null
        } finally {
            for (node in nodes) {
                AccessibilityTreeWalker.safeRecycle(node)
            }
        }
    }

    internal fun normalizeUrlForMatching(raw: String): String {
        val decoded = runCatching { Uri.decode(raw) }.getOrNull()
            ?: runCatching { URLDecoder.decode(raw, StandardCharsets.UTF_8.name()) }.getOrDefault(raw)
        return decoded.replace('+', ' ')
    }
}
