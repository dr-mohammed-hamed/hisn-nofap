package com.drmohammed.antiporn.wordshield.engine

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.banking.BankingAppRegistry
import timber.log.Timber
import java.util.IdentityHashMap
import java.util.Locale

/**
 * Clean-room, app-agnostic semantic extractor for active/submitted search queries and URLs.
 * Works regardless of bar placement (top or bottom), orientation, split-screen, or Display Zoom.
 */
object SemanticQueryExtractor {

    private const val TAG = "AntiPorn_SemanticQuery"
    private const val HISN_PACKAGE = "com.drmohammed.antiporn"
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

        val activeFlags = IdentityHashMap<AccessibilityNodeInfo, Boolean>()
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
            val isActiveOrFocused = try {
                window.isActive || window.isFocused
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading window active/focused state")
                false
            }
            val root = try {
                window.root
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading window.root")
                null
            } ?: return@mapNotNull null
            activeFlags[root] = isActiveOrFocused
            windowType to root
        }

        val appContext = try {
            service.applicationContext
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading applicationContext")
            null
        }
        val ownPackage = appContext?.packageName?.takeIf { it.isNotBlank() } ?: HISN_PACKAGE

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
            shouldAbort = shouldAbort,
            ownPackageName = ownPackage,
            isKnownOrInstalledBrowser = { pkg ->
                pkg in WordShieldScopeResolver.KNOWN_BROWSER_PACKAGES ||
                    (appContext != null && InstalledBrowsersCache.isInstalledBrowser(appContext, pkg))
            },
            isWindowActiveProvider = { root -> activeFlags[root] ?: false }
        )
    }

    internal fun <R> extractQueryFromWindows(
        packageName: String,
        windows: List<Pair<Int, R>>?,
        fallbackRootProvider: () -> R?,
        rootPackageProvider: (R) -> String?,
        rootScanner: (R, StringBuilder) -> Unit,
        recycleRoot: (R) -> Unit,
        shouldAbort: () -> Boolean = { false },
        ownPackageName: String = HISN_PACKAGE,
        isKnownOrInstalledBrowser: (String) -> Boolean = { it in WordShieldScopeResolver.KNOWN_BROWSER_PACKAGES },
        isWindowActiveProvider: (R) -> Boolean = { true }
    ): String? {
        if (packageName.isBlank() || shouldAbort()) {
            windows?.forEach { (_, root) -> recycleRoot(root) }
            return null
        }

        val targetSb = StringBuilder()
        val browserFallbackSb = StringBuilder()
        var scannedTargetWindow = false
        var scannedBrowserFallback = false

        if (windows != null) {
            for ((windowType, root) in windows) {
                try {
                    if (!shouldAbort() && windowType == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        val rootPkg = rootPackageProvider(root)
                        if (isAllowedNonExcludedPackage(rootPkg, ownPackageName)) {
                            if (rootPkg == packageName && targetSb.length < MAX_COMBINED_CHARS) {
                                scannedTargetWindow = true
                                rootScanner(root, targetSb)
                            } else if (!scannedTargetWindow &&
                                browserFallbackSb.length < MAX_COMBINED_CHARS &&
                                rootPkg != null &&
                                isKnownOrInstalledBrowser(rootPkg) &&
                                isWindowActiveProvider(root)
                            ) {
                                scannedBrowserFallback = true
                                rootScanner(root, browserFallbackSb)
                            }
                        }
                    }
                } finally {
                    recycleRoot(root)
                }
            }
        }

        val sb = if (scannedTargetWindow) targetSb else browserFallbackSb
        if (!scannedTargetWindow && !scannedBrowserFallback && !shouldAbort()) {
            val root = fallbackRootProvider()
            if (root != null) {
                try {
                    val rootPkg = rootPackageProvider(root)
                    if (!shouldAbort() &&
                        isAllowedNonExcludedPackage(rootPkg, ownPackageName) &&
                        (rootPkg == packageName || (rootPkg != null && isKnownOrInstalledBrowser(rootPkg)))
                    ) {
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

    private fun isAllowedNonExcludedPackage(
        rootPkg: String?,
        ownPackageName: String
    ): Boolean {
        if (rootPkg.isNullOrBlank()) return false
        return rootPkg != ownPackageName && !BankingAppRegistry.isAllowed(rootPkg)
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
