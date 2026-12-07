package com.drmohammed.antiporn.wordshield.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.core.HisnAccessibilityModule
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.accessibility.util.AccessibilityInputHelper
import com.drmohammed.antiporn.accessibility.util.AccessibilityThrottle
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Accessibility module for Word Shield (`priority = 20`).
 * Monitors typed text across browsers and apps locally in O(n) time with zero text logging.
 */
class WordShieldAccessibilityModule internal constructor(
    private val activeServiceProvider: () -> AccessibilityService? = { HisnAccessibilityService.instance },
    private val refreshCapabilitiesCallback: ((AccessibilityService) -> Unit)? = null,
    private val clockMs: () -> Long = { defaultElapsedRealtime() },
    private val eventPackageNameProvider: (AccessibilityEvent) -> String? = { it.packageName?.toString() },
    private val eventWindowIdProvider: (AccessibilityEvent) -> Int = { it.windowId },
    private val eventTypeProvider: (AccessibilityEvent) -> Int = { it.eventType },
    private val isPasswordEventProvider: (AccessibilityEvent) -> Boolean = { it.isPassword },
    private val ownPackageProvider: (AccessibilityService) -> String = { it.applicationContext?.packageName ?: HISN_PACKAGE },
    private val selfSuppressionChecker: (String, Int) -> Boolean = { pkg, winId ->
        AccessibilityInputHelper.shouldSuppressSelfTriggeredEvent(pkg, winId)
    },
    private val editableFocusChecker: (AccessibilityService) -> Boolean = {
        AccessibilityInputHelper.hasEditableFocusedInput(it)
    },
    private val inputTextExtractor: (AccessibilityService, AccessibilityEvent?) -> String? = { service, event ->
        AccessibilityInputHelper.extractInputText(service, event)
    },
    private val reactionExecutor: (AccessibilityService, AccessibilityEvent?, String, WordShieldConfig, DevicePolicyBundle) -> Unit = { service, event, pkg, config, policy ->
        WordShieldReactionExecutor.executeReaction(service, event, pkg, config, policy)
    },
    private val deepBrowserChecker: (Context?, String?) -> Boolean = { ctx, pkg ->
        WordShieldScopeResolver.isDeepBrowserPackage(ctx, pkg)
    },
    private val urlBarExtractor: (AccessibilityService, String) -> String? = { service, pkg ->
        BrowserUrlBarExtractor.extractUrlBarText(service, pkg)
    },
    private val trailingScheduler: ((Long, Runnable) -> Unit)? = null
) : HisnAccessibilityModule {

    override val moduleId: String = MODULE_ID
    override val priority: Int = 20
    override val requirementReason: AccessibilityRequirementReason = AccessibilityRequirementReason.WORD_SHIELD
    override val ignoreOwnPackage: Boolean = true
    override val displayNameResId: Int = R.string.feature_name_word_shield
    override val onboardingReasonResId: Int = R.string.a11y_onboarding_reason_word_shield

    private data class ModuleState(
        val policy: DevicePolicyBundle = DevicePolicyBundle.defaultPolicy(),
        val config: WordShieldConfig = WordShieldConfig(),
        val matcher: WordAhoCorasickMatcher = WordAhoCorasickMatcher.EMPTY
    )

    @Volatile private var state: ModuleState = ModuleState()
    @Volatile private var appContextRef: Context? = null
    @Volatile private var currentForegroundPackage: String? = null
    @Volatile private var lastTypedPackage: String? = null
    @Volatile private var lastTypedText: String = ""

    private val matcherBuildLock = Any()
    private val trailingLock = Any()
    private var pendingTrailingRunnable: Runnable? = null
    private var pendingTrailingPackage: String? = null
    private val postWakeLock = Any()
    private var pendingPostWakeRunnable: Runnable? = null
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val contentThrottle = AccessibilityThrottle(clockMs)
    private val triggerThrottle = AccessibilityThrottle(clockMs)
    private val urlBarThrottle = AccessibilityThrottle(clockMs)

    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean =
        policy.wordShieldConfig.isEffectivelyActive()

    override fun requiredEventTypes(foregroundPackage: String?): Int {
        val ctx = appContextRef ?: activeServiceProvider()?.applicationContext
        if (!WordShieldScopeResolver.isPackageTargeted(ctx, state.config, foregroundPackage)) return 0
        return AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    }

    override fun requiredFlags(foregroundPackage: String?): Int {
        val ctx = appContextRef ?: activeServiceProvider()?.applicationContext
        if (!WordShieldScopeResolver.isPackageTargeted(ctx, state.config, foregroundPackage)) return 0
        return if (deepBrowserChecker(ctx, foregroundPackage)) {
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        } else {
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
    }

    override fun onPolicyUpdated(policy: DevicePolicyBundle) {
        val normalizedConfig = policy.wordShieldConfig.normalized()
        synchronized(matcherBuildLock) {
            val current = state
            val nextMatcher = if (current.config.blockedWords != normalizedConfig.blockedWords) {
                if (normalizedConfig.blockedWords.isEmpty()) WordAhoCorasickMatcher.EMPTY
                else WordAhoCorasickMatcher(normalizedConfig.blockedWords)
            } else current.matcher
            state = ModuleState(policy = policy, config = normalizedConfig, matcher = nextMatcher)
        }
        Timber.tag(TAG).i(
            "WordShield policy updated: enabled=%b, wordCount=%d, reaction=%s",
            normalizedConfig.isEnabled, normalizedConfig.blockedWords.size, normalizedConfig.reaction.name
        )
        val activeService = activeServiceProvider() ?: return
        refreshCapabilitiesCallback?.invoke(activeService) ?: (activeService as? HisnAccessibilityService)?.refreshCapabilities()
    }

    override fun onServiceConnected(service: AccessibilityService) {
        appContextRef = service.applicationContext
        Timber.tag(TAG).d("WordShield module connected to AccessibilityService")
    }

    override fun onServiceDisconnected() {
        cancelPendingTrailingCheck()
        cancelPendingPostWakeScan()
        currentForegroundPackage = null
        lastTypedPackage = null
        lastTypedText = ""
        contentThrottle.clear()
        triggerThrottle.clear()
        urlBarThrottle.clear()
    }

    override fun onForegroundChanged(
        service: AccessibilityService,
        packageName: String,
        className: String?,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        currentForegroundPackage = packageName
        cancelPendingTrailingCheck()
        resetLastTypedIfPackageChanged(packageName)
        if (alreadyBlockedByHigherPriority || !state.config.isEffectivelyActive()) return ModuleDispatchResult.IGNORED
        if (!WordShieldScopeResolver.isPackageTargeted(service.applicationContext, state.config, packageName)) {
            return ModuleDispatchResult.IGNORED
        }
        return evaluateCurrentState(service, event, packageName, allowUrlBar = true)
    }

    override fun onEvent(
        service: AccessibilityService,
        event: AccessibilityEvent,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        val snapshot = state
        if (alreadyBlockedByHigherPriority || !snapshot.config.isEffectivelyActive()) return ModuleDispatchResult.IGNORED
        val eventType = eventTypeProvider(event)
        if (eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return ModuleDispatchResult.IGNORED

        val pkg = eventPackageNameProvider(event)
        if (pkg.isNullOrBlank() || pkg == ownPackageProvider(service) || BankingAppRegistry.isAllowed(pkg) ||
            !WordShieldScopeResolver.isPackageTargeted(service.applicationContext, snapshot.config, pkg)
        ) return ModuleDispatchResult.IGNORED

        currentForegroundPackage = pkg
        resetLastTypedIfPackageChanged(pkg)
        if (selfSuppressionChecker(pkg, eventWindowIdProvider(event)) || isPasswordEventProvider(event)) {
            return ModuleDispatchResult.IGNORED
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (!contentThrottle.shouldAllow("content:$pkg", CONTENT_THROTTLE_MS)) {
                scheduleTrailingCheck(service, pkg)
                return ModuleDispatchResult.IGNORED
            }
            if (!editableFocusChecker(service)) {
                return evaluateUnfocusedOrUrlBar(service, event, pkg, snapshot, throttleUrlBar = true)
            }
        }
        if (triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)) return ModuleDispatchResult.IGNORED
        return evaluateFocusedInputText(service, event, pkg, snapshot)
    }

    private fun resetLastTypedIfPackageChanged(pkg: String) {
        if (lastTypedPackage != null && lastTypedPackage != pkg) {
            lastTypedPackage = null
            lastTypedText = ""
        }
    }

    private fun evaluateFocusedInputText(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        snapshot: ModuleState
    ): ModuleDispatchResult {
        val inputText = inputTextExtractor(service, event)
        if (inputText.isNullOrBlank()) return ModuleDispatchResult.OBSERVED
        lastTypedPackage = pkg
        lastTypedText = inputText
        if (!snapshot.matcher.containsBlockedWord(inputText)) return ModuleDispatchResult.OBSERVED
        lastTypedText = ""
        cancelPendingTrailingCheck()
        triggerReaction(service, event, pkg, snapshot.config, snapshot.policy)
        return ModuleDispatchResult.ACTION_TAKEN
    }

    private fun evaluateUnfocusedOrUrlBar(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        snapshot: ModuleState,
        throttleUrlBar: Boolean
    ): ModuleDispatchResult {
        if (triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)) return ModuleDispatchResult.IGNORED
        if (lastTypedPackage == pkg && lastTypedText.isNotBlank()) {
            val pendingText = lastTypedText
            lastTypedText = ""
            if (snapshot.matcher.containsBlockedWord(pendingText)) {
                triggerReaction(service, event, pkg, snapshot.config, snapshot.policy)
                return ModuleDispatchResult.ACTION_TAKEN
            }
        }
        val urlBarAllowed = !throttleUrlBar || urlBarThrottle.shouldAllow("urlbar:$pkg", URL_BAR_THROTTLE_MS)
        if (urlBarAllowed && checkUrlBarAndTrigger(service, event, pkg, snapshot)) {
            return ModuleDispatchResult.ACTION_TAKEN
        }
        return ModuleDispatchResult.IGNORED
    }

    private fun checkUrlBarAndTrigger(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        snapshot: ModuleState
    ): Boolean {
        if (!deepBrowserChecker(service.applicationContext, pkg)) return false
        val urlText = urlBarExtractor(service, pkg)
        if (!urlText.isNullOrBlank() && snapshot.matcher.containsBlockedWord(urlText)) {
            triggerReaction(service, event, pkg, snapshot.config, snapshot.policy)
            return true
        }
        return false
    }

    private fun evaluateCurrentState(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        allowUrlBar: Boolean
    ): ModuleDispatchResult {
        val snapshot = state
        if (!snapshot.config.isEffectivelyActive() ||
            !WordShieldScopeResolver.isPackageTargeted(service.applicationContext, snapshot.config, pkg) ||
            triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)
        ) return ModuleDispatchResult.IGNORED

        if (editableFocusChecker(service)) {
            val focusedResult = evaluateFocusedInputText(service, event, pkg, snapshot)
            if (focusedResult == ModuleDispatchResult.ACTION_TAKEN) return focusedResult
            if (allowUrlBar && checkUrlBarAndTrigger(service, event, pkg, snapshot)) return ModuleDispatchResult.ACTION_TAKEN
            return ModuleDispatchResult.OBSERVED
        }
        return if (allowUrlBar) evaluateUnfocusedOrUrlBar(service, event, pkg, snapshot, throttleUrlBar = false)
        else ModuleDispatchResult.OBSERVED
    }

    /**
     * Schedules a bounded trailing check for [pkg]. Unlike a pure debounce, this keeps any
     * already-pending timer for the same [pkg] so continuous rapid typing cannot starve checks.
     * If [pkg] changed, the previous timer is replaced.
     */
    private fun scheduleTrailingCheck(service: AccessibilityService, pkg: String) {
        val runnable = object : Runnable {
            override fun run() {
                synchronized(trailingLock) {
                    if (pendingTrailingRunnable !== this) return
                    pendingTrailingRunnable = null
                    pendingTrailingPackage = null
                }
                if (activeServiceProvider() === service && currentForegroundPackage == pkg) {
                    evaluateCurrentState(service, null, pkg, allowUrlBar = true)
                }
            }
        }
        synchronized(trailingLock) {
            if (pendingTrailingRunnable != null && pendingTrailingPackage == pkg) {
                return
            }
            clearPendingRunnableLocked()
            pendingTrailingPackage = pkg
            pendingTrailingRunnable = runnable
            if (trailingScheduler != null) trailingScheduler.invoke(TRAILING_CHECK_DELAY_MS, runnable)
            else mainHandler.postDelayed(runnable, TRAILING_CHECK_DELAY_MS)
        }
    }

    /**
     * Immediately evaluates [pkg] after an OnDemand wake-up and schedules a one-shot delayed
     * safety scan at [POST_WAKE_SAFETY_DELAY_MS] to catch text typed or submitted into the
     * Omnibox/search box during the Android binder connect window.
     */
    fun schedulePostWakeSafetyScan(service: AccessibilityService, pkg: String) {
        if (pkg.isBlank()) return
        val snapshot = state
        if (!snapshot.config.isEffectivelyActive() ||
            !WordShieldScopeResolver.isPackageTargeted(service.applicationContext, snapshot.config, pkg)
        ) return
        if (currentForegroundPackage == null) {
            currentForegroundPackage = pkg
        }
        evaluateCurrentState(service, null, pkg, allowUrlBar = true)

        val runnable = object : Runnable {
            override fun run() {
                synchronized(postWakeLock) {
                    if (pendingPostWakeRunnable !== this) return
                    pendingPostWakeRunnable = null
                }
                if (activeServiceProvider() === service && currentForegroundPackage == pkg) {
                    evaluateCurrentState(service, null, pkg, allowUrlBar = true)
                }
            }
        }
        synchronized(postWakeLock) {
            clearPendingPostWakeLocked()
            pendingPostWakeRunnable = runnable
            if (trailingScheduler != null) trailingScheduler.invoke(POST_WAKE_SAFETY_DELAY_MS, runnable)
            else mainHandler.postDelayed(runnable, POST_WAKE_SAFETY_DELAY_MS)
        }
    }

    private fun cancelPendingTrailingCheck() {
        synchronized(trailingLock) { clearPendingRunnableLocked() }
    }

    private fun clearPendingRunnableLocked() {
        pendingTrailingRunnable?.let { previous ->
            if (trailingScheduler == null) mainHandler.removeCallbacks(previous)
            pendingTrailingRunnable = null
        }
        pendingTrailingPackage = null
    }

    private fun cancelPendingPostWakeScan() {
        synchronized(postWakeLock) { clearPendingPostWakeLocked() }
    }

    private fun clearPendingPostWakeLocked() {
        pendingPostWakeRunnable?.let { previous ->
            if (trailingScheduler == null) mainHandler.removeCallbacks(previous)
            pendingPostWakeRunnable = null
        }
    }

    private fun triggerReaction(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        config: WordShieldConfig,
        policy: DevicePolicyBundle
    ) {
        triggerThrottle.markAction("trigger:$pkg")
        Timber.tag(TAG).i("WordShield triggered reaction=%s for pkg=%s", config.reaction.name, pkg)
        reactionExecutor(service, event, pkg, config, policy)
    }

    companion object {
        private const val TAG = "AntiPorn_WordShieldMod"
        const val MODULE_ID = "word_shield"
        private const val HISN_PACKAGE = "com.drmohammed.antiporn"
        internal const val CONTENT_THROTTLE_MS = 150L
        internal const val TRAILING_CHECK_DELAY_MS = 180L
        internal const val POST_WAKE_SAFETY_DELAY_MS = 350L
        internal const val URL_BAR_THROTTLE_MS = 300L
        internal const val POST_TRIGGER_COOLDOWN_MS = 500L

        private val clockFallbackLogged = AtomicBoolean(false)
        @Volatile private var instance: WordShieldAccessibilityModule? = null

        fun getInstance(): WordShieldAccessibilityModule =
            instance ?: synchronized(this) { instance ?: WordShieldAccessibilityModule().also { instance = it } }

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
