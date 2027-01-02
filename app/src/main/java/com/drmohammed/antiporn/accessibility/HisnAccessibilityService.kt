package com.drmohammed.antiporn.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.accessibility.core.A11yBackgroundEventDispatcher
import com.drmohammed.antiporn.accessibility.core.A11yEventSnapshot
import com.drmohammed.antiporn.accessibility.core.A11yWindowStateHandler
import com.drmohammed.antiporn.accessibility.core.AccessibilityCapabilitiesManager
import com.drmohammed.antiporn.accessibility.core.AccessibilityCoreBootstrap
import com.drmohammed.antiporn.accessibility.core.AccessibilityModuleRegistry
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.accessibility.core.StandaloneVisionAiDelegate
import com.drmohammed.antiporn.accessibility.filter.TransientWindowEventFilter
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardModule
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardPackages
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationGate
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserShieldAccessibilityModule
import com.drmohammed.antiporn.pageshield.engine.PageShieldAccessibilityHook
import com.drmohammed.antiporn.telemetry.PerformanceBlackBoxMonitor
import com.drmohammed.antiporn.wordshield.engine.WordShieldAccessibilityModule
import com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koin.core.context.GlobalContext
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * محرك خدمة الوصول المركزي لتطبيق الحصن (Hisn Accessibility Service).
 * يوفر رصداً لحظياً بسرعة 0ms لتغير نوافذ التطبيقات النشطة في الواجهة (TYPE_WINDOW_STATE_CHANGED).
 * يعمل بنمط الأحداث الصرفة (Zero-Polling) لتوفير 100% من استلاك المعالج الناتج عن الفحص الدوري.
 */
class HisnAccessibilityService : AccessibilityService() {

    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val visionAiDelegate = StandaloneVisionAiDelegate(
        service = this,
        screenshotExecutor = screenshotExecutor,
        onActiveStateChanged = { updateStandaloneAiActive(it) }
    )
    private lateinit var eventBus: ForegroundAppEventBus
    private lateinit var windowFilter: TransientWindowEventFilter
    private val disconnectNotified = AtomicBoolean(false)
    private val backgroundDispatcher = A11yBackgroundEventDispatcher(
        isActiveProvider = { !disconnectNotified.get() && instance === this },
        currentForegroundProvider = { currentForegroundPackage },
        isContentPackageVisibleProvider = { pkg ->
            !BankingAppRegistry.isAllowed(pkg) &&
                (pkg == currentForegroundPackage || pkg in visibleApplicationPackages)
        },
        onInspectForeground = { snapshot, shouldAbort ->
            A11yWindowStateHandler.dispatchBackgroundForegroundInspection(this, snapshot, shouldAbort)
        },
        onInspectContent = { snapshot, shouldAbort ->
            A11yWindowStateHandler.dispatchBackgroundContentInspection(this, snapshot, shouldAbort)
        }
    )

    @Volatile
    var currentForegroundPackage: String? = null
        private set

    @Volatile
    private var visibleApplicationPackages: Set<String> = emptySet()

    @Volatile
    private var transientSystemUiActive: Boolean = false

    @Volatile
    private var systemUiShadeActive: Boolean = false

    @Volatile
    private var lastWindowsChangedHandledMonoMs: Long = 0L

    private val visibleStateLock = Any()
    private val windowVisibilitySeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastPageShieldEventDispatchMs = java.util.concurrent.atomic.AtomicLong(0L)

