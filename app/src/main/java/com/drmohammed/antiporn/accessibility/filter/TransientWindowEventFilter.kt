package com.drmohammed.antiporn.accessibility.filter

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.core.AccessibilityCapabilitiesManager
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardModule
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import timber.log.Timber

/**
 * مرشح النوافذ المؤقتة والعابرة ولوحات المفاتيح لخدمة الوصول.
 * يمنع تسريب الأحداث المؤقتة التي قد تقطع جلسات وقفة أو تسبب تكرار الفحص غير المبرر.
 */
class TransientWindowEventFilter(private val context: Context) {

    private val appContext = context.applicationContext ?: context

    @Volatile
    private var lastImeCacheTimeMs: Long = 0L

    @Volatile
    private var cachedImePackages: Set<String> = emptySet()

    @VisibleForTesting
    @Volatile
    internal var canInspectInteractiveWindowsOverride: ((AccessibilityService) -> Boolean)? = null

    /**
     * يفحص ما إذا كان الحدث وارداً من نافذة عابرة أو لوحة مفاتيح يجب تجاهلها.
     *
     * @return true إذا كان الحدث عابراً ويجب إسقاطه، false إذا كان تغيراً حقيقياً في الواجهة.
     */
    fun isTransientOrIgnored(packageName: String, className: String?): Boolean {
        if (packageName.isBlank()) return true

        // 1. استثناء واجهة النظام المؤقتة (شريط الإشعارات، لوحة الصوت، إعدادات سريعة)
        if (packageName == SYSTEM_UI_PACKAGE || packageName == ANDROID_FRAMEWORK_PACKAGE) {
            Timber.tag(TAG).d("Ignored system UI / framework transient window: $packageName ($className)")
            return true
        }

        // 2. استثناء النوافذ المنبثقة التافهة (Popups / Toasts)
        if (className != null && (className.contains("Toast") || className.contains("PopupWindow"))) {
            Timber.tag(TAG).d("Ignored popup / toast window: $className")
            return true
        }

        // 3. استثناء لوحات المفاتيح المفعلة بالجهاز ديناميكياً (مع كاش 60 ثانية لتفادي استهلاك Binder IPC)
        if (isImePackage(packageName)) {
            Timber.tag(TAG).d("Ignored transient IME event: $packageName ($className)")
            return true
        }

        return false
    }

    /**
     * يفحص ما إذا كان حدث تغيير حالة النافذة قادماً من نافذة غير تطبيقية (مثل TYPE_ACCESSIBILITY_OVERLAY / IME / SYSTEM)
     * أو من طبقة التعتيم الذاتية لتطبيق الحصن، مع الحفاظ الكامل على أنشطة التطبيق الحقيقية (TYPE_APPLICATION).
     */
    fun isNonApplicationOrSelfOverlayEvent(
        service: AccessibilityService?,
        event: AccessibilityEvent,
        packageName: String,
        className: String?
    ): Boolean {
        if (isTransientOrIgnored(packageName, className)) return true
        val eventText = runCatching { event.text }
            .onFailure { Timber.tag(TAG).d(it, "Failed reading event.text") }
            .getOrNull()
        if (isSelfBlurOverlay(className, eventText)) return true
        if (service == null) return false

        val ownPkg = runCatching { appContext.packageName }
            .onFailure { Timber.tag(TAG).d(it, "Failed resolving appContext.packageName") }
            .getOrDefault("")
        val guardActive = runCatching { RecentsLockGuardModule.getInstance().isGuardActive() }
            .onFailure { Timber.tag(TAG).d(it, "Failed checking RecentsLockGuard active state") }
            .getOrDefault(true)
        if (shouldSkipWindowsInspection(packageName, ownPkg, className, guardActive)) return false
        if (!canInspectInteractiveWindows(service)) return false

        val windowId = runCatching { event.windowId }
            .onFailure { Timber.tag(TAG).d(it, "Failed reading event.windowId") }
            .getOrDefault(-1)
        if (service is HisnAccessibilityService && ownPkg.isNotBlank() && packageName != ownPkg && windowId < 0) {
            return false
        }
        return isNonApplicationOrSelfOverlayEventInternal(
            windowsProvider = { snapshotWindowsForEvent(service, ownPkg, packageName, windowId) },
            windowId = windowId,
            eventText = eventText,
            packageName = packageName,
            className = className,
            skipPreChecks = true
        )
    }

    @VisibleForTesting
    internal fun canInspectInteractiveWindows(service: AccessibilityService): Boolean {
        canInspectInteractiveWindowsOverride?.let { return it(service) }
        if (AccessibilityCapabilitiesManager.isInteractiveWindowsEnabled(service)) return true
        // HisnAccessibilityService keeps AccessibilityCapabilitiesManager's zero-IPC cache synced.
        if (service is HisnAccessibilityService) return false
        // Honor explicit serviceInfo without FLAG_RETRIEVE_INTERACTIVE_WINDOWS, while allowing bare
        // unmocked JVM test stubs (null/throws) to keep exercising window inspection.
        val info = runCatching { service.serviceInfo }.getOrNull() ?: return true
        return (info.flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0
    }

    private fun readWindowTitleSafely(win: AccessibilityWindowInfo): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) runCatching { win.title?.toString() }.getOrNull() else null

