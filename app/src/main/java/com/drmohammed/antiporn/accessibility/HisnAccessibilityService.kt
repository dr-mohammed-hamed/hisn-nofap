package com.drmohammed.antiporn.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.accessibility.core.AccessibilityCapabilitiesManager
import com.drmohammed.antiporn.accessibility.core.AccessibilityCoreBootstrap
import com.drmohammed.antiporn.accessibility.core.AccessibilityModuleRegistry
import com.drmohammed.antiporn.accessibility.core.StandaloneVisionAiDelegate
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.accessibility.filter.TransientWindowEventFilter
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardModule
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardPackages
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationGate
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.telemetry.PerformanceBlackBoxMonitor
import com.drmohammed.antiporn.wordshield.engine.WordShieldAccessibilityModule
import com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koin.core.context.GlobalContext
import timber.log.Timber
import java.util.Locale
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

    @Volatile
    var currentForegroundPackage: String? = null
        private set

    @Volatile
    private var transientSystemUiActive: Boolean = false

    @Volatile
    private var perfMonitor: PerformanceBlackBoxMonitor? = null

    private fun resolveCapabilityPackage(): String? =
        if (transientSystemUiActive && RecentsLockGuardModule.getInstance().isGuardActive()) {
            RecentsLockGuardPackages.SYSTEM_UI_PACKAGE
        } else {
            currentForegroundPackage
        }

    fun refreshCapabilities() {
        try {
            AccessibilityCapabilitiesManager.syncServiceInfo(this) { resolveCapabilityPackage() }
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
        OnDemandA11yController.onServiceReconnected(applicationContext)
        eventBus.registerListener(com.drmohammed.antiporn.apptimer.engine.AppTimerSystemActions.foregroundListener)
        AccessibilityModuleRegistry.notifyServiceConnected(this)

        val wakeTriggerPkg = OnDemandA11yController.consumeLastWakeTriggerPackage()
        val initialPkg = wakeTriggerPkg ?: resolveActiveWindowPackageSafely()

        AccessibilityCapabilitiesManager.withCapabilityLock {
            if (!initialPkg.isNullOrBlank() && !windowFilter.isTransientOrIgnored(initialPkg, null)) {
                currentForegroundPackage = initialPkg
            }
            AccessibilityCapabilitiesManager.syncServiceInfo(this) { currentForegroundPackage }
        }

        eventBus.setAccessibilityActive(true)

        val resolvedInitialPkg = currentForegroundPackage
        if (!resolvedInitialPkg.isNullOrBlank()) {
            AccessibilityModuleRegistry.dispatchForegroundChanged(this, resolvedInitialPkg, null, null)
            OnDemandA11yController.onForegroundObservedByA11y(applicationContext, resolvedInitialPkg)
            if (!wakeTriggerPkg.isNullOrBlank() &&
                policy.wordShieldConfig.isEffectivelyActive() &&
                WordShieldScopeResolver.isPackageTargeted(applicationContext, policy.wordShieldConfig, wakeTriggerPkg)
            ) {
                WordShieldAccessibilityModule.getInstance().schedulePostWakeSafetyScan(this, wakeTriggerPkg)
            }
        }

        // مزامنة محرك حارس غض البصر المستقل على أندرويد 14+ وفقاً للسياسة النشطة فقط
        syncStandaloneAiState(policy.isScreenAiEnabledGlobally)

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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val evt = event ?: return
        val eventType = evt.eventType
        if (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // تجاهل صريح: استعلام windows/root المتزامن يسبب ثقلاً أثناء حركات الـ Recents
            return
        }
        if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && evt.isPassword) return
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            isSensitiveEvent(evt)
        ) {
            return
        }

        val startElapsedMs = SystemClock.elapsedRealtime()
        try {
            when (eventType) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    handleWindowStateChanged(evt)
                }
                AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                    restoreFromTransientSystemUiIfNeeded(evt)
                    visionAiDelegate.onViewScrolled()
                    AccessibilityModuleRegistry.dispatchEvent(this, evt)
                }
                else -> {
                    restoreFromTransientSystemUiIfNeeded(evt)
                    AccessibilityModuleRegistry.dispatchEvent(this, evt)
                }
            }
        } finally {
            val elapsedMs = SystemClock.elapsedRealtime() - startElapsedMs
            val monitor = perfMonitor ?: GlobalContext.getOrNull()
                ?.getOrNull<PerformanceBlackBoxMonitor>()
                ?.also { perfMonitor = it }
            monitor?.recordA11yEventTiming(evt.packageName?.toString(), eventType, elapsedMs)
        }
    }

    private fun restoreFromTransientSystemUiIfNeeded(evt: AccessibilityEvent) {
        if (!transientSystemUiActive) return
        val pkg = evt.packageName?.toString()
        if (pkg.isNullOrBlank() || pkg == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE) return
        AccessibilityCapabilitiesManager.withCapabilityLock {
            if (transientSystemUiActive) {
                transientSystemUiActive = false
                AccessibilityCapabilitiesManager.syncServiceInfo(this) { resolveCapabilityPackage() }
            }
        }
    }

    private fun resolveActiveWindowPackageSafely(): String? {
        return try {
            val root = rootInActiveWindow ?: return null
            try {
                root.packageName?.toString()?.takeIf { it.isNotBlank() }
            } finally {
                AccessibilityTreeWalker.safeRecycle(root)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed resolving active window package on connect")
            null
        }
    }

    private fun isSensitiveEvent(evt: AccessibilityEvent): Boolean {
        if (evt.isPassword) return true
        val type = evt.eventType
        val mayCarrySensitiveInput = type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_FOCUSED
        if (!mayCarrySensitiveInput) return false
        val source = try {
            evt.source
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed obtaining event source for sensitive check")
            null
        }
        return try {
            AccessibilityTreeWalker.isSensitiveInputNode(source)
        } finally {
            AccessibilityTreeWalker.safeRecycle(source)
        }
    }

    private fun handleWindowStateChanged(event: AccessibilityEvent) {
        val packageName = event.packageName?.toString() ?: run {
            try {
                val win = windows?.firstOrNull { it != null && it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                val root = win?.root
                try {
                    root?.packageName?.toString()
                } finally {
                    AccessibilityTreeWalker.safeRecycle(root)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed resolving foreground package from focused window")
                null
            }
        } ?: return
        val className = event.className?.toString()

        // 1. فلترة النوافذ العابرة ولوحات المفاتيح وواجهة النظام (مع تمرير SystemUI وPopupWindow لحارس قفل التطبيقات الحديثة فقط)
        if (windowFilter.isTransientOrIgnored(packageName, className)) {
            val isSysUi = packageName == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE
            if (isSysUi) {
                if (!shouldRouteSystemUiToRecentsGuard(className)) {
                    return
                }
                val guard = RecentsLockGuardModule.getInstance()
                if (guard.isGuardActive()) {
                    AccessibilityCapabilitiesManager.withCapabilityLock {
                        transientSystemUiActive = true
                        AccessibilityCapabilitiesManager.syncServiceInfo(this) { resolveCapabilityPackage() }
                    }
                    try {
                        guard.onForegroundChanged(this, packageName, className, event, alreadyBlockedByHigherPriority = false)
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed dispatching transient window to RecentsLockGuardModule")
                    }
                }
            } else if (className?.contains("PopupWindow") == true) {
                val guard = RecentsLockGuardModule.getInstance()
                if (guard.isGuardActive()) {
                    try {
                        guard.onForegroundChanged(this, packageName, className, event, alreadyBlockedByHigherPriority = false)
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed dispatching transient window to RecentsLockGuardModule")
                    }
                }
            }
            return
        }

        // 2. إرسال الحدث إلى الناقل المركزي لتغذية منظومة «وَقْفَة» و«الوقت المتاح» (مع دعم Split-Screen وPiP)
        val visibleAppPackages = resolveVisibleApplicationPackages(packageName)
        eventBus.emitFromAccessibility(packageName, className, visibleAppPackages)

        // 3. تحديث الحزمة النشطة ومزامنة قدرات الخدمة بشكل ذري
        AccessibilityCapabilitiesManager.withCapabilityLock {
            transientSystemUiActive = false
            currentForegroundPackage = packageName
            AccessibilityCapabilitiesManager.syncServiceInfo(this) { resolveCapabilityPackage() }
        }

        // 4. عدم فحص أحداث حقول كلمات المرور عبر الوحدات المسجلة
        if (event.isPassword) return

        // 5. توزيع تغير الواجهة على الوحدات المسجلة
        AccessibilityModuleRegistry.dispatchForegroundChanged(this, packageName, className, event)

        // 6. تغذية مراقب الخدمة عند الطلب لدخول الخمول أو إلغائه
        OnDemandA11yController.onForegroundObservedByA11y(applicationContext, packageName)
    }

    private fun shouldRouteSystemUiToRecentsGuard(className: String?): Boolean {
        val lowerClass = className?.lowercase(Locale.ROOT)
        if (lowerClass != null && SYSTEM_UI_IGNORED_CLASS_MARKERS.any { lowerClass.contains(it) }) {
            return false
        }
        val fg = currentForegroundPackage
        val isPopupLike = lowerClass != null &&
            (lowerClass.contains("popup") || lowerClass.contains("menu") || lowerClass.contains("dialog"))
        if (fg == packageName && !isPopupLike) {
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        if (fg != null && RecentsLockGuardPackages.isLauncherOrRecentsPackage(
                fg,
                LauncherPackageCache.isDefaultLauncher(applicationContext, fg)
            )
        ) {
            return true
        }
        if (RecentsLockGuardModule.getInstance().hasRecentHisnAnchor()) return true
        if (lowerClass == null) return false
        return SYSTEM_UI_RECENTS_CLASS_MARKERS.any { lowerClass.contains(it) }
    }

    private fun resolveVisibleApplicationPackages(primaryPackage: String): Set<String> {
        if (!AccessibilityCapabilitiesManager.isInteractiveWindowsEnabled(this)) {
            return emptySet()
        }
        return try {
            val allWindows = windows ?: return emptySet()
            var appWindowCount = 0
            for (win in allWindows) {
                if (win != null && win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    appWindowCount++
                    if (appWindowCount >= 2) break
                }
            }
            if (appWindowCount <= 1) {
                return setOf(primaryPackage)
            }
            val visible = linkedSetOf<String>()
            for (win in allWindows) {
                if (win == null || win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = win.root ?: continue
                try {
                    val pkg = root.packageName?.toString()
                    if (!pkg.isNullOrBlank() && !windowFilter.isTransientOrIgnored(pkg, null)) {
                        visible.add(pkg)
                    }
                } finally {
                    AccessibilityTreeWalker.safeRecycle(root)
                }
            }
            visible
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed resolving visible multi-window packages")
            emptySet()
        }
    }

    override fun onInterrupt() {
        Timber.tag(TAG).w("HisnAccessibilityService onInterrupt called by system")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Timber.tag(TAG).w("HisnAccessibilityService unbinding from system")
        transientSystemUiActive = false
        AccessibilityCapabilitiesManager.invalidateCache(this)
        OnDemandA11yController.cancelPendingStandby()
        // فصل نوافذ التعتيم المرتبطة بهذه النسخة لمنع ثغرة النافذة الميتة
        com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager.notifyServiceDestroyed(this)
        visionAiDelegate.stopStandaloneAiEngine()
        if (instance === this) {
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
        AccessibilityCapabilitiesManager.invalidateCache(this)
        Timber.tag(TAG).i("HisnAccessibilityService destroyed")
        OnDemandA11yController.cancelPendingStandby()
        com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager.notifyServiceDestroyed(this)
        visionAiDelegate.stopStandaloneAiEngine()
        if (instance === this) {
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
    fun syncStandaloneAiState(enabled: Boolean) {
        visionAiDelegate.syncStandaloneAiState(enabled)
        refreshCapabilities()
    }

    companion object {
        private const val TAG = "AntiPorn_A11yService"

        @Volatile
        var instance: HisnAccessibilityService? = null
            private set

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

        private val SYSTEM_UI_IGNORED_CLASS_MARKERS = listOf(
            "keyguard",
            "notification",
            "status_bar",
            "statusbar",
            "qs",
            "shade"
        )

        private val SYSTEM_UI_RECENTS_CLASS_MARKERS = listOf(
            "recents",
            "overview",
            "task",
            "popup",
            "menu",
            "dialog",
            "bottomsheet",
            "listview",
            "activity"
        )
    }
}
