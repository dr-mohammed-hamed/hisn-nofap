package com.drmohammed.antiporn.accessibility.guard

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import timber.log.Timber
import java.util.Locale

internal enum class TouchedCardKind {
    UNKNOWN,
    HISN,
    OTHER_APP
}

internal data class TouchedCardResult(
    val snapshot: GuardNodeSnapshot?,
    val cardKind: TouchedCardKind = TouchedCardKind.UNKNOWN
)

internal data class TouchedNodeProbe(
    val text: String,
    val contentDescription: String,
    val viewId: String,
    val isClickable: Boolean
)

/**
 * Classifies click/long-click targets inside launcher/Recents trees into [TouchedCardKind.HISN],
 * [TouchedCardKind.OTHER_APP], or [TouchedCardKind.UNKNOWN] without bleeding across sibling cards.
 */
internal object RecentsLockGuardCardClassifier {
    private const val TAG = "AntiPorn_RecentsCard"
    private const val MAX_CLICK_ANCESTOR_HOPS = 3
    private const val MAX_CLICK_HEADER_CHILDREN = 12

    private val RECENTS_CARD_CONTAINER_MARKERS = listOf(
        "task_view", "taskview", "task_item", "task_card", "recent_card", "card_view"
    )
    private val MULTI_CARD_LIST_MARKERS = listOf(
        "recyclerview", "viewpager", "listview", "recents_view", "overview_panel", "task_list"
    )
    private val GENERIC_RECENTS_CHROME_LABELS = listOf(
        "مسح الكل", "حذف الكل", "النوافذ المنبثقة", "المنظف", "فحص الحماية",
        "التنظيف العميق", "الالعاب", "المزيد", "خيارات", "قفل", "تثبيت", "الغاء",
        "معلومات التطبيق", "clear all", "close all", "floating windows", "cleaner",
        "security scan", "deep clean", "games", "options", "more", "lock", "pin",
        "app info", "dismiss", "remove", "split"
    )

    @VisibleForTesting
    internal fun classifyTouchedProbes(
        probes: List<TouchedNodeProbe>,
        isInsideTaskContainer: Boolean
    ): Pair<TouchedCardKind, String> {
        val snapshotProbes = probes.map {
            GuardNodeSnapshot(
                text = it.text,
                contentDescription = it.contentDescription,
                viewIdResourceName = it.viewId,
                isClickable = it.isClickable
            )
        }
        if (RecentsLockGuardMatcher.hasUnlockOrMenuSignal(snapshotProbes)) {
            return TouchedCardKind.UNKNOWN to ""
        }
        for (probe in probes) {
            if (RecentsLockGuardMatcher.isPotentialHisnAnchor(probe.text, probe.contentDescription)) {
                val label = probe.text.ifBlank { probe.contentDescription }
                return TouchedCardKind.HISN to label
            }
        }
        if (!isInsideTaskContainer) return TouchedCardKind.UNKNOWN to ""
        for (probe in probes) {
            val normalized = RecentsLockGuardMatcher.buildNormalizedLabel(probe.text, probe.contentDescription)
            if (normalized.length in 2..48 &&
                GENERIC_RECENTS_CHROME_LABELS.none { normalized.contains(it) }
            ) {
                return TouchedCardKind.OTHER_APP to probe.text.ifBlank { probe.contentDescription }
            }
        }
        return TouchedCardKind.UNKNOWN to ""
    }

