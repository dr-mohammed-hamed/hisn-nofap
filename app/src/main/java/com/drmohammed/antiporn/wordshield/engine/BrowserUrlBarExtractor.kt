package com.drmohammed.antiporn.wordshield.engine

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.banking.BankingAppRegistry
import timber.log.Timber
import java.net.IDN
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Extracts and normalizes address bar (`url_bar`) text from supported Android browsers
 * without scanning the entire web page node tree.
 */
object BrowserUrlBarExtractor {

    private const val TAG = "AntiPorn_UrlBarExt"
    private const val HISN_PACKAGE = "com.drmohammed.antiporn"
    private const val MAX_HEURISTIC_NODES = 60
    private const val MAX_HEURISTIC_DEPTH = 8
    private const val MAX_WEBVIEW_NODES = 3
    private const val TOOLBAR_BAND_FRACTION = 0.18f
    private val HOST_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$")
    private val TLD_REGEX = Regex("^(?:[a-z]{2,}|xn--[a-z0-9-]+)$")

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
        shouldAbort: () -> Boolean = { false },
        allowHeuristicFallback: Boolean = false
    ): String? = extractUrlBarTextInternal(service, packageName, shouldAbort, allowHeuristicFallback, normalizeOutput = true)

    /** Extracts the normalized host from raw address-bar text before URL-decoding query params. */
    fun extractUrlHost(
        service: AccessibilityService,
        packageName: String,
        shouldAbort: () -> Boolean = { false },
        allowHeuristicFallback: Boolean = true
    ): String? = extractUrlBarTextInternal(service, packageName, shouldAbort, allowHeuristicFallback, normalizeOutput = false)
        ?.let(::extractHostCandidate)

    fun extractUrlTarget(
        service: AccessibilityService,
        packageName: String,
        shouldAbort: () -> Boolean = { false },
        allowHeuristicFallback: Boolean = true
    ): String? = extractUrlBarTextInternal(service, packageName, shouldAbort, allowHeuristicFallback, normalizeOutput = false)
        ?.let(::extractUrlTargetCandidate)

    private fun extractUrlBarTextInternal(
        service: AccessibilityService,
        packageName: String,
        shouldAbort: () -> Boolean,
        allowHeuristicFallback: Boolean,
        normalizeOutput: Boolean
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
                    extractFromRoot(root, rootPkg, appContext, shouldAbort, allowHeuristicFallback, normalizeOutput)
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
        return extractFromBrowserWindows(service, appContext, ownPackage, shouldAbort, allowHeuristicFallback, normalizeOutput)
    }

    private fun extractFromBrowserWindows(
        service: AccessibilityService,
        appContext: Context?,
        ownPackage: String,
        shouldAbort: () -> Boolean,
        allowHeuristicFallback: Boolean,
        normalizeOutput: Boolean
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
                    extractFromRoot(windowRoot, rootPkg, appContext, shouldAbort, allowHeuristicFallback, normalizeOutput)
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
        context: Context?,
        shouldAbort: () -> Boolean,
        allowHeuristicFallback: Boolean,
        normalizeOutput: Boolean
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
                return if (normalizeOutput) normalizeUrlForMatching(extracted) else extracted
            }
        }
        if (!allowHeuristicFallback) return null
        val screenHeightPx = context?.resources?.displayMetrics?.heightPixels ?: 0
        if (screenHeightPx <= 0) return null
        val fallbackRaw = extractViaHeuristicFallback(root, screenHeightPx, shouldAbort) ?: return null
        return if (normalizeOutput) normalizeUrlForMatching(fallbackRaw) else fallbackRaw
    }

    private fun extractViaHeuristicFallback(
        root: AccessibilityNodeInfo,
        screenHeightPx: Int,
        shouldAbort: () -> Boolean
    ): String? {
        if (shouldAbort() || screenHeightPx <= 0) return null
        val rect = Rect()
        val topBandMax = (screenHeightPx * TOOLBAR_BAND_FRACTION).toInt()
        val bottomBandMin = (screenHeightPx * (1f - TOOLBAR_BAND_FRACTION)).toInt()
        var visited = 0
        var webViewsChecked = 0
        var webViewCandidate: String? = null

        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        val toRecycle = ArrayList<AccessibilityNodeInfo>(MAX_HEURISTIC_NODES)
        stack.addLast(root to 0)

        try {
            while (stack.isNotEmpty() && visited < MAX_HEURISTIC_NODES) {
                if (shouldAbort()) return null
                val (node, depth) = stack.removeLast()
                visited++

                if (AccessibilityTreeWalker.isSensitiveInputNode(node)) continue
                val isHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && try {
                    node.isShowingHintText
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading isShowingHintText during heuristic scan")
                    false
                }
                if (isHint) continue

                val className = try {
                    node.className?.toString()
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading className during heuristic scan")
                    null
                }

                if (className == "android.widget.EditText" || className == "android.widget.TextView") {
                    val inToolbarBand = runCatching { node.getBoundsInScreen(rect) }
                        .onFailure { Timber.tag(TAG).d(it, "Failed reading node bounds in heuristic scan") }
                        .isSuccess &&
                        !rect.isEmpty &&
                        (rect.centerY() <= topBandMax || rect.centerY() >= bottomBandMin)
                    if (inToolbarBand) {
                        val text = runCatching { node.text?.toString() }
                            .onFailure { Timber.tag(TAG).d(it, "Failed reading node text in heuristic scan") }
                            .getOrNull()
                        if (!text.isNullOrBlank() && extractHostCandidate(text) != null) {
                            return text
                        }
                    }
                } else if (className == "android.webkit.WebView" && webViewsChecked < MAX_WEBVIEW_NODES && webViewCandidate == null) {
                    webViewsChecked++
                    val webText = runCatching { node.text?.toString() }
                        .onFailure { Timber.tag(TAG).d(it, "Failed reading WebView text in heuristic scan") }
                        .getOrNull()
                    val webDesc = runCatching { node.contentDescription?.toString() }
                        .onFailure { Timber.tag(TAG).d(it, "Failed reading WebView contentDescription in heuristic scan") }
                        .getOrNull()
                    webViewCandidate = when {
                        extractHostCandidate(webText) != null -> webText
                        extractHostCandidate(webDesc) != null -> webDesc
                        else -> null
                    }
                }

                if (depth < MAX_HEURISTIC_DEPTH && className != "android.webkit.WebView") {
                    val remainingBudget = MAX_HEURISTIC_NODES - visited
                    if (remainingBudget <= 0) continue
                    val childCount = runCatching { node.childCount }
                        .onFailure { Timber.tag(TAG).d(it, "Failed reading childCount in heuristic scan") }
                        .getOrDefault(0)
                    val maxPush = minOf(childCount, remainingBudget)
                    for (i in (maxPush - 1) downTo 0) {
                        val child = runCatching { node.getChild(i) }
                            .onFailure { Timber.tag(TAG).d(it, "Failed reading child node %d in heuristic scan", i) }
                            .getOrNull() ?: continue
                        toRecycle.add(child)
                        stack.addLast(child to (depth + 1))
                    }
                }
            }
            return webViewCandidate
        } finally {
            for (child in toRecycle) {
                AccessibilityTreeWalker.safeRecycle(child)
            }
        }
    }

    internal fun extractUrlTargetCandidate(rawText: String?): String? {
        val host = extractHostCandidate(rawText) ?: return null
        var body = rawText?.trim()?.lowercase(Locale.ROOT) ?: return host
        body = body.removePrefix("view-source:").removePrefix("https://").removePrefix("http://")
        val delimIdx = body.indexOfAny(charArrayOf('/', '\\', '?', '#'))
        if (delimIdx < 0 || (body[delimIdx] != '/' && body[delimIdx] != '\\')) return host
        val path = body.substring(delimIdx)
            .replace('\\', '/')
            .substringBefore('?')
            .substringBefore('#')
            .replace(Regex("/+"), "/")
            .trimEnd('/')
        return if (path.isEmpty()) host else "$host$path"
    }

    internal fun extractHostCandidate(rawText: String?): String? {
        var candidate = rawText?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (candidate.isEmpty()) return null
        candidate = candidate.removePrefix("view-source:").removePrefix("https://").removePrefix("http://")
        val delimiterIdx = candidate.indexOfAny(charArrayOf('/', '\\', '?', '#'))
        if (delimiterIdx >= 0) candidate = candidate.substring(0, delimiterIdx)
        if (candidate.contains('@')) candidate = candidate.substringAfterLast('@')
        if (candidate.isEmpty() || candidate.any { it.isWhitespace() }) return null
        candidate = candidate.removePrefix("www.")
        val portIdx = candidate.indexOf(':')
        if (portIdx >= 0) candidate = candidate.substring(0, portIdx)
        candidate = candidate.trimEnd('.')
        if (candidate.isEmpty() || !candidate.contains('.')) return null
        if (candidate.any { it.code > 127 }) {
            candidate = runCatching {
                IDN.toASCII(candidate, IDN.ALLOW_UNASSIGNED).lowercase(Locale.ROOT)
            }.getOrNull() ?: return null
        }
        val labels = candidate.split('.')
        if (labels.size < 2) return null
        val tld = labels.last()
        if (!TLD_REGEX.matches(tld)) return null
        for (label in labels) {
            if (label.isEmpty() || !HOST_LABEL_REGEX.matches(label)) return null
        }
        return candidate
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
