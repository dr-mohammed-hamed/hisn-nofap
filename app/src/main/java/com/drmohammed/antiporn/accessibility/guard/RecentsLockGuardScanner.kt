package com.drmohammed.antiporn.accessibility.guard

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.banking.BankingAppRegistry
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
    private const val MAX_OEM_SECURITY_TREE_NODES = 180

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
        isAllowedRootPackage: (String) -> Boolean,
        screenWidthPx: Int = 0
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
            val maxNodes = resolveMaxTreeNodes(effectiveRootPkg)
            collectWindowNodes(
                root = root,
                maxNodes = maxNodes,
                scratchRect = scratchRect,
                snapshots = snapshots,
                anchorsOnly = false,
                screenWidthPx = screenWidthPx
            )
            if (shouldFallbackToBackgroundWindows(isOwnHint, snapshots, screenWidthPx)) {
                val activeWindowId = try {
                    root.windowId
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading active root.windowId")
                    -1
                }
                collectBackgroundAnchorFallback(
                    service = service,
                    activeWindowId = activeWindowId,
                    ownPackageName = ownPackageName,
                    isAllowedRootPackage = isAllowedRootPackage,
                    screenWidthPx = screenWidthPx,
                    scratchRect = scratchRect,
                    snapshots = snapshots
                )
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

    @VisibleForTesting
    internal fun resolveMaxTreeNodes(effectiveRootPkg: String): Int =
        if (RecentsLockGuardPackages.OEM_SECURITY_PACKAGES.contains(effectiveRootPkg)) {
            MAX_OEM_SECURITY_TREE_NODES
        } else {
            MAX_TREE_NODES
        }

    @VisibleForTesting
    internal fun shouldFallbackToBackgroundWindows(
        isOwnHint: Boolean,
        snapshots: List<GuardNodeSnapshot>,
        screenWidthPx: Int
    ): Boolean = !isOwnHint &&
        !RecentsLockGuardMatcher.containsHisnAnchor(snapshots, screenWidthPx) &&
        RecentsLockGuardMatcher.hasUnlockOrMenuSignal(snapshots)

    @VisibleForTesting
    internal fun isBackgroundAnchorAccepted(
        text: String,
        contentDescription: String,
        centerX: Int,
        screenWidthPx: Int
    ): Boolean {
        if (screenWidthPx <= 0 || centerX < 0) return false
        if (!RecentsLockGuardMatcher.isPotentialHisnAnchor(text, contentDescription)) return false
        val probe = GuardNodeSnapshot(
            text = text,
            contentDescription = contentDescription,
            isInActiveWindow = true,
            centerX = centerX
        )
        return RecentsLockGuardMatcher.isNodeCenteredHorizontally(probe, screenWidthPx)
    }

    private fun collectBackgroundAnchorFallback(
        service: AccessibilityService,
        activeWindowId: Int,
        ownPackageName: String,
        isAllowedRootPackage: (String) -> Boolean,
        screenWidthPx: Int,
        scratchRect: Rect,
        snapshots: MutableList<GuardNodeSnapshot>
    ) {
        if (screenWidthPx <= 0) return
        val windows = try {
            service.windows
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading interactive windows for fallback anchor scan")
            return
        } ?: return
        for (window in windows) {
            if (window == null) continue
            val winType = try {
                window.type
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading window.type for fallback anchor scan")
                continue
            }
            if (winType != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val winId = try {
                window.id
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading window.id for fallback anchor scan")
                -1
            }
            if (activeWindowId != -1) {
                if (winId == activeWindowId) continue
            } else {
                val isActive = try {
                    window.isActive
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading window.isActive for fallback anchor scan")
                    true
                }
                if (isActive) continue
            }
            val winRoot = try {
                window.root
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading background window root")
                null
            } ?: continue
            try {
                val winPkg = try {
                    winRoot.packageName?.toString().orEmpty()
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading background window root.packageName")
                    ""
                }
                if (winPkg.isBlank()) continue
                if (ownPackageName.isNotEmpty() && winPkg == ownPackageName) continue
                if (BankingAppRegistry.isAllowed(winPkg)) continue
                if (RecentsLockGuardPackages.isSecurityOrSettingsPackage(winPkg)) continue
                if (!isAllowedRootPackage(winPkg)) continue
                collectWindowNodes(
                    root = winRoot,
                    maxNodes = MAX_TREE_NODES,
                    scratchRect = scratchRect,
                    snapshots = snapshots,
                    anchorsOnly = true,
                    screenWidthPx = screenWidthPx
                )
                if (RecentsLockGuardMatcher.containsHisnAnchor(snapshots, screenWidthPx)) {
                    break
                }
            } finally {
                AccessibilityTreeWalker.safeRecycle(winRoot)
            }
        }
    }

    private fun collectWindowNodes(
        root: AccessibilityNodeInfo,
        maxNodes: Int,
        scratchRect: Rect,
        snapshots: MutableList<GuardNodeSnapshot>,
        anchorsOnly: Boolean,
        screenWidthPx: Int
    ) {
        AccessibilityTreeWalker.traverse(
            root = root,
            maxDepth = MAX_TREE_DEPTH,
            maxNodes = maxNodes,
            skipSensitiveNodes = true
        ) { node ->
            val text = try { node.text?.toString().orEmpty() } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading node.text")
                ""
            }
            val desc = try { node.contentDescription?.toString().orEmpty() } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading node.contentDescription")
                ""
            }
            val viewId = try { node.viewIdResourceName.orEmpty() } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading node.viewIdResourceName")
                ""
            }
            val className = try { node.className?.toString().orEmpty() } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading node.className")
                ""
            }
            val clickable = try { node.isClickable } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading node.isClickable")
                false
            }
            val isPotentialAnchor = RecentsLockGuardMatcher.isPotentialHisnAnchor(text, desc)
            if (anchorsOnly && !isPotentialAnchor) {
                return@traverse false
            }
            if (text.isNotBlank() || desc.isNotBlank() || viewId.isNotBlank()) {
                val (cx, cy) = if (isPotentialAnchor) {
                    try {
                        scratchRect.setEmpty()
                        node.getBoundsInScreen(scratchRect)
                        if (scratchRect.width() > 0 && scratchRect.height() > 0) {
                            scratchRect.centerX() to scratchRect.centerY()
                        } else -1 to -1
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed reading node bounds")
                        -1 to -1
                    }
                } else -1 to -1
                if (anchorsOnly) {
                    if (!isBackgroundAnchorAccepted(text, desc, cx, screenWidthPx)) {
                        return@traverse false
                    }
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
                    return@traverse true
                }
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
    }
}
