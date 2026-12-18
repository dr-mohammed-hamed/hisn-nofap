package com.drmohammed.antiporn.ai.core.pipeline

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import timber.log.Timber

/**
 * Bounded, fail-open Accessibility node pre-gate (< 1.5ms typical, 2ms hard budget,
 * depth <= 10, nodes <= 60) that classifies whether the active `TYPE_APPLICATION` window
 * is pure text/settings/UI or likely contains visual media.
 */
class AccessibilityMediaPreGate(
    private val maxDepth: Int = DEFAULT_MAX_DEPTH,
    private val maxNodes: Int = DEFAULT_MAX_NODES,
    private val timeBudgetNs: Long = DEFAULT_TIME_BUDGET_NS,
    private val safetyVerificationIntervalMs: Long = DEFAULT_SAFETY_VERIFICATION_INTERVAL_MS,
    private val nanoTimeProvider: () -> Long = { System.nanoTime() }
) {
    enum class MediaGateDecision {
        HAS_VISUAL_MEDIA,
        TEXT_OR_UI_ONLY,
        UNKNOWN_FAIL_OPEN
    }

    internal interface GateNode {
        val className: String
        val childCount: Int
        fun getChild(index: Int): GateNode?
        fun boundsWidthPx(): Int
        fun boundsHeightPx(): Int
        fun recycle()
    }

    private val stateLock = Any()
    private var lastSafetyVerificationMs: Long = 0L
    private var lastEvaluatedPackage: String? = null

    fun reset() {
        synchronized(stateLock) {
            lastSafetyVerificationMs = 0L
            lastEvaluatedPackage = null
        }
    }

    fun evaluateActiveWindow(
        service: AccessibilityService?,
        targetPackage: String?,
        nowMs: Long
    ): MediaGateDecision {
        if (service == null) return recordNonSkipDecision(targetPackage, nowMs, MediaGateDecision.UNKNOWN_FAIL_OPEN)

        val density = try {
            service.resources?.displayMetrics?.density?.takeIf { it > 0f } ?: 1f
        } catch (e: Exception) {
            safeLogD("Failed reading displayMetrics density", e)
            1f
        }
        val minVisualSizePx = (MIN_VISUAL_DP * density).toInt().coerceAtLeast(1)

        val root = selectApplicationWindowRoot(service, targetPackage)
            ?: return recordNonSkipDecision(targetPackage, nowMs, MediaGateDecision.UNKNOWN_FAIL_OPEN)

        val rectScratch = Rect()
        val adapter = AndroidGateNode(root, rectScratch)
        return try {
            evaluateRootNode(
                root = adapter,
                targetPackage = targetPackage,
                minVisualSizePx = minVisualSizePx,
                nowMs = nowMs
            )
        } finally {
            AccessibilityTreeWalker.safeRecycle(root)
        }
    }

    internal fun evaluateRootNode(
        root: GateNode?,
        targetPackage: String?,
        minVisualSizePx: Int,
        nowMs: Long
    ): MediaGateDecision {
        if (root == null) {
            return recordNonSkipDecision(targetPackage, nowMs, MediaGateDecision.UNKNOWN_FAIL_OPEN)
        }

        synchronized(stateLock) {
            if (targetPackage != lastEvaluatedPackage || lastSafetyVerificationMs <= 0L) {
                lastEvaluatedPackage = targetPackage
                lastSafetyVerificationMs = nowMs
            } else if ((nowMs - lastSafetyVerificationMs) >= safetyVerificationIntervalMs) {
                lastSafetyVerificationMs = nowMs
                return MediaGateDecision.UNKNOWN_FAIL_OPEN
            }
        }

        val deadlineNs = nanoTimeProvider() + timeBudgetNs
        var visitedNodes = 0
        var hitCapOrBudget = false
        var foundVisualMedia = false

        fun visit(node: GateNode, depth: Int): Boolean {
            if (nanoTimeProvider() >= deadlineNs || visitedNodes >= maxNodes) {
                hitCapOrBudget = true
                return true
            }
            visitedNodes++

            val cls = node.className
            if (isAlwaysVisualClass(cls)) {
                foundVisualMedia = true
                return true
            }
            if (isBoundedVisualClass(cls)) {
                val w = node.boundsWidthPx()
                val h = node.boundsHeightPx()
                if (w >= minVisualSizePx && h >= minVisualSizePx) {
                    foundVisualMedia = true
                    return true
                }
            }

            val count = node.childCount
            if (count > 0 && depth >= maxDepth) {
                hitCapOrBudget = true
                return true
            }

            for (i in 0 until count) {
                if (nanoTimeProvider() >= deadlineNs || visitedNodes >= maxNodes) {
                    hitCapOrBudget = true
                    return true
                }
                val child = node.getChild(i) ?: continue
                try {
                    if (visit(child, depth + 1)) {
                        return true
                    }
                } finally {
                    child.recycle()
                }
            }
            return false
        }

        visit(root, 0)

        return when {
            foundVisualMedia -> recordNonSkipDecision(targetPackage, nowMs, MediaGateDecision.HAS_VISUAL_MEDIA)
            hitCapOrBudget -> recordNonSkipDecision(targetPackage, nowMs, MediaGateDecision.UNKNOWN_FAIL_OPEN)
            else -> MediaGateDecision.TEXT_OR_UI_ONLY
        }
    }

    private fun recordNonSkipDecision(
        targetPackage: String?,
        nowMs: Long,
        decision: MediaGateDecision
    ): MediaGateDecision {
        synchronized(stateLock) {
            lastEvaluatedPackage = targetPackage
            lastSafetyVerificationMs = nowMs
        }
        return decision
    }

    private fun selectApplicationWindowRoot(
        service: AccessibilityService,
        targetPackage: String?
    ): AccessibilityNodeInfo? {
        val ownPackage = try {
            service.applicationContext?.packageName
        } catch (e: Exception) {
            safeLogD("Failed reading own package name", e)
            null
        }
        val windows = try {
            service.windows
        } catch (e: Exception) {
            safeLogW("Failed querying accessibility windows", e)
            return null
        } ?: return null

        var bestRoot: AccessibilityNodeInfo? = null
        var bestScore = Long.MIN_VALUE
        val rect = Rect()

        for (win in windows) {
            if (win == null || win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = try {
                win.root
            } catch (e: Exception) {
                safeLogD("Failed reading accessibility window root", e)
                null
            } ?: continue

            val pkg = try {
                root.packageName?.toString()
            } catch (e: Exception) {
                safeLogD("Failed reading root package name", e)
                null
            }
            if (pkg == null || pkg == ownPackage) {
                AccessibilityTreeWalker.safeRecycle(root)
                continue
            }

            try {
                win.getBoundsInScreen(rect)
            } catch (e: Exception) {
                safeLogD("Failed reading accessibility window bounds", e)
                rect.setEmpty()
            }
            val area = rect.width().coerceAtLeast(0).toLong() * rect.height().coerceAtLeast(0).toLong()
            val targetBonus = if (!targetPackage.isNullOrBlank() && pkg == targetPackage) 4_000_000_000L else 0L
            val focusBonus = if (win.isFocused) 1_000_000_000L else 0L
            val score = targetBonus + focusBonus + area

            if (score > bestScore) {
                AccessibilityTreeWalker.safeRecycle(bestRoot)
                bestRoot = root
                bestScore = score
            } else {
                AccessibilityTreeWalker.safeRecycle(root)
            }
        }
        return bestRoot
    }

    private class AndroidGateNode(
        private val node: AccessibilityNodeInfo,
        private val rectScratch: Rect
    ) : GateNode {
        override val className: String
            get() = try {
                node.className?.toString().orEmpty()
            } catch (e: Exception) {
                safeLogD("Failed reading node className", e)
                ""
            }

        override val childCount: Int
            get() = try {
                node.childCount
            } catch (e: Exception) {
                safeLogD("Failed reading node childCount", e)
                0
            }

        override fun getChild(index: Int): GateNode? = try {
            node.getChild(index)?.let { AndroidGateNode(it, rectScratch) }
        } catch (e: Exception) {
            safeLogD("Failed reading child node at index $index", e)
            null
        }

        override fun boundsWidthPx(): Int = try {
            node.getBoundsInScreen(rectScratch)
            rectScratch.width().coerceAtLeast(0)
        } catch (e: Exception) {
            safeLogD("Failed reading node bounds width", e)
            0
        }

        override fun boundsHeightPx(): Int = try {
            node.getBoundsInScreen(rectScratch)
            rectScratch.height().coerceAtLeast(0)
        } catch (e: Exception) {
            safeLogD("Failed reading node bounds height", e)
            0
        }

        override fun recycle() {
            AccessibilityTreeWalker.safeRecycle(node)
        }
    }

    companion object {
        private const val TAG = "AccessibilityMediaPreGate"
        const val DEFAULT_MAX_DEPTH = 10
        const val DEFAULT_MAX_NODES = 60
        const val DEFAULT_TIME_BUDGET_NS = 2_000_000L
        const val DEFAULT_SAFETY_VERIFICATION_INTERVAL_MS = 3_000L
        const val MIN_VISUAL_DP = 120f

        private fun safeLogD(msg: String, tr: Throwable) {
            try {
                Timber.tag(TAG).d(tr, msg)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }

        private fun safeLogW(msg: String, tr: Throwable) {
            try {
                Timber.tag(TAG).w(tr, msg)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }

        internal fun isAlwaysVisualClass(className: String): Boolean {
            if (className.isEmpty()) return false
            return className.contains("WebView") ||
                className.contains("SurfaceView") ||
                className.contains("TextureView") ||
                className.contains("VideoView") ||
                className.contains("PlayerView")
        }

        internal fun isBoundedVisualClass(className: String): Boolean {
            if (className.isEmpty()) return false
            return className.contains("ImageView") ||
                className.contains("SimpleDraweeView") ||
                className.contains("RecyclerView") ||
                className.contains("ComposeView")
        }
    }
}
