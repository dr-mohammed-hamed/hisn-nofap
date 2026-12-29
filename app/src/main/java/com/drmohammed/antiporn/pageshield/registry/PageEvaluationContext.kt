package com.drmohammed.antiporn.pageshield.registry

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import timber.log.Timber
import java.io.Closeable

/**
 * Holds a single lazily-fetched [AccessibilityNodeInfo] root snapshot for one PageShield
 * evaluation cycle so composite strategies and multi-page rules share one IPC call.
 */
class PageEvaluationContext(
    val service: AccessibilityService,
    val event: AccessibilityEvent?,
    val screenWidth: Int,
    val screenHeight: Int,
    val className: String? = null
) : Closeable {

    private var closed = false
    private var rootFetched = false
    private var cachedRoot: AccessibilityNodeInfo? = null
    private var authExcludedCached: Boolean? = null

    fun isAuthExcluded(): Boolean {
        return authExcludedCached ?: com.drmohammed.antiporn.pageshield.rules.PageShieldAuthExclusionGuard
            .isExcluded(this)
            .also { authExcludedCached = it }
    }

    fun rootNode(): AccessibilityNodeInfo? {
        if (closed) return null
        if (!rootFetched) {
            rootFetched = true
            cachedRoot = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    service.getRootInActiveWindow(
                        AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID
                    )
                } else {
                    service.rootInActiveWindow
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed to retrieve rootInActiveWindow snapshot")
                null
            }
        }
        return cachedRoot
    }

    override fun close() {
        closed = true
        val root = cachedRoot
        cachedRoot = null
        if (root != null) {
            AccessibilityTreeWalker.safeRecycle(root)
        }
    }

    companion object {
        private const val TAG = "AntiPorn_PageEvalCtx"

        /**
         * Pure helper returning true only when the node's visible on-screen intersection
         * meets [minWidthRatio] and [minHeightRatio] of the viewport.
         * Rejects offscreen mounted ViewPager2 pages (e.g., negative X/Y offsets).
         */
        fun meetsVisibleBoundsRatio(
            bounds: Rect,
            screenWidth: Int,
            screenHeight: Int,
            minWidthRatio: Float,
            minHeightRatio: Float
        ): Boolean = meetsVisibleBoundsRatio(
            left = bounds.left,
            top = bounds.top,
            right = bounds.right,
            bottom = bounds.bottom,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            minWidthRatio = minWidthRatio,
            minHeightRatio = minHeightRatio
        )

        fun meetsVisibleBoundsRatio(
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            screenWidth: Int,
            screenHeight: Int,
            minWidthRatio: Float,
            minHeightRatio: Float
        ): Boolean {
            if (screenWidth <= 0 || screenHeight <= 0) return false
            val visibleLeft = maxOf(0, left)
            val visibleTop = maxOf(0, top)
            val visibleRight = minOf(screenWidth, right)
            val visibleBottom = minOf(screenHeight, bottom)
            if (visibleRight <= visibleLeft || visibleBottom <= visibleTop) return false
            val visibleWidth = visibleRight - visibleLeft
            val visibleHeight = visibleBottom - visibleTop
            val widthRatio = visibleWidth.toFloat() / screenWidth.toFloat()
            val heightRatio = visibleHeight.toFloat() / screenHeight.toFloat()
            return widthRatio >= minWidthRatio && heightRatio >= minHeightRatio
        }
    }
}
