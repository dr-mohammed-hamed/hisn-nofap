package com.drmohammed.antiporn.accessibility.core

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardModule
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserShieldAccessibilityModule
import com.drmohammed.antiporn.pageshield.engine.PageShieldAccessibilityHook
import com.drmohammed.antiporn.wordshield.engine.WordShieldAccessibilityModule
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Idempotent bootstrapper that registers built-in [HisnAccessibilityModule] implementations into
 * [AccessibilityModuleRegistry] and seeds them with the active [DevicePolicyBundle].
 */
object AccessibilityCoreBootstrap {

    private const val TAG = "AntiPorn_A11yBoot"

    private val registrationLock = Any()

    private var modulesRegistered = false

    @Volatile
    private var initialized = false

    /**
     * Ensures accessibility modules are registered and notified of the current policy once.
     * Passing [initialPolicy] avoids re-entrant [PolicyRepository.getInstance] lookups during
     * [PolicyRepository] construction.
     */
    fun ensureInitialized(context: Context, initialPolicy: DevicePolicyBundle? = null) {
        ensureInitializedInternal(context, initialPolicy)
    }

    internal fun ensureInitializedInternal(
        context: Context,
        initialPolicy: DevicePolicyBundle? = null
    ): Boolean {
        if (initialized) return false
        val appContext = context.applicationContext ?: context
        synchronized(registrationLock) {
            if (!modulesRegistered) {
                AccessibilityModuleRegistry.register(PageShieldAccessibilityHook.getInstance())
                AccessibilityModuleRegistry.register(WordShieldAccessibilityModule.getInstance())
                AccessibilityModuleRegistry.register(HiddenBrowserShieldAccessibilityModule.getInstance())
                AccessibilityModuleRegistry.register(
                    com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlGuardModule.getInstance()
                )
                AccessibilityModuleRegistry.register(RecentsLockGuardModule.getInstance())
                AccessibilityModuleRegistry.register(
                    com.drmohammed.antiporn.telegramlink.TelegramLinkAccessibilityModule.getInstance()
                )
                modulesRegistered = true
            }
        }

        val resolvedPolicy = initialPolicy ?: runCatching {
            PolicyRepository.getInstance(appContext).getCurrentPolicy()
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed to resolve initial policy during AccessibilityCoreBootstrap; modules stay unseeded until a policy is supplied")
        }.getOrNull() ?: return false

        AccessibilityModuleRegistry.notifyPolicyUpdated(resolvedPolicy)
        Thread({
            com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlGuardModule
                .getInstance()
                .refreshInstalledBrowsers(appContext)
        }, "hisn-browser-guard-boot").apply {
            isDaemon = true
            start()
        }
        initialized = true
        return true
    }

    @VisibleForTesting
    fun resetForTesting() {
        synchronized(registrationLock) {
            initialized = false
            modulesRegistered = false
        }
    }
}
