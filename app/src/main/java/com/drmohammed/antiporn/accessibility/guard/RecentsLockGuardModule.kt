package com.drmohammed.antiporn.accessibility.guard

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.core.HisnAccessibilityModule
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardEnv as Env
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import java.lang.ref.WeakReference

/**
 * Event-driven [HisnAccessibilityModule] preventing unlock/unpin of Hisn in OS Recents or
 * disabling its lock/autostart in OEM Security Managers. Zero-overhead outside monitored packages.
 */
class RecentsLockGuardModule private constructor() : HisnAccessibilityModule {

    override val moduleId: String = MODULE_ID
    override val priority: Int = PRIORITY
    override val requirementReason: AccessibilityRequirementReason = AccessibilityRequirementReason.RECENTS_LOCK_GUARD
    override val displayNameResId: Int = R.string.feature_name_recents_lock_guard
    override val onboardingReasonResId: Int = R.string.a11y_onboarding_recents_lock_guard_desc

    private data class ClickRecord(val elapsedMs: Long, val snapshot: GuardNodeSnapshot?)

    @Volatile private var isEnabled: Boolean = false
    @Volatile private var appContextRef: Context? = null
    @Volatile private var cachedLauncher: Pair<String, Long>? = null
    @Volatile private var lastClickRecord: ClickRecord? = null

    private val anchorTracker = RecentsLockGuardAnchorTracker()
    private val scheduler = RecentsLockGuardScanScheduler()
    private val reactionExecutor = RecentsLockGuardReactionExecutor()

    @VisibleForTesting internal var scanExecutorOverride: ((Runnable) -> Unit)?
        get() = scheduler.executorOverride
        set(value) { scheduler.executorOverride = value }
    @VisibleForTesting internal var keyguardLockedOverrideForTesting: Boolean? = null

    fun isGuardActive(): Boolean = isEnabled
    fun hasRecentHisnAnchor(): Boolean = anchorTracker.hasRecentHisnAnchor(monotonicNowMs())
    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean = policy.isRecentsLockGuardEnabled

    override fun onPolicyUpdated(policy: DevicePolicyBundle) {
        isEnabled = policy.isRecentsLockGuardEnabled
        if (!isEnabled) clearRuntimeState(resetLowDebounce = true, resetReaction = false)
    }

    override fun onServiceConnected(service: AccessibilityService) { appContextRef = service.applicationContext ?: service }
    override fun onServiceDisconnected() {
        clearRuntimeState(resetLowDebounce = true, resetReaction = true)
        scheduler.shutdown()
        appContextRef = null
    }
    override fun requiredEventTypes(foregroundPackage: String?): Int {
        if (!isEnabled) return 0
        if (foregroundPackage.isNullOrBlank()) return AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (BankingAppRegistry.isAllowed(foregroundPackage)) return 0
        val baseMask = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_VIEW_CLICKED or
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or AccessibilityEvent.TYPE_VIEW_SCROLLED
        if (RecentsLockGuardPackages.isSecurityOrSettingsPackage(foregroundPackage)) return baseMask
        return if (isLauncherOrRecentsMonitored(foregroundPackage)) baseMask or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED else 0
    }
    override fun requiredFlags(foregroundPackage: String?): Int =
        if (isEnabled && !foregroundPackage.isNullOrBlank() && !BankingAppRegistry.isAllowed(foregroundPackage) && isMonitoredPackage(foregroundPackage)) {
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        } else 0

