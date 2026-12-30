package com.drmohammed.antiporn.accessibility.guard

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.core.A11yWindowStateHandler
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
    val isOverlayWindow: Boolean = false,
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
    private const val MAX_TREE_DEPTH = 14
    private const val MAX_TREE_NODES = 200
    private const val MAX_OEM_SECURITY_TREE_NODES = 240
    private const val MAX_SECONDARY_WINDOW_NODES = 80

    fun collectActiveWindowSnapshots(
        service: AccessibilityService,
        hint: ScanEventHint,
        ownPackageName: String,
        isAllowedRootPackage: (String) -> Boolean,
        screenWidthPx: Int = 0,
        suppressBackgroundAnchorFallback: Boolean = false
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
            val rootPkg = safePkg(root)
            if (ownPackageName.isNotEmpty() && rootPkg == ownPackageName) {
                return ScanSnapshotResult(emptyList(), rootPkg, 0, 0, abortedForOwnPackage = true)
            }
            val effectiveRootPkg = rootPkg.ifBlank { hint.packageName }
            if (effectiveRootPkg.isBlank() || !isAllowedRootPackage(effectiveRootPkg)) {
                return ScanSnapshotResult(emptyList(), rootPkg, 0, 0)
            }
            val before = snapshots.size
            val scratchRect = Rect()
            collectWindowNodes(
                root = root,
                maxNodes = resolveMaxTreeNodes(effectiveRootPkg),
                scratchRect = scratchRect,
                snapshots = snapshots,
                anchorsOnly = false,
                screenWidthPx = screenWidthPx
            )
            if (!RecentsLockGuardPackages.isSecurityOrSettingsPackage(effectiveRootPkg) &&
                shouldScanSecondaryWindows(isOwnHint, snapshots, screenWidthPx, suppressBackgroundAnchorFallback)
            ) {
                val activeWindowId = safeRootWindowId(root)
                collectSecondaryWindows(
                    service = service,
                    activeWindowId = activeWindowId,
                    ownPackageName = ownPackageName,
                    isAllowedRootPackage = isAllowedRootPackage,
                    screenWidthPx = screenWidthPx,
                    suppressBackgroundAnchorFallback = suppressBackgroundAnchorFallback,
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
    internal fun shouldScanSecondaryWindows(
        isOwnHint: Boolean,
        snapshots: List<GuardNodeSnapshot>,
        screenWidthPx: Int,
        suppressBackgroundAnchorFallback: Boolean = false
    ): Boolean = !isOwnHint && (
        !RecentsLockGuardMatcher.hasUnlockOrMenuSignal(snapshots) ||
            (!suppressBackgroundAnchorFallback && !RecentsLockGuardMatcher.containsHisnAnchor(snapshots, screenWidthPx))
        )

    @VisibleForTesting
    internal fun isBackgroundAnchorAccepted(
        text: String,
        contentDescription: String,
        centerX: Int,
        screenWidthPx: Int,
        left: Int = -1,
        right: Int = -1
    ): Boolean {
        if (screenWidthPx <= 0 || centerX < 0) return false
        if (!RecentsLockGuardMatcher.isPotentialHisnAnchor(text, contentDescription)) return false
        val probe = GuardNodeSnapshot(
            text = text,
            contentDescription = contentDescription,
            isInActiveWindow = true,
            centerX = centerX,
            left = left,
            right = right
        )
        return RecentsLockGuardMatcher.isNodeCenteredHorizontally(probe, screenWidthPx)
    }

    private fun collectSecondaryWindows(
        service: AccessibilityService,
        activeWindowId: Int,
        ownPackageName: String,
        isAllowedRootPackage: (String) -> Boolean,
        screenWidthPx: Int,
        suppressBackgroundAnchorFallback: Boolean,
        scratchRect: Rect,
        snapshots: MutableList<GuardNodeSnapshot>
    ) {
        val windows = try {
            service.windows
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading interactive windows for secondary scan")
            return
        } ?: return

        for (window in windows) {
            if (window == null) continue
            val winType = try { window.type } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading window.type"); continue
            }
            if (winType != AccessibilityWindowInfo.TYPE_APPLICATION &&
                winType != AccessibilityWindowInfo.TYPE_SYSTEM
            ) continue
            if (isSameAsActiveWindow(window, activeWindowId)) continue

            val winRoot = try { window.root } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading secondary window root"); null
            } ?: continue
            try {
                val winPkg = safePkg(winRoot)
                if (winPkg.isBlank()) continue
                if (ownPackageName.isNotEmpty() && winPkg == ownPackageName) continue
                if (BankingAppRegistry.isAllowed(winPkg)) continue
                if (RecentsLockGuardPackages.isSecurityOrSettingsPackage(winPkg)) continue
                if (!isAllowedRootPackage(winPkg)) continue

                val winClass = safeClass(winRoot)
                if (winPkg == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE &&
                    A11yWindowStateHandler.isSystemUiShadeOrKeyguard(winClass)
                ) continue

                val hasUnlock = RecentsLockGuardMatcher.hasUnlockOrMenuSignal(snapshots)
                val hasAnchor = RecentsLockGuardMatcher.containsHisnAnchor(snapshots, screenWidthPx)
                if (hasUnlock && hasAnchor) break

                if (hasUnlock && !hasAnchor) {
                    if (suppressBackgroundAnchorFallback || screenWidthPx <= 0 || winType != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val candidateNodes = ArrayList<GuardNodeSnapshot>(32)
                    collectWindowNodes(
                        root = winRoot,
                        maxNodes = MAX_TREE_NODES,
                        scratchRect = scratchRect,
                        snapshots = candidateNodes,
                        anchorsOnly = false,
                        screenWidthPx = screenWidthPx
                    )
                    if (RecentsLockGuardMatcher.isRecentsOrPopupContext(winPkg, winClass, candidateNodes)) {
                        for (candidate in candidateNodes) {
                            if (isBackgroundAnchorAccepted(
                                    text = candidate.text,
                                    contentDescription = candidate.contentDescription,
                                    centerX = candidate.centerX,
                                    screenWidthPx = screenWidthPx,
                                    left = candidate.left,
                                    right = candidate.right
                                )
                            ) {
                                snapshots.add(candidate)
                                break
                            }
                        }
                    }
                } else if (!hasUnlock) {
                    val candidateNodes = ArrayList<GuardNodeSnapshot>(32)
                    collectWindowNodes(
                        root = winRoot,
                        maxNodes = MAX_SECONDARY_WINDOW_NODES,
                        scratchRect = scratchRect,
                        snapshots = candidateNodes,
                        anchorsOnly = false,
                        screenWidthPx = screenWidthPx
                    )
                    val isMenuOrRecentsWindow =
                        RecentsLockGuardMatcher.hasUnlockOrMenuSignal(candidateNodes) ||
                            (winPkg != RecentsLockGuardPackages.SYSTEM_UI_PACKAGE &&
                                RecentsLockGuardMatcher.isRecentsOrPopupContext(winPkg, winClass, candidateNodes))
                    if (isMenuOrRecentsWindow) {
                        snapshots.addAll(candidateNodes)
                    }
                }
                if (RecentsLockGuardMatcher.hasUnlockOrMenuSignal(snapshots) &&
                    RecentsLockGuardMatcher.containsHisnAnchor(snapshots, screenWidthPx)
                ) {
                    break
                }
            } finally {
                AccessibilityTreeWalker.safeRecycle(winRoot)
            }
        }
    }

    private fun isSameAsActiveWindow(window: AccessibilityWindowInfo, activeWindowId: Int): Boolean =
        if (activeWindowId != -1) {
            try { window.id == activeWindowId } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading window.id"); true
            }
        } else {
            try { window.isActive } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading window.isActive"); true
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
            val text = safeText(node)
            val desc = safeDesc(node)
            val isPotentialAnchor = RecentsLockGuardMatcher.isPotentialHisnAnchor(text, desc)
            if (anchorsOnly && !isPotentialAnchor) return@traverse false
            val viewId = safeViewId(node)
            if (text.isBlank() && desc.isBlank() && viewId.isBlank()) return@traverse false
            val className = safeClass(node)
            val clickable = safeClickable(node)

            var cx = -1
            var cy = -1
            var left = -1
            var right = -1
            if (isPotentialAnchor) {
                try {
                    scratchRect.setEmpty()
                    node.getBoundsInScreen(scratchRect)
                    if (scratchRect.width() > 0 && scratchRect.height() > 0) {
                        cx = scratchRect.centerX()
                        cy = scratchRect.centerY()
                        left = scratchRect.left
                        right = scratchRect.right
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading node bounds")
                }
            }
            if (anchorsOnly && !isBackgroundAnchorAccepted(text, desc, cx, screenWidthPx, left, right)) {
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
                    centerY = cy,
                    left = left,
                    right = right
                )
            )
            anchorsOnly
        }
    }

    private fun safeRootWindowId(node: AccessibilityNodeInfo): Int = try {
        node.windowId
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading active root.windowId"); -1
    }

    private fun safePkg(node: AccessibilityNodeInfo): String = try {
        node.packageName?.toString().orEmpty()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading node.packageName"); ""
    }

    private fun safeText(node: AccessibilityNodeInfo): String = try {
        node.text?.toString().orEmpty()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading node.text"); ""
    }

    private fun safeDesc(node: AccessibilityNodeInfo): String = try {
        node.contentDescription?.toString().orEmpty()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading node.contentDescription"); ""
    }

    private fun safeViewId(node: AccessibilityNodeInfo): String = try {
        node.viewIdResourceName.orEmpty()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading node.viewIdResourceName"); ""
    }

    private fun safeClass(node: AccessibilityNodeInfo): String = try {
        node.className?.toString().orEmpty()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading node.className"); ""
    }

    private fun safeClickable(node: AccessibilityNodeInfo): Boolean = try {
        node.isClickable
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading node.isClickable"); false
    }
}
