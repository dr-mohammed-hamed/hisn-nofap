package com.drmohammed.antiporn.wordshield.engine

import android.accessibilityservice.AccessibilityService
import android.net.Uri
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.banking.BankingAppRegistry
import timber.log.Timber
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Extracts and normalizes address bar (`url_bar`) text from supported Android browsers
 * without scanning the entire web page node tree.
 */
object BrowserUrlBarExtractor {

    private const val TAG = "AntiPorn_UrlBarExt"
    private const val HISN_PACKAGE = "com.drmohammed.antiporn"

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
        }

        val appContext = try {
            service.applicationContext
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading applicationContext for URL bar")
            null
        }
        val ownPackage = appContext?.packageName?.takeIf { it.isNotBlank() } ?: HISN_PACKAGE

        if (root != null) {
            val fromActiveRoot = try {
                val rootPkg = try {
                    root.packageName?.toString()
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading active root.packageName")
                    null
                }
                if (rootPkg != null && isScannableBrowserWindowPackage(rootPkg, ownPackage, appContext)) {
                    extractFromRoot(root, rootPkg, shouldAbort)
                } else {
                    null
                }
            } finally {
                AccessibilityTreeWalker.safeRecycle(root)
            }
            if (!fromActiveRoot.isNullOrBlank()) {
                return fromActiveRoot
            }
        }

        if (shouldAbort()) return null
        return extractFromBrowserWindows(service, appContext, ownPackage, shouldAbort)
    }

    private fun extractFromBrowserWindows(
        service: AccessibilityService,
        appContext: android.content.Context?,
        ownPackage: String,
        shouldAbort: () -> Boolean
    ): String? {
        val windows = try {
            service.windows
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading interactive windows for URL bar")
            null
        } ?: return null

        for (window in windows) {
            if (window == null || shouldAbort()) return null
            val windowType = try {
                window.type
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading window.type for URL bar")
                continue
            }
            if (windowType != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val isActiveOrFocused = try {
                window.isActive || window.isFocused
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading window active/focused state for URL bar")
                false
            }
            if (!isActiveOrFocused) continue

            val windowRoot = try {
                window.root
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading window.root for URL bar")
                null
            } ?: continue

            val extracted = try {
                val rootPkg = try {
                    windowRoot.packageName?.toString()
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading windowRoot.packageName")
                    null
                }
                if (rootPkg != null && isScannableBrowserWindowPackage(rootPkg, ownPackage, appContext)) {
                    extractFromRoot(windowRoot, rootPkg, shouldAbort)
                } else {
                    null
                }
            } finally {
                AccessibilityTreeWalker.safeRecycle(windowRoot)
            }
            if (!extracted.isNullOrBlank()) {
                return extracted
            }
        }
        return null
    }

    private fun isScannableBrowserWindowPackage(
        rootPkg: String?,
        ownPackage: String?,
        context: android.content.Context?
    ): Boolean {
        if (rootPkg.isNullOrBlank()) return false
        if (rootPkg == ownPackage || BankingAppRegistry.isAllowed(rootPkg)) return false
        return rootPkg in WordShieldScopeResolver.KNOWN_BROWSER_PACKAGES ||
            (context != null && InstalledBrowsersCache.isInstalledBrowser(context, rootPkg))
    }

    private fun extractFromRoot(
        root: AccessibilityNodeInfo,
        fallbackPackageName: String,
        shouldAbort: () -> Boolean
    ): String? {
        val effectivePkg = try {
            root.packageName?.toString()?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading root.packageName")
            null
        } ?: fallbackPackageName

        for (suffix in URL_BAR_VIEW_ID_SUFFIXES) {
            if (shouldAbort()) return null
            val viewId = "$effectivePkg:id/$suffix"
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
        return null
    }

    private fun extractFromNodes(nodes: List<AccessibilityNodeInfo?>): String? {
        return try {
            for (node in nodes) {
                if (node == null) continue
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
