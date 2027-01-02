package com.drmohammed.antiporn.telegramlink

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.core.HisnAccessibilityModule
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardPackages
import com.drmohammed.antiporn.accessibility.util.AccessibilityThrottle
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.wordshield.engine.BrowserUrlBarExtractor
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * Passive, zero-onboarding Accessibility module that intercepts blocked `t.me` / `telegram.me` /
 * `telegram.dog` links inside supported browsers and redirects them into HisnGram / Telegram.
 *
 * [isRequired] always returns `false` so blocking Telegram Web never triggers Accessibility
 * onboarding on devices that do not already use Accessibility shields.
 */
class TelegramLinkAccessibilityModule internal constructor(
    private val clockMs: () -> Long = { safeElapsedRealtime() },
    private val browserChecker: (Context, String) -> Boolean = { ctx, pkg ->
        InstalledBrowsersCache.isInstalledBrowser(ctx, pkg)
    },
    private val urlBarExtractor: (AccessibilityService, String) -> String? = { service, pkg ->
        BrowserUrlBarExtractor.extractUrlBarText(service, pkg)
    },
    private val launcher: (Context, String, DevicePolicyBundle) -> Boolean = { ctx, tgUri, policy ->
        defaultLaunch(ctx, tgUri, policy)
    }
) : HisnAccessibilityModule {

    private data class PolicySnapshot(
        val policy: DevicePolicyBundle = DevicePolicyBundle(),
        val isRedirectActive: Boolean = false
    )

    override val moduleId: String = "telegram_link_router"
    override val priority: Int = 45
    override val requirementReason: AccessibilityRequirementReason = AccessibilityRequirementReason.CUSTOM_SHIELD
    override val ignoreOwnPackage: Boolean = true

    @Volatile
    private var snapshot = PolicySnapshot()

    @Volatile
    private var appContextRef: Context? = null

    private val scanThrottle = AccessibilityThrottle(clockMs)
    private val lastRedirectMap = ConcurrentHashMap<String, Long>()

    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean = false

    override fun onServiceConnected(service: AccessibilityService) {
        appContextRef = service.applicationContext ?: service
    }

    override fun onServiceDisconnected() {
        appContextRef = null
    }

    override fun onPolicyUpdated(policy: DevicePolicyBundle) {
        snapshot = PolicySnapshot(
            policy = policy,
            isRedirectActive = TelegramLinkPolicyEvaluator.isTelegramLinkRedirectActive(policy)
        )
    }

    override fun requiredEventTypes(foregroundPackage: String?): Int {
        if (!snapshot.isRedirectActive || foregroundPackage.isNullOrBlank()) return 0
        if (isIgnoredSystemOrLauncherPackage(foregroundPackage)) return 0
        if (!isBrowserPackage(foregroundPackage)) return 0
        return AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    }

    override fun requiredFlags(foregroundPackage: String?): Int {
        if (!snapshot.isRedirectActive || foregroundPackage.isNullOrBlank()) return 0
        if (isIgnoredSystemOrLauncherPackage(foregroundPackage)) return 0
        if (!isBrowserPackage(foregroundPackage)) return 0
        return AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
    }

    fun isTargetedForBackgroundScan(packageName: String): Boolean =
        snapshot.isRedirectActive &&
            packageName.isNotBlank() &&
            !isIgnoredSystemOrLauncherPackage(packageName) &&
            isBrowserPackage(packageName)

    fun mayBeTargetedForBackgroundScan(packageName: String): Boolean {
        if (!snapshot.isRedirectActive || packageName.isBlank()) return false
        if (packageName == appContextRef?.packageName ||
            BankingAppRegistry.isAllowed(packageName) ||
            isIgnoredSystemOrLauncherPackage(packageName) ||
            LauncherPackageCache.peekIsDefaultLauncher(packageName)
        ) {
            return false
        }
        return InstalledBrowsersCache.peekIsInstalledBrowser(packageName) ?: true
    }

    private fun isBrowserPackage(packageName: String): Boolean {
        val ctx = appContextRef
        return if (ctx != null) {
            browserChecker(ctx, packageName)
        } else {
            packageName in WordShieldScopeResolver.KNOWN_BROWSER_PACKAGES
        }
    }

    private fun isIgnoredSystemOrLauncherPackage(packageName: String): Boolean =
        RecentsLockGuardPackages.isLauncherOrRecentsPackage(packageName, isDefaultLauncher = false)

    fun evaluateFromBackground(
        service: AccessibilityService,
        packageName: String,
        isStillValid: () -> Boolean = { true }
    ): ModuleDispatchResult {
        if (!isStillValid() || packageName.isBlank()) {
            return ModuleDispatchResult.IGNORED
        }
        return handleBrowserWindow(
            service = service,
            packageName = packageName,
            alreadyBlockedByHigherPriority = false,
            isStillValid = isStillValid
        )
    }

    override fun onForegroundChanged(
        service: AccessibilityService,
        packageName: String,
        className: String?,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        return handleBrowserWindow(service, packageName, alreadyBlockedByHigherPriority)
    }

    override fun onEvent(
        service: AccessibilityService,
        event: AccessibilityEvent,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        if (alreadyBlockedByHigherPriority || !snapshot.isRedirectActive) {
            return ModuleDispatchResult.IGNORED
        }
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() }
            ?: return ModuleDispatchResult.IGNORED
        return handleBrowserWindow(service, pkg, alreadyBlockedByHigherPriority)
    }

    private fun handleBrowserWindow(
        service: AccessibilityService,
        packageName: String,
        alreadyBlockedByHigherPriority: Boolean,
        isStillValid: () -> Boolean = { true }
    ): ModuleDispatchResult {
        val current = snapshot
        if (alreadyBlockedByHigherPriority || !current.isRedirectActive) {
            return ModuleDispatchResult.IGNORED
        }

        val ctx = service.applicationContext ?: service
        if (!browserChecker(ctx, packageName)) {
            return ModuleDispatchResult.IGNORED
        }

        if (!scanThrottle.shouldAllow(packageName, MIN_SCAN_INTERVAL_MS)) {
            return ModuleDispatchResult.IGNORED
        }

        val rawUrl = urlBarExtractor(service, packageName) ?: return ModuleDispatchResult.IGNORED
        if (!isStillValid()) {
            return ModuleDispatchResult.IGNORED
        }
        if (TelegramLinkPolicyEvaluator.isHostExplicitlyAllowed(rawUrl, current.policy)) {
            return ModuleDispatchResult.IGNORED
        }
        val tgUri = TelegramDeepLinkConverter.toTelegramDeepLink(rawUrl)
            ?: return ModuleDispatchResult.IGNORED

        val now = clockMs()
        pruneCooldownMapIfNeeded(now)
        var withinCooldown = false
        lastRedirectMap.compute(tgUri) { _, prev ->
            if (prev != null && (now - prev) in 0L until REDIRECT_COOLDOWN_MS) {
                withinCooldown = true
                prev
            } else {
                now
            }
        }
        if (withinCooldown) {
            return ModuleDispatchResult.OBSERVED
        }

        val launched = runCatching {
            launcher(service, tgUri, current.policy)
        }.onFailure { t ->
            Timber.tag(TAG).w(t, "Failed launching Telegram deep link from browser")
        }.getOrElse { false }

        return if (launched) ModuleDispatchResult.ACTION_TAKEN else ModuleDispatchResult.OBSERVED
    }

    private fun pruneCooldownMapIfNeeded(now: Long) {
        if (lastRedirectMap.size <= MAX_COOLDOWN_ENTRIES) return
        val iterator = lastRedirectMap.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if ((now - entry.value) >= REDIRECT_COOLDOWN_MS || now < entry.value) {
                iterator.remove()
            }
        }
        if (lastRedirectMap.size > MAX_COOLDOWN_ENTRIES) {
            val oldest = lastRedirectMap.entries
                .sortedBy { it.value }
                .take(lastRedirectMap.size - MAX_COOLDOWN_ENTRIES)
            for (entry in oldest) {
                lastRedirectMap.remove(entry.key, entry.value)
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_TgLinkA11y"
        internal const val MIN_SCAN_INTERVAL_MS = 350L
        internal const val REDIRECT_COOLDOWN_MS = 3_000L
        private const val MAX_COOLDOWN_ENTRIES = 32

        @Volatile
        private var instance: TelegramLinkAccessibilityModule? = null

        fun getInstance(): TelegramLinkAccessibilityModule =
            instance ?: synchronized(this) {
                instance ?: TelegramLinkAccessibilityModule().also { instance = it }
            }

        private fun safeElapsedRealtime(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.nanoTime() / 1_000_000L
        }

        private fun defaultLaunch(
            ctx: Context,
            tgUri: String,
            policy: DevicePolicyBundle
        ): Boolean {
            val intent = TelegramClientResolver.buildLaunchIntent(
                context = ctx,
                tgUriString = tgUri,
                policy = policy,
                chooserTitle = ctx.getString(R.string.telegram_link_chooser_title)
            ) ?: return false
            ctx.startActivity(intent)
            return true
        }
    }
}