    fun extractTouchedCardResult(event: AccessibilityEvent?): TouchedCardResult {
        if (event == null) return TouchedCardResult(null)
        val isPassword = try {
            event.isPassword
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading event.isPassword in card classifier")
            return TouchedCardResult(null)
        }
        if (isPassword) return TouchedCardResult(null)
        val type = try {
            event.eventType
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading event.eventType in card classifier")
            return TouchedCardResult(null)
        }
        if (type != AccessibilityEvent.TYPE_VIEW_CLICKED &&
            type != AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
        ) return TouchedCardResult(null)
        val source = try {
            event.source
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading clicked event source")
            null
        } ?: return TouchedCardResult(null)

        val probes = ArrayList<TouchedNodeProbe>(8)
        var isInsideTaskContainer = false
        var directSnapshot: GuardNodeSnapshot? = null

        try {
            if (AccessibilityTreeWalker.isSensitiveInputNode(source)) {
                return TouchedCardResult(null)
            }
            val srcText = safeNodeText(source)
            val srcDesc = safeNodeDesc(source)
            val srcViewId = safeNodeViewId(source)
            val srcClass = safeNodeClass(source)
            val srcClickable = safeNodeClickable(source, defaultVal = true)
            if (srcText.isNotBlank() || srcDesc.isNotBlank() || srcViewId.isNotBlank()) {
                directSnapshot = GuardNodeSnapshot(
                    text = srcText,
                    contentDescription = srcDesc,
                    viewIdResourceName = srcViewId,
                    className = srcClass,
                    isClickable = srcClickable,
                    isInActiveWindow = true
                )
                probes.add(TouchedNodeProbe(srcText, srcDesc, srcViewId, srcClickable))
            }
            if (isMultiCardListContainer(srcViewId, srcClass)) {
                val (kind, _) = classifyTouchedProbes(probes, isInsideTaskContainer = false)
                return TouchedCardResult(directSnapshot, kind)
            }
            if (looksLikeTaskContainer(srcViewId, srcClass)) {
                isInsideTaskContainer = true
                collectDirectHeaderProbes(source, probes)
                val (srcKind, srcLabel) = classifyTouchedProbes(probes, isInsideTaskContainer = true)
                val snap = if (srcKind == TouchedCardKind.HISN) {
                    directSnapshot ?: GuardNodeSnapshot(
                        text = srcLabel,
                        className = srcClass,
                        viewIdResourceName = srcViewId,
                        isClickable = srcClickable,
                        isInActiveWindow = true
                    )
                } else directSnapshot
                return TouchedCardResult(snap, srcKind)
            }

            // Walk up at most MAX_CLICK_ANCESTOR_HOPS parents to inspect at most one single-card container
            var current: AccessibilityNodeInfo? = safeParent(source)
            var hops = 0
            while (current != null && hops < MAX_CLICK_ANCESTOR_HOPS) {
                val nextParent: AccessibilityNodeInfo?
                try {
                    if (AccessibilityTreeWalker.isSensitiveInputNode(current)) break
                    val pText = safeNodeText(current)
                    val pDesc = safeNodeDesc(current)
                    val pViewId = safeNodeViewId(current)
                    val pClass = safeNodeClass(current)
                    if (isMultiCardListContainer(pViewId, pClass)) break
                    val pClickable = safeNodeClickable(current, defaultVal = false)
                    val enteredContainer = looksLikeTaskContainer(pViewId, pClass)
                    if (enteredContainer) {
                        isInsideTaskContainer = true
                    }
                    if (pText.isNotBlank() || pDesc.isNotBlank() || pViewId.isNotBlank()) {
                        probes.add(TouchedNodeProbe(pText, pDesc, pViewId, pClickable))
                    }
                    if (enteredContainer) {
                        collectDirectHeaderProbes(current, probes)
                    }
                    val (earlyKind, earlyLabel) = classifyTouchedProbes(probes, isInsideTaskContainer)
                    if (earlyKind == TouchedCardKind.HISN) {
                        val hisnSnapshot = directSnapshot ?: GuardNodeSnapshot(
                            text = earlyLabel,
                            className = pClass,
                            viewIdResourceName = pViewId,
                            isClickable = true,
                            isInActiveWindow = true
                        )
                        return TouchedCardResult(hisnSnapshot, TouchedCardKind.HISN)
                    }
                    if (enteredContainer) {
                        return TouchedCardResult(directSnapshot, earlyKind)
                    }
                    nextParent = safeParent(current)
                } finally {
                    AccessibilityTreeWalker.safeRecycle(current)
                }
                current = nextParent
                hops++
            }
            current?.let { AccessibilityTreeWalker.safeRecycle(it) }

            val (finalKind, _) = classifyTouchedProbes(probes, isInsideTaskContainer)
            return TouchedCardResult(directSnapshot, finalKind)
        } finally {
            AccessibilityTreeWalker.safeRecycle(source)
        }
    }

    @VisibleForTesting
    internal fun isMultiCardListContainer(viewId: String, className: String): Boolean {
        val lowerId = viewId.lowercase(Locale.ROOT)
        val lowerClass = className.lowercase(Locale.ROOT)
        return MULTI_CARD_LIST_MARKERS.any { lowerId.contains(it) || lowerClass.contains(it) }
    }

    private fun looksLikeTaskContainer(viewId: String, className: String): Boolean {
        if (isMultiCardListContainer(viewId, className)) return false
        val lowerId = viewId.lowercase(Locale.ROOT)
        val lowerClass = className.lowercase(Locale.ROOT)
        return RECENTS_CARD_CONTAINER_MARKERS.any { lowerId.contains(it) || lowerClass.contains(it) }
    }

    private fun collectDirectHeaderProbes(
        container: AccessibilityNodeInfo,
        probes: MutableList<TouchedNodeProbe>
    ) {
        val childCount = try {
            container.childCount
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading task container childCount")
            0
        }
        val limit = childCount.coerceAtMost(MAX_CLICK_HEADER_CHILDREN)
        for (i in 0 until limit) {
            val child = try {
                container.getChild(i)
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading task container child at index %d", i)
                null
            } ?: continue
            try {
                if (AccessibilityTreeWalker.isSensitiveInputNode(child)) continue
                val cText = safeNodeText(child)
                val cDesc = safeNodeDesc(child)
                val cViewId = safeNodeViewId(child)
                if (cText.isNotBlank() || cDesc.isNotBlank()) {
                    probes.add(
                        TouchedNodeProbe(
                            text = cText,
                            contentDescription = cDesc,
                            viewId = cViewId,
                            isClickable = safeNodeClickable(child, defaultVal = false)
                        )
                    )
                }
            } finally {
                AccessibilityTreeWalker.safeRecycle(child)
            }
        }
    }

    private fun safeParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? = try {
        node.parent
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading node.parent")
        null
    }

    private fun safeNodeText(node: AccessibilityNodeInfo): String = try {
        node.text?.toString().orEmpty()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading node.text")
        ""
    }

    private fun safeNodeDesc(node: AccessibilityNodeInfo): String = try {
        node.contentDescription?.toString().orEmpty()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading node.contentDescription")
        ""
    }

    private fun safeNodeViewId(node: AccessibilityNodeInfo): String = try {
        node.viewIdResourceName.orEmpty()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading node.viewIdResourceName")
        ""
    }

    private fun safeNodeClass(node: AccessibilityNodeInfo): String = try {
        node.className?.toString().orEmpty()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading node.className")
        ""
    }

    private fun safeNodeClickable(node: AccessibilityNodeInfo, defaultVal: Boolean): Boolean = try {
        node.isClickable
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading node.isClickable")
        defaultVal
    }
}
