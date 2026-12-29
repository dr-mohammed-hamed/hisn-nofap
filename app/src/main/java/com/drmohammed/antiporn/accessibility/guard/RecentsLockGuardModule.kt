package com.drmohammed.antiporn.accessibility.guard

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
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

    override val moduleId: String = MODULE_ID
    override val priority: Int = PRIORITY
    override val requirementReason: AccessibilityRequirementReason = AccessibilityRequirementReason.RECENTS_LOCK_GUARD
    override val displayNameResId: Int = R.string.feature_name_recents_lock_guard
    override val onboardingReasonResId: Int = R.string.a11y_onboarding_recents_lock_guard_desc

    @Volatile private var isEnabled: Boolean = false
    @Volatile private var appContextRef: Context? = null
    @Volatile private var cachedLauncher: Pair<String, Long>? = null
    @Volatile private var lastReactionElapsedMs: Long = 0L
    private val anchorTracker = RecentsLockGuardAnchorTracker()
    @Volatile private var pendingScanIsContentChange: Boolean = false
    private var inFlightHighPriorityScans: Int = 0
    private var inFlightContentChangeScans: Int = 0
    @Volatile private var lastLauncherContentEnqueueMs: Long = 0L
    @Volatile private var lastClickElapsedMs: Long = 0L
    @Volatile private var lastClickedSnapshot: GuardNodeSnapshot? = null
    @Volatile private var pendingScanRunnable: Runnable? = null
    @Volatile private var workerThread: HandlerThread? = null
    @Volatile private var workerHandler: Handler? = null
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val workerLock = Any()
    private val scanGeneration = AtomicLong(0L)

    @VisibleForTesting internal var scanExecutorOverride: ((Runnable) -> Unit)? = null
    @VisibleForTesting internal var keyguardLockedOverrideForTesting: Boolean? = null

    fun isGuardActive(): Boolean = isEnabled

    fun hasRecentHisnAnchor(): Boolean = anchorTracker.hasRecentHisnAnchor(monotonicNowMs())

    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean = policy.isRecentsLockGuardEnabled

    override fun onPolicyUpdated(policy: DevicePolicyBundle) {
        isEnabled = policy.isRecentsLockGuardEnabled
        if (!isEnabled) {
            invalidatePendingScans(resetContentDebounce = true)
            cachedLauncher = null
            anchorTracker.clearAll()
            lastClickElapsedMs = 0L
            lastClickedSnapshot = null
        }
    }

    override fun onServiceConnected(service: AccessibilityService) {
        appContextRef = service.applicationContext ?: service
    }

    override fun onServiceDisconnected() {
        invalidatePendingScans(resetContentDebounce = true)
        appContextRef = null
        cachedLauncher = null
        lastReactionElapsedMs = 0L
        anchorTracker.clearAll()
        lastClickElapsedMs = 0L
        lastClickedSnapshot = null
    }

    override fun requiredEventTypes(foregroundPackage: String?): Int {
        if (!isEnabled) return 0
        if (foregroundPackage.isNullOrBlank()) return AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (BankingAppRegistry.isAllowed(foregroundPackage)) return 0
        val baseMask = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_VIEW_CLICKED or
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or
            AccessibilityEvent.TYPE_VIEW_SCROLLED
        if (RecentsLockGuardPackages.isSecurityOrSettingsPackage(foregroundPackage)) {
            return baseMask
        }
        if (isLauncherOrRecentsMonitored(foregroundPackage)) {
            return baseMask or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        }
        return 0
    }

    override fun requiredFlags(foregroundPackage: String?): Int {
        if (!isEnabled || foregroundPackage.isNullOrBlank() || BankingAppRegistry.isAllowed(foregroundPackage)) return 0
        return if (isMonitoredPackage(foregroundPackage)) {
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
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

    private fun isMonitoredPackage(packageName: String): Boolean =
        RecentsLockGuardPackages.isSecurityOrSettingsPackage(packageName) ||
            isLauncherOrRecentsMonitored(packageName)

    private fun isLauncherOrRecentsMonitored(packageName: String): Boolean {
        if (RecentsLockGuardPackages.isLauncherOrRecentsPackage(packageName, isCachedLauncherValid(packageName))) {
            return true
        }
        val ctx = appContextRef ?: return false
        val isLauncher = isDefaultLauncherSafely(ctx, packageName)
        if (isLauncher) {
            cachedLauncher = packageName to monotonicNowMs()
        }
        return isLauncher
    }

    fun isLauncherContentChangeTarget(context: Context, packageName: String): Boolean {
        if (!isEnabled || packageName.isBlank()) return false
        if (BankingAppRegistry.isAllowed(packageName)) return false
        if (RecentsLockGuardPackages.isSecurityOrSettingsPackage(packageName)) return false
        val appCtx = appContextRef ?: (context.applicationContext ?: context).also { appContextRef = it }
        val ownPkg = safeOwnPackageName(appCtx)
        if (ownPkg.isNotEmpty() && packageName == ownPkg) return false
        return isLauncherOrRecentsMonitored(packageName)
    }

    fun onLauncherContentChanged(
        service: AccessibilityService,
        packageName: String,
        className: String?,
        event: AccessibilityEvent
    ) {
        if (!isEnabled || ProtectionTransitionGuard.isTeardownInProgress) return
        val isPassword = try {
            event.isPassword
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading event.isPassword on launcher content change")
            return
        }
        if (isPassword) return
        val changeTypes = try {
            event.contentChangeTypes
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading contentChangeTypes on launcher content change")
            return
        }
        dispatchLauncherContentChangeInternal(service, packageName, className, changeTypes)
    }

    private fun dispatchLauncherContentChangeInternal(
        service: AccessibilityService,
        packageName: String,
        className: String?,
        changeTypes: Int
    ) {
        if (!isEnabled || ProtectionTransitionGuard.isTeardownInProgress) return
        if (packageName == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE &&
            com.drmohammed.antiporn.accessibility.core.A11yWindowStateHandler.isSystemUiShadeOrKeyguard(className.orEmpty())
        ) {
            return
        }
        val activeFg = HisnAccessibilityService.instance?.currentForegroundPackage
        if (!activeFg.isNullOrBlank() && !isLauncherOrRecentsMonitored(activeFg)) {
            return
        }
        if (changeTypes != 0 &&
            (changeTypes and (AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE or
                AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED)) == 0
        ) {
            return
        }
        val now = monotonicNowMs()
        if (lastLauncherContentEnqueueMs > 0L &&
            (now - lastLauncherContentEnqueueMs) in 0L until LAUNCHER_CONTENT_DEBOUNCE_MS
        ) {
            return
        }
        val appCtx = appContextRef ?: (service.applicationContext ?: service).also { appContextRef = it }
        if (isCloakedSafely(appCtx) || isKeyguardLockedSafely(appCtx)) return
        val hint = ScanEventHint(
            packageName = packageName,
            className = className.orEmpty(),
            eventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            safeText = "",
            contentDesc = ""
        )
        if (scheduleWorkerScan(service, hint, LAUNCHER_CONTENT_DEBOUNCE_MS, isContentChange = true)) {
            lastLauncherContentEnqueueMs = now
        }
    }

    private fun isCachedLauncherValid(packageName: String): Boolean {
        val entry = cachedLauncher ?: return false
        if (entry.first != packageName) return false
        return entry.second == 0L || (monotonicNowMs() - entry.second) in 0L..LAUNCHER_CACHE_TTL_MS
    }

    private fun inspectAndProtect(
        service: AccessibilityService,
        fallbackPackageName: String,
        fallbackClassName: String?,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean,
        eventTypeOverride: Int? = null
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
            anchorTracker.clearAll()
            lastClickElapsedMs = 0L
            lastClickedSnapshot = null
            return ModuleDispatchResult.IGNORED
        }
        val eventType = eventTypeOverride ?: event?.eventType ?: AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val activeFg = HisnAccessibilityService.instance?.currentForegroundPackage
            if (!activeFg.isNullOrBlank() &&
                ((ownPackageName.isNotEmpty() && activeFg == ownPackageName) ||
                    BankingAppRegistry.isAllowed(activeFg))
            ) {
                invalidatePendingScans()
                return ModuleDispatchResult.IGNORED
            }
        }
        val eventClass = if (event != null) safeEventClassName(event) else fallbackClassName.orEmpty()
        if (pkg == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE &&
            com.drmohammed.antiporn.accessibility.core.A11yWindowStateHandler.isSystemUiShadeOrKeyguard(eventClass)
        ) {
            return ModuleDispatchResult.IGNORED
        }
        val isLauncher = isDefaultLauncherSafely(appCtx, pkg)
        if (isLauncher) {
            cachedLauncher = pkg to monotonicNowMs()
        }
        val isSecurity = RecentsLockGuardPackages.isSecurityOrSettingsPackage(pkg)
        val isLauncherOrSysUi = RecentsLockGuardPackages.isLauncherOrRecentsPackage(pkg, isLauncher)
        if (!isLauncherOrSysUi && !isSecurity) {
            invalidatePendingScans(resetContentDebounce = true)
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                anchorTracker.clearAll()
                lastClickElapsedMs = 0L
                lastClickedSnapshot = null
            }
            return ModuleDispatchResult.IGNORED
        }
        val now = monotonicNowMs()
        if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            if (!isLauncherOrSysUi) return ModuleDispatchResult.IGNORED
            val scrollHint = ScanEventHint(
                packageName = pkg,
                className = if (event != null) safeEventClassName(event) else fallbackClassName.orEmpty(),
                eventType = eventType,
                safeText = "",
                contentDesc = ""
            )
            scheduleWorkerScan(service, scrollHint, SCROLL_SETTLE_DEBOUNCE_MS)
            return ModuleDispatchResult.OBSERVED
        }
        val touchedCard = RecentsLockGuardCardClassifier.extractTouchedCardResult(event)
        val clickedSnapshot = touchedCard.snapshot
        val isRawClick = eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
        if (isRawClick) {
            lastClickElapsedMs = now
            lastClickedSnapshot = clickedSnapshot
            when (touchedCard.cardKind) {
                TouchedCardKind.HISN -> anchorTracker.recordHisnAnchor(now)
                TouchedCardKind.OTHER_APP -> anchorTracker.recordOtherCardTouched(now)
                TouchedCardKind.UNKNOWN -> Unit
            }
        }
        val carryClick = !isRawClick &&
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            lastClickElapsedMs > 0L &&
            (now - lastClickElapsedMs) in 0L..CLICK_CARRYOVER_MS
        val effectiveClickedSnapshot = clickedSnapshot ?: if (carryClick) lastClickedSnapshot else null
        val hint = ScanEventHint(
            packageName = pkg,
            className = if (event != null) safeEventClassName(event) else fallbackClassName.orEmpty(),
            eventType = eventType,
            safeText = if (event != null) AccessibilityTreeWalker.extractSafeEventText(event) else "",
            contentDesc = if (event != null) safeEventContentDescription(event) else "",
            clickedNodeSnapshot = effectiveClickedSnapshot,
            isClickCarryover = carryClick,
            remainingFollowUpDelaysMs = if (isRawClick && isLauncherOrSysUi) POST_CLICK_FOLLOW_UP_DELAYS_MS else emptyList()
        )
        scheduleWorkerScan(service, hint, 0L)
        return ModuleDispatchResult.OBSERVED
    }

    private fun scheduleWorkerScan(
        service: AccessibilityService,
        hint: ScanEventHint,
        delayMs: Long,
        isContentChange: Boolean = false
    ): Boolean {
        val serviceRef = WeakReference(service)
        lateinit var runnable: Runnable
        val expectedGen = synchronized(workerLock) {
            if (isContentChange && (
                    pendingScanRunnable != null ||
                        inFlightHighPriorityScans > 0 ||
                        inFlightContentChangeScans > 0
                    )
            ) {
                return false
            }
            val gen = invalidatePendingScansLocked()
            runnable = Runnable {
                synchronized(workerLock) {
                    if (pendingScanRunnable === runnable) {
                        pendingScanRunnable = null
                        pendingScanIsContentChange = false
                    }
                    if (isContentChange) inFlightContentChangeScans++ else inFlightHighPriorityScans++
                }
                try {
                    executeScanOnWorker(serviceRef, hint, gen)
                } catch (t: Throwable) {
                    Timber.tag(TAG).e(t, "Unhandled failure in Recents guard worker")
                } finally {
                    synchronized(workerLock) {
                        if (isContentChange) {
                            inFlightContentChangeScans = (inFlightContentChangeScans - 1).coerceAtLeast(0)
                        } else {
                            inFlightHighPriorityScans = (inFlightHighPriorityScans - 1).coerceAtLeast(0)
                        }
                    }
                }
            }
            pendingScanRunnable = runnable
            pendingScanIsContentChange = isContentChange
            gen
        }
        scanExecutorOverride?.let { it.invoke(runnable); return true }
        val handler = getOrCreateWorkerHandler() ?: run {
            synchronized(workerLock) {
                if (pendingScanRunnable === runnable) {
                    pendingScanRunnable = null
                    pendingScanIsContentChange = false
                }
            }
            return false
        }
        val posted = runCatching {
            if (delayMs > 0L) handler.postDelayed(runnable, delayMs) else handler.post(runnable)
        }.onFailure { e -> Timber.tag(TAG).d(e, "Failed scheduling Recents guard worker scan") }
            .getOrDefault(false)
        if (!posted) {
            synchronized(workerLock) {
                if (pendingScanRunnable === runnable) {
                    pendingScanRunnable = null
                    pendingScanIsContentChange = false
                }
            }
            return false
        }
        return true
    }

    private fun executeScanOnWorker(serviceRef: WeakReference<AccessibilityService>, hint: ScanEventHint, expectedGen: Long) {
        if (scanGeneration.get() != expectedGen || !isEnabled || ProtectionTransitionGuard.isTeardownInProgress) return
        val activeService = serviceRef.get() ?: return
        val currentInstance = HisnAccessibilityService.instance
        if (currentInstance != null && currentInstance !== activeService) return

        val appCtx = appContextRef ?: activeService.applicationContext ?: activeService
        val ownPackageName = safeOwnPackageName(appCtx)
        val isTransientHint = hint.packageName == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE ||
            hint.className.contains("PopupWindow")
        val fgPkg = HisnAccessibilityService.instance?.currentForegroundPackage
        if (shouldAbortForCurrentState(appCtx, ownPackageName, fgPkg, isTransientHint)) return

        val scanStartMs = monotonicNowMs()
        val screenWidthPx = try {
            appCtx.resources?.displayMetrics?.widthPixels ?: 0
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading displayMetrics.widthPixels for Recents guard")
            0
        }
        val collection = RecentsLockGuardScanner.collectActiveWindowSnapshots(
            service = activeService,
            hint = hint,
            ownPackageName = ownPackageName,
            isAllowedRootPackage = { rootPkg -> isPackageAllowedForGuard(appCtx, rootPkg, ownPackageName) },
            screenWidthPx = screenWidthPx
        )
        if (collection.abortedForOwnPackage || collection.snapshots.isEmpty()) return
        if (scanGeneration.get() != expectedGen || !isEnabled || ProtectionTransitionGuard.isTeardownInProgress) return
        val anchorCandidates = if (collection.eventHintCount > 0) {
            collection.snapshots.drop(collection.eventHintCount)
        } else {
            collection.snapshots
        }
        val inRecentsOrPopupContext = RecentsLockGuardMatcher.isRecentsOrPopupContext(
            hint.packageName, hint.className, anchorCandidates
        )
        val hasCenteredHisnAnchor = inRecentsOrPopupContext &&
            RecentsLockGuardMatcher.containsHisnAnchor(anchorCandidates, screenWidthPx)
        if (scanGeneration.get() != expectedGen || !isEnabled || ProtectionTransitionGuard.isTeardownInProgress) return
        val isContentChangeEvent = hint.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        if (hasCenteredHisnAnchor) {
            anchorTracker.recordHisnAnchorFromScan(scanStartMs)
        } else if (!isContentChangeEvent &&
            ((!inRecentsOrPopupContext && hint.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) ||
                (inRecentsOrPopupContext &&
                    !hint.isFollowUpScan &&
                    !RecentsLockGuardMatcher.hasUnlockOrMenuSignal(anchorCandidates)))
        ) {
            anchorTracker.clearHisnAnchorIfOlderThan(scanStartMs)
        }
        val isLauncher = isCachedLauncherValid(hint.packageName) || isDefaultLauncherSafely(appCtx, hint.packageName)
        val isLauncherOrSysUi = RecentsLockGuardPackages.isLauncherOrRecentsPackage(hint.packageName, isLauncher)
        val recentAnchorActive = isLauncherOrSysUi && anchorTracker.isEffectiveRecentAnchorActive(scanStartMs)

        val result = RecentsLockGuardMatcher.evaluate(
            packageName = hint.packageName,
            isDefaultLauncher = isLauncher,
            nodes = collection.snapshots,
            recentHisnAnchorActive = recentAnchorActive,
            screenWidthPx = screenWidthPx,
            isClickEvent = hint.isClickEvent
        )
        val inCooldown = lastReactionElapsedMs > 0L && (scanStartMs - lastReactionElapsedMs) in 0L until REACTION_COOLDOWN_MS
        if (!result.shouldBlock || inCooldown) {
            if (!result.shouldBlock && !inCooldown) {
                val nextDelayMs = hint.remainingFollowUpDelaysMs.firstOrNull()
                if (nextDelayMs != null &&
                    isLauncherOrSysUi &&
                    anchorTracker.isEffectiveRecentAnchorActive(scanStartMs) &&
                    scanGeneration.get() == expectedGen
                ) {
                    val followUpHint = hint.copy(
                        safeText = "",
                        contentDesc = "",
                        clickedNodeSnapshot = null,
                        isClickCarryover = false,
                        isFollowUpScan = true,
                        remainingFollowUpDelaysMs = hint.remainingFollowUpDelaysMs.drop(1)
                    )
                    scheduleWorkerScan(activeService, followUpHint, nextDelayMs)
                }
            }
            return
        }

        val latestFgPkg = HisnAccessibilityService.instance?.currentForegroundPackage
        if (scanGeneration.get() != expectedGen || !isEnabled || ProtectionTransitionGuard.isTeardownInProgress ||
            shouldAbortForCurrentState(appCtx, ownPackageName, latestFgPkg, isTransientHint)
        ) return

        if (!isLiveActiveWindowStillTarget(activeService, ownPackageName, hint.packageName)) {
            Timber.tag(TAG).d("Aborted Recents guard reaction: active window transitioned away from %s", hint.packageName)
            return
        }
        if (scanGeneration.get() != expectedGen || !isEnabled || ProtectionTransitionGuard.isTeardownInProgress) return

        val acted = try {
            when (result.matchType) {
                RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU ->
                    activeService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) ||
                        activeService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER ->
                    activeService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) ||
                        activeService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                RecentsGuardMatchType.NONE -> false
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed performing global action to block Recents unlock")
            false
        }
        if (acted) {
            lastReactionElapsedMs = monotonicNowMs()
        }
        runCatching {
            mainHandler.post {
                runCatching { Toast.makeText(appCtx, R.string.recents_lock_guard_blocked_toast, Toast.LENGTH_SHORT).show() }
                    .onFailure { Timber.tag(TAG).w(it, "Failed showing Recents lock guard toast") }
            }
        }.onFailure { Timber.tag(TAG).w(it, "Failed posting Recents lock guard toast") }
        val scanMs = (monotonicNowMs() - scanStartMs).coerceAtLeast(0L)
        Timber.tag(TAG).i(
            "Blocked Recents unlock: pkg=${hint.packageName} type=${result.matchType} signal=${result.matchedSignal} acted=$acted scanMs=$scanMs nodes=${collection.traversedNodeCount}"
        )
        runCatching {
            BlackBoxRecorder.recordA11y(
                appCtx,
                action = "RECENTS_LOCK_GUARD_BLOCKED",
                isSuccess = acted,
                details = "pkg=${hint.packageName}, type=${result.matchType}, signal=${result.matchedSignal}, scanMs=$scanMs, nodes=${collection.traversedNodeCount}"
            )
        }.onFailure { Timber.tag(TAG).w(it, "Failed recording Recents lock guard event in BlackBoxRecorder") }
    }

    private fun isLiveActiveWindowStillTarget(
        service: AccessibilityService,
        ownPackageName: String,
        expectedPackage: String
    ): Boolean {
        val root = try {
            service.rootInActiveWindow
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading rootInActiveWindow in live window check")
            null
        }
        if (root == null) {
            val fgPkg = HisnAccessibilityService.instance?.currentForegroundPackage
            if (ownPackageName.isNotEmpty() && fgPkg == ownPackageName) return false
            if (!fgPkg.isNullOrBlank() && BankingAppRegistry.isAllowed(fgPkg)) return false
            return fgPkg.isNullOrBlank() ||
                fgPkg == expectedPackage ||
                expectedPackage == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE
        }
        return try {
            val livePkg = try {
                root.packageName?.toString().orEmpty()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading live root packageName")
                ""
            }
            if (livePkg.isBlank()) {
                return !BankingAppRegistry.isAllowed(expectedPackage) &&
                    (ownPackageName.isEmpty() || expectedPackage != ownPackageName)
            }
            if (ownPackageName.isNotEmpty() && livePkg == ownPackageName) return false
            if (BankingAppRegistry.isAllowed(livePkg)) return false
            livePkg == expectedPackage ||
                (RecentsLockGuardPackages.isLauncherOrRecentsPackage(expectedPackage, isCachedLauncherValid(expectedPackage)) &&
                    RecentsLockGuardPackages.isLauncherOrRecentsPackage(livePkg, isCachedLauncherValid(livePkg)))
        } finally {
            AccessibilityTreeWalker.safeRecycle(root)
        }
    }

    private fun getOrCreateWorkerHandler(): Handler? {
        workerHandler?.let { return it }
        synchronized(workerLock) {
            workerHandler?.let { return it }
            return runCatching {
                val ht = HandlerThread("HisnRecentsGuardWorker", Process.THREAD_PRIORITY_BACKGROUND)
                ht.start()
                Handler(ht.looper).also { workerThread = ht; workerHandler = it }
            }.getOrNull()
        }
    }

    private fun invalidatePendingScans(resetContentDebounce: Boolean = false): Long = synchronized(workerLock) {
        if (resetContentDebounce) lastLauncherContentEnqueueMs = 0L
        invalidatePendingScansLocked()
    }

    private fun invalidatePendingScansLocked(): Long {
        val gen = scanGeneration.incrementAndGet()
        val runnable = pendingScanRunnable ?: return gen
        pendingScanRunnable = null
        pendingScanIsContentChange = false
        runCatching { workerHandler?.removeCallbacks(runnable) }
            .onFailure { Timber.tag(TAG).d(it, "Failed removing pending Recents guard scan callback") }
        return gen
    }

    private fun shouldAbortForCurrentState(
        appCtx: Context,
        ownPackageName: String,
        fgPkg: String?,
        isTransientHint: Boolean = false
    ): Boolean {
        if (isCloakedSafely(appCtx) || isKeyguardLockedSafely(appCtx)) return true
        if (BankingAppRegistry.isAllowed(fgPkg.orEmpty())) return true
        if (isTransientHint) return false
        if (ownPackageName.isNotEmpty() && fgPkg == ownPackageName) return true
        if (!fgPkg.isNullOrBlank() && !isMonitoredOrLauncher(appCtx, fgPkg)) return true
        return false
    }

    private fun isMonitoredOrLauncher(ctx: Context, pkg: String): Boolean {
        if (pkg.isBlank()) return false
        if (appContextRef == null) appContextRef = ctx.applicationContext ?: ctx
        return isMonitoredPackage(pkg)
    }

    private fun isPackageAllowedForGuard(ctx: Context, pkg: String, ownPackageName: String): Boolean {
        if (ownPackageName.isNotEmpty() && pkg == ownPackageName) return false
        if (BankingAppRegistry.isAllowed(pkg)) return false
        return isMonitoredOrLauncher(ctx, pkg)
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

    @VisibleForTesting internal fun setCachedLauncherForTesting(launcherPkg: String?) {
        cachedLauncher = launcherPkg?.let { it to monotonicNowMs() }
    }
    @VisibleForTesting internal fun setLastHisnAnchorElapsedForTesting(elapsedMs: Long) {
        anchorTracker.setLastHisnAnchorElapsedForTesting(elapsedMs)
    }
    @VisibleForTesting internal fun dispatchEventForTesting(
        service: AccessibilityService,
        packageName: String,
        className: String? = null,
        eventType: Int
    ): ModuleDispatchResult = inspectAndProtect(
        service = service,
        fallbackPackageName = packageName,
        fallbackClassName = className,
        event = null,
        alreadyBlockedByHigherPriority = false,
        eventTypeOverride = eventType
    )
    @VisibleForTesting internal fun onLauncherContentChangedForTesting(
        service: AccessibilityService,
        packageName: String,
        className: String? = null,
        changeTypes: Int = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
    ) = dispatchLauncherContentChangeInternal(service, packageName, className, changeTypes)
    @VisibleForTesting internal fun currentScanGenerationForTesting(): Long = scanGeneration.get()
    @VisibleForTesting internal fun hasPendingScanForTesting(): Boolean = pendingScanRunnable != null
    @VisibleForTesting internal fun isKeyguardLockedForTesting(ctx: Context): Boolean = isKeyguardLockedSafely(ctx)

    @VisibleForTesting
    internal fun resetForTesting() {
        invalidatePendingScans(resetContentDebounce = true)
        scanExecutorOverride = null
        keyguardLockedOverrideForTesting = null
        isEnabled = false
        appContextRef = null
        cachedLauncher = null
        lastReactionElapsedMs = 0L
        anchorTracker.clearAll()
        pendingScanIsContentChange = false
        synchronized(workerLock) {
            inFlightHighPriorityScans = 0
            inFlightContentChangeScans = 0
        }
        lastLauncherContentEnqueueMs = 0L
        lastClickElapsedMs = 0L
        lastClickedSnapshot = null
    }

    companion object {
        private const val TAG = "AntiPorn_RecentsGuard"
        const val MODULE_ID = "recents_lock_guard"
        const val PRIORITY = 15
        private const val REACTION_COOLDOWN_MS = 800L
        private const val CLICK_CARRYOVER_MS = 350L
        private const val SCROLL_SETTLE_DEBOUNCE_MS = 200L
        private const val LAUNCHER_CONTENT_DEBOUNCE_MS = 300L
        private const val LAUNCHER_CACHE_TTL_MS = 5 * 60_000L
        private val POST_CLICK_FOLLOW_UP_DELAYS_MS = listOf(150L, 170L)

        @Volatile private var instance: RecentsLockGuardModule? = null

        fun getInstance(): RecentsLockGuardModule =
            instance ?: synchronized(this) { instance ?: RecentsLockGuardModule().also { instance = it } }
    }
}
