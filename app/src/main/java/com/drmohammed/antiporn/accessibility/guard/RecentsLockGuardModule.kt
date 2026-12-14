package com.drmohammed.antiporn.accessibility.guard

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import java.lang.ref.WeakReference
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.core.HisnAccessibilityModule
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber

/**
 * Event-driven [HisnAccessibilityModule] that prevents unlocking/unpinning Hisn in OS Recents
 * or disabling its lock/autostart inside OEM Security Managers.
 *
 * Strictly zero-overhead outside the default launcher, SystemUI, and OEM security apps,
 * and completely inert whenever a banking app or teardown/cloak state is active.
 */
class RecentsLockGuardModule private constructor() : HisnAccessibilityModule {

    private data class SnapshotCollection(
        val snapshots: List<GuardNodeSnapshot>,
        val hasBackgroundWindow: Boolean
    )

    override val moduleId: String = MODULE_ID
    override val priority: Int = PRIORITY
    override val requirementReason: AccessibilityRequirementReason =
        AccessibilityRequirementReason.RECENTS_LOCK_GUARD
    override val displayNameResId: Int = R.string.feature_name_recents_lock_guard
    override val onboardingReasonResId: Int = R.string.a11y_onboarding_recents_lock_guard_desc

    @Volatile private var isEnabled: Boolean = false
    @Volatile private var appContextRef: Context? = null
    @Volatile private var cachedLauncherPackage: String? = null
    @Volatile private var lastScanElapsedMs: Long = 0L
    @Volatile private var lastReactionElapsedMs: Long = 0L
    @Volatile private var lastHisnAnchorElapsedMs: Long = 0L
    @Volatile private var pendingRescanRunnable: Runnable? = null

    fun isGuardActive(): Boolean = isEnabled

    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean =
        policy.isRecentsLockGuardEnabled

    override fun onPolicyUpdated(policy: DevicePolicyBundle) {
        isEnabled = policy.isRecentsLockGuardEnabled
    }

    override fun onServiceConnected(service: AccessibilityService) {
        appContextRef = service.applicationContext ?: service
    }

    override fun onServiceDisconnected() {
        cancelPendingRescan()
        cachedLauncherPackage = null
        lastScanElapsedMs = 0L
        lastReactionElapsedMs = 0L
        lastHisnAnchorElapsedMs = 0L
    }