    private fun snapshotWindowsForEvent(
        service: AccessibilityService,
        ownPkg: String,
        packageName: String,
        windowId: Int
    ): List<WindowSnapshot>? = try {
        val rawWindows = service.windows ?: return null
        selectWindowSnapshots(
            rawWindows = rawWindows,
            ownPkg = ownPkg,
            packageName = packageName,
            windowId = windowId,
            idOf = { runCatching { it.id }.getOrDefault(-1) },
            typeOf = { runCatching { it.type }.getOrNull() },
            isFocusedOf = { runCatching { it.isFocused }.getOrDefault(false) },
            titleOf = { readWindowTitleSafely(it) },
            rootPackageProviderOf = { win -> { resolveWindowRootPackageSafely(win) } }
        )
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed inspecting service windows in TransientWindowEventFilter")
        null
    }

    @VisibleForTesting
    internal fun <T> selectWindowSnapshots(
        rawWindows: List<T?>,
        ownPkg: String,
        packageName: String,
        windowId: Int,
        idOf: (T) -> Int,
        typeOf: (T) -> Int?,
        isFocusedOf: (T) -> Boolean,
        titleOf: (T) -> String?,
        rootPackageProviderOf: (T) -> (() -> String?)
    ): List<WindowSnapshot> {
        if (ownPkg.isBlank() || packageName != ownPkg) {
            if (windowId < 0) return emptyList()
            for (win in rawWindows) {
                if (win == null || idOf(win) != windowId) continue
                val winType = typeOf(win)
                return if (winType != null) {
                    listOf(WindowSnapshot(windowId, winType, isFocused = false, title = titleOf(win)))
                } else {
                    emptyList()
                }
            }
            return emptyList()
        }
        return rawWindows.mapNotNull { win ->
            if (win == null) return@mapNotNull null
            val winId = idOf(win)
            val winType = typeOf(win) ?: return@mapNotNull null
            val title = if (winId == windowId) titleOf(win) else null
            WindowSnapshot(winId, winType, isFocusedOf(win), title, rootPackageProvider = rootPackageProviderOf(win))
        }
    }

    @VisibleForTesting
    internal fun shouldSkipWindowsInspection(
        packageName: String,
        ownPackage: String,
        className: String?,
        isRecentsGuardActive: Boolean
    ): Boolean {
        if (isRecentsGuardActive) return false
        if (ownPackage.isBlank() || packageName == ownPackage) return false
        if (packageName == SYSTEM_UI_PACKAGE || packageName == ANDROID_FRAMEWORK_PACKAGE) return false
        if (className.isNullOrBlank()) return false
        return !isSuspiciousThirdPartyOverlayClass(className) && className.endsWith("Activity")
    }

    private fun isSuspiciousThirdPartyOverlayClass(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        return OVERLAY_CLASS_MARKERS.any { className.contains(it, ignoreCase = true) }
    }

    internal class WindowSnapshot(
        val id: Int,
        val type: Int,
        val isFocused: Boolean,
        val title: String? = null,
        val rootPackageName: String? = null
    ) {
        private var rootPackageProvider: (() -> String?)? = null

        @Volatile
        private var rootPackageResolved: Boolean = true

        @Volatile
        private var cachedRootPackageName: String? = rootPackageName

        constructor(
            id: Int,
            type: Int,
            isFocused: Boolean,
            title: String? = null,
            rootPackageName: String? = null,
            rootPackageProvider: (() -> String?)?
        ) : this(id, type, isFocused, title, rootPackageName) {
            this.rootPackageProvider = if (rootPackageName == null) rootPackageProvider else null
            this.rootPackageResolved = rootPackageName != null || rootPackageProvider == null
        }

        fun resolveRootPackageName(): String? {
            if (rootPackageResolved) return cachedRootPackageName
            return synchronized(this) {
                if (rootPackageResolved) {
                    cachedRootPackageName
                } else {
                    val resolved = rootPackageProvider?.invoke()
                    cachedRootPackageName = resolved
                    rootPackageProvider = null
                    rootPackageResolved = true
                    resolved
                }
            }
        }
    }

