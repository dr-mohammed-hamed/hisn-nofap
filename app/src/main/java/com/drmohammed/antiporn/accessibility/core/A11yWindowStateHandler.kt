package com.drmohammed.antiporn.accessibility.core

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.accessibility.filter.TransientWindowEventFilter
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardModule
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardPackages
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserDetector
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserShieldAccessibilityModule
import com.drmohammed.antiporn.pageshield.engine.PageShieldAccessibilityHook
import com.drmohammed.antiporn.wordshield.engine.WordShieldAccessibilityModule
import timber.log.Timber
import java.util.Locale

/**
 * Helper encapsulating AccessibilityService window inspection, SystemUI/Recents routing,
 * sensitive-event filtering, and scroll payload extraction for
 * [com.drmohammed.antiporn.accessibility.HisnAccessibilityService].
 */
internal object A11yWindowStateHandler {

    private const val TAG = "AntiPorn_A11yWindow"

    internal val SYSTEM_UI_IGNORED_CLASS_MARKERS = listOf(
        "keyguard",
        "notification",
        "status_bar",
        "statusbar",
        "qs",
        "shade"
    )

    internal val SYSTEM_UI_RECENTS_CLASS_MARKERS = listOf(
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

    internal data class ScrollPayload(
        val dx: Int,
        val dy: Int,
        val containerBounds: Rect?,
        val windowId: Int = -1,
        val timestampMs: Long = 0L
    )

    fun isSystemUiShadeOrKeyguard(className: String?): Boolean {
        val lowerClass = className?.lowercase(Locale.ROOT) ?: return false
        return SYSTEM_UI_IGNORED_CLASS_MARKERS.any { lowerClass.contains(it) }
    }

    fun resolveActiveWindowPackageSafely(service: AccessibilityService): String? {
        return try {
            val root = service.rootInActiveWindow ?: return null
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

    fun resolveFocusedWindowPackageSafely(service: AccessibilityService): String? {
        return try {
            val win = service.windows?.firstOrNull {
                it != null && it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
            }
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
    }

    fun isSensitiveEvent(evt: AccessibilityEvent): Boolean {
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

    fun shouldRouteSystemUiToRecentsGuard(
        context: Context,
        currentForegroundPackage: String?,
        className: String?
    ): Boolean {
        val lowerClass = className?.lowercase(Locale.ROOT)
        if (lowerClass != null && SYSTEM_UI_IGNORED_CLASS_MARKERS.any { lowerClass.contains(it) }) {
            return false
        }
        val fg = currentForegroundPackage
        val isPopupLike = lowerClass != null &&
            (lowerClass.contains("popup") || lowerClass.contains("menu") || lowerClass.contains("dialog"))
        if (fg == context.packageName && !isPopupLike) {
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        val appContext = context.applicationContext ?: context
        if (fg != null && RecentsLockGuardPackages.isLauncherOrRecentsPackage(
                fg,
                LauncherPackageCache.isDefaultLauncher(appContext, fg)
            )
        ) {
            return true
        }
        if (RecentsLockGuardModule.getInstance().hasRecentHisnAnchor()) return true
        if (lowerClass == null) return false
        return SYSTEM_UI_RECENTS_CLASS_MARKERS.any { lowerClass.contains(it) }
    }

    fun resolveVisibleApplicationPackages(
        service: AccessibilityService,
        windowFilter: TransientWindowEventFilter,
        primaryPackage: String
    ): Set<String> {
        if (!AccessibilityCapabilitiesManager.isInteractiveWindowsEnabled(service)) {
            return setOf(primaryPackage)
        }
        return try {
            val allWindows = service.windows ?: return setOf(primaryPackage)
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
            if (visible.isEmpty()) setOf(primaryPackage) else visible
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed resolving visible multi-window packages")
            setOf(primaryPackage)
        }
    }

    fun extractScrollPayload(evt: AccessibilityEvent): ScrollPayload {
        var dx = 0
        var dy = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                dx = sanitizeScrollDelta(evt.scrollDeltaX)
                dy = sanitizeScrollDelta(evt.scrollDeltaY)
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading scrollDeltaX/Y")
            }
        }
        val containerBounds: Rect? = try {
            val source = evt.source
            if (source != null) {
                try {
                    Rect().also { rect ->
                        source.getBoundsInScreen(rect)
                    }.takeIf { !it.isEmpty }
                } finally {
                    AccessibilityTreeWalker.safeRecycle(source)
                }
            } else {
                null
            }
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading scroll container bounds")
            null
        }
        val windowId = try {
            evt.windowId
        } catch (_: Exception) {
            -1
        }
        val timestampMs = try {
            android.os.SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.nanoTime() / 1_000_000L
        } catch (_: LinkageError) {
            System.nanoTime() / 1_000_000L
        }
        return ScrollPayload(dx, dy, containerBounds, windowId, timestampMs)
    }

    private fun sanitizeScrollDelta(raw: Int): Int =
        if (raw == Int.MIN_VALUE || raw == AccessibilityEvent.INVALID_POSITION) 0 else raw

    fun handleNonApplicationOrSelfOverlayEvent(
        service: AccessibilityService,
        packageName: String,
        className: String?,
        event: AccessibilityEvent,
        currentForegroundPackage: String?,
        onActivateSystemUiShade: () -> Unit,
        onActivateTransientSystemUi: () -> Unit
    ) {
        val isSysUi = packageName == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE
        if (isSysUi) {
            if (isSystemUiShadeOrKeyguard(className)) {
                onActivateSystemUiShade()
            }
            if (!shouldRouteSystemUiToRecentsGuard(service, currentForegroundPackage, className)) {
                return
            }
            val guard = RecentsLockGuardModule.getInstance()
            if (guard.isGuardActive()) {
                onActivateTransientSystemUi()
                dispatchToRecentsGuardSafely(guard, service, packageName, className, event)
            }
        } else if (!BankingAppRegistry.isAllowed(currentForegroundPackage.orEmpty())) {
            val guard = RecentsLockGuardModule.getInstance()
            val isPopup = className?.contains("PopupWindow", ignoreCase = true) == true
            val isToast = className?.contains("Toast", ignoreCase = true) == true
            if (guard.isGuardActive() && (isPopup || (!isToast && guard.isMonitoredOverlayPackage(service, packageName)))) {
                dispatchToRecentsGuardSafely(guard, service, packageName, className, event, isOverlayWindow = true)
            }
        }
    }

    private fun dispatchToRecentsGuardSafely(
        guard: RecentsLockGuardModule,
        service: AccessibilityService,
        packageName: String,
        className: String?,
        event: AccessibilityEvent,
        isOverlayWindow: Boolean = false
    ) {
        try {
            if (isOverlayWindow) {
                guard.onMonitoredOverlayWindow(service, packageName, className, event)
            } else {
                guard.onForegroundChanged(service, packageName, className, event, alreadyBlockedByHigherPriority = false)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed dispatching transient window to RecentsLockGuardModule")
        }
    }

    fun dispatchBackgroundForegroundInspection(
        service: AccessibilityService,
        snapshot: A11yEventSnapshot,
        shouldAbort: () -> Boolean
    ) {
        if (shouldAbort()) return
        var blocked = false
        if (snapshot.runPageShield) {
            val pageRes = PageShieldAccessibilityHook.getInstance().evaluateFromBackground(
                service = service,
                packageName = snapshot.packageName,
                className = snapshot.className,
                scheduleRetryIfAbsent = true,
                bypassThrottle = true,
                isStillValid = { !shouldAbort() }
            )
            if (pageRes == ModuleDispatchResult.ACTION_TAKEN) {
                blocked = true
            }
        }
        if (!blocked && !shouldAbort() && snapshot.runWordShield) {
            val wordShield = WordShieldAccessibilityModule.getInstance()
            if (wordShield.isTargetedForBackgroundScan(service, snapshot.packageName)) {
                val res = wordShield.evaluateFromBackground(
                    service = service,
                    packageName = snapshot.packageName,
                    isStillValid = { !shouldAbort() }
                )
                if (res == ModuleDispatchResult.ACTION_TAKEN) {
                    blocked = true
                }
            }
        }
        if (!blocked && !shouldAbort() && snapshot.runTelegramLink) {
            val tgRes = com.drmohammed.antiporn.telegramlink.TelegramLinkAccessibilityModule.getInstance()
                .evaluateFromBackground(
                    service = service,
                    packageName = snapshot.packageName,
                    isStillValid = { !shouldAbort() }
                )
            if (tgRes == ModuleDispatchResult.ACTION_TAKEN) {
                blocked = true
            }
        }
        if (!blocked && !shouldAbort() && snapshot.runHiddenBrowser &&
            !HiddenBrowserDetector.isExplicitAdActivity(snapshot.className)
        ) {
            val hbRes = HiddenBrowserShieldAccessibilityModule.getInstance().evaluateWebViewFromBackground(
                service = service,
                packageName = snapshot.packageName,
                scheduleRetryIfAbsent = true,
                isStillValid = { !shouldAbort() }
            )
            if (hbRes == ModuleDispatchResult.ACTION_TAKEN) {
                blocked = true
            }
        }
        if (!blocked && !shouldAbort() && snapshot.runUnmanagedBrowserGuard) {
            com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlGuardModule.getInstance()
                .evaluateFromBackground(
                    service = service,
                    packageName = snapshot.packageName,
                    throttle = false,
                    isStillValid = { !shouldAbort() }
                )
        }
    }

    fun dispatchBackgroundContentInspection(
        service: AccessibilityService,
        snapshot: A11yEventSnapshot,
        shouldAbort: () -> Boolean
    ) {
        if (shouldAbort()) return
        var blocked = false
        val pageShield = PageShieldAccessibilityHook.getInstance()
        if (pageShield.requiredEventTypes(snapshot.packageName) != 0) {
            val pageRes = pageShield.evaluateSettledContent(
                service = service,
                packageName = snapshot.packageName,
                className = snapshot.className,
                isStillValid = { !shouldAbort() }
            )
            if (pageRes == ModuleDispatchResult.ACTION_TAKEN) {
                blocked = true
            }
        }
        val wordShield = WordShieldAccessibilityModule.getInstance()
        if (!blocked && !shouldAbort() && wordShield.requiredEventTypes(snapshot.packageName) != 0) {
            val res = wordShield.evaluateFromBackground(
                service = service,
                packageName = snapshot.packageName,
                requireForegroundMatch = false,
                isStillValid = { !shouldAbort() }
            )
            if (res == ModuleDispatchResult.ACTION_TAKEN) {
                blocked = true
            }
        }
        if (!blocked && !shouldAbort()) {
            val hiddenBrowser = HiddenBrowserShieldAccessibilityModule.getInstance()
            if (hiddenBrowser.requiredEventTypes(snapshot.packageName) != 0) {
                val hbRes = hiddenBrowser.evaluateWebViewFromBackground(
                    service = service,
                    packageName = snapshot.packageName,
                    scheduleRetryIfAbsent = false,
                    requireForegroundMatch = false,
                    isStillValid = { !shouldAbort() }
                )
                if (hbRes == ModuleDispatchResult.ACTION_TAKEN) {
                    blocked = true
                }
            }
        }
        if (!blocked && !shouldAbort()) {
            val unmanagedGuard = com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlGuardModule.getInstance()
            if (unmanagedGuard.requiredEventTypes(snapshot.packageName) != 0) {
                val guardRes = unmanagedGuard.evaluateFromBackground(
                    service = service,
                    packageName = snapshot.packageName,
                    throttle = true,
                    isStillValid = { !shouldAbort() }
                )
                if (guardRes == ModuleDispatchResult.ACTION_TAKEN) {
                    blocked = true
                }
            }
        }
        if (!blocked && !shouldAbort()) {
            val tgModule = com.drmohammed.antiporn.telegramlink.TelegramLinkAccessibilityModule.getInstance()
            if ((tgModule.requiredEventTypes(snapshot.packageName) and AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) != 0) {
                tgModule.evaluateFromBackground(
                    service = service,
                    packageName = snapshot.packageName,
                    isStillValid = { !shouldAbort() }
                )
            }
        }
    }
}
