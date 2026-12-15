package com.drmohammed.antiporn.accessibility.guard

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import timber.log.Timber

internal data class ScanEventHint(
    val packageName: String,
    val className: String,
    val eventType: Int,
    val safeText: String,
    val contentDesc: String,
    val clickedNodeSnapshot: GuardNodeSnapshot? = null,
    val isClickCarryover: Boolean = false,
    val isFollowUpScan: Boolean = false,
    val remainingFollowUpDelaysMs: List<Long> = emptyList()
) {
    val isClickEvent: Boolean
        get() = !isFollowUpScan && (
            isClickCarryover ||
                eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
            )
}

internal data class ScanSnapshotResult(
    val snapshots: List<GuardNodeSnapshot>,
    val rootPackageName: String,
    val traversedNodeCount: Int,
    val eventHintCount: Int,
    val abortedForOwnPackage: Boolean = false
)

internal object RecentsLockGuardScanner {
    private const val TAG = "AntiPorn_RecentsScanner"
    private const val MAX_TREE_DEPTH = 8
    private const val MAX_TREE_NODES = 80

    fun extractClickedNodeSnapshot(event: AccessibilityEvent?): GuardNodeSnapshot? {
        if (event == null || event.isPassword) return null
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_VIEW_CLICKED &&
            type != AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
        ) return null
        val source = try {
            event.source
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading clicked event source")
            null
        } ?: return null
        return try {
            if (AccessibilityTreeWalker.isSensitiveInputNode(source)) return null
            val text = try { source.text?.toString().orEmpty() } catch (e: Exception) { Timber.tag(TAG).d(e, "Failed reading source text"); "" }
            val desc = try { source.contentDescription?.toString().orEmpty() } catch (e: Exception) { Timber.tag(TAG).d(e, "Failed reading source desc"); "" }
            val viewId = try { source.viewIdResourceName.orEmpty() } catch (e: Exception) { Timber.tag(TAG).d(e, "Failed reading source viewId"); "" }
            val className = try { source.className?.toString().orEmpty() } catch (e: Exception) { Timber.tag(TAG).d(e, "Failed reading source className"); "" }
            val clickable = try { source.isClickable } catch (e: Exception) { Timber.tag(TAG).d(e, "Failed reading source isClickable"); true }
            if (text.isBlank() && desc.isBlank() && viewId.isBlank()) return null
            GuardNodeSnapshot(
                text = text,
                contentDescription = desc,
                viewIdResourceName = viewId,
                className = className,
                isClickable = clickable,
                isInActiveWindow = true
            )
        } finally {
            AccessibilityTreeWalker.safeRecycle(source)
        }
    }

    fun collectActiveWindowSnapshots(
        service: AccessibilityService,
        hint: ScanEventHint,
        ownPackageName: String,
        isAllowedRootPackage: (String) -> Boolean
    ): ScanSnapshotResult {
        val snapshots = ArrayList<GuardNodeSnapshot>(32)
        var eventHintCount = 0
        val isOwnHint = ownPackageName.isNotEmpty() && hint.packageName == ownPackageName
        if (!isOwnHint) {
            hint.clickedNodeSnapshot?.let {
                snapshots.add(it)
                eventHintCount++
            }
            if (hint.safeText.isNotBlank() || hint.contentDesc.isNotBlank()) {
                snapshots.add(
                    GuardNodeSnapshot(
                        text = hint.safeText,
                        contentDescription = hint.contentDesc,
                        className = hint.className,
                        isClickable = hint.isClickEvent,
                        isInActiveWindow = true
                    )
                )
                eventHintCount++
            }
        }

        val root = try {
            service.rootInActiveWindow
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading rootInActiveWindow")
            null
        } ?: return if (!isOwnHint && snapshots.isNotEmpty() && isAllowedRootPackage(hint.packageName)) {
            ScanSnapshotResult(snapshots, hint.packageName, 0, eventHintCount)
        } else {
            ScanSnapshotResult(emptyList(), "", 0, 0)
        }
        return try {
            val rootPkg = try { root.packageName?.toString().orEmpty() } catch (e: Exception) { Timber.tag(TAG).d(e, "Failed reading root packageName"); "" }
            if (ownPackageName.isNotEmpty() && rootPkg == ownPackageName) {
                return ScanSnapshotResult(emptyList(), rootPkg, 0, 0, abortedForOwnPackage = true)
            }
            val effectiveRootPkg = rootPkg.ifBlank { hint.packageName }
            if (effectiveRootPkg.isBlank() || !isAllowedRootPackage(effectiveRootPkg)) {
                return ScanSnapshotResult(emptyList(), rootPkg, 0, 0)
            }
            val before = snapshots.size
            val scratchRect = Rect()
            AccessibilityTreeWalker.traverse(
                root = root,
                maxDepth = MAX_TREE_DEPTH,
                maxNodes = MAX_TREE_NODES,
                skipSensitiveNodes = true
            ) { node ->
                val text = try { node.text?.toString().orEmpty() } catch (_: Exception) { "" }
                val desc = try { node.contentDescription?.toString().orEmpty() } catch (_: Exception) { "" }
                val viewId = try { node.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
                val className = try { node.className?.toString().orEmpty() } catch (_: Exception) { "" }
                val clickable = try { node.isClickable } catch (_: Exception) { false }
                if (text.isNotBlank() || desc.isNotBlank() || viewId.isNotBlank()) {
                    val (cx, cy) = if (RecentsLockGuardMatcher.isPotentialHisnAnchor(text, desc)) {
                        try {
                            scratchRect.setEmpty()
                            node.getBoundsInScreen(scratchRect)
                            if (scratchRect.width() > 0 && scratchRect.height() > 0) {
                                scratchRect.centerX() to scratchRect.centerY()
                            } else -1 to -1
                        } catch (_: Exception) { -1 to -1 }
                    } else -1 to -1
                    snapshots.add(
                        GuardNodeSnapshot(
                            text = text,
                            contentDescription = desc,
                            viewIdResourceName = viewId,
                            className = className,
                            isClickable = clickable,
                            isInActiveWindow = true,
                            centerX = cx,
                            centerY = cy
                        )
                    )
                }
                false
            }
            ScanSnapshotResult(
                snapshots = snapshots,
                rootPackageName = rootPkg,
                traversedNodeCount = snapshots.size - before,
                eventHintCount = eventHintCount
            )
        } finally {
            AccessibilityTreeWalker.safeRecycle(root)
        }
    }
}
