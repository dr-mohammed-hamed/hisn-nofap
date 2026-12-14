package com.drmohammed.antiporn.accessibility.guard

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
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
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

/**
 * Event-driven [HisnAccessibilityModule] that prevents unlocking/unpinning Hisn in OS Recents
 * or disabling its lock/autostart inside OEM Security Managers.
 *
 * Strictly zero-overhead outside the default launcher, SystemUI, and OEM security apps,
 * and completely inert whenever a banking app or teardown/cloak state is active.
 */
class RecentsLockGuardModule private constructor() : HisnAccessibilityModule {

    private data class EventHint(val packageName: String, val className: String, val eventType: Int, val safeText: String, val contentDesc: String)
    private data class SnapshotCollection(
        val snapshots: List<GuardNodeSnapshot>,
        val hasBackgroundWindow: Boolean,
        val traversedNodeCount: Int = 0,
        val eventHintCount: Int = 0
    )

    override val moduleId: String = MODULE_ID
    override val priority: Int = PRIORITY
    override val requirementReason: AccessibilityRequirementReason = AccessibilityRequirementReason.RECENTS_LOCK_GUARD
    override val displayNameResId: Int = R.string.feature_name_recents_lock_guard
    override val onboardingReasonResId: Int = R.string.a11y_onboarding_recents_lock_guard_desc

    @Volatile private var isEnabled: Boolean = false
    @Volatile private var appContextRef: Context? = null
    @Volatile private var cachedLauncherPackage: String? = null
    @Volatile private var lastScanElapsedMs: Long = 0L
    @Volatile private var lastReactionElapsedMs: Long = 0L
    @Volatile private var lastHisnAnchorElapsedMs: Long = 0L
    @Volatile private var pendingScanRunnable: Runnable? = null
    @Volatile private var workerThread: HandlerThread? = null
    @Volatile private var workerHandler: Handler? = null
    private val workerLock = Any()
    private val scanGeneration = AtomicLong(0L)

    @VisibleForTesting internal var scanExecutorOverride: ((Runnable) -> Unit)? = null
    @VisibleForTesting internal var keyguardLockedOverrideForTesting: Boolean? = null

    fun isGuardActive(): Boolean = isEnabled

    fun hasRecentHisnAnchor(): Boolean {
        val anchorMs = lastHisnAnchorElapsedMs
        return anchorMs > 0L && (monotonicNowMs() - anchorMs) in 0L..HISN_ANCHOR_TTL_MS
    }

    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean = policy.isRecentsLockGuardEnabled

    override fun onPolicyUpdated(policy: DevicePolicyBundle) {
        isEnabled = policy.isRecentsLockGuardEnabled
        if (!isEnabled) invalidatePendingScans()
    }

    override fun onServiceConnected(service: AccessibilityService) {
        appContextRef = service.applicationContext ?: service
    }

    override fun onServiceDisconnected() {
        invalidatePendingScans()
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
        if (!isEnabled || foregroundPackage.isNullOrBlank() || BankingAppRegistry.isAllowed(foregroundPackage)) return 0
        return if (isMonitoredPackage(foregroundPackage)) {
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        } else 0
    }

