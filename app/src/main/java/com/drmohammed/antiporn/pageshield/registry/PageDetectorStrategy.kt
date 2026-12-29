package com.drmohammed.antiporn.pageshield.registry

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import timber.log.Timber

/**
 * واجهة معيارية لاستراتيجيات كشف الصفحات داخل التطبيقات عبر خدمة الوصول.
 */
interface PageDetectorStrategy {
    /**
     * التحقق مما إذا كانت الصفحة المستهدفة معروضة حالياً على الشاشة.
     *
     * @param service مرجع خدمة الوصول للاستعلام عن الشجرة وعقد الواجهة.
     * @param event الحدث الحالي (إن وجد) للاستفادة من بيانات الحدث المباشرة.
     * @param screenWidth عرض الشاشة الحالي بالبكسل.
     * @param screenHeight ارتفاع الشاشة الحالي بالبكسل.
     */
    fun isPageDetected(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean

    fun isPageDetected(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        screenWidth: Int,
        screenHeight: Int,
        className: String?
    ): Boolean = isPageDetected(service, event, screenWidth, screenHeight)

    fun isPageDetected(context: PageEvaluationContext): Boolean =
        isPageDetected(
            service = context.service,
            event = context.event,
            screenWidth = context.screenWidth,
            screenHeight = context.screenHeight,
            className = context.className
        )
}

/**
 * استراتيجية الكشف عبر مطابقة اسم الـ Activity (`event.className`).
 * الأسرع والأخف للتطبيقات ذات الـ Activities المنفصلة.
 */
class ActivityClassStrategy(
    private val targetClassNames: Set<String>
) : PageDetectorStrategy {

    override fun isPageDetected(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean = isPageDetected(service, event, screenWidth, screenHeight, className = null)

    override fun isPageDetected(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        screenWidth: Int,
        screenHeight: Int,
        className: String?
    ): Boolean {
        val resolvedClassName = className ?: event?.className?.toString() ?: return false
        return targetClassNames.any { target ->
            resolvedClassName.equals(target, ignoreCase = true) ||
                resolvedClassName.endsWith(target, ignoreCase = true)
        }
    }
    override fun isPageDetected(context: PageEvaluationContext): Boolean =
        isPageDetected(
            service = context.service,
            event = context.event,
            screenWidth = context.screenWidth,
            screenHeight = context.screenHeight,
            className = context.className
        )
}

/**
 * استراتيجية الكشف عبر معرفات الموارد (Resource View IDs) مع حارس أبعاد الشاشة والظهور.
 */
@Suppress("DEPRECATION")
class ViewIdResourceStrategy(
    private val viewIdResourceNames: List<String>,
    private val minHeightRatio: Float = 0.60f,
    private val minWidthRatio: Float = 0.80f,
    private val requireVisibleToUser: Boolean = true
) : PageDetectorStrategy {

    override fun isPageDetected(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean = PageEvaluationContext(service, event, screenWidth, screenHeight).use {
        isPageDetected(it)
    }

    override fun isPageDetected(context: PageEvaluationContext): Boolean {
        val rootNode = context.rootNode() ?: return false

        var matched = false
        for (id in viewIdResourceNames) {
            if (matched) break
            val nodes = try {
                rootNode.findAccessibilityNodeInfosByViewId(id)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error querying viewId $id")
                emptyList<AccessibilityNodeInfo>()
            }

            if (!nodes.isNullOrEmpty()) {
                for (node in nodes) {
                    if (node == null) continue
                    try {
                        if (!matched) {
                            if (requireVisibleToUser && !node.isVisibleToUser) {
                                continue
                            }

                            if (context.screenWidth > 0 && context.screenHeight > 0) {
                                val bounds = Rect()
                                node.getBoundsInScreen(bounds)
                                // Guard against PiP, mini-players, homepage shelves, and offscreen ViewPager2 pages
                                if (PageEvaluationContext.meetsVisibleBoundsRatio(
                                        bounds = bounds,
                                        screenWidth = context.screenWidth,
                                        screenHeight = context.screenHeight,
                                        minWidthRatio = minWidthRatio,
                                        minHeightRatio = minHeightRatio
                                    )
                                ) {
                                    matched = true
                                }
                            } else {
                                // Fail closed: without valid screen bounds we cannot
                                // distinguish a full-screen page from a PiP/mini-player.
                                continue
                            }
                        }
                    } finally {
                        if (node !== rootNode) {
                            AccessibilityTreeWalker.safeRecycle(node)
                        }
                    }
                }
            }
        }

        return matched
    }

    companion object {
        private const val TAG = "AntiPorn_ViewIdStrat"
    }
}

/**
 * Matches accessibility nodes whose viewIdResourceName ends with ":id/<suffix>".
 * Useful when an app has multiple package aliases (e.g. com.whatsapp & com.whatsapp.w4b)
 * or obfuscated/dynamic prefix layouts.
 */
class ViewIdSuffixStrategy(
    val viewIdSuffixes: Set<String>,
    val minHeightRatio: Float = 0.0f,
    val minWidthRatio: Float = 0.0f,
    val requireVisibleToUser: Boolean = true,
    val maxDepth: Int = 10,
    val maxNodes: Int = 160
) : PageDetectorStrategy {

    override fun isPageDetected(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean = PageEvaluationContext(service, event, screenWidth, screenHeight).use {
        isPageDetected(it)
    }

    override fun isPageDetected(context: PageEvaluationContext): Boolean {
        if (viewIdSuffixes.isEmpty()) return false
        val rootNode = context.rootNode() ?: return false
        val normalizedSuffixes = viewIdSuffixes
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { suffix -> if (suffix.startsWith(":id/")) suffix else ":id/$suffix" }
        if (normalizedSuffixes.isEmpty()) return false
        val rect = Rect()

        return AccessibilityTreeWalker.traverse(
            root = rootNode,
            maxDepth = maxDepth,
            maxNodes = maxNodes,
            skipSensitiveNodes = true
        ) { node ->
            val resName = try {
                node.viewIdResourceName
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading viewIdResourceName")
                null
            }
            if (resName.isNullOrEmpty() || normalizedSuffixes.none { resName.endsWith(it, ignoreCase = false) }) {
                return@traverse false
            }
            if (requireVisibleToUser && !node.isVisibleToUser) {
                return@traverse false
            }
            if (context.screenWidth > 0 && context.screenHeight > 0) {
                node.getBoundsInScreen(rect)
                PageEvaluationContext.meetsVisibleBoundsRatio(
                    bounds = rect,
                    screenWidth = context.screenWidth,
                    screenHeight = context.screenHeight,
                    minWidthRatio = minWidthRatio,
                    minHeightRatio = minHeightRatio
                )
            } else {
                // Fail closed when display dimensions are unavailable
                false
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_ViewIdSuffix"
    }
}

/**
 * استراتيجية الكشف عبر الدلالات وشجرة الوصول (التبويبات المحددة والأوصاف التوضيحية) مع استبعاد نصوص البحث.
 */
class SemanticsAndTreeStrategy(
    private val targetKeywords: Set<String> = emptySet(),
    private val targetContentDescriptions: Set<String> = emptySet(),
    private val excludedKeywords: Set<String> = emptySet(),
    private val requireSelected: Boolean = false,
    private val maxDepth: Int = 8,
    private val maxNodes: Int = 150,
    private val exactMatchKeywords: Set<String> = emptySet()
) : PageDetectorStrategy {

    override fun isPageDetected(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean = PageEvaluationContext(service, event, screenWidth, screenHeight).use {
        isPageDetected(it)
    }

    override fun isPageDetected(context: PageEvaluationContext): Boolean {
        val rootNode = context.rootNode() ?: return false
        return AccessibilityTreeWalker.traverse(
            root = rootNode,
            maxDepth = maxDepth,
            maxNodes = maxNodes,
            skipSensitiveNodes = true
        ) { node ->
            matchesTargetNode(node)
        }
    }

    private fun matchesTargetNode(node: AccessibilityNodeInfo): Boolean {
        val text = node.text?.toString() ?: ""
        val desc = node.contentDescription?.toString() ?: ""

        // Exclusions check
        for (ex in excludedKeywords) {
            if (text.contains(ex, ignoreCase = true) || desc.contains(ex, ignoreCase = true)) {
                return false
            }
        }

        val matchesText = targetKeywords.any { kw -> text.contains(kw, ignoreCase = true) }
        val matchesDesc = targetContentDescriptions.any { cd -> desc.contains(cd, ignoreCase = true) }
        val normalizedText = text.replace(BIDI_MARKS_REGEX, "").trim()
        val normalizedDesc = desc.replace(BIDI_MARKS_REGEX, "").trim()
        val matchesExact = exactMatchKeywords.any { kw ->
            normalizedText.equals(kw, ignoreCase = true) ||
                normalizedDesc.equals(kw, ignoreCase = true) ||
                normalizedDesc.startsWith("$kw،", ignoreCase = true) ||
                normalizedDesc.startsWith("$kw,", ignoreCase = true)
        }

        return (matchesText || matchesDesc || matchesExact) &&
            (!requireSelected || node.isSelected) &&
            node.isVisibleToUser
    }

    companion object {
        private const val TAG = "AntiPorn_SemanticsStrat"
        private val BIDI_MARKS_REGEX = Regex("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]")
    }
}

/**
 * استراتيجية مركبة تتيح دمج أكثر من استراتيجية بشروط منطقية.
 */
enum class StrategyOperator {
    ANY,
    ALL,
    EXCLUDE
}

class CompositePageStrategy(
    private val primary: PageDetectorStrategy,
    private val secondary: PageDetectorStrategy,
    internal val operator: StrategyOperator = StrategyOperator.ANY
) : PageDetectorStrategy {

    override fun isPageDetected(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean = isPageDetected(service, event, screenWidth, screenHeight, className = null)

    override fun isPageDetected(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        screenWidth: Int,
        screenHeight: Int,
        className: String?
    ): Boolean = PageEvaluationContext(service, event, screenWidth, screenHeight, className).use {
        isPageDetected(it)
    }

    override fun isPageDetected(context: PageEvaluationContext): Boolean {
        return when (operator) {
            StrategyOperator.ANY -> {
                primary.isPageDetected(context) || secondary.isPageDetected(context)
            }
            StrategyOperator.ALL -> {
                primary.isPageDetected(context) && secondary.isPageDetected(context)
            }
            StrategyOperator.EXCLUDE -> {
                primary.isPageDetected(context) && !secondary.isPageDetected(context)
            }
        }
    }
}
