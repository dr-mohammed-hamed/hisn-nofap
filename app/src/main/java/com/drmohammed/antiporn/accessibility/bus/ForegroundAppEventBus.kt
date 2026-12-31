package com.drmohammed.antiporn.accessibility.bus

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.waqfa.engine.WaqfaInterceptor
import com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Decoupled subscriber interface for foreground app transitions and Accessibility status changes.
 */
interface ForegroundAppListener {
    fun onForegroundAppChanged(
        context: Context,
        foregroundPackage: String,
        isPackageChanged: Boolean,
        isFromAccessibility: Boolean,
        visiblePackages: Set<String>
    )

    fun onAccessibilityStateChanged(context: Context, isActive: Boolean) {}
}

/**
 * ناقل الأحداث المركزي الموحد لحالة التطبيق النشط في الواجهة (Single Source of Truth).
 * يعزل كلاً من خدمة الوصول ومراقب الـ Fallback عن المستهلكين (Waqfa و AppTimer و AI)،
 * ويوفر مرجعاً وحيداً موحداً (Unified Singleton) لكافة مكونات النظام.
 */
class ForegroundAppEventBus(context: Context) {

    private val appContext = context.applicationContext

    private val _isAccessibilityActive = MutableStateFlow(false)
    val isAccessibilityActive: StateFlow<Boolean> = _isAccessibilityActive.asStateFlow()

    private val _activePackage = MutableStateFlow<String?>(null)
    val activePackage: StateFlow<String?> = _activePackage.asStateFlow()

    private val _visiblePackages = MutableStateFlow<Set<String>>(emptySet())
    val visiblePackages: StateFlow<Set<String>> = _visiblePackages.asStateFlow()

    private val _activeWindowId = MutableStateFlow(UNKNOWN_WINDOW_ID)
    val activeWindowId: StateFlow<Int> = _activeWindowId.asStateFlow()

    internal data class ForegroundSnapshot(
        val packageName: String? = null,
        val visiblePackages: Set<String> = emptySet(),
        val windowId: Int = UNKNOWN_WINDOW_ID,
        val isImeWindow: Boolean = false
    )

    private val _foregroundSnapshot = MutableStateFlow(ForegroundSnapshot())
    internal val foregroundSnapshot: StateFlow<ForegroundSnapshot> = _foregroundSnapshot.asStateFlow()