    private val screenReceiverRegistered = AtomicBoolean(false)
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                Intent.ACTION_SCREEN_OFF -> visionAiDelegate.onScreenInteractiveChanged(false)
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> visionAiDelegate.onScreenInteractiveChanged(true)
            }
        }
    }

    @Volatile
    private var perfMonitor: PerformanceBlackBoxMonitor? = null

    private fun resolveCapabilityPackage(): String? {
        val fg = currentForegroundPackage
        return if (!BankingAppRegistry.isAllowed(fg) &&
            transientSystemUiActive &&
            RecentsLockGuardModule.getInstance().isGuardActive()
        ) {
            RecentsLockGuardPackages.SYSTEM_UI_PACKAGE
        } else {
            fg
        }
    }

    fun refreshCapabilities() {
        try {
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = this,
                foregroundPackageProvider = { resolveCapabilityPackage() },
                visiblePackagesProvider = { visibleApplicationPackages }
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error refreshing service capabilities")
        }
    }

    override fun onCreate() {
        super.onCreate()
        eventBus = ForegroundAppEventBus.getInstance(applicationContext)
        windowFilter = TransientWindowEventFilter.getInstance(applicationContext)
        AccessibilityCoreBootstrap.ensureInitialized(applicationContext)
        Timber.tag(TAG).i("HisnAccessibilityService created")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        disconnectNotified.set(false)
        AccessibilityCapabilitiesManager.invalidateCache(this)

        val policyRepo = try {
            PolicyRepository.getInstance(applicationContext)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed getting PolicyRepository in onServiceConnected; falling back to default")
            null
        }
        val policy = policyRepo?.getCurrentPolicy() ?: DevicePolicyBundle.defaultPolicy()
        val isInitialPolicyLoaded = policyRepo?.isInitialPolicyLoaded == true

        if (isInitialPolicyLoaded &&
            !AccessibilityPolicyCoordinator.isAccessibilityRequired(policy) &&
            !AccessibilityActivationGate.isWithinDirectEnableGraceWindow()
        ) {
            Timber.tag(TAG).i("HisnAccessibilityService connected but not required by policy; disabling self cleanly")
            AccessibilitySelfActivator.markIntentionalDisable()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    disableSelf()
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Error calling disableSelf() in onServiceConnected")
                }
            }
            return
        }

        instance = this
        windowFilter.warmUpAsync()
        lastConnectedElapsedMs = try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.nanoTime() / 1_000_000L
        }
        val connectEpoch = backgroundDispatcher.bumpEpochAndCancel()
        val bgScheduler: (Long, Runnable) -> Boolean = { delayMs, runnable ->
            backgroundDispatcher.scheduleEpochTask(delayMs) { shouldAbort ->
                if (!shouldAbort()) runnable.run()
            }
        }
        val epochBgScheduler: (Long, Long, (() -> Boolean) -> Unit) -> Boolean = { delayMs, expectedEpoch, task ->
            backgroundDispatcher.scheduleEpochTask(delayMs, expectedEpoch, task)
        }
        WordShieldAccessibilityModule.getInstance().setBackgroundTaskScheduler(bgScheduler)
        WordShieldAccessibilityModule.getInstance().setEpochBackgroundTaskScheduler(epochBgScheduler)
        HiddenBrowserShieldAccessibilityModule.getInstance().setBackgroundDelayedScheduler(bgScheduler)
        com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlGuardModule.getInstance()
            .setBackgroundDelayedScheduler(bgScheduler)
        OnDemandA11yController.onServiceReconnected(applicationContext)
        eventBus.registerListener(com.drmohammed.antiporn.apptimer.engine.AppTimerSystemActions.foregroundListener)
        AccessibilityModuleRegistry.notifyServiceConnected(this)

        val wakeTriggerPkg = OnDemandA11yController.consumeLastWakeTriggerPackage()
        val initialPkg = wakeTriggerPkg ?: A11yWindowStateHandler.resolveActiveWindowPackageSafely(this)

        AccessibilityCapabilitiesManager.withCapabilityLock {
            if (!initialPkg.isNullOrBlank() && !windowFilter.isTransientOrIgnored(initialPkg, null)) {
                currentForegroundPackage = initialPkg
                visibleApplicationPackages = if (BankingAppRegistry.isAllowed(initialPkg)) {
                    emptySet()
                } else {
                    A11yWindowStateHandler.resolveVisibleApplicationPackages(this, windowFilter, initialPkg)
                }
            }
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = this,
                foregroundPackageProvider = { resolveCapabilityPackage() },
                visiblePackagesProvider = { visibleApplicationPackages }
            )
        }

        registerScreenStateReceiverIfNeeded()
        eventBus.setAccessibilityActive(true)

        val resolvedInitialPkg = currentForegroundPackage
        if (!resolvedInitialPkg.isNullOrBlank()) {
            val initialWindowId = resolveActiveWindowIdSafely()
            if (BankingAppRegistry.isAllowed(resolvedInitialPkg)) {
                eventBus.emitFromAccessibility(resolvedInitialPkg, null, emptySet(), windowId = initialWindowId)
                OnDemandA11yController.onForegroundObservedByA11y(applicationContext, resolvedInitialPkg, emptySet())
            } else {
                eventBus.emitFromAccessibility(
                    resolvedInitialPkg,
                    null,
                    visibleApplicationPackages,
                    windowId = initialWindowId
                )
                dispatchForegroundFastAndScheduleBackground(resolvedInitialPkg, null, null, connectEpoch)
                OnDemandA11yController.onForegroundObservedByA11y(
                    applicationContext,
                    resolvedInitialPkg,
                    visibleApplicationPackages
                )
                if (!wakeTriggerPkg.isNullOrBlank() &&
                    policy.wordShieldConfig.isEffectivelyActive() &&
                    WordShieldScopeResolver.isPackageTargeted(applicationContext, policy.wordShieldConfig, wakeTriggerPkg)
                ) {
                    WordShieldAccessibilityModule.getInstance().schedulePostWakeSafetyScan(this, wakeTriggerPkg)
                }
            }
        }

        // مزامنة محرك حارس غض البصر المستقل على أندرويد 14+ وفقاً للسياسة النشطة فقط
        syncStandaloneAiState(enabled = policy.isScreenAiEnabledGlobally, policy = policy)

        // مزامنة قدرات الجهاز بعد اتصال الخدمة
        val safeAppContext = applicationContext ?: this
        AccessibilityPolicyCoordinator.notifyCapabilitiesChanged(safeAppContext, recordTamper = false)
        AccessibilityPolicyCoordinator.cancelStaleManualActivationNotifications(safeAppContext)

        Timber.tag(TAG).i("HisnAccessibilityService connected to Android Framework (Instant 0ms Engine Active)")
        com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordA11y(
            context = safeAppContext,
            action = "SERVICE_CONNECTED",
            isSuccess = true,
            details = "Instant 0ms Engine Active"
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        visionAiDelegate.onDisplayConfigurationChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val evt = event ?: return
        val eventType = try {
            evt.eventType
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading evt.eventType")
            return
        }
        val eventPkg = try {
            evt.packageName?.toString()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading evt.packageName")
            null
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            handleWindowsChangedLightly(eventPkg)
            return
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            handleWindowContentChanged(evt)
            return
        }
        val eventIsPassword = try {
            evt.isPassword
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading evt.isPassword")
            true
        }
        if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && eventIsPassword) return
        if ((eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
                eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) &&
            eventIsPassword
        ) {
            return
        }
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (!eventPkg.isNullOrBlank()) {
                val isNonAppOrOverlay = if (eventPkg == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE) {
                    true
                } else if (transientSystemUiActive || systemUiShadeActive ||
                    (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && eventPkg != currentForegroundPackage)
                ) {
                    val eventClass = try {
                        evt.className?.toString()
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed reading evt.className")
                        null
                    }
                    windowFilter.isNonApplicationOrSelfOverlayEvent(this, evt, eventPkg, eventClass)
                } else if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
                    val eventClass = try {
                        evt.className?.toString()
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed reading evt.className for popup scroll check")
                        null
                    }
                    eventClass != null && (
                        eventClass.contains("PopupWindow", ignoreCase = true) ||
                            eventClass.contains("Toast", ignoreCase = true)
                        )
                } else {
                    false
                }
                if (isNonAppOrOverlay) {
                    if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
                        val eventClass = try {
                            evt.className?.toString()
                        } catch (e: Exception) {
                            Timber.tag(TAG).d(e, "Failed reading evt.className for SystemUI scroll")
                            null
                        }
                        if (eventPkg == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE &&
                            !A11yWindowStateHandler.isSystemUiShadeOrKeyguard(eventClass) &&
                            RecentsLockGuardModule.getInstance().isGuardActive()
                        ) {
                            val guard = RecentsLockGuardModule.getInstance()
                            if ((guard.requiredEventTypes(eventPkg) and eventType) != 0) {
                                guard.onEvent(this, evt, alreadyBlockedByHigherPriority = false)
                            }
                        }
                        return
                    }
                } else {
                    restoreFromTransientSystemUiIfNeeded(eventPkg)
                    clearSystemUiShadeIfNeeded(eventPkg)
                }
                if (eventPkg == packageName || BankingAppRegistry.isAllowed(eventPkg)) {
                    return
                }
            }
            if (eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
                eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED &&
                eventType != AccessibilityEvent.TYPE_VIEW_CLICKED &&
                A11yWindowStateHandler.isSensitiveEvent(evt)
            ) {
                return
            }
        }

        val startElapsedMs = SystemClock.elapsedRealtime()
        try {
            when (eventType) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    handleWindowStateChanged(evt)
                }
                AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                    if (visionAiDelegate.isListeningForScroll()) {
                        val payload = A11yWindowStateHandler.extractScrollPayload(evt)
                        visionAiDelegate.onViewScrolled(
                            scrollDeltaX = payload.dx,
                            scrollDeltaY = payload.dy,
                            containerBounds = payload.containerBounds,
                            windowId = payload.windowId,
                            timestampMs = payload.timestampMs
                        )
                    }
                    AccessibilityModuleRegistry.dispatchEvent(this, evt, PAGE_SHIELD_EXCLUDED_IDS)
                    schedulePageShieldEventIfTargeted(evt, eventPkg)
                }
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                    WordShieldAccessibilityModule.getInstance().captureAndEnqueueFastEvent(
                        service = this,
                        event = evt,
                        epoch = backgroundDispatcher.currentEpoch()
                    )
                    // WordShield remains excluded even when enqueue returns false (cooldown, untargeted,
                    // disconnect, or password) so heavy synchronous scans never fall back to the main thread.
                    // Check explicit subscriber presence first to avoid per-keystroke evt.source Binder IPC.
                    if (AccessibilityModuleRegistry.hasExplicitSubscriberForEvent(
                            eventType = eventType,
                            packageName = eventPkg,
                            ownPackage = applicationContext?.packageName,
                            excludedModuleIds = WORD_SHIELD_EXCLUDED_IDS
                        ) && !A11yWindowStateHandler.isSensitiveEvent(evt)
                    ) {
                        AccessibilityModuleRegistry.dispatchEvent(this, evt, WORD_SHIELD_EXCLUDED_IDS)
                    }
                }
                else -> {
                    if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                        WordShieldAccessibilityModule.getInstance().captureAndEnqueueFastEvent(
                            service = this,
                            event = evt,
                            epoch = backgroundDispatcher.currentEpoch()
                        )
                        // Keep WordShield excluded so skipped/throttled clicks never fall back to
                        // synchronous main-thread traversal.
                        AccessibilityModuleRegistry.dispatchEvent(this, evt, WORD_SHIELD_AND_PAGE_SHIELD_EXCLUDED_IDS)
                        schedulePageShieldEventIfTargeted(evt, eventPkg)
                    } else {
                        AccessibilityModuleRegistry.dispatchEvent(this, evt)
                    }
                }
            }
        } finally {
            recordA11yEventTiming(eventPkg, eventType, startElapsedMs)
        }
    }

    private fun handleWindowsChangedLightly(eventPkg: String?) {
        if (transientSystemUiActive &&
            !eventPkg.isNullOrBlank() &&
            eventPkg != RecentsLockGuardPackages.SYSTEM_UI_PACKAGE &&
            eventPkg != packageName &&
            !windowFilter.isTransientOrIgnored(eventPkg, null)
        ) {
            restoreFromTransientSystemUiIfNeeded(eventPkg)
        }
        val fg = currentForegroundPackage
        if (fg.isNullOrBlank() ||
            BankingAppRegistry.isAllowed(fg) ||
            transientSystemUiActive ||
            !AccessibilityCapabilitiesManager.isInteractiveWindowsEnabled(this)
        ) {
            return
        }
        val nowMono = SystemClock.elapsedRealtime()
        if (nowMono - lastWindowsChangedHandledMonoMs < WINDOWS_CHANGED_DEBOUNCE_MS) {
            return
        }
        lastWindowsChangedHandledMonoMs = nowMono
        val updatedVisible = A11yWindowStateHandler.resolveVisibleApplicationPackages(this, windowFilter, fg)
        val shouldNotify = synchronized(visibleStateLock) {
            if (currentForegroundPackage != fg ||
                BankingAppRegistry.isAllowed(fg) ||
                transientSystemUiActive ||
                updatedVisible == visibleApplicationPackages
            ) {
                false
            } else {
                windowVisibilitySeq.incrementAndGet()
                visibleApplicationPackages = updatedVisible
                true
            }
        }
        if (shouldNotify) {
            eventBus.emitFromAccessibility(fg, null, updatedVisible)
            OnDemandA11yController.onForegroundObservedByA11y(applicationContext, fg, updatedVisible)
            refreshCapabilities()
        }
    }

    private fun handleWindowContentChanged(evt: AccessibilityEvent) {
        val pkg: String?
        val className: String?
        val windowId: Int
        try {
            if (evt.isPassword) return
            pkg = evt.packageName?.toString()
            if (pkg.isNullOrBlank() || pkg == packageName || BankingAppRegistry.isAllowed(pkg)) {
                return
            }
            className = evt.className?.toString()
            windowId = evt.windowId
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading AccessibilityEvent fields in handleWindowContentChanged")
            return
        }
        val startElapsedMs = SystemClock.elapsedRealtime()
        var allowLeadingPageShield = false
        try {
            if (transientSystemUiActive &&
                pkg != RecentsLockGuardPackages.SYSTEM_UI_PACKAGE &&
                pkg == currentForegroundPackage &&
                A11yWindowStateHandler.resolveFocusedWindowPackageSafely(this) == pkg
            ) {
                restoreFromTransientSystemUiIfNeeded(pkg)
            }
            clearSystemUiShadeIfNeeded(pkg)
            val recentsGuard = RecentsLockGuardModule.getInstance()
            if (recentsGuard.isGuardActive() && recentsGuard.isLauncherContentChangeTarget(this, pkg)) {
                recentsGuard.onLauncherContentChanged(this, pkg, className, evt)
            }
            val snapshot = A11yEventSnapshot(
                packageName = pkg,
                className = className,
                eventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                windowId = windowId,
                isPassword = false,
                epoch = backgroundDispatcher.currentEpoch()
            )
            allowLeadingPageShield = backgroundDispatcher.onContentChanged(snapshot)
            if (allowLeadingPageShield && PageShieldAccessibilityHook.getInstance().hasActiveRulesForPackage(pkg)) {
                backgroundDispatcher.scheduleEpochTask(0L, snapshot.epoch) { shouldAbort ->
                    PageShieldAccessibilityHook.getInstance().evaluateFromBackground(
                        service = this,
                        packageName = pkg,
                        className = className,
                        scheduleRetryIfAbsent = true,
                        bypassThrottle = false,
                        isStillValid = {
                            !shouldAbort() &&
                                !BankingAppRegistry.isAllowed(pkg) &&
                                (pkg == currentForegroundPackage || pkg in visibleApplicationPackages)
                        }
                    )
                }
            }
        } finally {
            val elapsedMs = SystemClock.elapsedRealtime() - startElapsedMs
            if (elapsedMs >= PerformanceBlackBoxMonitor.A11Y_SLOW_EVENT_THRESHOLD_MS) {
                recordA11yEventTimingElapsed(pkg, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, elapsedMs)
            }
        }
    }

    private fun recordA11yEventTiming(packageName: String?, eventType: Int, startElapsedMs: Long) {
        val elapsedMs = SystemClock.elapsedRealtime() - startElapsedMs
        recordA11yEventTimingElapsed(packageName, eventType, elapsedMs)
    }

    private fun recordA11yEventTimingElapsed(packageName: String?, eventType: Int, elapsedMs: Long) {
        val monitor = perfMonitor ?: GlobalContext.getOrNull()
            ?.getOrNull<PerformanceBlackBoxMonitor>()
            ?.also { perfMonitor = it }
        monitor?.recordA11yEventTiming(packageName, eventType, elapsedMs)
    }

    private fun restoreFromTransientSystemUiIfNeeded(pkg: String?) {
        if (!transientSystemUiActive) return
        if (pkg.isNullOrBlank() || pkg == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE) return
        AccessibilityCapabilitiesManager.withCapabilityLock {
            if (transientSystemUiActive) {
                transientSystemUiActive = false
                AccessibilityCapabilitiesManager.syncServiceInfo(
                    service = this,
                    foregroundPackageProvider = { resolveCapabilityPackage() },
                    visiblePackagesProvider = { visibleApplicationPackages }
                )
            }
        }
    }

    private fun resolveActiveWindowIdSafely(): Int {
        return try {
            val root = rootInActiveWindow ?: return ForegroundAppEventBus.UNKNOWN_WINDOW_ID
            try {
                root.windowId
            } finally {
                AccessibilityTreeWalker.safeRecycle(root)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed resolving active window id on connect")
            ForegroundAppEventBus.UNKNOWN_WINDOW_ID
        }
    }

    private fun clearSystemUiShadeIfNeeded(pkg: String?) {
        if (!systemUiShadeActive) return
        if (pkg.isNullOrBlank() || pkg == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE) return
        systemUiShadeActive = false
        visionAiDelegate.onSystemUiShadeChanged(false)
    }

    private fun handleWindowStateChanged(event: AccessibilityEvent) {
        val packageName = event.packageName?.toString()
            ?: A11yWindowStateHandler.resolveFocusedWindowPackageSafely(this)
            ?: return
        val className = event.className?.toString()

        // 1. فلترة النوافذ غير التطبيقية وطبقة التعتيم الذاتية والعابرة (مع تمرير SystemUI وPopupWindow لحارس قفل التطبيقات الحديثة فقط)
        if (windowFilter.isNonApplicationOrSelfOverlayEvent(this, event, packageName, className)) {
            A11yWindowStateHandler.handleNonApplicationOrSelfOverlayEvent(
                service = this,
                packageName = packageName,
                className = className,
                event = event,
                currentForegroundPackage = currentForegroundPackage,
                onActivateSystemUiShade = {
                    if (!systemUiShadeActive) {
                        systemUiShadeActive = true
                        visionAiDelegate.onSystemUiShadeChanged(true)
                    }
                },
                onActivateTransientSystemUi = {
                    AccessibilityCapabilitiesManager.withCapabilityLock {
                        transientSystemUiActive = true
                        AccessibilityCapabilitiesManager.syncServiceInfo(
                            service = this,
                            foregroundPackageProvider = { resolveCapabilityPackage() },
                            visiblePackagesProvider = { visibleApplicationPackages }
                        )
                    }
                }
            )
            return
        }

        clearSystemUiShadeIfNeeded(packageName)

        val eventWindowId = try {
            event.windowId
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading event.windowId in handleWindowStateChanged")
            ForegroundAppEventBus.UNKNOWN_WINDOW_ID
        }
        val isImeWindow = className != null && (
            className.contains("SoftInputWindow", ignoreCase = true) ||
                className.contains("InputMethod", ignoreCase = true)
            )

        // 2. بوابة فورية للتطبيقات البنكية: تصفير المهام المعلقة وإدخال الخدمة الخمول 0ms بدون أي IPC أو قفل على الخيط الرئيسي
        if (BankingAppRegistry.isAllowed(packageName)) {
            windowVisibilitySeq.incrementAndGet()
            val bankEpoch = backgroundDispatcher.bumpEpochAndCancel()
            currentForegroundPackage = packageName
            transientSystemUiActive = false
            visibleApplicationPackages = emptySet()
            eventBus.emitFromAccessibility(
                packageName = packageName,
                className = className,
                visiblePackages = emptySet(),
                windowId = eventWindowId,
                isImeWindow = isImeWindow
            )
            OnDemandA11yController.scheduleBankingStandbyAsync(applicationContext, packageName)
            WordShieldAccessibilityModule.getInstance().onForegroundStateReset(packageName)
            HiddenBrowserShieldAccessibilityModule.getInstance().cancelPendingAndUpdateForeground(packageName)
            PageShieldAccessibilityHook.getInstance().onForegroundStateReset(packageName)
            RecentsLockGuardModule.getInstance().invalidateForForegroundSwitch()
            backgroundDispatcher.scheduleEpochTask(0L, bankEpoch) { shouldAbort ->
                if (shouldAbort() || currentForegroundPackage != packageName) return@scheduleEpochTask
                AccessibilityCapabilitiesManager.withCapabilityLock {
                    if (shouldAbort() || currentForegroundPackage != packageName) return@withCapabilityLock
                    AccessibilityCapabilitiesManager.syncServiceInfo(
                        service = this,
                        foregroundPackageProvider = { resolveCapabilityPackage() },
                        visiblePackagesProvider = { emptySet() }
                    )
                }
            }
            return
        }

        // 3. رفع جيل الواجهة قبل التوزيع لإجهاض أي فحص خلفي متقادم فوراً
        val visSeq = windowVisibilitySeq.incrementAndGet()
        val epoch = backgroundDispatcher.bumpEpochAndCancel()

        // 4. تحديث الحالة الفورية وإرسال الحدث إلى الناقل المركزي بدون أي IPC على الخيط الرئيسي
        val initialVisible = if (packageName != currentForegroundPackage) {
            setOf(packageName)
        } else {
            visibleApplicationPackages.ifEmpty { setOf(packageName) }
        }
        currentForegroundPackage = packageName
        transientSystemUiActive = false
        visibleApplicationPackages = initialVisible
        eventBus.emitFromAccessibility(
            packageName = packageName,
            className = className,
            visiblePackages = initialVisible,
            windowId = eventWindowId,
            isImeWindow = isImeWindow
        )

        val isPassword = try {
            event.isPassword
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading event.isPassword in handleWindowStateChanged; defaulting to false")
            false
        }

        // 5. ترحيل العمليات الحاجزة (مزامنة القدرات، جلب النوافذ، ومراقب الخدمة عند الطلب) إلى الخلفية قبل الفحص الشجري
        backgroundDispatcher.scheduleEpochTask(0L, epoch) { shouldAbort ->
            if (shouldAbort() ||
                currentForegroundPackage != packageName ||
                BankingAppRegistry.isAllowed(packageName)
            ) {
                return@scheduleEpochTask
            }
            // مزامنة القدرات أولاً لتفعيل FLAG_RETRIEVE_INTERACTIVE_WINDOWS قبل قراءة service.windows
            var capsSynced = false
            AccessibilityCapabilitiesManager.withCapabilityLock {
                if (!shouldAbort() &&
                    currentForegroundPackage == packageName &&
                    !BankingAppRegistry.isAllowed(packageName)
                ) {
                    capsSynced = AccessibilityCapabilitiesManager.syncServiceInfo(
                        service = this,
                        foregroundPackageProvider = { resolveCapabilityPackage() },
                        visiblePackagesProvider = { visibleApplicationPackages }
                    )
                }
            }
            if (capsSynced && !shouldAbort() && currentForegroundPackage == packageName) {
                val guard = RecentsLockGuardModule.getInstance()
                if (guard.isGuardActive()) {
                    guard.onCapabilitiesSynced(this, packageName)
                }
            }
            if (shouldAbort() ||
                currentForegroundPackage != packageName ||
                BankingAppRegistry.isAllowed(packageName)
            ) {
                return@scheduleEpochTask
            }
            val resolvedVisible = try {
                A11yWindowStateHandler.resolveVisibleApplicationPackages(this, windowFilter, packageName)
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed resolving visible application packages in background")
                initialVisible
            }
            val visibleChanged = synchronized(visibleStateLock) {
                if (shouldAbort() ||
                    windowVisibilitySeq.get() != visSeq ||
                    currentForegroundPackage != packageName ||
                    BankingAppRegistry.isAllowed(packageName)
                ) {
                    return@scheduleEpochTask
                }
                if (resolvedVisible != visibleApplicationPackages) {
                    visibleApplicationPackages = resolvedVisible
                    true
                } else {
                    false
                }
            }
            if (visibleChanged) {
                eventBus.emitFromAccessibility(
                    packageName = packageName,
                    className = className,
                    visiblePackages = resolvedVisible,
                    windowId = eventWindowId,
                    isImeWindow = isImeWindow
                )
                var visCapsSynced = false
                AccessibilityCapabilitiesManager.withCapabilityLock {
                    if (!shouldAbort() &&
                        windowVisibilitySeq.get() == visSeq &&
                        currentForegroundPackage == packageName &&
                        !BankingAppRegistry.isAllowed(packageName)
                    ) {
                        visCapsSynced = AccessibilityCapabilitiesManager.syncServiceInfo(
                            service = this,
                            foregroundPackageProvider = { resolveCapabilityPackage() },
                            visiblePackagesProvider = { resolvedVisible }
                        )
                    }
                }
                if (visCapsSynced && !shouldAbort() && currentForegroundPackage == packageName) {
                    val guard = RecentsLockGuardModule.getInstance()
                    if (guard.isGuardActive()) {
                        guard.onCapabilitiesSynced(this, packageName)
                    }
                }
            }
            if (!isPassword &&
                !shouldAbort() &&
                windowVisibilitySeq.get() == visSeq &&
                currentForegroundPackage == packageName &&
                !BankingAppRegistry.isAllowed(packageName)
            ) {
                OnDemandA11yController.onForegroundObservedByA11y(
                    applicationContext,
                    packageName,
                    resolvedVisible
                )
            }
        }

        // 6. عدم فحص أحداث حقول كلمات المرور عبر الوحدات المسجلة وإلغاء أي دفعات معلقة فوراً
        if (isPassword) {
            WordShieldAccessibilityModule.getInstance().cancelPendingTextChange()
            return
        }

        // 7. توزيع الوحدات السريعة فوراً وترحيل الفحص الشجري الثقيل إلى الخلفية
        dispatchForegroundFastAndScheduleBackground(packageName, className, event, epoch)
    }

    private fun schedulePageShieldEventIfTargeted(evt: AccessibilityEvent, eventPkg: String?) {
        if (eventPkg.isNullOrBlank()) return
        if (!PageShieldAccessibilityHook.getInstance().hasActiveRulesForPackage(eventPkg)) return
        val className = try {
            evt.className?.toString()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading evt.className for PageShield offload")
            null
        }
        if (PageShieldAccessibilityHook.isNoisyEventClass(className)) return
        val now = SystemClock.elapsedRealtime()
        val prev = lastPageShieldEventDispatchMs.get()
        if (now - prev in 0L until PAGE_SHIELD_EVENT_THROTTLE_MS ||
            !lastPageShieldEventDispatchMs.compareAndSet(prev, now)
        ) {
            return
        }
        val epoch = backgroundDispatcher.currentEpoch()
        backgroundDispatcher.scheduleEpochTask(0L, epoch) { shouldAbort ->
            PageShieldAccessibilityHook.getInstance().evaluateFromBackground(
                service = this,
                packageName = eventPkg,
                className = className,
                scheduleRetryIfAbsent = true,
                bypassThrottle = false,
                isStillValid = {
                    !shouldAbort() &&
                        !BankingAppRegistry.isAllowed(eventPkg) &&
                        (eventPkg == currentForegroundPackage || eventPkg in visibleApplicationPackages)
                }
            )
        }
    }

    private fun dispatchForegroundFastAndScheduleBackground(
        packageName: String,
        className: String?,
        event: AccessibilityEvent?,
        epoch: Long
    ) {
        var actionTaken = false
        var schedulePageShieldBg = false
        var scheduleWordShieldBg = false
        var scheduleTelegramLinkBg = false
        var scheduleHiddenBrowserBg = false
        var scheduleUnmanagedBrowserBg = false

        for (module in AccessibilityModuleRegistry.getModules()) {
            try {
                when (module) {
                    is PageShieldAccessibilityHook -> {
                        module.onForegroundStateReset(packageName)
                        if (!actionTaken && module.hasActiveRulesForPackage(packageName)) {
                            schedulePageShieldBg = true
                        }
                    }
                    is WordShieldAccessibilityModule -> {
                        module.onForegroundStateReset(packageName)
                        if (!actionTaken && module.mayBeTargetedForBackgroundScan(this, packageName)) {
                            scheduleWordShieldBg = true
                        }
                    }
                    is com.drmohammed.antiporn.telegramlink.TelegramLinkAccessibilityModule -> {
                        if (!actionTaken && module.mayBeTargetedForBackgroundScan(packageName)) {
                            scheduleTelegramLinkBg = true
                        }
                    }
                    is HiddenBrowserShieldAccessibilityModule -> {
                        val (res, needsBgWebView) = module.onForegroundFastPath(
                            service = this,
                            packageName = packageName,
                            className = className,
                            event = event,
                            alreadyBlockedByHigherPriority = actionTaken
                        )
                        if (res == ModuleDispatchResult.ACTION_TAKEN) {
                            actionTaken = true
                        }
                        if (!actionTaken && needsBgWebView) {
                            scheduleHiddenBrowserBg = true
                        }
                    }
                    is com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlGuardModule -> {
                        if (!actionTaken && module.isTargetedForBackgroundScan(packageName)) {
                            scheduleUnmanagedBrowserBg = true
                        }
                    }
                    else -> {
                        val res = module.onForegroundChanged(
                            service = this,
                            packageName = packageName,
                            className = className,
                            event = event,
                            alreadyBlockedByHigherPriority = actionTaken
                        )
                        if (res == ModuleDispatchResult.ACTION_TAKEN) {
                            actionTaken = true
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error in fast foreground dispatch for module=%s", module.moduleId)
            }
        }

        if (!actionTaken && (
                schedulePageShieldBg ||
                    scheduleWordShieldBg ||
                    scheduleTelegramLinkBg ||
                    scheduleHiddenBrowserBg ||
                    scheduleUnmanagedBrowserBg
                )
        ) {
            backgroundDispatcher.enqueueForegroundInspection(
                A11yEventSnapshot(
                    packageName = packageName,
                    className = className,
                    eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                    windowId = event?.windowId ?: -1,
                    isPassword = false,
                    epoch = epoch,
                    runWordShield = scheduleWordShieldBg,
                    runHiddenBrowser = scheduleHiddenBrowserBg,
                    runUnmanagedBrowserGuard = scheduleUnmanagedBrowserBg,
                    runPageShield = schedulePageShieldBg,
                    runTelegramLink = scheduleTelegramLinkBg
                )
            )
        }
    }

    private fun registerScreenStateReceiverIfNeeded() {
        if (screenReceiverRegistered.compareAndSet(false, true)) {
            try {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
                ContextCompat.registerReceiver(
                    this,
                    screenStateReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
            } catch (e: Exception) {
                screenReceiverRegistered.set(false)
                Timber.tag(TAG).w(e, "Failed registering screen state receiver")
            }
        }
    }

    private fun unregisterScreenStateReceiverIfNeeded() {
        if (screenReceiverRegistered.compareAndSet(true, false)) {
            try {
                unregisterReceiver(screenStateReceiver)
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Ignored error unregistering screen state receiver")
            }
        }
    }

    override fun onInterrupt() {
        Timber.tag(TAG).w("HisnAccessibilityService onInterrupt called by system")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Timber.tag(TAG).w("HisnAccessibilityService unbinding from system")
        unregisterScreenStateReceiverIfNeeded()
        backgroundDispatcher.bumpEpochAndCancel()
        transientSystemUiActive = false
        systemUiShadeActive = false
        visibleApplicationPackages = emptySet()
        AccessibilityCapabilitiesManager.invalidateCache(this)
        OnDemandA11yController.cancelPendingStandby()
        // فصل نوافذ التعتيم المرتبطة بهذه النسخة لمنع ثغرة النافذة الميتة
        com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager.notifyServiceDestroyed(this)
        visionAiDelegate.stopStandaloneAiEngine()
        if (instance === this) {
            WordShieldAccessibilityModule.getInstance().setBackgroundTaskScheduler(null)
            WordShieldAccessibilityModule.getInstance().setEpochBackgroundTaskScheduler(null)
            HiddenBrowserShieldAccessibilityModule.getInstance().setBackgroundDelayedScheduler(null)
            com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlGuardModule.getInstance()
                .setBackgroundDelayedScheduler(null)
            instance = null
        }
        if (::eventBus.isInitialized) {
            eventBus.setAccessibilityActive(false)
        }
        notifyDisconnectedOnce()
        com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordA11y(
            context = applicationContext,
            action = "SERVICE_UNBIND",
            isSuccess = true
        )
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterScreenStateReceiverIfNeeded()
        backgroundDispatcher.shutdown()
        transientSystemUiActive = false
        systemUiShadeActive = false
        visibleApplicationPackages = emptySet()
        AccessibilityCapabilitiesManager.invalidateCache(this)
        Timber.tag(TAG).i("HisnAccessibilityService destroyed")
        OnDemandA11yController.cancelPendingStandby()
        com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager.notifyServiceDestroyed(this)
        visionAiDelegate.destroy()
        if (instance === this) {
            WordShieldAccessibilityModule.getInstance().setBackgroundTaskScheduler(null)
            WordShieldAccessibilityModule.getInstance().setEpochBackgroundTaskScheduler(null)
            HiddenBrowserShieldAccessibilityModule.getInstance().setBackgroundDelayedScheduler(null)
            com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlGuardModule.getInstance()
                .setBackgroundDelayedScheduler(null)
            instance = null
        }
        try {
            screenshotExecutor.shutdown()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Ignored error shutting down screenshotExecutor")
        }
        if (::eventBus.isInitialized) {
            eventBus.setAccessibilityActive(false)
        }
        notifyDisconnectedOnce()
        com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordA11y(
            context = applicationContext,
            action = "SERVICE_DESTROYED",
            isSuccess = true
        )
    }

    private fun notifyDisconnectedOnce() {
        if (disconnectNotified.compareAndSet(false, true)) {
            AccessibilityCapabilitiesManager.withCapabilityLock {
                currentForegroundPackage = null
            }
            AccessibilityModuleRegistry.notifyServiceDisconnected()
            AccessibilityPolicyCoordinator.onServiceDisconnected(applicationContext)
            AccessibilitySelfActivator.clearIntentionalDisable()
        }
    }

    /**
     * هل التقاط الشباك النظيف بدون طبقة التعتيم مدعوم في النظام الحالي.
     * متاح حصرياً على أندرويد 14+ (API 34+) لأن takeScreenshot في أندرويد 11-13 تلتقط التعتيم أيضاً.
     */
    fun isCleanWindowCaptureSupported(): Boolean = visionAiDelegate.isCleanWindowCaptureSupported()

    /**
     * أخذ لقطة شاشة نظيفة 100% للنافذة التفاعلية بدون طبقة التعتيم (TYPE_ACCESSIBILITY_OVERLAY).
     * متاح على نظام أندرويد 14+ (API 34+) عبر takeScreenshotOfWindow مع استخراج حدود الشباك بدقة
     * وإرجاع كود الخطأ errorCode للجدولة التكيفية وتجاهل أخطاء FLAG_SECURE بصمت.
     *
     * **عقد الملكية (Ownership Contract):** عند عودة [Bitmap] غير فارغ، يكون مملوكاً لمخزن الـ Double-Buffer
     * ويجب على المستدعي إرجاعه إلزامياً عبر [releaseCleanWindowBitmap] بدلاً من استدعاء `bitmap.recycle()` مباشرة.
     */
    fun captureCleanWindowBitmap(onResult: (Bitmap?, Rect, Int) -> Unit) {
        visionAiDelegate.captureCleanWindowBitmap(onResult)
    }

    fun resolveTargetContentBounds(
        targetPackage: String? = null
    ): com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds =
        visionAiDelegate.resolveTargetContentBounds(targetPackage)

    @Deprecated(
        message = "Use the 3-argument captureCleanWindowBitmap overload and release bitmaps via releaseCleanWindowBitmap().",
        replaceWith = ReplaceWith("captureCleanWindowBitmap { bitmap, bounds, _ -> onResult(bitmap, bounds) }")
    )
    fun captureCleanWindowBitmap(onResult: (Bitmap?, Rect) -> Unit) {
        visionAiDelegate.captureCleanWindowBitmap { bitmap, bounds, _ -> onResult(bitmap, bounds) }
    }

    fun releaseCleanWindowBitmap(bitmap: Bitmap) = visionAiDelegate.releaseCapturedBitmap(bitmap)

    /**
     * يزامن حالة محرك حارس غض البصر المستقل (API 34+) وفقاً لتفعيل الميزة في السياسة النشطة.
     * محمي بقفل متزامن وفحص مزدوج لضمان عدم تشغيل نسختين من [com.drmohammed.antiporn.ai.service.AiInferenceCoordinator] بالتوازي أبداً.
     */
    fun syncStandaloneAiState(
        enabled: Boolean,
        policy: com.drmohammed.antiporn.core.model.DevicePolicyBundle? = null
    ) {
        visionAiDelegate.syncStandaloneAiState(enabled = enabled, policy = policy)
        refreshCapabilities()
    }

    companion object {
        private const val TAG = "AntiPorn_A11yService"
        private const val WINDOWS_CHANGED_DEBOUNCE_MS = 200L
        private const val PAGE_SHIELD_EVENT_THROTTLE_MS = 280L
        private val PAGE_SHIELD_EXCLUDED_IDS = setOf(PageShieldAccessibilityHook.MODULE_ID)
        private val WORD_SHIELD_EXCLUDED_IDS = setOf(WordShieldAccessibilityModule.MODULE_ID)
        private val WORD_SHIELD_AND_PAGE_SHIELD_EXCLUDED_IDS = setOf(
            WordShieldAccessibilityModule.MODULE_ID,
            PageShieldAccessibilityHook.MODULE_ID
        )

        @Volatile
        var instance: HisnAccessibilityService? = null
            private set

        @Volatile
        var lastConnectedElapsedMs: Long = -1L
            private set

        @VisibleForTesting
        internal fun setLastConnectedElapsedMsForTesting(value: Long) {
            lastConnectedElapsedMs = value
        }

        @Volatile
        var isStandaloneAiActive: Boolean = false
            private set

        private val _standaloneAiInitErrorFlow = MutableStateFlow("")
        val standaloneAiInitErrorFlow: StateFlow<String> = _standaloneAiInitErrorFlow.asStateFlow()

        @Volatile
        var standaloneAiInitError: String = ""
            internal set(value) {
                field = value
                _standaloneAiInitErrorFlow.value = value
            }

        @Volatile
        var standaloneLastDetection: com.drmohammed.antiporn.ai.service.ScreenAiProjectionService.Companion.LastDetection =
            com.drmohammed.antiporn.ai.service.ScreenAiProjectionService.Companion.LastDetection()
            internal set

        @Volatile
        var standaloneFps: Float = 0f
            internal set

        @Volatile
        var standaloneMetricsSnapshot: com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot =
            com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot()
            internal set

        private val _isStandaloneAiActiveFlow = MutableStateFlow(false)
        val isStandaloneAiActiveFlow: StateFlow<Boolean> = _isStandaloneAiActiveFlow.asStateFlow()

        private fun updateStandaloneAiActive(active: Boolean) {
            isStandaloneAiActive = active
            _isStandaloneAiActiveFlow.value = active
            // The engine handoff completes asynchronously; re-sync capabilities here.
            instance?.refreshCapabilities()
        }
    }
}
