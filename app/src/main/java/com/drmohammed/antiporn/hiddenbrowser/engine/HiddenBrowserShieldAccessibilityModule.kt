package com.drmohammed.antiporn.hiddenbrowser.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.core.HisnAccessibilityModule
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.accessibility.util.AccessibilityThrottle
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Accessibility module for Hidden Browser Shield (`priority = 25`).
 *
 * Enforces per-app rules against both embedded WebViews and Chrome Custom Tabs launched from
 * targeted host applications, while attributing Custom Tab sessions back to their host app.
 */
class HiddenBrowserShieldAccessibilityModule internal constructor(
    private val activeServiceProvider: () -> AccessibilityService? = { HisnAccessibilityService.instance },
    private val refreshCapabilitiesCallback: ((AccessibilityService) -> Unit)? = null,
    private val clockMs: () -> Long = { defaultElapsedRealtime() },
    private val eventPackageNameProvider: (AccessibilityEvent) -> String? = { it.packageName?.toString() },
    private val eventWindowIdProvider: (AccessibilityEvent) -> Int = { it.windowId },
    private val eventTypeProvider: (AccessibilityEvent) -> Int = { it.eventType },
    private val browserPackageChecker: (Context?, String?) -> Boolean = DEFAULT_BROWSER_PACKAGE_CHECKER,
    private val customTabClassChecker: (String?) -> Boolean = { className ->
        HiddenBrowserDetector.isCustomTabClassName(className)
    },
    private val adActivityChecker: (String?) -> Boolean = { className ->
        HiddenBrowserDetector.isExplicitAdActivity(className)
    },
    private val inAppBrowserActivityChecker: (String?) -> Boolean = { className ->
        HiddenBrowserDetector.isExplicitInAppBrowserActivity(className)
    },
    private val webViewPresenceChecker: (AccessibilityService, Int, Int) -> Boolean = DEFAULT_WEBVIEW_PRESENCE_CHECKER,
    private val screenSizeProvider: (AccessibilityService) -> Pair<Int, Int> = { service ->
        val dm = service.resources.displayMetrics
        dm.widthPixels to dm.heightPixels
    },
    private val reactionExecutor: (
        AccessibilityService,
        String,
        HiddenBrowserKind,
        HiddenBrowserShieldConfig,
        DevicePolicyBundle,
        () -> Boolean
    ) -> Unit = { service, hostPackage, kind, config, policy, isStillVisibleCheck ->
        HiddenBrowserReactionExecutor.executeReaction(
            service = service,
            hostPackage = hostPackage,
            browserKind = kind,
            config = config,
            policy = policy,
            isStillVisibleCheck = isStillVisibleCheck
        )
    },
    private val retryDispatcher: CoroutineDispatcher = Dispatchers.Default
) : HisnAccessibilityModule {

    override val moduleId: String = MODULE_ID
    override val priority: Int = 25
    override val requirementReason: AccessibilityRequirementReason = AccessibilityRequirementReason.HIDDEN_BROWSER_SHIELD
    override val ignoreOwnPackage: Boolean = true
    override val displayNameResId: Int = R.string.feature_name_hidden_browser_shield
    override val onboardingReasonResId: Int = R.string.a11y_onboarding_reason_hidden_browser_shield

    private data class ModuleState(
        val policy: DevicePolicyBundle = DevicePolicyBundle.defaultPolicy(),
        val config: HiddenBrowserShieldConfig = HiddenBrowserShieldConfig()
    )

    @Volatile private var state: ModuleState = ModuleState()
    @Volatile private var appContextRef: Context? = null
    @Volatile private var currentForegroundPackage: String? = null
    @Volatile private var lastNonBrowserPackage: String? = null
    @Volatile private var activeCustomTabWindowId: Int = -1
    @Volatile private var activeCustomTabHostPackage: String? = null
    private val retryLock = Any()
    @Volatile private var retryJob: Job? = null
    @Volatile private var coldCacheVerifyJob: Job? = null
    @Volatile private var backgroundDelayedScheduler: ((Long, Runnable) -> Boolean)? = null
    @androidx.annotation.VisibleForTesting
    @Volatile internal var coldCacheBrowserVerifierOverride: ((Context?, String?) -> Boolean)? = null

    private val moduleScope = CoroutineScope(SupervisorJob() + retryDispatcher)
    private val contentThrottle = AccessibilityThrottle(clockMs)
    private val triggerThrottle = AccessibilityThrottle(clockMs)

    fun setBackgroundDelayedScheduler(scheduler: ((Long, Runnable) -> Boolean)?) {
        backgroundDelayedScheduler = scheduler
    }

    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean =
        policy.hiddenBrowserShieldConfig.isEffectivelyActive()

    override fun requiredEventTypes(foregroundPackage: String?): Int {
        return if (state.config.isWebViewTargeted(foregroundPackage)) {
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        } else {
            0
        }
    }

    override fun requiredFlags(foregroundPackage: String?): Int {
        return if (state.config.isWebViewTargeted(foregroundPackage)) {
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        } else {
            0
        }
    }

    override fun onPolicyUpdated(policy: DevicePolicyBundle) {
        val normalized = policy.hiddenBrowserShieldConfig.normalized()
        val wasActive = state.config.isEffectivelyActive()
        state = ModuleState(policy = policy, config = normalized)
        if (!normalized.isEffectivelyActive()) {
            cancelPendingRetry()
            lastNonBrowserPackage = null
            activeCustomTabWindowId = -1
            activeCustomTabHostPackage = null
        } else if (!wasActive) {
            val fg = currentForegroundPackage
            if (!fg.isNullOrBlank() &&
                fg !in TRANSIENT_SYSTEM_PACKAGES &&
                !isBrowserPackageForFastPath(appContextRef, fg)
            ) {
                lastNonBrowserPackage = fg
            }
        }
        Timber.tag(TAG).i(
            "HiddenBrowserShield policy updated: enabled=%b, rules=%d, reaction=%s",
            normalized.isEnabled,
            normalized.appRules.size,
            normalized.reaction.name
        )
        val activeService = activeServiceProvider() ?: return
        refreshCapabilitiesCallback?.invoke(activeService) ?: (activeService as? HisnAccessibilityService)?.refreshCapabilities()
    }

    override fun onServiceConnected(service: AccessibilityService) {
        appContextRef = service.applicationContext
        Timber.tag(TAG).d("HiddenBrowserShield module connected to AccessibilityService")
    }

    override fun onServiceDisconnected() {
        cancelPendingRetry()
        moduleScope.coroutineContext.cancelChildren()
        currentForegroundPackage = null
        lastNonBrowserPackage = null
        activeCustomTabWindowId = -1
        activeCustomTabHostPackage = null
        contentThrottle.clear()
        triggerThrottle.clear()
    }

    fun cancelPendingAndUpdateForeground(packageName: String) {
        currentForegroundPackage = packageName
        cancelPendingRetry()
    }

    /**
     * Executes only O(1) foreground checks (no WebView tree walk) on the main thread.
     * Returns `(dispatchResult, needsBackgroundWebViewScan)`.
     */
    fun onForegroundFastPath(
        service: AccessibilityService,
        packageName: String,
        className: String?,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean
    ): Pair<ModuleDispatchResult, Boolean> {
        currentForegroundPackage = packageName
        cancelPendingRetry()

        val ctx = appContextRef ?: service.applicationContext
        val currentState = state
        val config = currentState.config
        val policy = currentState.policy
        if (!config.isEffectivelyActive()) {
            return ModuleDispatchResult.IGNORED to false
        }

        val isBrowser = isBrowserPackageForFastPath(ctx, packageName)
        val isColdCacheCustomTabCandidate =
            browserPackageChecker === DEFAULT_BROWSER_PACKAGE_CHECKER &&
                !isBrowser &&
                packageName != lastNonBrowserPackage &&
                !BankingAppRegistry.isAllowed(packageName) &&
                InstalledBrowsersCache.peekIsInstalledBrowser(packageName) == null &&
                customTabClassChecker(className)
        if (isColdCacheCustomTabCandidate) {
            val eventWindowId = event?.let(eventWindowIdProvider) ?: -1
            scheduleColdCacheCustomTabVerification(
                service = service,
                ctx = ctx,
                packageName = packageName,
                className = className,
                eventWindowId = eventWindowId,
                alreadyBlockedByHigherPriority = alreadyBlockedByHigherPriority
            )
            return ModuleDispatchResult.OBSERVED to false
        }
        if (!isBrowser) {
            if (packageName !in TRANSIENT_SYSTEM_PACKAGES) {
                lastNonBrowserPackage = packageName
            }
            if (alreadyBlockedByHigherPriority ||
                BankingAppRegistry.isAllowed(packageName) ||
                !config.isWebViewTargeted(packageName) ||
                adActivityChecker(className)
            ) {
                return ModuleDispatchResult.IGNORED to false
            }
            if (inAppBrowserActivityChecker(className)) {
                val triggered = tryTriggerReaction(
                    service = service,
                    hostPackage = packageName,
                    kind = HiddenBrowserKind.IN_APP_ACTIVITY,
                    config = config,
                    policy = policy,
                    isStillVisibleCheck = { currentForegroundPackage == packageName }
                )
                return (if (triggered) ModuleDispatchResult.ACTION_TAKEN else ModuleDispatchResult.OBSERVED) to false
            }
            return ModuleDispatchResult.OBSERVED to true
        }

        val customTabResult = handleBrowserCustomTabForeground(
            service = service,
            ctx = ctx,
            packageName = packageName,
            className = className,
            event = event,
            config = config,
            policy = policy,
            alreadyBlockedByHigherPriority = alreadyBlockedByHigherPriority
        )
        return customTabResult to false
    }

    fun evaluateWebViewFromBackground(
        service: AccessibilityService,
        packageName: String,
        scheduleRetryIfAbsent: Boolean,
        requireForegroundMatch: Boolean = true,
        isStillValid: () -> Boolean
    ): ModuleDispatchResult {
        val checkValid = {
            isStillValid() &&
                (!requireForegroundMatch || currentForegroundPackage == packageName) &&
                !BankingAppRegistry.isAllowed(packageName)
        }
        if (!checkValid()) {
            return ModuleDispatchResult.IGNORED
        }
        val currentState = state
        val config = currentState.config
        if (!config.isWebViewTargeted(packageName)) {
            return ModuleDispatchResult.IGNORED
        }
        if (triggerThrottle.isInCooldown("trigger:$packageName", POST_TRIGGER_COOLDOWN_MS)) {
            return ModuleDispatchResult.IGNORED
        }
        if (isWebViewVisible(service, shouldAbort = { !checkValid() })) {
            if (!checkValid()) {
                return ModuleDispatchResult.IGNORED
            }
            return if (tryTriggerReaction(
                    service = service,
                    hostPackage = packageName,
                    kind = HiddenBrowserKind.WEBVIEW,
                    config = config,
                    policy = currentState.policy,
                    isStillVisibleCheck = {
                        checkValid() && isWebViewVisible(service, shouldAbort = { !checkValid() })
                    }
                )
            ) {
                ModuleDispatchResult.ACTION_TAKEN
            } else {
                ModuleDispatchResult.OBSERVED
            }
        }
        if (scheduleRetryIfAbsent && checkValid()) {
            scheduleDelayedWebViewRetry(service, packageName, isStillValid, requireForegroundMatch)
        }
        return ModuleDispatchResult.OBSERVED
    }

    override fun onForegroundChanged(
        service: AccessibilityService,
        packageName: String,
        className: String?,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        val (fastResult, needsWebViewScan) = onForegroundFastPath(
            service = service,
            packageName = packageName,
            className = className,
            event = event,
            alreadyBlockedByHigherPriority = alreadyBlockedByHigherPriority
        )
        if (!needsWebViewScan) {
            return fastResult
        }
        return evaluateWebViewFromBackground(
            service = service,
            packageName = packageName,
            scheduleRetryIfAbsent = true,
            isStillValid = { currentForegroundPackage == packageName }
        )
    }

    private fun isBrowserPackageForFastPath(ctx: Context?, packageName: String): Boolean =
        if (browserPackageChecker !== DEFAULT_BROWSER_PACKAGE_CHECKER) {
            browserPackageChecker(ctx, packageName)
        } else {
            HiddenBrowserDetector.isBrowserPackageWithoutIpc(packageName)
        }

    private fun scheduleColdCacheCustomTabVerification(
        service: AccessibilityService,
        ctx: Context?,
        packageName: String,
        className: String?,
        eventWindowId: Int,
        alreadyBlockedByHigherPriority: Boolean
    ) {
        synchronized(retryLock) {
            coldCacheVerifyJob?.cancel()
            coldCacheVerifyJob = moduleScope.launch(retryDispatcher) {
                val confirmedBrowser = coldCacheBrowserVerifierOverride?.invoke(ctx, packageName)
                    ?: browserPackageChecker(ctx, packageName)
                val latestState = state
                if (currentForegroundPackage != packageName || !latestState.config.isEffectivelyActive()) {
                    return@launch
                }
                if (confirmedBrowser) {
                    handleBrowserCustomTabForegroundByWindowId(
                        service = service,
                        ctx = ctx,
                        packageName = packageName,
                        className = className,
                        eventWindowId = eventWindowId,
                        config = latestState.config,
                        policy = latestState.policy,
                        alreadyBlockedByHigherPriority = alreadyBlockedByHigherPriority
                    )
                } else {
                    if (packageName !in TRANSIENT_SYSTEM_PACKAGES) {
                        lastNonBrowserPackage = packageName
                    }
                    if (alreadyBlockedByHigherPriority ||
                        BankingAppRegistry.isAllowed(packageName) ||
                        !latestState.config.isWebViewTargeted(packageName) ||
                        adActivityChecker(className)
                    ) {
                        return@launch
                    }
                    if (inAppBrowserActivityChecker(className)) {
                        tryTriggerReaction(
                            service = service,
                            hostPackage = packageName,
                            kind = HiddenBrowserKind.IN_APP_ACTIVITY,
                            config = latestState.config,
                            policy = latestState.policy,
                            isStillVisibleCheck = { currentForegroundPackage == packageName }
                        )
                    } else {
                        evaluateWebViewFromBackground(
                            service = service,
                            packageName = packageName,
                            scheduleRetryIfAbsent = true,
                            isStillValid = { currentForegroundPackage == packageName }
                        )
                    }
                }
            }
        }
    }

    private fun handleBrowserCustomTabForeground(
        service: AccessibilityService,
        ctx: Context?,
        packageName: String,
        className: String?,
        event: AccessibilityEvent?,
        config: HiddenBrowserShieldConfig,
        policy: DevicePolicyBundle,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        if (alreadyBlockedByHigherPriority || !config.isEffectivelyActive()) {
            activeCustomTabWindowId = -1
            activeCustomTabHostPackage = null
            return ModuleDispatchResult.IGNORED
        }
        if (!customTabClassChecker(className)) {
            if (className != null) {
                activeCustomTabWindowId = -1
                activeCustomTabHostPackage = null
            }
            return ModuleDispatchResult.IGNORED
        }
        val eventWindowId = event?.let(eventWindowIdProvider) ?: -1
        return handleBrowserCustomTabForegroundByWindowId(
            service = service,
            ctx = ctx,
            packageName = packageName,
            className = className,
            eventWindowId = eventWindowId,
            config = config,
            policy = policy,
            alreadyBlockedByHigherPriority = alreadyBlockedByHigherPriority
        )
    }

    private fun handleBrowserCustomTabForegroundByWindowId(
        service: AccessibilityService,
        ctx: Context?,
        packageName: String,
        className: String?,
        eventWindowId: Int,
        config: HiddenBrowserShieldConfig,
        policy: DevicePolicyBundle,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        if (alreadyBlockedByHigherPriority || !config.isEffectivelyActive()) {
            activeCustomTabWindowId = -1
            activeCustomTabHostPackage = null
            return ModuleDispatchResult.IGNORED
        }
        if (!customTabClassChecker(className)) {
            if (className != null) {
                activeCustomTabWindowId = -1
                activeCustomTabHostPackage = null
            }
            return ModuleDispatchResult.IGNORED
        }

        val hostPackage = resolveCustomTabHost(config, eventWindowId) ?: return ModuleDispatchResult.IGNORED

        return if (tryTriggerReaction(
                service = service,
                hostPackage = hostPackage,
                kind = HiddenBrowserKind.CUSTOM_TAB,
                config = config,
                policy = policy,
                isStillVisibleCheck = {
                    currentForegroundPackage == packageName &&
                        (coldCacheBrowserVerifierOverride?.invoke(ctx, currentForegroundPackage)
                            ?: browserPackageChecker(ctx, currentForegroundPackage))
                }
            )
        ) {
            ModuleDispatchResult.ACTION_TAKEN
        } else {
            ModuleDispatchResult.OBSERVED
        }
    }

    override fun onEvent(
        service: AccessibilityService,
        event: AccessibilityEvent,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        if (alreadyBlockedByHigherPriority) return ModuleDispatchResult.IGNORED
        if (eventTypeProvider(event) != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return ModuleDispatchResult.IGNORED
        }

        val currentState = state
        val config = currentState.config
        val pkg = eventPackageNameProvider(event)
        if (pkg.isNullOrBlank() || BankingAppRegistry.isAllowed(pkg) || !config.isWebViewTargeted(pkg)) {
            return ModuleDispatchResult.IGNORED
        }
        if (!contentThrottle.shouldAllow("content:$pkg", THROTTLE_INTERVAL_MS)) {
            return ModuleDispatchResult.IGNORED
        }
        if (triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)) {
            return ModuleDispatchResult.IGNORED
        }

        if (!isWebViewVisible(service)) {
            return ModuleDispatchResult.OBSERVED
        }

        return if (tryTriggerReaction(
                service = service,
                hostPackage = pkg,
                kind = HiddenBrowserKind.WEBVIEW,
                config = config,
                policy = currentState.policy,
                isStillVisibleCheck = {
                    currentForegroundPackage == pkg && isWebViewVisible(service)
                }
            )
        ) {
            ModuleDispatchResult.ACTION_TAKEN
        } else {
            ModuleDispatchResult.OBSERVED
        }
    }

    private fun resolveCustomTabHost(
        config: HiddenBrowserShieldConfig,
        eventWindowId: Int
    ): String? {
        val lastHost = lastNonBrowserPackage
        if (config.isCustomTabsTargeted(lastHost)) {
            activeCustomTabWindowId = eventWindowId
            activeCustomTabHostPackage = lastHost
            return lastHost
        }
        if (
            eventWindowId != -1 &&
            eventWindowId == activeCustomTabWindowId &&
            config.isCustomTabsTargeted(activeCustomTabHostPackage)
        ) {
            return activeCustomTabHostPackage
        }
        return null
    }

    private fun isWebViewVisible(
        service: AccessibilityService,
        shouldAbort: () -> Boolean = { false }
    ): Boolean {
        if (shouldAbort()) return false
        val (width, height) = try {
            screenSizeProvider(service)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed resolving screen dimensions")
            return false
        }
        if (shouldAbort()) return false
        return if (webViewPresenceChecker === DEFAULT_WEBVIEW_PRESENCE_CHECKER) {
            HiddenBrowserDetector.isLargeVisibleWebViewPresent(service, width, height, shouldAbort)
        } else {
            webViewPresenceChecker(service, width, height)
        }
    }

    private fun scheduleDelayedWebViewRetry(
        service: AccessibilityService,
        packageName: String,
        isStillValid: () -> Boolean = { true },
        requireForegroundMatch: Boolean = true
    ) {
        val runRetry = {
            val checkValid = {
                isStillValid() &&
                    (!requireForegroundMatch || currentForegroundPackage == packageName) &&
                    !BankingAppRegistry.isAllowed(packageName)
            }
            if (checkValid()) {
                val currentState = state
                val config = currentState.config
                if (config.isWebViewTargeted(packageName) &&
                    !triggerThrottle.isInCooldown("trigger:$packageName", POST_TRIGGER_COOLDOWN_MS) &&
                    isWebViewVisible(service, shouldAbort = { !checkValid() }) &&
                    checkValid()
                ) {
                    tryTriggerReaction(
                        service = service,
                        hostPackage = packageName,
                        kind = HiddenBrowserKind.WEBVIEW,
                        config = config,
                        policy = currentState.policy,
                        isStillVisibleCheck = {
                            checkValid() && isWebViewVisible(service, shouldAbort = { !checkValid() })
                        }
                    )
                }
            }
        }
        val bgScheduler = backgroundDelayedScheduler
        if (bgScheduler != null && bgScheduler.invoke(FOREGROUND_RETRY_DELAY_MS, Runnable { runRetry() })) {
            return
        }
        synchronized(retryLock) {
            retryJob?.cancel()
            retryJob = moduleScope.launch {
                delay(FOREGROUND_RETRY_DELAY_MS)
                runRetry()
            }
        }
    }

    private fun cancelPendingRetry() {
        synchronized(retryLock) {
            retryJob?.cancel()
            retryJob = null
            coldCacheVerifyJob?.cancel()
            coldCacheVerifyJob = null
        }
    }

    private fun tryTriggerReaction(
        service: AccessibilityService,
        hostPackage: String,
        kind: HiddenBrowserKind,
        config: HiddenBrowserShieldConfig,
        policy: DevicePolicyBundle,
        isStillVisibleCheck: () -> Boolean
    ): Boolean {
        if (BankingAppRegistry.isAllowed(hostPackage) ||
            !triggerThrottle.shouldAllow("trigger:$hostPackage", POST_TRIGGER_COOLDOWN_MS)
        ) {
            return false
        }
        Timber.tag(TAG).i(
            "HiddenBrowserShield triggered: host=%s, kind=%s, reaction=%s",
            hostPackage,
            kind.name,
            config.reaction.name
        )
        reactionExecutor(service, hostPackage, kind, config, policy, isStillVisibleCheck)
        return true
    }

    companion object {
        private const val TAG = "AntiPorn_HiddenBrowserMod"
        const val MODULE_ID = "hidden_browser_shield"
        internal const val THROTTLE_INTERVAL_MS = 350L
        internal const val POST_TRIGGER_COOLDOWN_MS = 1_500L
        internal const val FOREGROUND_RETRY_DELAY_MS = 150L

        private val TRANSIENT_SYSTEM_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller"
        )

        @Volatile
        private var instance: HiddenBrowserShieldAccessibilityModule? = null

        fun getInstance(): HiddenBrowserShieldAccessibilityModule =
            instance ?: synchronized(this) {
                instance ?: HiddenBrowserShieldAccessibilityModule().also { instance = it }
            }

        private val DEFAULT_BROWSER_PACKAGE_CHECKER: (Context?, String?) -> Boolean = { ctx, pkg ->
            HiddenBrowserDetector.isBrowserPackage(ctx, pkg)
        }
        private val DEFAULT_WEBVIEW_PRESENCE_CHECKER: (AccessibilityService, Int, Int) -> Boolean = { service, w, h ->
            HiddenBrowserDetector.isLargeVisibleWebViewPresent(service, w, h)
        }
        private val clockFallbackLogged = AtomicBoolean(false)

        private fun defaultElapsedRealtime(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (e: Throwable) {
            if (clockFallbackLogged.compareAndSet(false, true)) {
                Timber.tag(TAG).d(e, "SystemClock.elapsedRealtime unavailable; falling back to System.nanoTime")
            }
            System.nanoTime() / 1_000_000L
        }
    }
}