    @VisibleForTesting
    internal fun isNonApplicationOrSelfOverlayEventInternal(
        windowsProvider: () -> List<WindowSnapshot>?,
        windowId: Int,
        eventText: List<CharSequence?>?,
        packageName: String,
        className: String?,
        skipPreChecks: Boolean = false
    ): Boolean {
        if (!skipPreChecks) {
            if (isTransientOrIgnored(packageName, className)) return true
            if (isSelfBlurOverlay(className, eventText)) return true
        }

        val windows = windowsProvider()
        val matchingWindow = if (windowId >= 0 && !windows.isNullOrEmpty()) {
            windows.firstOrNull { it.id == windowId }
        } else {
            null
        }

        if (matchingWindow != null) {
            if (matchingWindow.title == BLUR_OVERLAY_WINDOW_TITLE) {
                Timber.tag(TAG).d("Ignored self blur overlay window by title: $packageName ($className)")
                return true
            }
            if (matchingWindow.type != AccessibilityWindowInfo.TYPE_APPLICATION) {
                Timber.tag(TAG).d(
                    "Ignored non-application window type=${matchingWindow.type} pkg=$packageName class=$className"
                )
                return true
            }
            return false
        }

        // Guard when windowId is absent from windows snapshot: prevent self non-Activity overlays/dialogs
        // from overwriting foreground when a different TYPE_APPLICATION window is still focused.
        val ownPkg = try {
            appContext.packageName
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed resolving appContext.packageName")
            ""
        }
        if (ownPkg.isNotBlank() && packageName == ownPkg && isSuspiciousSelfNonActivityClass(className)) {
            val otherFocusedAppPkg = findDifferentFocusedApplicationPackage(windows, ownPkg)
            if (otherFocusedAppPkg != null) {
                Timber.tag(TAG).d(
                    "Ignored self non-activity event ($className) while $otherFocusedAppPkg TYPE_APPLICATION is focused"
                )
                return true
            }
        }

        return false
    }

    private fun isSelfBlurOverlay(className: String?, eventText: List<CharSequence?>?): Boolean {
        if (!className.isNullOrBlank() &&
            (className == BLUR_OVERLAY_CLASS_NAME ||
                className == BLUR_OVERLAY_SIMPLE_NAME ||
                className.endsWith(".$BLUR_OVERLAY_SIMPLE_NAME"))
        ) {
            return true
        }
        if (eventText != null) {
            for (item in eventText) {
                if (item != null && item.toString().contains(BLUR_OVERLAY_WINDOW_TITLE)) {
                    return true
                }
            }
        }
        return false
    }

    private fun isSuspiciousSelfNonActivityClass(className: String?): Boolean {
        if (className.isNullOrBlank()) return true
        if (className.contains("BlurOverlayView", ignoreCase = true) ||
            className.contains("Overlay", ignoreCase = true) ||
            className.contains("Dialog", ignoreCase = true) ||
            className.contains("Window", ignoreCase = true)
        ) {
            return true
        }
        return !className.endsWith("Activity")
    }

    private fun findDifferentFocusedApplicationPackage(
        windows: List<WindowSnapshot>?,
        ownPkg: String
    ): String? {
        if (windows.isNullOrEmpty()) return null
        for (win in windows) {
            if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION && win.isFocused) {
                val rootPkg = win.resolveRootPackageName()
                if (!rootPkg.isNullOrBlank() && rootPkg != ownPkg) {
                    return rootPkg
                }
            }
        }
        return null
    }

    private fun resolveWindowRootPackageSafely(win: AccessibilityWindowInfo): String? {
        return try {
            val root = win.root ?: return null
            try {
                root.packageName?.toString()?.takeIf { it.isNotBlank() }
            } finally {
                AccessibilityTreeWalker.safeRecycle(root)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed resolving window root package")
            null
        }
    }

    private fun isImePackage(packageName: String): Boolean {
        val now = try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.currentTimeMillis()
        }
        if (lastImeCacheTimeMs == 0L || (now - lastImeCacheTimeMs > IME_CACHE_TTL_MS)) {
            cachedImePackages = fetchEnabledImePackages()
            lastImeCacheTimeMs = now
        }
        return cachedImePackages.contains(packageName)
    }

    private fun fetchEnabledImePackages(): Set<String> {
        return try {
            val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val imes = imm?.enabledInputMethodList ?: emptyList()
            imes.mapNotNull { it?.packageName?.takeIf { p -> p.isNotBlank() } }.toSet()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving enabled input method packages")
            emptySet()
        }
    }

    companion object {
        private const val TAG = "AntiPorn_WindowFilter"
        private const val IME_CACHE_TTL_MS = 60_000L // دقيقة واحدة
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val ANDROID_FRAMEWORK_PACKAGE = "android"
        private const val BLUR_OVERLAY_CLASS_NAME = "com.drmohammed.antiporn.ai.overlay.BlurOverlayView"
        private const val BLUR_OVERLAY_SIMPLE_NAME = "BlurOverlayView"
        private const val BLUR_OVERLAY_WINDOW_TITLE = "AntiPornScreenBlurOverlay"
        private val OVERLAY_CLASS_MARKERS = listOf(
            "BlurOverlayView",
            "Overlay",
            "Popup",
            "Toast",
            "Dialog",
            "FloatingWindow",
            "InputMethod",
            "SoftInput",
            "SystemWindow",
            "Magnifier"
        )

        @Volatile
        private var instance: TransientWindowEventFilter? = null

        fun getInstance(context: Context): TransientWindowEventFilter {
            return instance ?: synchronized(this) {
                instance ?: TransientWindowEventFilter(context.applicationContext).also { instance = it }
            }
        }
    }
}
