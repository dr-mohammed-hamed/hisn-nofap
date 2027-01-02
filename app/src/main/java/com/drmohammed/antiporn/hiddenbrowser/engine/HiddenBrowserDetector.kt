package com.drmohammed.antiporn.hiddenbrowser.engine

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver
import timber.log.Timber

/**
 * Pure, unit-testable detection engine for Hidden Browser Shield.
 *
 * Identifies:
 * - Installed/known browser packages (for Custom Tabs attribution)
 * - Chrome Custom Tab activity classes (while excluding standard tabbed browser UI)
 * - Unambiguous dedicated in-app browser activity classes
 * - Full-screen ad SDK activities (so ads are never misclassified as in-app browsers)
 * - Large visible WebView/GeckoView/XWalkView nodes inside the accessibility hierarchy
 */
object HiddenBrowserDetector {

    private const val TAG = "AntiPorn_HiddenBrowserDet"

    internal const val MAX_TRAVERSAL_DEPTH = 28
    internal const val MAX_TRAVERSAL_NODES = 500

    private val STANDARD_BROWSER_ACTIVITY_MARKERS = listOf(
        "chrometabbedactivity",
        "tabbedmode",
        "documentactivity"
    )

    private val CUSTOM_TAB_MARKERS = listOf(
        "customtabactivity",
        "translucentcustomtabactivity",
        "separatetaskcustomtabactivity",
        "customtabmainactivity",
        "externalappbrowseractivity",
        "chromecustomtabactivity",
        "sbrowsercustomtabactivity",
        "customtab"
    )

    private val EXPLICIT_AD_ACTIVITY_MARKERS = listOf(
        "adactivity",
        "applovinfullscreenactivity",
        "interstitialadactivity",
        "rewardedadactivity",
        "unityads"
    )

    private val EXPLICIT_IN_APP_BROWSER_MARKERS = listOf(
        "browserliteactivity",
        "inappbrowseractivity",
        "webviewbrowseractivity",
        "internalbrowseractivity"
    )

    private val WEBVIEW_CLASS_MARKERS = listOf(
        "webview",
        "geckoview",
        "xwalkview"
    )

    private val AD_VIEW_ID_MARKERS = listOf(
        "ad_view",
        "admob",
        "banner",
        "ads_",
        "ad_container"
    )

    fun isBrowserPackage(context: Context?, packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (context != null && InstalledBrowsersCache.isInstalledBrowser(context, packageName)) {
            return true
        }
        return packageName in AppPolicyRegistry.getTargetBrowserPackages()
    }

    fun isBrowserPackageWithoutIpc(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (InstalledBrowsersCache.peekIsInstalledBrowser(packageName) == true) return true
        return packageName in AppPolicyRegistry.getTargetBrowserPackages() ||
            packageName in WordShieldScopeResolver.KNOWN_BROWSER_PACKAGES
    }

    fun isCustomTabClassName(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        val normalized = className.lowercase()
        val hasCustomTabMarker = CUSTOM_TAB_MARKERS.any { normalized.contains(it) }
        if (!hasCustomTabMarker) return false
        val isStandardTabbed = !normalized.contains("customtab") &&
            STANDARD_BROWSER_ACTIVITY_MARKERS.any { normalized.contains(it) }
        return !isStandardTabbed
    }

    fun isExplicitAdActivity(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        val normalized = className.lowercase()
        return EXPLICIT_AD_ACTIVITY_MARKERS.any { normalized.contains(it) }
    }

    fun isExplicitInAppBrowserActivity(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        val normalized = className.lowercase()
        return EXPLICIT_IN_APP_BROWSER_MARKERS.any { normalized.contains(it) }
    }