    override fun onForegroundChanged(
        service: AccessibilityService, packageName: String, className: String?,
        event: AccessibilityEvent?, alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult = inspectAndProtect(service, packageName, className, event, alreadyBlockedByHigherPriority)

    override fun onEvent(
        service: AccessibilityService, event: AccessibilityEvent, alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult =
        inspectAndProtect(service, Env.safeEventPackageName(event), null, event, alreadyBlockedByHigherPriority)

    fun onMonitoredOverlayWindow(service: AccessibilityService, packageName: String, className: String?, event: AccessibilityEvent) {
        inspectAndProtect(service, packageName, className, event, alreadyBlockedByHigherPriority = false, isOverlayWindow = true)
    }

    fun onCapabilitiesSynced(service: AccessibilityService, packageName: String) {
        if (!isEnabled || ProtectionTransitionGuard.isTeardownInProgress || packageName.isBlank()) return
        val liveFg = HisnAccessibilityService.instance?.currentForegroundPackage
        if (!liveFg.isNullOrBlank() && liveFg != packageName) return
        val appCtx = ensureAppContext(service)
        if (Env.isCloakedSafely(appCtx) || isKeyguardLockedSafely(appCtx)) return
        val ownPkg = Env.safeOwnPackageName(appCtx)
        if ((ownPkg.isNotEmpty() && packageName == ownPkg) || BankingAppRegistry.isAllowed(packageName)) return
        if (!isMonitoredPackage(packageName)) return
        val hint = ScanEventHint(packageName, "", AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "", "", isFollowUpScan = true)
        scheduleWorkerScan(service, hint, GuardScanPriority.MEDIUM, CAPABILITY_SYNC_SETTLE_MS, isEntrySettleScan = true)
    }

    fun isMonitoredOverlayPackage(context: Context, packageName: String): Boolean =
        isEnabled && isEligibleLauncherTarget(context, packageName)

    fun invalidateForForegroundSwitch() = clearRuntimeState(resetLowDebounce = true, resetReaction = false)

    fun isLauncherContentChangeTarget(context: Context, packageName: String): Boolean =
        isEnabled && isEligibleLauncherTarget(context, packageName)

    fun onLauncherContentChanged(service: AccessibilityService, packageName: String, className: String?, event: AccessibilityEvent) {
        if (!isEnabled || ProtectionTransitionGuard.isTeardownInProgress) return
        val isPassword = Env.safeEventIsPassword(event) ?: return
        val changeTypes = Env.safeEventContentChangeTypes(event) ?: return
        if (!isPassword) dispatchLauncherContentChangeInternal(service, packageName, className, changeTypes)
    }

    private fun dispatchLauncherContentChangeInternal(
        service: AccessibilityService, packageName: String, className: String?, changeTypes: Int
    ) {
        if (!isEnabled || ProtectionTransitionGuard.isTeardownInProgress) return
        if (Env.isIgnoredSystemUiClass(packageName, className.orEmpty())) return
        val activeFg = HisnAccessibilityService.instance?.currentForegroundPackage
        if (!activeFg.isNullOrBlank() && !isLauncherOrRecentsMonitored(activeFg)) return
        if (!Env.isAllowedLauncherContentChangeType(changeTypes)) return
        val appCtx = ensureAppContext(service)
        if (Env.isCloakedSafely(appCtx) || isKeyguardLockedSafely(appCtx)) return
        val hint = ScanEventHint(packageName, className.orEmpty(), AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, "", "")
        scheduleWorkerScan(service, hint, GuardScanPriority.LOW, LAUNCHER_CONTENT_DEBOUNCE_MS)
    }

    private fun inspectAndProtect(
        service: AccessibilityService, fallbackPackageName: String, fallbackClassName: String?,
        event: AccessibilityEvent?, alreadyBlockedByHigherPriority: Boolean,
        eventTypeOverride: Int? = null, isOverlayWindow: Boolean = false
    ): ModuleDispatchResult {
        if (!isEnabled || alreadyBlockedByHigherPriority || ProtectionTransitionGuard.isTeardownInProgress) {
            scheduler.invalidateAll(); return ModuleDispatchResult.IGNORED
        }
        val appCtx = ensureAppContext(service)
        if (Env.isCloakedSafely(appCtx) || isKeyguardLockedSafely(appCtx)) {
            scheduler.invalidateAll(); return ModuleDispatchResult.IGNORED
        }
        val ownPkg = Env.safeOwnPackageName(appCtx)
        val pkg = Env.safeEventPackageName(event).takeIf { it.isNotBlank() } ?: fallbackPackageName
        if (pkg.isBlank() || (ownPkg.isNotEmpty() && pkg == ownPkg) || BankingAppRegistry.isAllowed(pkg)) {
            scheduler.invalidateAll(); clearClickAndAnchor(); return ModuleDispatchResult.IGNORED
        }
        val eventType = eventTypeOverride ?: Env.safeEventType(event)
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val activeFg = HisnAccessibilityService.instance?.currentForegroundPackage
            if (!activeFg.isNullOrBlank() && ((ownPkg.isNotEmpty() && activeFg == ownPkg) || BankingAppRegistry.isAllowed(activeFg))) {
                scheduler.invalidateAll(); return ModuleDispatchResult.IGNORED
            }
        }
        val eventClass = if (event != null) Env.safeEventClassName(event) else fallbackClassName.orEmpty()
        if (Env.isIgnoredSystemUiClass(pkg, eventClass)) return ModuleDispatchResult.IGNORED

        val isLauncher = Env.isDefaultLauncherSafely(appCtx, pkg).also { if (it) cacheLauncherIfActive(pkg) }
        val isSecurity = RecentsLockGuardPackages.isSecurityOrSettingsPackage(pkg)
        val isLauncherOrSysUi = RecentsLockGuardPackages.isLauncherOrRecentsPackage(pkg, isLauncher)
        if (!isLauncherOrSysUi && !isSecurity) {
            scheduler.invalidateAll(resetLowDebounce = true)
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) clearClickAndAnchor()
            return ModuleDispatchResult.IGNORED
        }
        if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            scheduleWorkerScan(service, ScanEventHint(pkg, eventClass, eventType, "", ""), GuardScanPriority.MEDIUM, SCROLL_SETTLE_DEBOUNCE_MS)
            return ModuleDispatchResult.OBSERVED
        }
        val now = monotonicNowMs()
        val touchedCard = RecentsLockGuardCardClassifier.extractTouchedCardResult(event)
        val isRawClick = eventType == AccessibilityEvent.TYPE_VIEW_CLICKED || eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
        if (isRawClick) {
            lastClickRecord = ClickRecord(now, touchedCard.snapshot)
            when (touchedCard.cardKind) {
                TouchedCardKind.HISN -> anchorTracker.recordHisnAnchor(now)
                TouchedCardKind.OTHER_APP -> anchorTracker.recordOtherCardTouched(now)
                TouchedCardKind.UNKNOWN -> Unit
            }
        }
        val prevClick = lastClickRecord
        val carryClick = !isRawClick && eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            prevClick != null && prevClick.elapsedMs > 0L && (now - prevClick.elapsedMs) in 0L..CLICK_CARRYOVER_MS
        val isEntryStateChange = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            isLauncherOrSysUi && !anchorTracker.hasRecentHisnAnchor(now)
        val followUps = when {
            isRawClick && isLauncherOrSysUi -> POST_CLICK_FOLLOW_UP_DELAYS_MS
            isEntryStateChange -> ENTRY_SETTLE_FOLLOW_UP_DELAYS_MS
            else -> emptyList()
        }
        val hint = ScanEventHint(
            packageName = pkg, className = eventClass, eventType = eventType,
            safeText = if (event != null) AccessibilityTreeWalker.extractSafeEventText(event) else "",
            contentDesc = if (event != null) Env.safeEventContentDescription(event) else "",
            clickedNodeSnapshot = touchedCard.snapshot ?: if (carryClick) prevClick?.snapshot else null,
            isClickCarryover = carryClick, isOverlayWindow = isOverlayWindow, remainingFollowUpDelaysMs = followUps
        )
        scheduleWorkerScan(
            service, hint, GuardScanPriority.HIGH, 0L,
            isEntrySettleScan = isEntryStateChange,
            allowPreemptVerification = isSecurity && eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        )
        return ModuleDispatchResult.OBSERVED
    }

    private fun scheduleWorkerScan(
        service: AccessibilityService, hint: ScanEventHint, priority: GuardScanPriority,
        delayMs: Long, isEntrySettleScan: Boolean = false, isVerificationScan: Boolean = false,
        allowPreemptVerification: Boolean = false
    ) {
        val serviceRef = WeakReference(service)
        scheduler.schedule(priority, delayMs, isVerification = isVerificationScan, allowPreemptVerification = allowPreemptVerification) { expectedGen, suppressTrailing ->
            executeScanOnWorker(serviceRef, hint, expectedGen, isEntrySettleScan, isVerificationScan, suppressTrailing)
        }
    }

    private fun executeScanOnWorker(
        serviceRef: WeakReference<AccessibilityService>, hint: ScanEventHint, expectedGen: Long,
        isEntrySettleScan: Boolean, isVerificationScan: Boolean, markSuppressTrailing: () -> Unit
    ) {
        if (!isScanGenerationActive(expectedGen)) return
        val activeService = serviceRef.get() ?: return
        val startInstance = HisnAccessibilityService.instance
        if (startInstance != null && startInstance !== activeService) return

        val appCtx = ensureAppContext(activeService)
        val ownPkg = Env.safeOwnPackageName(appCtx)
        val isTransient = hint.isOverlayWindow || hint.packageName == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE ||
            hint.className.contains("PopupWindow", ignoreCase = true)
        if (shouldAbortForCurrentState(appCtx, ownPkg, startInstance?.currentForegroundPackage, isTransient)) return

        val scanStartMs = monotonicNowMs()
        val hintIsLauncher = isCachedLauncherValid(hint.packageName) || Env.isDefaultLauncherSafely(appCtx, hint.packageName)
        val suppressOtherCardAnchor = RecentsLockGuardPackages.isLauncherOrRecentsPackage(hint.packageName, hintIsLauncher) &&
            anchorTracker.isOtherCardTouchSuppressed(scanStartMs)
        val screenWidthPx = Env.safeScreenWidthPx(appCtx)
        val collection = RecentsLockGuardScanner.collectActiveWindowSnapshots(
            service = activeService, hint = hint, ownPackageName = ownPkg,
            isAllowedRootPackage = { rootPkg -> isPackageAllowedForGuard(appCtx, rootPkg, ownPkg) },
            screenWidthPx = screenWidthPx, suppressBackgroundAnchorFallback = suppressOtherCardAnchor
        )
        if (collection.abortedForOwnPackage || collection.snapshots.isEmpty() || !isScanGenerationActive(expectedGen)) return

        val effectivePkg = collection.rootPackageName.ifBlank { hint.packageName }
        val isLauncher = isCachedLauncherValid(effectivePkg) || Env.isDefaultLauncherSafely(appCtx, effectivePkg)
        val isLauncherOrSysUi = RecentsLockGuardPackages.isLauncherOrRecentsPackage(effectivePkg, isLauncher)
        val anchorCandidates = if (collection.eventHintCount > 0) collection.snapshots.drop(collection.eventHintCount) else collection.snapshots
        updateAnchorAndMenuState(hint, effectivePkg, isLauncherOrSysUi, anchorCandidates, screenWidthPx, scanStartMs, isVerificationScan, expectedGen)

        val otherCardSuppressed = isLauncherOrSysUi && anchorTracker.isOtherCardTouchSuppressed(scanStartMs)
        val recentAnchorActive = isLauncherOrSysUi && anchorTracker.isEffectiveRecentAnchorActive(scanStartMs)
        val rawResult = RecentsLockGuardMatcher.evaluate(effectivePkg, isLauncher, collection.snapshots, recentAnchorActive, screenWidthPx, hint.isClickEvent)
        val result = if (otherCardSuppressed && rawResult.matchType != RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER) {
            RecentsGuardMatchResult(RecentsGuardMatchType.NONE)
        } else rawResult
        val scanMs = (monotonicNowMs() - scanStartMs).coerceAtLeast(0L)

        if (!result.shouldBlock) {
            val allowFollowUp = reactionExecutor.handleUnblockedScan(
                appCtx, effectivePkg, hint.eventType, isLauncherOrSysUi, isVerificationScan,
                RecentsLockGuardMatcher.hasOpenRecentsMenuSignal(collection.snapshots),
                anchorTracker.hasRecentHisnAnchor(scanStartMs), recentAnchorActive,
                otherCardSuppressed, scanStartMs, scanMs, collection.traversedNodeCount
            )
            val nextDelayMs = hint.remainingFollowUpDelaysMs.firstOrNull()
            if (allowFollowUp && nextDelayMs != null && isLauncherOrSysUi &&
                (anchorTracker.isEffectiveRecentAnchorActive(scanStartMs) || isEntrySettleScan) &&
                scheduler.currentGeneration() == expectedGen
            ) {
                val followUp = hint.copy(safeText = "", contentDesc = "", clickedNodeSnapshot = null, isClickCarryover = false, isFollowUpScan = true, remainingFollowUpDelaysMs = hint.remainingFollowUpDelaysMs.drop(1))
                scheduleWorkerScan(activeService, followUp, GuardScanPriority.HIGH, nextDelayMs, isEntrySettleScan = isEntrySettleScan)
            }
            return
        }
        reactionExecutor.executeVerifiedReaction(
            activeService, appCtx, result, effectivePkg, isVerificationScan, scanStartMs, scanMs,
            collection.traversedNodeCount, ownPkg, ::isCachedLauncherValid,
            {
                val live = HisnAccessibilityService.instance
                (live == null || live === activeService) && isScanGenerationActive(expectedGen) &&
                    !shouldAbortForCurrentState(appCtx, ownPkg, live?.currentForegroundPackage, isTransient)
            },
            markSuppressTrailing
        ) { verifyDelayMs ->
            if (!isScanGenerationActive(expectedGen)) return@executeVerifiedReaction
            val verifyHint = hint.copy(packageName = effectivePkg, safeText = "", contentDesc = "", clickedNodeSnapshot = null, isClickCarryover = false, isFollowUpScan = true, remainingFollowUpDelaysMs = emptyList())
            scheduleWorkerScan(activeService, verifyHint, GuardScanPriority.HIGH, verifyDelayMs, isVerificationScan = true)
        }
    }

    private fun updateAnchorAndMenuState(
        hint: ScanEventHint, effectivePkg: String, isLauncherOrSysUi: Boolean, anchorCandidates: List<GuardNodeSnapshot>,
        screenWidthPx: Int, scanStartMs: Long, isVerificationScan: Boolean, expectedGen: Long
    ) {
        if (!isScanGenerationActive(expectedGen)) return
        val inRecentsOrPopup = RecentsLockGuardMatcher.isRecentsOrPopupContext(effectivePkg, hint.className, anchorCandidates)
        val hasCenteredHisnAnchor = inRecentsOrPopup && RecentsLockGuardMatcher.containsHisnAnchor(anchorCandidates, screenWidthPx)
        val hasOpenMenu = isLauncherOrSysUi && RecentsLockGuardMatcher.hasOpenRecentsMenuSignal(anchorCandidates)
        if (isLauncherOrSysUi) {
            if (hasOpenMenu) {
                if (!hasCenteredHisnAnchor) anchorTracker.markOtherCardMenuObserved(scanStartMs, allowRefresh = true)
                else if (anchorTracker.isOtherCardTouchSuppressed(scanStartMs)) anchorTracker.markOtherCardMenuObserved(scanStartMs, allowRefresh = false)
            } else if (!hint.isClickEvent && !hint.isFollowUpScan && !hint.isClickCarryover && !isVerificationScan) {
                val minAge = if (hint.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                    if (!inRecentsOrPopup) -1L else RecentsLockGuardAnchorTracker.DEFAULT_MENU_CLOSE_CONTENT_SETTLE_MS
                } else 0L
                if (minAge >= 0L) anchorTracker.clearOtherCardSuppressionOnMenuClosed(scanStartMs, minAge)
            }
        }
        val protectedScan = hint.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || hint.isClickEvent || hint.isFollowUpScan || isVerificationScan
        if (hasCenteredHisnAnchor) {
            anchorTracker.recordHisnAnchorFromScan(scanStartMs)
        } else if (!protectedScan &&
            ((!inRecentsOrPopup && hint.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) ||
                (inRecentsOrPopup && !RecentsLockGuardMatcher.hasUnlockOrMenuSignal(anchorCandidates)))
        ) anchorTracker.clearHisnAnchorIfOlderThan(scanStartMs)
    }

    private fun isEligibleLauncherTarget(ctx: Context, pkg: String): Boolean {
        if (pkg.isBlank() || BankingAppRegistry.isAllowed(pkg) || RecentsLockGuardPackages.isSecurityOrSettingsPackage(pkg)) return false
        val ownPkg = Env.safeOwnPackageName(ensureAppContext(ctx))
        return (ownPkg.isEmpty() || pkg != ownPkg) && isLauncherOrRecentsMonitored(pkg)
    }

    private fun isScanGenerationActive(expectedGen: Long): Boolean =
        scheduler.currentGeneration() == expectedGen && isEnabled && !ProtectionTransitionGuard.isTeardownInProgress

    private fun isMonitoredPackage(pkg: String): Boolean =
        RecentsLockGuardPackages.isSecurityOrSettingsPackage(pkg) || isLauncherOrRecentsMonitored(pkg)

    private fun isLauncherOrRecentsMonitored(pkg: String): Boolean {
        if (RecentsLockGuardPackages.isLauncherOrRecentsPackage(pkg, isCachedLauncherValid(pkg))) return true
        val ctx = appContextRef ?: return false
        return Env.isDefaultLauncherSafely(ctx, pkg).also { if (it) cacheLauncherIfActive(pkg) }
    }

    private fun cacheLauncherIfActive(pkg: String) {
        if (isEnabled && !ProtectionTransitionGuard.isTeardownInProgress) cachedLauncher = pkg to monotonicNowMs()
    }

    private fun isCachedLauncherValid(pkg: String): Boolean {
        val entry = cachedLauncher ?: return false
        return entry.first == pkg && (entry.second == 0L || (monotonicNowMs() - entry.second) in 0L..LAUNCHER_CACHE_TTL_MS)
    }

    private fun shouldAbortForCurrentState(appCtx: Context, ownPkg: String, fgPkg: String?, isTransient: Boolean): Boolean {
        if (Env.isCloakedSafely(appCtx) || isKeyguardLockedSafely(appCtx) || BankingAppRegistry.isAllowed(fgPkg.orEmpty())) return true
        if (isTransient) return false
        if (ownPkg.isNotEmpty() && fgPkg == ownPkg) return true
        return !fgPkg.isNullOrBlank() && !isMonitoredOrLauncher(appCtx, fgPkg)
    }

    private fun isMonitoredOrLauncher(ctx: Context, pkg: String): Boolean {
        if (pkg.isBlank()) return false
        ensureAppContext(ctx); return isMonitoredPackage(pkg)
    }

    private fun isPackageAllowedForGuard(ctx: Context, pkg: String, ownPkg: String): Boolean =
        (ownPkg.isEmpty() || pkg != ownPkg) && !BankingAppRegistry.isAllowed(pkg) && isMonitoredOrLauncher(ctx, pkg)

    private fun ensureAppContext(ctx: Context): Context =
        appContextRef ?: (ctx.applicationContext ?: ctx).also { appContextRef = it }

    private fun clearClickAndAnchor() { anchorTracker.clearAll(); lastClickRecord = null }
    private fun clearRuntimeState(resetLowDebounce: Boolean, resetReaction: Boolean) {
        scheduler.invalidateAll(resetLowDebounce = resetLowDebounce); cachedLauncher = null; clearClickAndAnchor()
        if (resetReaction) reactionExecutor.reset()
    }
    private fun isKeyguardLockedSafely(ctx: Context): Boolean = keyguardLockedOverrideForTesting ?: Env.isKeyguardLockedSafely(ctx)
    private fun monotonicNowMs(): Long = RecentsLockGuardScanScheduler.defaultMonotonicNowMs()
    @VisibleForTesting internal fun setCachedLauncherForTesting(launcherPkg: String?) { cachedLauncher = launcherPkg?.let { it to monotonicNowMs() } }
    @VisibleForTesting internal fun setLastHisnAnchorElapsedForTesting(elapsedMs: Long) { anchorTracker.setLastHisnAnchorElapsedForTesting(elapsedMs) }
    @VisibleForTesting internal fun dispatchEventForTesting(service: AccessibilityService, packageName: String, className: String? = null, eventType: Int): ModuleDispatchResult = inspectAndProtect(service, packageName, className, null, false, eventType)
    @VisibleForTesting internal fun onLauncherContentChangedForTesting(service: AccessibilityService, packageName: String, className: String? = null, changeTypes: Int = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE) = dispatchLauncherContentChangeInternal(service, packageName, className, changeTypes)
    @VisibleForTesting internal fun currentScanGenerationForTesting(): Long = scheduler.currentGeneration()
    @VisibleForTesting internal fun hasPendingScanForTesting(): Boolean = scheduler.hasPendingScan()
    @VisibleForTesting internal fun isKeyguardLockedForTesting(ctx: Context): Boolean = isKeyguardLockedSafely(ctx)
    @VisibleForTesting internal fun isAllowedLauncherContentChangeTypeForTesting(changeTypes: Int): Boolean = Env.isAllowedLauncherContentChangeType(changeTypes)
    @VisibleForTesting internal fun resetForTesting() {
        scheduler.resetForTesting(); reactionExecutor.reset(); keyguardLockedOverrideForTesting = null
        isEnabled = false; appContextRef = null; cachedLauncher = null; clearClickAndAnchor()
    }
    companion object {
        const val MODULE_ID = "recents_lock_guard"
        const val PRIORITY = 15
        private const val CLICK_CARRYOVER_MS = 350L
        private const val SCROLL_SETTLE_DEBOUNCE_MS = 200L
        private const val LAUNCHER_CONTENT_DEBOUNCE_MS = 300L
        private const val CAPABILITY_SYNC_SETTLE_MS = 120L
        private const val LAUNCHER_CACHE_TTL_MS = 5 * 60_000L
        private val POST_CLICK_FOLLOW_UP_DELAYS_MS = listOf(150L, 170L)
        private val ENTRY_SETTLE_FOLLOW_UP_DELAYS_MS = listOf(320L)
        @Volatile private var instance: RecentsLockGuardModule? = null
        fun getInstance(): RecentsLockGuardModule =
            instance ?: synchronized(this) { instance ?: RecentsLockGuardModule().also { instance = it } }
    }
}
