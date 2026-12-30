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
    private const val MAX_CLICK_ANCESTOR_HOPS = 5
    private const val MAX_CLICK_SUBTREE_DEPTH = 3
    private const val MAX_CLICK_SUBTREE_NODES = 24

    private val TASK_CONTAINER_MARKERS = listOf(
        "task_view", "taskview", "task_item", "task_card", "recent_card", "card_view", "task_container"
    )
    private val TASK_CHILD_ID_MARKERS = listOf(
        "thumbnail", "snapshot", "header", "_title", "title_", "_icon", "icon_",
        "iv_lock", "lock_icon", "img_lock", "task_view_lock", "badge", "preview",
        "dismiss", "btn_close", "menu_item", "menu_container"
    )
    private val TASK_CHILD_EXACT_IDS = setOf("title", "icon", "lock", "menu", "close")
    private val TASK_CHILD_CLASS_MARKERS = listOf(
        "thumbnail", "snapshot", "header", "title", "icon", "badge", "preview"
    )
    private val MULTI_CARD_LIST_MARKERS = listOf(
        "recyclerview", "viewpager", "listview", "recents_view", "overview_panel",
        "task_list", "taskstack", "task_stack", "recents_container", "recentscontainer"
    )
    private val GENERIC_RECENTS_CHROME_LABELS = listOf(
        "مسح الكل", "حذف الكل", "النوافذ المنبثقة", "المنظف", "فحص الحماية",
        "التنظيف العميق", "الالعاب", "المزيد", "خيارات", "قفل", "تثبيت", "الغاء",
        "معلومات التطبيق", "clear all", "close all", "floating windows", "cleaner",
        "security scan", "deep clean", "games", "options", "more", "lock", "pin",
        "app info", "dismiss", "remove", "split"
    )
    private val LOCKED_BADGE_LABELS = setOf(
        "مقفل", "مقفول", "مؤمن", "محمي", "مثبت", "locked", "pinned", "protected"
    )

    @VisibleForTesting
    internal fun classifyTouchedProbes(
        probes: List<TouchedNodeProbe>,
        isInsideTaskContainer: Boolean,
        directSourceIsMenuOrUnlock: Boolean = false
    ): Pair<TouchedCardKind, String> {
        if (directSourceIsMenuOrUnlock) return TouchedCardKind.UNKNOWN to ""
        val snapshotProbes = probes.map {
            GuardNodeSnapshot(
                text = it.text,
                contentDescription = it.contentDescription,
                viewIdResourceName = it.viewId,
                isClickable = it.isClickable
            )
        }
        if (!isInsideTaskContainer && RecentsLockGuardMatcher.hasUnlockOrMenuSignal(snapshotProbes)) {
            return TouchedCardKind.UNKNOWN to ""
        }
        for (probe in probes) {
            if (RecentsLockGuardMatcher.isPotentialHisnAnchor(probe.text, probe.contentDescription)) {
                val label = probe.text.ifBlank { probe.contentDescription }
                return TouchedCardKind.HISN to label
            }
        }
        if (!isInsideTaskContainer) return TouchedCardKind.UNKNOWN to ""
        if (RecentsLockGuardMatcher.hasOpenRecentsMenuSignal(snapshotProbes)) {
            return TouchedCardKind.UNKNOWN to ""
        }
        for (probe in probes) {
            val normalized = RecentsLockGuardMatcher.buildNormalizedLabel(probe.text, probe.contentDescription)
            val badgeNormalized = normalized.trim { !it.isLetterOrDigit() }
            if (normalized.length in 2..48 &&
                badgeNormalized !in LOCKED_BADGE_LABELS &&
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

        val probes = ArrayList<TouchedNodeProbe>(12)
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
            val srcClickable = safeNodeClickable(source, defaultVal = false)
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
            val directSourceIsMenuOrUnlock = directSnapshot != null &&
                RecentsLockGuardMatcher.hasOpenRecentsMenuSignal(listOf(directSnapshot))
            if (isMultiCardListContainer(srcViewId, srcClass)) {
                val (kind, _) = classifyTouchedProbes(probes, isInsideTaskContainer = false, directSourceIsMenuOrUnlock)
                return TouchedCardResult(directSnapshot, kind)
            }
            if (looksLikeTaskContainer(srcViewId, srcClass)) {
                isInsideTaskContainer = true
                collectSubtreeHeaderProbes(source, probes)
                val (srcKind, srcLabel) = classifyTouchedProbes(probes, isInsideTaskContainer = true, directSourceIsMenuOrUnlock)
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
                val nodeToInspect = current
                current = null
                var nextParent: AccessibilityNodeInfo? = null
                try {
                    if (AccessibilityTreeWalker.isSensitiveInputNode(nodeToInspect)) break
                    val pText = safeNodeText(nodeToInspect)
                    val pDesc = safeNodeDesc(nodeToInspect)
                    val pViewId = safeNodeViewId(nodeToInspect)
                    val pClass = safeNodeClass(nodeToInspect)
                    if (isMultiCardListContainer(pViewId, pClass)) break
                    val pClickable = safeNodeClickable(nodeToInspect, defaultVal = false)
                    val enteredContainer = looksLikeTaskContainer(pViewId, pClass)
                    if (enteredContainer) {
                        isInsideTaskContainer = true
                    }
                    if (pText.isNotBlank() || pDesc.isNotBlank() || pViewId.isNotBlank()) {
                        probes.add(TouchedNodeProbe(pText, pDesc, pViewId, pClickable))
                    }
                    if (enteredContainer) {
                        collectSubtreeHeaderProbes(nodeToInspect, probes)
                        val (cardKind, cardLabel) = classifyTouchedProbes(probes, isInsideTaskContainer = true, directSourceIsMenuOrUnlock)
                        val snap = if (cardKind == TouchedCardKind.HISN) {
                            directSnapshot ?: GuardNodeSnapshot(
                                text = cardLabel,
                                className = pClass,
                                viewIdResourceName = pViewId,
                                isClickable = true,
                                isInActiveWindow = true
                            )
                        } else directSnapshot
                        return TouchedCardResult(snap, cardKind)
                    }
                    nextParent = safeParent(nodeToInspect)
                } finally {
                    AccessibilityTreeWalker.safeRecycle(nodeToInspect)
                }
                current = nextParent
                hops++
            }
            current?.let { AccessibilityTreeWalker.safeRecycle(it) }

            val (finalKind, finalLabel) = classifyTouchedProbes(probes, isInsideTaskContainer, directSourceIsMenuOrUnlock)
            val snap = if (finalKind == TouchedCardKind.HISN) {
                directSnapshot ?: GuardNodeSnapshot(
                    text = finalLabel,
                    className = srcClass,
                    viewIdResourceName = srcViewId,
                    isClickable = true,
                    isInActiveWindow = true
                )
            } else directSnapshot
            return TouchedCardResult(snap, finalKind)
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

    @VisibleForTesting
    internal fun looksLikeTaskContainer(viewId: String, className: String): Boolean {
        if (isMultiCardListContainer(viewId, className)) return false
        val lowerId = viewId.lowercase(Locale.ROOT)
        val idName = lowerId.substringAfter(":id/", missingDelimiterValue = lowerId)
        val simpleClass = className.lowercase(Locale.ROOT).substringAfterLast('.')
        if (idName in TASK_CHILD_EXACT_IDS ||
            TASK_CHILD_ID_MARKERS.any { idName.contains(it) } ||
            TASK_CHILD_CLASS_MARKERS.any { simpleClass.contains(it) }
        ) {
            return false
        }
        return TASK_CONTAINER_MARKERS.any { idName.contains(it) || simpleClass.contains(it) }
    }

    private fun collectSubtreeHeaderProbes(
        container: AccessibilityNodeInfo,
        probes: MutableList<TouchedNodeProbe>
    ) {
        var isRoot = true
        AccessibilityTreeWalker.traverse(
            root = container,
            maxDepth = MAX_CLICK_SUBTREE_DEPTH,
            maxNodes = MAX_CLICK_SUBTREE_NODES,
            skipSensitiveNodes = true
        ) { node ->
            if (isRoot) {
                isRoot = false
                return@traverse false
            }
            val cText = safeNodeText(node)
            val cDesc = safeNodeDesc(node)
            if (cText.isBlank() && cDesc.isBlank()) return@traverse false
            val cViewId = safeNodeViewId(node)
            probes.add(
                TouchedNodeProbe(
                    text = cText,
                    contentDescription = cDesc,
                    viewId = cViewId,
                    isClickable = safeNodeClickable(node, defaultVal = false)
                )
            )
            RecentsLockGuardMatcher.isPotentialHisnAnchor(cText, cDesc)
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
