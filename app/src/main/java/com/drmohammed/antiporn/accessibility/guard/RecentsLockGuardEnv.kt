package com.drmohammed.antiporn.accessibility.guard

import android.app.KeyguardManager
import android.content.Context
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.core.A11yWindowStateHandler
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import timber.log.Timber

/**
 * Exception-safe Android context and [AccessibilityEvent] field readers for Recents Lock Guard.
 */
internal object RecentsLockGuardEnv {
    private const val TAG = "AntiPorn_RecentsEnv"

    fun safeOwnPackageName(ctx: Context): String = runCatching {
        ctx.packageName.orEmpty()
    }.onFailure { Timber.tag(TAG).d(it, "Failed reading packageName") }.getOrDefault("")

    fun isKeyguardLockedSafely(ctx: Context): Boolean = runCatching {
        (ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
    }.onFailure { Timber.tag(TAG).d(it, "Failed reading keyguard state") }.getOrDefault(false)

    fun isCloakedSafely(ctx: Context): Boolean = runCatching {
        AccessibilitySelfActivator.isCloaked(ctx)
    }.onFailure { Timber.tag(TAG).w(it, "Failed reading cloak state") }.getOrDefault(false)

    fun isDefaultLauncherSafely(ctx: Context, pkg: String): Boolean = runCatching {
        LauncherPackageCache.isDefaultLauncher(ctx, pkg)
    }.onFailure { Timber.tag(TAG).d(it, "Failed resolving default launcher") }.getOrDefault(false)

    fun safeScreenWidthPx(ctx: Context): Int = try {
        ctx.resources?.displayMetrics?.widthPixels ?: 0
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading screen width")
        0
    }

    fun safeEventPackageName(event: AccessibilityEvent?): String = try {
        event?.packageName?.toString().orEmpty()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading event.packageName")
        ""
    }

    fun safeEventType(event: AccessibilityEvent?): Int = try {
        event?.eventType ?: AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading event.eventType")
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    }

    fun safeEventContentDescription(event: AccessibilityEvent): String = try {
        if (event.isPassword) "" else event.contentDescription?.toString().orEmpty()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading event.contentDescription")
        ""
    }

    fun safeEventClassName(event: AccessibilityEvent): String = try {
        event.className?.toString().orEmpty()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading event.className")
        ""
    }

    fun safeEventIsPassword(event: AccessibilityEvent): Boolean? = try {
        event.isPassword
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading event.isPassword")
        null
    }

    fun safeEventContentChangeTypes(event: AccessibilityEvent): Int? = try {
        event.contentChangeTypes
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading event.contentChangeTypes")
        null
    }

    fun isIgnoredSystemUiClass(pkg: String, className: String): Boolean =
        pkg == RecentsLockGuardPackages.SYSTEM_UI_PACKAGE &&
            A11yWindowStateHandler.isSystemUiShadeOrKeyguard(className)

    // SUBTREE(1) | TEXT(2) | CONTENT_DESCRIPTION(4) | PANE_APPEARED(16) | PANE_DISAPPEARED(32) | STATE_DESCRIPTION(64)
    private const val ALLOWED_CONTENT_CHANGE_MASK = 1 or 2 or 4 or 16 or 32 or 64

    fun isAllowedLauncherContentChangeType(changeTypes: Int): Boolean =
        changeTypes == 0 || (changeTypes and ALLOWED_CONTENT_CHANGE_MASK) != 0
}
