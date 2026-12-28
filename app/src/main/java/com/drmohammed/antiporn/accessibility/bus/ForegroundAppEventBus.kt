package com.drmohammed.antiporn.accessibility.bus

import android.content.Context
import com.drmohammed.antiporn.waqfa.engine.WaqfaInterceptor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArraySet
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

    private val listeners = CopyOnWriteArraySet<ForegroundAppListener>()
    private val listenerEpoch = AtomicLong(0L)
    private val listenerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "HisnEventBusListener").apply { isDaemon = true }
    }

    @Volatile
    private var lastProcessedPackage: String = ""

    @Volatile
    private var lastVisiblePackages: Set<String> = emptySet()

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

    @Synchronized
    private fun dispatchForegroundPackage(
        packageName: String,
        isFromAccessibility: Boolean,
        visiblePackages: Set<String>,
        windowId: Int = UNKNOWN_WINDOW_ID,
        isImeWindow: Boolean = false
    ) {
        if (!isFromAccessibility && _isAccessibilityActive.value) {
            Timber.tag(TAG).d("Dropped fallback dispatch for $packageName because Accessibility is active")
            return
        }

        val isChanged = packageName != lastProcessedPackage || visiblePackages != lastVisiblePackages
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
        _foregroundSnapshot.value = ForegroundSnapshot(
            packageName = packageName,
            visiblePackages = visiblePackages,
            windowId = resolvedWindowId,
            isImeWindow = isImeWindow
        )

        Timber.tag(TAG).d("ForegroundAppEventBus dispatch: pkg=$packageName, changed=$isChanged, fromA11y=$isFromAccessibility")

        // 1. تغذية منظومة «وَقْفَة» فوراً وبأعلى أولوية
        try {
            WaqfaInterceptor.evaluateForegroundPackage(
                context = appContext,
                foregroundPackage = packageName,
                isPackageChanged = isChanged,
                isFromAccessibility = isFromAccessibility,
                visiblePackages = visiblePackages
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error evaluating foreground package in WaqfaInterceptor")
        }

        // 2. إشعار المشتركين الإضافيين المفصولين (مثل AppTimer) في الخلفية مع إسقاط الأحداث المتقادمة
        val dispatchEpoch = listenerEpoch.incrementAndGet()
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