    override fun onForegroundChanged(
        service: AccessibilityService, packageName: String, className: String?,
        event: AccessibilityEvent?, alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult = inspectAndProtect(service, packageName, className, event, alreadyBlockedByHigherPriority)

    override fun onEvent(
        service: AccessibilityService, event: AccessibilityEvent, alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult =
        inspectAndProtect(service, event.packageName?.toString().orEmpty(), null, event, alreadyBlockedByHigherPriority)

    private fun isMonitoredPackage(packageName: String): Boolean {
        if (RecentsLockGuardPackages.isSecurityOrSettingsPackage(packageName)) return true
        if (RecentsLockGuardPackages.isLauncherOrRecentsPackage(packageName, packageName == cachedLauncherPackage)) return true
        val ctx = appContextRef ?: return false
        val isLauncher = isDefaultLauncherSafely(ctx, packageName)
        if (isLauncher) cachedLauncherPackage = packageName
        return isLauncher
    }

    private fun inspectAndProtect(
        service: AccessibilityService,
        fallbackPackageName: String,
        fallbackClassName: String?,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        if (!isEnabled || alreadyBlockedByHigherPriority || ProtectionTransitionGuard.isTeardownInProgress) {
            invalidatePendingScans()
            return ModuleDispatchResult.IGNORED
        }
        val appCtx = service.applicationContext ?: service
        appContextRef = appCtx
        if (isCloakedSafely(appCtx) || isKeyguardLockedSafely(appCtx)) {
            invalidatePendingScans()
            return ModuleDispatchResult.IGNORED
        }
        val ownPackageName = safeOwnPackageName(appCtx)
        val pkg = event?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: fallbackPackageName
        if (pkg.isBlank() || (ownPackageName.isNotEmpty() && pkg == ownPackageName) || BankingAppRegistry.isAllowed(pkg)) {
            invalidatePendingScans()
            return ModuleDispatchResult.IGNORED
        }
        val eventType = event?.eventType ?: AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val activeFg = HisnAccessibilityService.instance?.currentForegroundPackage
            if (!activeFg.isNullOrBlank() &&
                (activeFg == ownPackageName ||
                    (!isDefaultLauncherSafely(appCtx, activeFg) &&
                        !RecentsLockGuardPackages.isLauncherOrRecentsPackage(activeFg, false) &&
                        !RecentsLockGuardPackages.isSecurityOrSettingsPackage(activeFg)))
            ) {
                invalidatePendingScans()
                return ModuleDispatchResult.IGNORED
            }
        }
        val isLauncher = isDefaultLauncherSafely(appCtx, pkg)
        if (isLauncher) cachedLauncherPackage = pkg
        val isSecurity = RecentsLockGuardPackages.isSecurityOrSettingsPackage(pkg)
        val isLauncherOrSysUi = RecentsLockGuardPackages.isLauncherOrRecentsPackage(pkg, isLauncher)
        if (!isLauncherOrSysUi && !isSecurity) {
            invalidatePendingScans()
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) lastHisnAnchorElapsedMs = 0L
            return ModuleDispatchResult.IGNORED
        }
        val hint = EventHint(
            packageName = pkg,
            className = if (event != null) safeEventClassName(event) else fallbackClassName.orEmpty(),
            eventType = eventType,
            safeText = if (event != null) AccessibilityTreeWalker.extractSafeEventText(event) else "",
            contentDesc = if (event != null) safeEventContentDescription(event) else ""
        )
        val now = monotonicNowMs()
        val elapsedSinceLastScan = now - lastScanElapsedMs
        val delayMs = if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && elapsedSinceLastScan < SCAN_DEBOUNCE_MS) {
            (SCAN_DEBOUNCE_MS - elapsedSinceLastScan).coerceAtLeast(16L)
        } else 0L
        scheduleWorkerScan(service, hint, delayMs, now)
        return ModuleDispatchResult.OBSERVED
    }

    private fun scheduleWorkerScan(service: AccessibilityService, hint: EventHint, delayMs: Long, nowMs: Long) {
        val expectedGen = invalidatePendingScans()
        if (delayMs == 0L) lastScanElapsedMs = nowMs
        val serviceRef = WeakReference(service)
        val runnable = Runnable {
            pendingScanRunnable = null
            executeScanOnWorker(serviceRef, hint, expectedGen)
        }
        pendingScanRunnable = runnable
        scanExecutorOverride?.let { it.invoke(runnable); return }
        val handler = getOrCreateWorkerHandler() ?: return
        runCatching {
            if (delayMs > 0L) handler.postDelayed(runnable, delayMs) else handler.post(runnable)
        }.onFailure { e -> Timber.tag(TAG).d(e, "Failed scheduling Recents guard worker scan") }
    }

    private fun executeScanOnWorker(serviceRef: WeakReference<AccessibilityService>, hint: EventHint, expectedGen: Long) {
        if (scanGeneration.get() != expectedGen || !isEnabled || ProtectionTransitionGuard.isTeardownInProgress) return
        val activeService = serviceRef.get() ?: return
        val currentInstance = HisnAccessibilityService.instance
        if (currentInstance != null && currentInstance !== activeService) return

        val appCtx = appContextRef ?: activeService.applicationContext ?: activeService
        val ownPackageName = safeOwnPackageName(appCtx)
        val fgPkg = HisnAccessibilityService.instance?.currentForegroundPackage
        if (shouldAbortForCurrentState(appCtx, ownPackageName, fgPkg)) return

        val now = monotonicNowMs()
        lastScanElapsedMs = now
        val collection = collectSafeSnapshots(activeService, hint, appCtx, ownPackageName, fgPkg)
        if (collection.snapshots.isEmpty()) return

        val screenWidthPx = runCatching { appCtx.resources?.displayMetrics?.widthPixels ?: 0 }.getOrDefault(0)
        val anchorCandidates = if (collection.traversedNodeCount > 0 && collection.eventHintCount > 0) {
            collection.snapshots.drop(collection.eventHintCount)
        } else {
            collection.snapshots
        }
        if (RecentsLockGuardMatcher.containsHisnAnchor(anchorCandidates, screenWidthPx)) {
            lastHisnAnchorElapsedMs = now
        }
        val isLauncher = hint.packageName == cachedLauncherPackage || isDefaultLauncherSafely(appCtx, hint.packageName)
        val isLauncherOrSysUi = RecentsLockGuardPackages.isLauncherOrRecentsPackage(hint.packageName, isLauncher)
        val recentAnchorActive = isLauncherOrSysUi && !collection.hasBackgroundWindow && hasRecentHisnAnchor()

        val result = RecentsLockGuardMatcher.evaluate(
            hint.packageName, isLauncher, collection.snapshots, recentAnchorActive, screenWidthPx
        )
        if (!result.shouldBlock || now - lastReactionElapsedMs < REACTION_COOLDOWN_MS) return

        val latestFgPkg = HisnAccessibilityService.instance?.currentForegroundPackage
        if (scanGeneration.get() != expectedGen || !isEnabled || ProtectionTransitionGuard.isTeardownInProgress ||
            shouldAbortForCurrentState(appCtx, ownPackageName, latestFgPkg)
        ) return

        lastReactionElapsedMs = now
        val acted = try {
            activeService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) ||
                activeService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed performing global action to block Recents unlock")
            false
        }
        runCatching {
            Handler(Looper.getMainLooper()).post {
                runCatching { Toast.makeText(appCtx, R.string.recents_lock_guard_blocked_toast, Toast.LENGTH_SHORT).show() }
            }
        }
        Timber.tag(TAG).i("Blocked Recents unlock: pkg=%s type=%s signal=%s acted=%s", hint.packageName, result.matchType, result.matchedSignal, acted)
        runCatching {
            BlackBoxRecorder.recordA11y(appCtx, action = "RECENTS_LOCK_GUARD_BLOCKED", isSuccess = acted, details = "pkg=${hint.packageName}, type=${result.matchType}, signal=${result.matchedSignal}")
        }
    }

    private fun collectSafeSnapshots(
        service: AccessibilityService,
        hint: EventHint,
        appCtx: Context,
        ownPackageName: String,
        fgPkg: String?
    ): SnapshotCollection {
        val snapshots = ArrayList<GuardNodeSnapshot>(48)
        val isOwnEventHint = ownPackageName.isNotEmpty() && (hint.packageName == ownPackageName || fgPkg == ownPackageName)
        var eventHintCount = 0
        if (!isOwnEventHint && (hint.safeText.isNotBlank() || hint.contentDesc.isNotBlank())) {
            snapshots.add(GuardNodeSnapshot(hint.safeText, hint.contentDesc, className = hint.className, isInActiveWindow = true))
            eventHintCount = 1
        }
        var traversedNodes = 0
        val allWindows = try { service.windows } catch (_: Exception) { null }
        if (!allWindows.isNullOrEmpty()) {
            val candidates = allWindows.filterNotNull()
                .filter { win ->
                    val wt = safeWindowType(win)
                    wt != AccessibilityWindowInfo.TYPE_INPUT_METHOD && wt != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                }
                .sortedWith(compareByDescending<AccessibilityWindowInfo> { safeIsWindowActiveOrFocused(it) }.thenByDescending { safeWindowLayer(it) })

            val rect = Rect()
            var activeNodesUsed = 0
            for (win in candidates) {
                if (!safeIsWindowActiveOrFocused(win)) continue
                val remaining = ACTIVE_WINDOW_MAX_NODES - activeNodesUsed
                if (remaining <= 0) break
                val added = traverseWindow(win, remaining, isActiveWin = true, rect, snapshots, appCtx, ownPackageName, fgPkg)
                if (added == ABORT_SCAN) return SnapshotCollection(emptyList(), hasBackgroundWindow = false)
                activeNodesUsed += added
                traversedNodes += added
            }
            val shouldScanBackground = hint.className.contains("PopupWindow") || hint.className.contains("Menu") ||
                hint.className.contains("Dialog") || RecentsLockGuardMatcher.hasUnlockOrMenuSignal(snapshots)
            var hasBackgroundWindow = false
            if (shouldScanBackground) {
                var bgNodesUsed = 0
                for (win in candidates) {
                    if (safeIsWindowActiveOrFocused(win) || safeWindowType(win) != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val remaining = BACKGROUND_WINDOW_MAX_NODES - bgNodesUsed
                    if (remaining <= 0) break
                    val added = traverseWindow(win, remaining, isActiveWin = false, rect, snapshots, appCtx, ownPackageName, fgPkg)
                    if (added > 0) {
                        bgNodesUsed += added
                        traversedNodes += added
                        hasBackgroundWindow = true
                    }
                }
            }
            if (snapshots.isNotEmpty()) {
                return SnapshotCollection(snapshots, hasBackgroundWindow, traversedNodes, eventHintCount)
            }
        }
        val root = try { service.rootInActiveWindow } catch (_: Exception) { null }
            ?: return SnapshotCollection(snapshots, hasBackgroundWindow = false, traversedNodes, eventHintCount)
        try {
            val rootPkg = try { root.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
            if (ownPackageName.isNotEmpty() && rootPkg == ownPackageName) {
                return SnapshotCollection(emptyList(), hasBackgroundWindow = false)
            }
            if (!isRootPackageAllowedForGuard(appCtx, rootPkg, ownPackageName, fgPkg)) {
                return SnapshotCollection(snapshots, hasBackgroundWindow = false, traversedNodes, eventHintCount)
            }
            val before = snapshots.size
            traverseIntoSnapshots(root, MAX_TREE_NODES, isInActiveWindow = true, Rect(), snapshots)
            traversedNodes += (snapshots.size - before)
        } finally {
            AccessibilityTreeWalker.safeRecycle(root)
        }
        return SnapshotCollection(snapshots, hasBackgroundWindow = false, traversedNodes, eventHintCount)
    }

    private fun traverseWindow(
        win: AccessibilityWindowInfo,
        maxNodes: Int,
        isActiveWin: Boolean,
        scratchRect: Rect,
        snapshots: MutableList<GuardNodeSnapshot>,
        appCtx: Context,
        ownPackageName: String,
        fgPkg: String?
    ): Int {
        val root = try { win.root } catch (_: Exception) { null } ?: return 0
        return try {
            val rootPkg = try { root.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
            if (ownPackageName.isNotEmpty() && rootPkg == ownPackageName) {
                return if (isActiveWin) ABORT_SCAN else 0
            }
            if (!isRootPackageAllowedForGuard(appCtx, rootPkg, ownPackageName, fgPkg)) {
                return 0
            }
            val before = snapshots.size
            traverseIntoSnapshots(root, maxNodes, isActiveWin, scratchRect, snapshots)
            snapshots.size - before
        } finally { AccessibilityTreeWalker.safeRecycle(root) }
    }

    private fun traverseIntoSnapshots(root: AccessibilityNodeInfo, maxNodes: Int, isInActiveWindow: Boolean, scratchRect: Rect, out: MutableList<GuardNodeSnapshot>) {
        AccessibilityTreeWalker.traverse(root = root, maxDepth = MAX_TREE_DEPTH, maxNodes = maxNodes, skipSensitiveNodes = true) { node ->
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
                        if (scratchRect.width() > 0 && scratchRect.height() > 0) scratchRect.centerX() to scratchRect.centerY() else -1 to -1
                    } catch (_: Exception) { -1 to -1 }
                } else -1 to -1
                out.add(GuardNodeSnapshot(text, desc, viewId, className, clickable, isInActiveWindow, cx, cy))
            }
            false
        }
    }

    private fun getOrCreateWorkerHandler(): Handler? {
        workerHandler?.let { return it }
        synchronized(workerLock) {
            workerHandler?.let { return it }
            return runCatching {
                val ht = HandlerThread("HisnRecentsGuardWorker", Process.THREAD_PRIORITY_FOREGROUND)
                ht.start()
                Handler(ht.looper).also { workerThread = ht; workerHandler = it }
            }.getOrNull()
        }
    }

    private fun invalidatePendingScans(): Long {
        val gen = scanGeneration.incrementAndGet()
        val runnable = pendingScanRunnable ?: return gen
        pendingScanRunnable = null
        runCatching { workerHandler?.removeCallbacks(runnable) }
        return gen
    }

    private fun shouldAbortForCurrentState(appCtx: Context, ownPackageName: String, fgPkg: String?): Boolean {
        if (isCloakedSafely(appCtx) || isKeyguardLockedSafely(appCtx)) return true
        if (ownPackageName.isNotEmpty() && fgPkg == ownPackageName) return true
        if (BankingAppRegistry.isAllowed(fgPkg.orEmpty())) return true
        if (!fgPkg.isNullOrBlank() && !isMonitoredOrLauncher(appCtx, fgPkg)) return true
        return false
    }

    private fun isMonitoredOrLauncher(ctx: Context, pkg: String): Boolean {
        if (pkg.isBlank()) return false
        if (RecentsLockGuardPackages.isSecurityOrSettingsPackage(pkg)) return true
        val isLauncher = pkg == cachedLauncherPackage || isDefaultLauncherSafely(ctx, pkg)
        if (isLauncher) cachedLauncherPackage = pkg
        return RecentsLockGuardPackages.isLauncherOrRecentsPackage(pkg, isLauncher)
    }

    private fun isPackageAllowedForGuard(ctx: Context, pkg: String, ownPackageName: String): Boolean {
        if (ownPackageName.isNotEmpty() && pkg == ownPackageName) return false
        if (BankingAppRegistry.isAllowed(pkg)) return false
        return isMonitoredOrLauncher(ctx, pkg)
    }

    private fun isRootPackageAllowedForGuard(
        ctx: Context,
        rootPkg: String,
        ownPackageName: String,
        fgPkg: String?
    ): Boolean {
        if (rootPkg.isNotBlank()) return isPackageAllowedForGuard(ctx, rootPkg, ownPackageName)
        return !fgPkg.isNullOrBlank() &&
            (ownPackageName.isEmpty() || fgPkg != ownPackageName) &&
            isMonitoredOrLauncher(ctx, fgPkg)
    }

    private fun safeOwnPackageName(ctx: Context): String = runCatching { ctx.packageName.orEmpty() }.getOrDefault("")

    private fun isKeyguardLockedSafely(ctx: Context): Boolean =
        keyguardLockedOverrideForTesting ?: runCatching {
            (ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
        }.getOrDefault(false)

    private fun isCloakedSafely(ctx: Context): Boolean = runCatching { AccessibilitySelfActivator.isCloaked(ctx) }.getOrDefault(false)
    private fun isDefaultLauncherSafely(ctx: Context, pkg: String): Boolean = runCatching { LauncherPackageCache.isDefaultLauncher(ctx, pkg) }.getOrDefault(false)
    private fun monotonicNowMs(): Long = try { SystemClock.elapsedRealtime() } catch (_: Throwable) { System.nanoTime() / 1_000_000L }
    private fun safeEventContentDescription(event: AccessibilityEvent): String = try { if (event.isPassword) "" else event.contentDescription?.toString().orEmpty() } catch (_: Exception) { "" }
    private fun safeEventClassName(event: AccessibilityEvent): String = try { event.className?.toString().orEmpty() } catch (_: Exception) { "" }
    private fun safeWindowType(win: AccessibilityWindowInfo): Int = try { win.type } catch (_: Exception) { -1 }
    private fun safeIsWindowActiveOrFocused(win: AccessibilityWindowInfo): Boolean = try { win.isActive || win.isFocused } catch (_: Exception) { false }
    private fun safeWindowLayer(win: AccessibilityWindowInfo): Int = try { win.layer } catch (_: Exception) { 0 }

    @VisibleForTesting internal fun setCachedLauncherForTesting(launcherPkg: String?) { cachedLauncherPackage = launcherPkg }
    @VisibleForTesting internal fun setLastHisnAnchorElapsedForTesting(elapsedMs: Long) { lastHisnAnchorElapsedMs = elapsedMs }
    @VisibleForTesting internal fun currentScanGenerationForTesting(): Long = scanGeneration.get()
    @VisibleForTesting internal fun hasPendingScanForTesting(): Boolean = pendingScanRunnable != null
    @VisibleForTesting internal fun isKeyguardLockedForTesting(ctx: Context): Boolean = isKeyguardLockedSafely(ctx)

    @VisibleForTesting
    internal fun resetForTesting() {
        invalidatePendingScans()
        scanExecutorOverride = null
        keyguardLockedOverrideForTesting = null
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
        private const val ABORT_SCAN = -1

        @Volatile private var instance: RecentsLockGuardModule? = null

        fun getInstance(): RecentsLockGuardModule =
            instance ?: synchronized(this) { instance ?: RecentsLockGuardModule().also { instance = it } }
    }
}
