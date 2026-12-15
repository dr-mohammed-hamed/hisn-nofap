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
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Accessibility module for Word Shield (`priority = 20`).
 * Monitors typed text, clicked suggestions/results, and semantic search bars in O(n) time
 * with zero text logging.
 */
class WordShieldAccessibilityModule internal constructor(
    private val activeServiceProvider: () -> AccessibilityService? = { HisnAccessibilityService.instance },
    private val refreshCapabilitiesCallback: ((AccessibilityService) -> Unit)? = null,
    private val clockMs: () -> Long = { defaultElapsedRealtime() },
    private val eventPackageNameProvider: (AccessibilityEvent) -> String? = {
        try { it.packageName?.toString() } catch (e: Exception) { Timber.tag(TAG).d(e, "Failed reading event.packageName"); null }
    },
    private val eventWindowIdProvider: (AccessibilityEvent) -> Int = {
        try { it.windowId } catch (e: Exception) { Timber.tag(TAG).d(e, "Failed reading event.windowId"); -1 }
    },
    private val eventTypeProvider: (AccessibilityEvent) -> Int = {
        try { it.eventType } catch (e: Exception) { Timber.tag(TAG).d(e, "Failed reading event.eventType"); 0 }
    },
    private val eventRemovedCountProvider: (AccessibilityEvent) -> Int = {
        try { it.removedCount } catch (e: Exception) { Timber.tag(TAG).d(e, "Failed reading event.removedCount"); 0 }
    },
    private val eventAddedCountProvider: (AccessibilityEvent) -> Int = {
        try { it.addedCount } catch (e: Exception) { Timber.tag(TAG).d(e, "Failed reading event.addedCount"); 0 }
    },
    private val isPasswordEventProvider: (AccessibilityEvent) -> Boolean = {
        try { it.isPassword } catch (e: Exception) { Timber.tag(TAG).d(e, "Failed reading event.isPassword"); true }
    },
    private val ownPackageProvider: (AccessibilityService) -> String = { it.applicationContext?.packageName ?: HISN_PACKAGE },
    private val selfSuppressionChecker: (String, Int) -> Boolean = { pkg, winId ->
        AccessibilityInputHelper.shouldSuppressSelfTriggeredEvent(pkg, winId)
    },
    private val editableFocusChecker: (AccessibilityService, String) -> Boolean = { svc, pkg ->
        AccessibilityInputHelper.hasEditableFocusedInput(svc, pkg)
    },
    private val imeVisibleChecker: (AccessibilityService) -> Boolean = { AccessibilityInputHelper.isImeWindowVisible(it) },
    private val inputTextExtractor: (AccessibilityService, AccessibilityEvent?, String) -> String? = { svc, ev, pkg ->
        AccessibilityInputHelper.extractInputText(svc, ev, pkg)
    },
    private val clickExtractor: (AccessibilityEvent) -> WordShieldClickExtractor.ClickExtractionResult = {
        WordShieldClickExtractor.extract(it)
    },
    private val reactionExecutor: (AccessibilityService, AccessibilityEvent?, String, WordShieldConfig, DevicePolicyBundle) -> Unit = { svc, ev, pkg, cfg, pol ->
        WordShieldReactionExecutor.executeReaction(svc, ev, pkg, cfg, pol)
    },
    private val deepBrowserChecker: (Context?, String?) -> Boolean = { ctx, pkg -> WordShieldScopeResolver.isDeepBrowserPackage(ctx, pkg) },
    private val urlBarExtractor: (AccessibilityService, String) -> String? = { svc, pkg -> BrowserUrlBarExtractor.extractUrlBarText(svc, pkg) },
    private val semanticQueryExtractor: (AccessibilityService, String) -> String? = { svc, pkg -> SemanticQueryExtractor.extractQueryText(svc, pkg) },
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

    private data class NonEditableEraseSignature(
        val pkg: String,
        val length: Int,
        val hash: Int,
        val recordedAtMs: Long
    )

    private fun resolveAppContext(service: AccessibilityService): Context =
        appContextRef ?: service.applicationContext ?: service

    @Volatile private var state: ModuleState = ModuleState()
    @Volatile private var appContextRef: Context? = null
    @Volatile private var currentForegroundPackage: String? = null
    @Volatile private var lastNonEditableEraseSignature: NonEditableEraseSignature? = null

    private val matcherBuildLock = Any()
    private val sessionLock = Any()
    private val sessionTracker = WordInputSessionTracker()
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val trailingSlot by lazy { newDelayedSlot(keepExistingSamePkg = true) }
    private val postWakeSlot by lazy { newDelayedSlot(keepExistingSamePkg = false) }
    private val postSubmitSlot by lazy { newDelayedSlot(keepExistingSamePkg = true) }
    private val contentThrottle = AccessibilityThrottle(clockMs)
    private val triggerThrottle = AccessibilityThrottle(clockMs)
    private val urlBarThrottle = AccessibilityThrottle(clockMs)

    private fun newDelayedSlot(keepExistingSamePkg: Boolean) = WordShieldDelayedSlot(
        keepExistingSamePkg = keepExistingSamePkg,
        mainHandlerProvider = { mainHandler },
        customScheduler = trailingScheduler,
        isStillRelevant = { svc, pkg -> activeServiceProvider() === svc && currentForegroundPackage == pkg },
        onFire = { svc, pkg -> evaluateCurrentState(svc, null, pkg, allowUrlBar = true) }
    )

    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean =
        policy.wordShieldConfig.isEffectivelyActive()

    override fun requiredEventTypes(foregroundPackage: String?): Int {
        val ctx = appContextRef ?: activeServiceProvider()?.applicationContext
        if (!WordShieldScopeResolver.isPackageTargeted(ctx, state.config, foregroundPackage)) return 0
        return AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_VIEW_CLICKED
    }

    override fun requiredFlags(foregroundPackage: String?): Int {
        val ctx = appContextRef ?: activeServiceProvider()?.applicationContext
        if (!WordShieldScopeResolver.isPackageTargeted(ctx, state.config, foregroundPackage)) return 0
        val base = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        return if (deepBrowserChecker(ctx, foregroundPackage)) {
            base or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        } else base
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
        lastNonEditableEraseSignature = null
        if (!normalizedConfig.isEffectivelyActive()) {
            trailingSlot.cancel()
            postWakeSlot.cancel()
            postSubmitSlot.cancel()
            synchronized(sessionLock) { sessionTracker.reset() }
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
        trailingSlot.cancel()
        postWakeSlot.cancel()
        postSubmitSlot.cancel()
        currentForegroundPackage = null
        lastNonEditableEraseSignature = null
        synchronized(sessionLock) { sessionTracker.reset() }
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
        if (currentForegroundPackage != packageName) {
            lastNonEditableEraseSignature = null
        }
        currentForegroundPackage = packageName
        trailingSlot.cancel()
        postWakeSlot.cancel()
        postSubmitSlot.cancel()
        synchronized(sessionLock) { sessionTracker.onPackageChanged(packageName) }
        if (alreadyBlockedByHigherPriority || !state.config.isEffectivelyActive()) return ModuleDispatchResult.IGNORED
        if (!WordShieldScopeResolver.isPackageTargeted(resolveAppContext(service), state.config, packageName)) {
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
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            eventType != AccessibilityEvent.TYPE_VIEW_CLICKED
        ) return ModuleDispatchResult.IGNORED

        val pkg = eventPackageNameProvider(event)
        if (pkg.isNullOrBlank() || pkg == ownPackageProvider(service) || BankingAppRegistry.isAllowed(pkg) ||
            !WordShieldScopeResolver.isPackageTargeted(resolveAppContext(service), snapshot.config, pkg)
        ) return ModuleDispatchResult.IGNORED

        val prevPkg = currentForegroundPackage
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            prevPkg != null &&
            prevPkg != pkg &&
            !editableFocusChecker(service, pkg) &&
            (editableFocusChecker(service, prevPkg) ||
                synchronized(sessionLock) { sessionTracker.isInPostSubmitWindow(prevPkg, clockMs()) })
        ) {
            return ModuleDispatchResult.IGNORED
        }

        if (prevPkg != null && prevPkg != pkg) {
            trailingSlot.cancel()
            postWakeSlot.cancel()
            postSubmitSlot.cancel()
            lastNonEditableEraseSignature = null
        }
        currentForegroundPackage = pkg
        synchronized(sessionLock) { sessionTracker.onPackageChanged(pkg) }
        if (selfSuppressionChecker(pkg, eventWindowIdProvider(event)) || isPasswordEventProvider(event)) {
            return ModuleDispatchResult.IGNORED
        }

        if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            return handleClickEvent(service, event, pkg, snapshot)
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (!contentThrottle.shouldAllow("content:$pkg", CONTENT_THROTTLE_MS)) {
                trailingSlot.schedule(service, pkg, TRAILING_CHECK_DELAY_MS)
                return ModuleDispatchResult.IGNORED
            }
            val hasFocus = editableFocusChecker(service, pkg)
            val isImeVisible = imeVisibleChecker(service)
            val endedOrPostSubmit = synchronized(sessionLock) {
                sessionTracker.hasEndedSession(pkg, hasFocus, isImeVisible) ||
                    (!isImeVisible && sessionTracker.isInPostSubmitWindow(pkg, clockMs()))
            }
            if (!hasFocus || endedOrPostSubmit) {
                return evaluateUnfocusedOrPostSubmit(service, event, pkg, snapshot, throttleUrlBar = true)
            }
            if (triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)) return ModuleDispatchResult.IGNORED
            return evaluateFocusedInputText(service, event, pkg, snapshot, hasFocus, isImeVisible)
        }
        if (triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)) return ModuleDispatchResult.IGNORED
        return evaluateFocusedInputText(service, event, pkg, snapshot, editableFocusChecker(service, pkg), imeVisibleChecker(service))
    }

    private fun handleClickEvent(
        service: AccessibilityService,
        event: AccessibilityEvent,
        pkg: String,
        snapshot: ModuleState
    ): ModuleDispatchResult {
        if (triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)) return ModuleDispatchResult.IGNORED
        val result = clickExtractor(event)
        if (!result.isEditableTarget && result.extractedText.isNotBlank() &&
            snapshot.matcher.containsBlockedWord(result.extractedText)
        ) {
            completeTrigger(service, event, pkg, snapshot)
            return ModuleDispatchResult.ACTION_TAKEN
        }
        return ModuleDispatchResult.OBSERVED
    }

    private fun evaluateFocusedInputText(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        snapshot: ModuleState,
        hasFocus: Boolean,
        isImeVisible: Boolean
    ): ModuleDispatchResult {
        val inputText = inputTextExtractor(service, event, pkg)
        val removed = if (event != null) eventRemovedCountProvider(event) else 0
        val added = if (event != null) eventAddedCountProvider(event) else 0
        if (inputText.isNullOrBlank()) {
            val isTextChangeEvent = event != null && eventTypeProvider(event) == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            if (isTextChangeEvent || removed > 0) {
                synchronized(sessionLock) {
                    if (sessionTracker.currentActivePackage == pkg) {
                        sessionTracker.onInputObserved(pkg, "", removed, added, hasFocus, isImeVisible)
                    }
                }
            }
            return ModuleDispatchResult.OBSERVED
        }
        lastNonEditableEraseSignature = null
        synchronized(sessionLock) {
            sessionTracker.onInputObserved(pkg, inputText, removed, added, hasFocus, isImeVisible)
        }
        if (!snapshot.matcher.containsBlockedWord(inputText)) return ModuleDispatchResult.OBSERVED
        completeTrigger(service, event, pkg, snapshot)
        return ModuleDispatchResult.ACTION_TAKEN
    }

    private fun evaluateUnfocusedOrPostSubmit(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        snapshot: ModuleState,
        throttleUrlBar: Boolean
    ): ModuleDispatchResult {
        if (triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)) return ModuleDispatchResult.IGNORED
        val pendingText = synchronized(sessionLock) { sessionTracker.onSessionEnded(pkg, clockMs()) }
        if (pendingText.isNotBlank() && snapshot.matcher.containsBlockedWord(pendingText)) {
            completeTrigger(service, event, pkg, snapshot)
            return ModuleDispatchResult.ACTION_TAKEN
        }
        val urlBarAllowed = !throttleUrlBar || urlBarThrottle.shouldAllow("urlbar:$pkg", URL_BAR_THROTTLE_MS)
        if (urlBarAllowed && checkSemanticOrUrlBarMatch(service, pkg, snapshot)) {
            completeTrigger(service, event, pkg, snapshot)
            return ModuleDispatchResult.ACTION_TAKEN
        }
        if (synchronized(sessionLock) { sessionTracker.isInPostSubmitWindow(pkg, clockMs()) }) {
            postSubmitSlot.schedule(service, pkg, POST_SUBMIT_DELAY_MS)
        }
        return ModuleDispatchResult.IGNORED
    }

    private fun checkSemanticOrUrlBarMatch(
        service: AccessibilityService,
        pkg: String,
        snapshot: ModuleState
    ): Boolean {
        if (deepBrowserChecker(resolveAppContext(service), pkg)) {
            val urlText = urlBarExtractor(service, pkg)
            if (!urlText.isNullOrBlank() && snapshot.matcher.containsBlockedWord(urlText)) {
                if (shouldSuppressRepeatedNonEditableErase(pkg, snapshot.config, urlText)) {
                    return false
                }
                recordNonEditableEraseIfNeeded(pkg, snapshot.config, urlText)
                return true
            }
        }
        val semanticText = semanticQueryExtractor(service, pkg)
        if (!semanticText.isNullOrBlank() && snapshot.matcher.containsBlockedWord(semanticText)) {
            if (shouldSuppressRepeatedNonEditableErase(pkg, snapshot.config, semanticText)) {
                return false
            }
            recordNonEditableEraseIfNeeded(pkg, snapshot.config, semanticText)
            return true
        }
        return false
    }

    private fun shouldSuppressRepeatedNonEditableErase(
        pkg: String,
        config: WordShieldConfig,
        matchedText: String
    ): Boolean {
        if (config.reaction != WordShieldReaction.ERASE_ONLY) return false
        val sig = lastNonEditableEraseSignature ?: return false
        if (clockMs() - sig.recordedAtMs !in 0L until NON_EDITABLE_ERASE_SUPPRESS_TTL_MS) return false
        return sig.pkg == pkg && sig.length == matchedText.length && sig.hash == matchedText.hashCode()
    }

    private fun recordNonEditableEraseIfNeeded(
        pkg: String,
        config: WordShieldConfig,
        matchedText: String
    ) {
        lastNonEditableEraseSignature = if (config.reaction == WordShieldReaction.ERASE_ONLY) {
            NonEditableEraseSignature(
                pkg = pkg,
                length = matchedText.length,
                hash = matchedText.hashCode(),
                recordedAtMs = clockMs()
            )
        } else {
            null
        }
    }

    private fun evaluateCurrentState(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        allowUrlBar: Boolean
    ): ModuleDispatchResult {
        val snapshot = state
        if (!snapshot.config.isEffectivelyActive() ||
            !WordShieldScopeResolver.isPackageTargeted(resolveAppContext(service), snapshot.config, pkg) ||
            triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)
        ) return ModuleDispatchResult.IGNORED

        val hasFocus = editableFocusChecker(service, pkg)
        val isImeVisible = imeVisibleChecker(service)
        val inEndedOrPostSubmit = synchronized(sessionLock) {
            sessionTracker.hasEndedSession(pkg, hasFocus, isImeVisible) ||
                (!isImeVisible && sessionTracker.isInPostSubmitWindow(pkg, clockMs()))
        }
        if (hasFocus && !inEndedOrPostSubmit) {
            val focusedResult = evaluateFocusedInputText(service, event, pkg, snapshot, hasFocus, isImeVisible)
            if (focusedResult == ModuleDispatchResult.ACTION_TAKEN) return focusedResult
            if (allowUrlBar && checkSemanticOrUrlBarMatch(service, pkg, snapshot)) {
                completeTrigger(service, event, pkg, snapshot)
                return ModuleDispatchResult.ACTION_TAKEN
            }
            return ModuleDispatchResult.OBSERVED
        }
        return if (allowUrlBar) evaluateUnfocusedOrPostSubmit(service, event, pkg, snapshot, throttleUrlBar = false)
        else ModuleDispatchResult.OBSERVED
    }

    fun schedulePostWakeSafetyScan(service: AccessibilityService, pkg: String) {
        if (pkg.isBlank()) return
        val snapshot = state
        if (!snapshot.config.isEffectivelyActive() ||
            !WordShieldScopeResolver.isPackageTargeted(resolveAppContext(service), snapshot.config, pkg)
        ) return
        if (currentForegroundPackage == null) currentForegroundPackage = pkg
        evaluateCurrentState(service, null, pkg, allowUrlBar = true)
        postWakeSlot.schedule(service, pkg, POST_WAKE_SAFETY_DELAY_MS)
    }

    private fun completeTrigger(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        snapshot: ModuleState
    ) {
        synchronized(sessionLock) { sessionTracker.clearAfterTrigger() }
        trailingSlot.cancel()
        postWakeSlot.cancel()
        postSubmitSlot.cancel()
        triggerReaction(service, event, pkg, snapshot.config, snapshot.policy)
    }

    private fun triggerReaction(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        config: WordShieldConfig,
        policy: DevicePolicyBundle
    ) {
        if (!state.config.isEffectivelyActive()) return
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
        internal const val POST_SUBMIT_DELAY_MS = 400L
        internal const val URL_BAR_THROTTLE_MS = 300L
        internal const val POST_TRIGGER_COOLDOWN_MS = 500L
        internal const val NON_EDITABLE_ERASE_SUPPRESS_TTL_MS = 15_000L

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