    override fun requiredEventTypes(foregroundPackage: String?): Int {
        if (!isEnabled) return 0
        if (foregroundPackage.isNullOrBlank()) return AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (BankingAppRegistry.isAllowed(foregroundPackage)) return 0
        return if (isMonitoredPackage(foregroundPackage)) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_CLICKED
        } else 0
    }

    override fun requiredFlags(foregroundPackage: String?): Int {
        if (!isEnabled || foregroundPackage.isNullOrBlank()) return 0
        if (BankingAppRegistry.isAllowed(foregroundPackage)) return 0
        return if (isMonitoredPackage(foregroundPackage)) {
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        } else 0
    }

    override fun onForegroundChanged(
        service: AccessibilityService,
        packageName: String,
        className: String?,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult = inspectAndProtect(service, packageName, event, alreadyBlockedByHigherPriority)

    override fun onEvent(
        service: AccessibilityService,
        event: AccessibilityEvent,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult =
        inspectAndProtect(service, event.packageName?.toString().orEmpty(), event, alreadyBlockedByHigherPriority)

    private fun isMonitoredPackage(packageName: String): Boolean {
        if (RecentsLockGuardPackages.isSecurityOrSettingsPackage(packageName)) return true
        if (RecentsLockGuardPackages.isLauncherOrRecentsPackage(packageName, packageName == cachedLauncherPackage)) return true
        val ctx = appContextRef ?: return false
        val isLauncher = LauncherPackageCache.isDefaultLauncher(ctx, packageName)
        if (isLauncher) cachedLauncherPackage = packageName
        return isLauncher
    }

    private fun inspectAndProtect(
        service: AccessibilityService,
        fallbackPackageName: String,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        if (!isEnabled || alreadyBlockedByHigherPriority || ProtectionTransitionGuard.isTeardownInProgress) {
            return ModuleDispatchResult.IGNORED
        }
        val appCtx = service.applicationContext ?: service
        appContextRef = appCtx
        if (AccessibilitySelfActivator.isCloaked(appCtx)) return ModuleDispatchResult.IGNORED

        val pkg = event?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: fallbackPackageName
        if (pkg.isBlank() || BankingAppRegistry.isAllowed(pkg)) return ModuleDispatchResult.IGNORED

        val isLauncher = LauncherPackageCache.isDefaultLauncher(appCtx, pkg)
        if (isLauncher) cachedLauncherPackage = pkg
        val isSecurity = RecentsLockGuardPackages.isSecurityOrSettingsPackage(pkg)
        val isLauncherOrSysUi = RecentsLockGuardPackages.isLauncherOrRecentsPackage(pkg, isLauncher)
        if (!isLauncherOrSysUi && !isSecurity) {
            if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                lastHisnAnchorElapsedMs = 0L
            }
            return ModuleDispatchResult.IGNORED
        }

        val isContentChangeOnly = event?.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        val now = SystemClock.elapsedRealtime()
        val elapsedSinceLastScan = now - lastScanElapsedMs
        if (isContentChangeOnly && elapsedSinceLastScan < SCAN_DEBOUNCE_MS) {
            scheduleTrailingRescan(service, pkg, (SCAN_DEBOUNCE_MS - elapsedSinceLastScan).coerceAtLeast(16L))
            return ModuleDispatchResult.OBSERVED
        }
        cancelPendingRescan()
        lastScanElapsedMs = now

        val collection = collectSafeSnapshots(service, event)
        if (collection.snapshots.isEmpty()) return ModuleDispatchResult.OBSERVED

        val screenWidthPx = try {
            appCtx.resources?.displayMetrics?.widthPixels ?: 0
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading displayMetrics.widthPixels")
            0
        }
        if (RecentsLockGuardMatcher.containsHisnAnchor(collection.snapshots, screenWidthPx)) {
            lastHisnAnchorElapsedMs = now
        }
        val recentAnchorActive = isLauncherOrSysUi &&
            !collection.hasBackgroundWindow &&
            lastHisnAnchorElapsedMs > 0L &&
            (now - lastHisnAnchorElapsedMs) in 0L..HISN_ANCHOR_TTL_MS

        val result = RecentsLockGuardMatcher.evaluate(
            packageName = pkg,
            isDefaultLauncher = isLauncher,
            nodes = collection.snapshots,
            recentHisnAnchorActive = recentAnchorActive,
            screenWidthPx = screenWidthPx
        )
        if (!result.shouldBlock) return ModuleDispatchResult.OBSERVED

        if (now - lastReactionElapsedMs < REACTION_COOLDOWN_MS) return ModuleDispatchResult.ACTION_TAKEN
        lastReactionElapsedMs = now

        val acted = try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) ||
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed performing global action to block Recents unlock")
            false
        }
        runCatching {
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    Toast.makeText(appCtx, R.string.recents_lock_guard_blocked_toast, Toast.LENGTH_SHORT).show()
                }.onFailure { e -> Timber.tag(TAG).d(e, "Failed posting Recents Lock Guard toast") }
            }
        }.onFailure { e -> Timber.tag(TAG).d(e, "Failed scheduling Recents Lock Guard toast") }
        Timber.tag(TAG).i(
            "Blocked Recents unlock attempt: pkg=%s type=%s signal=%s acted=%s",
            pkg, result.matchType, result.matchedSignal, acted
        )
        runCatching {
            BlackBoxRecorder.recordA11y(
                appCtx,
                action = "RECENTS_LOCK_GUARD_BLOCKED",
                isSuccess = acted,
                details = "pkg=$pkg, type=${result.matchType}, signal=${result.matchedSignal}"
            )
        }.onFailure { e -> Timber.tag(TAG).d(e, "Failed recording BlackBox A11y event") }
        return ModuleDispatchResult.ACTION_TAKEN
    }

    private fun collectSafeSnapshots(
        service: AccessibilityService,
        event: AccessibilityEvent?
    ): SnapshotCollection {
        val snapshots = ArrayList<GuardNodeSnapshot>(48)
        if (event != null) {
            val safeEventText = AccessibilityTreeWalker.extractSafeEventText(event)
            val eventDesc = try {
                if (event.isPassword) "" else event.contentDescription?.toString().orEmpty()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading event contentDescription")
                ""
            }
            val eventClass = try {
                event.className?.toString().orEmpty()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading event className")
                ""
            }
            if (safeEventText.isNotBlank() || eventDesc.isNotBlank()) {
                snapshots.add(
                    GuardNodeSnapshot(
                        text = safeEventText,
                        contentDescription = eventDesc,
                        className = eventClass,
                        isInActiveWindow = true
                    )
                )
            }
        }

        val allWindows = try {
            service.windows
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading interactive windows in RecentsLockGuardModule")
            null
        }

        if (!allWindows.isNullOrEmpty()) {
            val candidates = allWindows
                .filterNotNull()
                .filter { win ->
                    val winType = safeWindowType(win)
                    winType != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                        winType != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                }
                .sortedWith(
                    compareByDescending<AccessibilityWindowInfo> { safeIsWindowActiveOrFocused(it) }
                        .thenByDescending { safeWindowLayer(it) }
                )

            var activeNodesUsed = 0
            var backgroundNodesUsed = 0
            var hasBackgroundWindow = false
            val rect = Rect()

            for (win in candidates) {
                val isActiveWin = safeIsWindowActiveOrFocused(win)
                val winType = safeWindowType(win)
                if (winType == AccessibilityWindowInfo.TYPE_SYSTEM && !isActiveWin) continue

                val remaining = if (isActiveWin) ACTIVE_WINDOW_MAX_NODES - activeNodesUsed
                else BACKGROUND_WINDOW_MAX_NODES - backgroundNodesUsed
                if (remaining <= 0) continue

                val root = try { win.root } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading window root in RecentsLockGuardModule")
                    null
                } ?: continue

                try {
                    val beforeSize = snapshots.size
                    traverseIntoSnapshots(root, remaining, isActiveWin, rect, snapshots)
                    val added = snapshots.size - beforeSize
                    if (isActiveWin) {
                        activeNodesUsed += added
                    } else if (added > 0 && winType == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        backgroundNodesUsed += added
                        hasBackgroundWindow = true
                    }
                } finally {
                    AccessibilityTreeWalker.safeRecycle(root)
                }
            }
            if (snapshots.isNotEmpty()) return SnapshotCollection(snapshots, hasBackgroundWindow)
        }

        val root = try { service.rootInActiveWindow } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading rootInActiveWindow in RecentsLockGuardModule")
            null
        } ?: return SnapshotCollection(snapshots, hasBackgroundWindow = false)

        try {
            traverseIntoSnapshots(root, MAX_TREE_NODES, isInActiveWindow = true, Rect(), snapshots)
        } finally {
            AccessibilityTreeWalker.safeRecycle(root)
        }
        return SnapshotCollection(snapshots, hasBackgroundWindow = false)
    }

    private fun traverseIntoSnapshots(
        root: AccessibilityNodeInfo,
        maxNodes: Int,
        isInActiveWindow: Boolean,
        scratchRect: Rect,
        out: MutableList<GuardNodeSnapshot>
    ) {
        AccessibilityTreeWalker.traverse(
            root = root,
            maxDepth = MAX_TREE_DEPTH,
            maxNodes = maxNodes,
            skipSensitiveNodes = true
        ) { node ->
            val text = try { node.text?.toString().orEmpty() } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading node text")
                ""
            }
            val desc = try { node.contentDescription?.toString().orEmpty() } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading node contentDescription")
                ""
            }
            val viewId = try { node.viewIdResourceName.orEmpty() } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading node viewIdResourceName")
                ""
            }
            val className = try { node.className?.toString().orEmpty() } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading node className")
                ""
            }
            val clickable = try { node.isClickable } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading node isClickable")
                false
            }
            if (text.isNotBlank() || desc.isNotBlank() || viewId.isNotBlank()) {
                val (cx, cy) = try {
                    scratchRect.setEmpty()
                    node.getBoundsInScreen(scratchRect)
                    if (scratchRect.width() > 0 && scratchRect.height() > 0) {
                        scratchRect.centerX() to scratchRect.centerY()
                    } else -1 to -1
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading node bounds")
                    -1 to -1
                }
                out.add(
                    GuardNodeSnapshot(
                        text = text,
                        contentDescription = desc,
                        viewIdResourceName = viewId,
                        className = className,
                        isClickable = clickable,
                        isInActiveWindow = isInActiveWindow,
                        centerX = cx,
                        centerY = cy
                    )
                )
            }
            false
        }
    }

    private fun safeWindowType(win: AccessibilityWindowInfo): Int = try {
        win.type
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading window type")
        -1
    }

    private fun safeIsWindowActiveOrFocused(win: AccessibilityWindowInfo): Boolean = try {
        win.isActive || win.isFocused
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading window active/focused state")
        false
    }

    private fun safeWindowLayer(win: AccessibilityWindowInfo): Int = try {
        win.layer
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading window layer")
        0
    }

    private fun scheduleTrailingRescan(service: AccessibilityService, pkg: String, delayMs: Long) {
        runCatching {
            val handler = Handler(Looper.getMainLooper())
            pendingRescanRunnable?.let { handler.removeCallbacks(it) }
            val serviceRef = WeakReference(service)
            val runnable = Runnable {
                pendingRescanRunnable = null
                val activeService = serviceRef.get() ?: return@Runnable
                if (isEnabled) {
                    inspectAndProtect(activeService, pkg, event = null, alreadyBlockedByHigherPriority = false)
                }
            }
            pendingRescanRunnable = runnable
            handler.postDelayed(runnable, delayMs)
        }.onFailure { e -> Timber.tag(TAG).d(e, "Failed scheduling trailing Recents rescan") }
    }

    private fun cancelPendingRescan() {
        val runnable = pendingRescanRunnable ?: return
        pendingRescanRunnable = null
        runCatching {
            Handler(Looper.getMainLooper()).removeCallbacks(runnable)
        }.onFailure { e -> Timber.tag(TAG).d(e, "Failed cancelling trailing Recents rescan") }
    }

    @VisibleForTesting
    internal fun setCachedLauncherForTesting(launcherPkg: String?) {
        cachedLauncherPackage = launcherPkg
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        cancelPendingRescan()
        isEnabled = false
        appContextRef = null
        cachedLauncherPackage = null
        lastScanElapsedMs = 0L
        lastReactionElapsedMs = 0L
        lastHisnAnchorElapsedMs = 0L
    }

    companion object {
        private const val TAG = "AntiPorn_RecentsGuard"
        const val MODULE_ID = "recents_lock_guard"
        const val PRIORITY = 15
        private const val SCAN_DEBOUNCE_MS = 150L
        private const val REACTION_COOLDOWN_MS = 800L
        private const val HISN_ANCHOR_TTL_MS = 2_500L
        private const val MAX_TREE_DEPTH = 8
        private const val MAX_TREE_NODES = 90
        private const val ACTIVE_WINDOW_MAX_NODES = 60
        private const val BACKGROUND_WINDOW_MAX_NODES = 60

        @Volatile
        private var instance: RecentsLockGuardModule? = null

        fun getInstance(): RecentsLockGuardModule =
            instance ?: synchronized(this) {
                instance ?: RecentsLockGuardModule().also { instance = it }
            }
    }
}