    fun isLargeVisibleWebViewPresent(
        service: AccessibilityService,
        screenWidth: Int,
        screenHeight: Int,
        shouldAbort: () -> Boolean = { false }
    ): Boolean {
        if (screenWidth <= 0 || screenHeight <= 0 || shouldAbort()) return false
        val root = try {
            service.rootInActiveWindow
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed retrieving rootInActiveWindow")
            null
        } ?: return false

        return try {
            val bounds = Rect()
            findQualifyingWebViewInTree(
                root = root,
                isSensitive = { AccessibilityTreeWalker.isSensitiveInputNode(it) },
                childCountOf = { node ->
                    try {
                        node.childCount
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed reading node.childCount")
                        0
                    }
                },
                childAt = { node, idx ->
                    try {
                        node.getChild(idx)
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed reading node.getChild(%d)", idx)
                        null
                    }
                },
                recycle = { AccessibilityTreeWalker.safeRecycle(it) },
                classNameOf = { node ->
                    try {
                        node.className?.toString()
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed reading node.className")
                        null
                    }
                },
                viewIdOf = { node ->
                    try {
                        node.viewIdResourceName
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed reading node.viewIdResourceName")
                        null
                    }
                },
                isVisibleOf = { node ->
                    try {
                        node.isVisibleToUser
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed reading node.isVisibleToUser")
                        false
                    }
                },
                boundsReader = { node ->
                    try {
                        node.getBoundsInScreen(bounds)
                        bounds
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed reading node.getBoundsInScreen")
                        null
                    }
                },
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                shouldAbort = shouldAbort
            )
        } finally {
            AccessibilityTreeWalker.safeRecycle(root)
        }
    }

    /**
     * Traverses children in reverse order (topmost overlay screens first in Android ViewGroup /
     * Jetpack Compose stacks) up to [MAX_TRAVERSAL_DEPTH] and [MAX_TRAVERSAL_NODES].
     */
    internal fun <N> findQualifyingWebViewInTree(
        root: N,
        isSensitive: (N) -> Boolean,
        childCountOf: (N) -> Int,
        childAt: (N, Int) -> N?,
        recycle: (N) -> Unit,
        classNameOf: (N) -> String?,
        viewIdOf: (N) -> String?,
        isVisibleOf: (N) -> Boolean,
        boundsReader: (N) -> Rect?,
        screenWidth: Int,
        screenHeight: Int,
        shouldAbort: () -> Boolean = { false }
    ): Boolean {
        if (screenWidth <= 0 || screenHeight <= 0 || shouldAbort()) return false
        var visitedCount = 0

        fun visit(node: N, depth: Int): Boolean {
            if (visitedCount >= MAX_TRAVERSAL_NODES || shouldAbort()) return false
            if (isSensitive(node)) return false

            visitedCount++
            val bounds = boundsReader(node)
            if (bounds != null && isQualifyingWebViewNode(
                    className = classNameOf(node),
                    viewId = viewIdOf(node),
                    isVisibleToUser = isVisibleOf(node),
                    bounds = bounds,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight
                )
            ) {
                return true
            }

            if (depth >= MAX_TRAVERSAL_DEPTH || visitedCount >= MAX_TRAVERSAL_NODES || shouldAbort()) {
                return false
            }

            val count = childCountOf(node)
            for (i in (count - 1) downTo 0) {
                if (visitedCount >= MAX_TRAVERSAL_NODES || shouldAbort()) break
                val child = childAt(node, i) ?: continue
                try {
                    if (visit(child, depth + 1)) {
                        return true
                    }
                } finally {
                    recycle(child)
                }
            }
            return false
        }

        return visit(root, 0)
    }

    internal fun isQualifyingWebViewNode(
        className: String?,
        viewId: String?,
        isVisibleToUser: Boolean,
        bounds: Rect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (!isVisibleToUser || screenWidth <= 0 || screenHeight <= 0) return false
        if (className.isNullOrBlank()) return false

        val normalizedClass = className.lowercase()
        if (WEBVIEW_CLASS_MARKERS.none { normalizedClass.contains(it) }) return false

        if (!viewId.isNullOrBlank()) {
            val normalizedId = viewId.lowercase()
            if (AD_VIEW_ID_MARKERS.any { normalizedId.contains(it) }) return false
        }

        val interLeft = maxOf(0, bounds.left)
        val interTop = maxOf(0, bounds.top)
        val interRight = minOf(screenWidth, bounds.right)
        val interBottom = minOf(screenHeight, bounds.bottom)
        if (interRight <= interLeft || interBottom <= interTop) return false

        val visW = (interRight - interLeft).toFloat() / screenWidth
        val visH = (interBottom - interTop).toFloat() / screenHeight
        val visArea = visW * visH
        return (visW >= 0.70f && visH >= 0.55f) || (visArea >= 0.50f && visH >= 0.50f)
    }
}