    private val stateLock = Any()
    private val listeners = CopyOnWriteArraySet<ForegroundAppListener>()
    private val listenerEpoch = AtomicLong(0L)
    private val waqfaDispatchEpoch = AtomicLong(0L)
    private val listenerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "HisnEventBusListener").apply { isDaemon = true }
    }
    private val defaultWaqfaHousekeepingExecutor by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "HisnEventBusWaqfa").apply { isDaemon = true }
        }
    }

    @VisibleForTesting
    internal var waqfaConfigProviderForTesting: (() -> WaqfaConfig?)? = null

    @VisibleForTesting
    internal var waqfaEvaluatorForTesting: ((String, Boolean, Boolean, Set<String>) -> Unit)? = null

    @VisibleForTesting
    internal var waqfaReconcilerForTesting: ((String, Set<String>) -> Unit)? = null

    @VisibleForTesting
    internal var waqfaHousekeepingExecutorOverride: Executor? = null

    @Volatile
    private var lastProcessedPackage: String = ""

    @Volatile
    private var lastVisiblePackages: Set<String> = emptySet()

    @Volatile
    private var lastNonOwnForegroundSnapshot: ForegroundSnapshot? = null

    fun registerListener(listener: ForegroundAppListener) {
        listeners.add(listener)
    }

    fun unregisterListener(listener: ForegroundAppListener) {
        listeners.remove(listener)
    }

    fun setAccessibilityActive(active: Boolean) {
        if (_isAccessibilityActive.value != active) {
            _isAccessibilityActive.value = active
            Timber.tag(TAG).i("Accessibility active state changed -> $active")
            if (listeners.isNotEmpty()) {
                listenerExecutor.execute {
                    for (listener in listeners) {
                        try {
                            listener.onAccessibilityStateChanged(appContext, active)
                        } catch (e: Exception) {
                            Timber.tag(TAG).w(e, "Error notifying listener on accessibility state change")
                        }
                    }
                }
            }
        }
    }

    /**
     * استقبال حدث فوري (0ms) من خدمة الوصول المركزية (HisnAccessibilityService).
     */
    fun emitFromAccessibility(
        packageName: String,
        className: String? = null,
        visiblePackages: Set<String> = emptySet(),
        windowId: Int = UNKNOWN_WINDOW_ID,
        isImeWindow: Boolean = false
    ) {
        if (packageName.isBlank()) return
        dispatchForegroundPackage(
            packageName = packageName,
            isFromAccessibility = true,
            visiblePackages = visiblePackages,
            windowId = windowId,
            isImeWindow = isImeWindow
        )
    }

    /**
     * استقبال حدث من مراقب الاستخدام الاحتياطي (WaqfaForegroundWatcher Fallback).
     */
    fun emitFromFallbackWatcher(packageName: String, windowId: Int = UNKNOWN_WINDOW_ID) {
        if (packageName.isBlank()) return
        if (_isAccessibilityActive.value) {
            Timber.tag(TAG).d("Dropped fallback watcher event for $packageName because Accessibility is active")
            return
        }
        dispatchForegroundPackage(
            packageName = packageName,
            isFromAccessibility = false,
            visiblePackages = emptySet(),
            windowId = windowId,
            isImeWindow = false
        )
    }

    private fun dispatchForegroundPackage(
        packageName: String,
        isFromAccessibility: Boolean,
        visiblePackages: Set<String>,
        windowId: Int = UNKNOWN_WINDOW_ID,
        isImeWindow: Boolean = false
    ) {
        val ownPkg = resolveOwnPackageSafely()
        val isOwnPkg = ownPkg != null && packageName == ownPkg
        val config = if (isOwnPkg) null else peekWaqfaConfigFast()
        val needsInstantSyncInterception = !isOwnPkg && (
            config == null || (
                config.isEnabled && (
                    config.targetPackages.contains(packageName) ||
                        visiblePackages.any { config.targetPackages.contains(it) }
                    )
                )
            )

        val isChanged: Boolean
        val dispatchEpoch: Long
        val needsBgWaqfaHousekeeping: Boolean
        val waqfaEpoch: Long
        synchronized(stateLock) {
            if (!isFromAccessibility && _isAccessibilityActive.value) {
                Timber.tag(TAG).d("Dropped fallback dispatch for $packageName because Accessibility is active")
                return
            }

            isChanged = packageName != lastProcessedPackage || visiblePackages != lastVisiblePackages
            val resolvedWindowId = when {
                windowId >= 0 -> windowId
                !isFromAccessibility || packageName != lastProcessedPackage -> UNKNOWN_WINDOW_ID
                else -> _activeWindowId.value
            }
            lastProcessedPackage = packageName
            lastVisiblePackages = visiblePackages
            _activePackage.value = packageName
            _visiblePackages.value = visiblePackages
            _activeWindowId.value = resolvedWindowId
            val snapshot = ForegroundSnapshot(
                packageName = packageName,
                visiblePackages = visiblePackages,
                windowId = resolvedWindowId,
                isImeWindow = isImeWindow
            )
            _foregroundSnapshot.value = snapshot
            if (!isOwnPkg) {
                lastNonOwnForegroundSnapshot = snapshot
            }
            dispatchEpoch = listenerEpoch.incrementAndGet()
            needsBgWaqfaHousekeeping = !isOwnPkg && !needsInstantSyncInterception && isChanged
            waqfaEpoch = if (needsInstantSyncInterception || needsBgWaqfaHousekeeping) {
                waqfaDispatchEpoch.incrementAndGet()
            } else {
                0L
            }
        }

        Timber.tag(TAG).d("ForegroundAppEventBus dispatch: pkg=$packageName, changed=$isChanged, fromA11y=$isFromAccessibility")

        // 1. تغذية منظومة «وَقْفَة» فوراً (0ms) للتطبيقات المستهدفة، وترحيل صيانة الجلسات غير المستهدفة خارج الخيط الرئيسي
        if (needsInstantSyncInterception) {
            dispatchWaqfaSyncInterception(
                packageName = packageName,
                isChanged = isChanged,
                isFromAccessibility = isFromAccessibility,
                visiblePackages = visiblePackages,
                waqfaEpoch = waqfaEpoch,
                ownPackage = ownPkg
            )
        } else if (needsBgWaqfaHousekeeping) {
            dispatchWaqfaBackgroundHousekeeping(
                packageName = packageName,
                isFromAccessibility = isFromAccessibility,
                visiblePackages = visiblePackages,
                waqfaEpoch = waqfaEpoch,
                ownPackage = ownPkg
            )
        }

        // 2. إشعار المشتركين الإضافيين المفصولين (مثل AppTimer) في الخلفية مع إسقاط الأحداث المتقادمة
        if (listeners.isNotEmpty()) {
            listenerExecutor.execute {
                if (listenerEpoch.get() != dispatchEpoch) {
                    return@execute
                }
                for (listener in listeners) {
                    if (listenerEpoch.get() != dispatchEpoch) {
                        return@execute
                    }
                    try {
                        listener.onForegroundAppChanged(
                            context = appContext,
                            foregroundPackage = packageName,
                            isPackageChanged = isChanged,
                            isFromAccessibility = isFromAccessibility,
                            visiblePackages = visiblePackages
                        )
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "Error notifying ForegroundAppListener")
                    }
                }
            }
        }
    }

    private fun dispatchWaqfaSyncInterception(
        packageName: String,
        isChanged: Boolean,
        isFromAccessibility: Boolean,
        visiblePackages: Set<String>,
        waqfaEpoch: Long,
        ownPackage: String?
    ) {
        if (waqfaDispatchEpoch.get() != waqfaEpoch) {
            return
        }
        try {
            invokeWaqfaEvaluator(packageName, isChanged, isFromAccessibility, visiblePackages)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error evaluating foreground package in WaqfaInterceptor")
        } finally {
            if (waqfaDispatchEpoch.get() != waqfaEpoch) {
                reconcileLatestWaqfaForeground(ownPackage)
            }
        }
    }

    private fun dispatchWaqfaBackgroundHousekeeping(
        packageName: String,
        isFromAccessibility: Boolean,
        visiblePackages: Set<String>,
        waqfaEpoch: Long,
        ownPackage: String?
    ) {
        val executor = waqfaHousekeepingExecutorOverride ?: defaultWaqfaHousekeepingExecutor
        executor.execute {
            if (waqfaDispatchEpoch.get() != waqfaEpoch) {
                return@execute
            }
            try {
                invokeWaqfaEvaluator(packageName, true, isFromAccessibility, visiblePackages)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error running background Waqfa housekeeping for %s", packageName)
            } finally {
                if (waqfaDispatchEpoch.get() != waqfaEpoch) {
                    reconcileLatestWaqfaForeground(ownPackage)
                }
            }
        }
    }

    private fun invokeWaqfaEvaluator(
        packageName: String,
        isChanged: Boolean,
        isFromAccessibility: Boolean,
        visiblePackages: Set<String>
    ) {
        waqfaEvaluatorForTesting?.let {
            it(packageName, isChanged, isFromAccessibility, visiblePackages)
            return
        }
        WaqfaInterceptor.evaluateForegroundPackage(
            context = appContext,
            foregroundPackage = packageName,
            isPackageChanged = isChanged,
            isFromAccessibility = isFromAccessibility,
            visiblePackages = visiblePackages
        )
    }

    private fun reconcileLatestWaqfaForeground(ownPackage: String?) {
        val latest = lastNonOwnForegroundSnapshot ?: return
        val latestPkg = latest.packageName
        if (!latestPkg.isNullOrBlank() && latestPkg != ownPackage) {
            waqfaReconcilerForTesting?.let {
                it(latestPkg, latest.visiblePackages)
                return
            }
            WaqfaSessionManager.getInstance(appContext)
                .onForegroundPackageChanged(latestPkg, latest.visiblePackages)
        }
    }

    private fun resolveOwnPackageSafely(): String? = try {
        appContext.packageName
    } catch (_: Exception) {
        null
    }

    private fun peekWaqfaConfigFast(): WaqfaConfig? {
        waqfaConfigProviderForTesting?.let { return it() }
        return try {
            PolicyRepository.getInstance(appContext).getCurrentPolicy().waqfaConfig
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "AntiPorn_EventBus"
        const val UNKNOWN_WINDOW_ID = -1

        @Volatile
        private var instance: ForegroundAppEventBus? = null

        /**
         * الوصول للنسخة الوحيدة المعتمدة من الناقل المركزي عبر كافة العمليات والخدمات.
         */
        fun getInstance(context: Context): ForegroundAppEventBus {
            return instance ?: synchronized(this) {
                instance ?: ForegroundAppEventBus(context.applicationContext).also { instance = it }
            }
        }

        /**
         * تعيين المرجع الوحيد (مفيد للاختبارات وللربط مع Koin).
         */
        fun setInstance(bus: ForegroundAppEventBus?) {
            instance = bus
        }
    }
}
