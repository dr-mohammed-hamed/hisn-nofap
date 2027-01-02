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
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.accessibility.core.HisnAccessibilityModule
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.accessibility.util.AccessibilityInputHelper
import com.drmohammed.antiporn.accessibility.util.AccessibilityThrottle
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
    private val urlBarExtractor: (AccessibilityService, String) -> String? = DEFAULT_URL_BAR_EXTRACTOR,
    private val semanticQueryExtractor: (AccessibilityService, String) -> String? = DEFAULT_SEMANTIC_EXTRACTOR,
    private val trailingScheduler: ((Long, Runnable) -> Unit)? = null,
    private val focusedInputInspector: (AccessibilityService, String) -> FocusedInputInspection = { svc, pkg ->
        WordShieldFastEventEvaluator.inspectFocusedInput(svc, pkg)
    },
    private val focusedInputSensitiveChecker: (AccessibilityService) -> Boolean = { svc ->
        WordShieldFastEventEvaluator.isFocusedInputSensitive(svc)
    }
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
        val matcher: WordAhoCorasickMatcher = WordAhoCorasickMatcher.EMPTY,
        val matcherRevision: Long = 0L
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
    private val currentForegroundPackageRef = AtomicReference<String?>(null)
    private var currentForegroundPackage: String?
        get() = currentForegroundPackageRef.get()
        set(value) { currentForegroundPackageRef.set(value) }
    @Volatile private var lastNonEditableEraseSignature: NonEditableEraseSignature? = null

    private val matcherBuildLock = Any()
    private val sessionLock = Any()
    private val triggerLock = Any()
    private val navigationScanLock = Any()
    @Volatile private var navigationScanGeneration: Long = 0L
    private val pendingNavigationRunnables = mutableListOf<Runnable>()
    private val sessionTracker = WordInputSessionTracker()
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val trailingSlot by lazy { newDelayedSlot(keepExistingSamePkg = true) }
    private val postWakeSlot by lazy { newDelayedSlot(keepExistingSamePkg = false) }
    private val postSubmitSlot by lazy { newDelayedSlot(keepExistingSamePkg = true) }
    private val contentThrottle = AccessibilityThrottle(clockMs)
    private val triggerThrottle = AccessibilityThrottle(clockMs)
    private val urlBarThrottle = AccessibilityThrottle(clockMs)
    private val asyncCoordinator = WordShieldAsyncEventCoordinator(
        isClickInCooldown = { pkg -> triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS) },
        fallbackDelayedScheduler = { trailingScheduler },
        onEvaluateClick = { svc, snapshot, shouldAbort -> evaluateClickSnapshotAsync(svc, snapshot, shouldAbort) },
        onEvaluateTextChange = { svc, snapshot, shouldAbort -> evaluateTextChangeSnapshotAsync(svc, snapshot, shouldAbort) },
        isBlockedClick = { snapshot -> isBlockedClickSnapshot(snapshot) }
    )

    internal val currentMatcherRevision: Long
        get() = state.matcherRevision

    private fun isBlockedClickSnapshot(snapshot: WordShieldAsyncEventSnapshot): Boolean {
        if (snapshot.isPassword ||
            snapshot.isSourceSensitiveOrEditable ||
            WordShieldFastEventEvaluator.isEditableInputClass(snapshot.className)
        ) {
            return false
        }
        val text = WordShieldFastEventEvaluator.extractClickText(snapshot)
        return text.isNotBlank() && state.matcher.containsBlockedWord(text)
    }

    fun setBackgroundTaskScheduler(scheduler: ((Long, Runnable) -> Boolean)?) {
        asyncCoordinator.setBackgroundTaskScheduler(scheduler)
    }

    fun setEpochBackgroundTaskScheduler(scheduler: ((Long, Long, (() -> Boolean) -> Unit) -> Boolean)?) {
        asyncCoordinator.setEpochBackgroundTaskScheduler(scheduler)
    }

    internal fun cancelPendingTextChange() {
        asyncCoordinator.cancelPending()
    }

    private fun newDelayedSlot(keepExistingSamePkg: Boolean) = WordShieldDelayedSlot(
        keepExistingSamePkg = keepExistingSamePkg,
        mainHandlerProvider = { mainHandler },
        customScheduler = { delayMs, runnable ->
            val testScheduler = trailingScheduler
            if (testScheduler != null) {
                testScheduler.invoke(delayMs, runnable)
            } else {
                val bgScheduler = asyncCoordinator.getBackgroundTaskScheduler()
                if (bgScheduler == null || !bgScheduler.invoke(delayMs, runnable)) {
                    mainHandler.postDelayed(runnable, delayMs)
                }
            }
        },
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
        var configChanged = false
        var wordsChanged = false
        var exitedAllAppsMode = false
        synchronized(matcherBuildLock) {
            val current = state
            configChanged = current.config != normalizedConfig
            wordsChanged = current.config.blockedWords != normalizedConfig.blockedWords
            exitedAllAppsMode = current.config.isEffectivelyActive() &&
                current.config.scopeMode == WordShieldScopeMode.ALL_APPS &&
                normalizedConfig.isEffectivelyActive() &&
                normalizedConfig.scopeMode != WordShieldScopeMode.ALL_APPS
            val nextMatcher = if (wordsChanged) {
                if (normalizedConfig.blockedWords.isEmpty()) WordAhoCorasickMatcher.EMPTY
                else WordAhoCorasickMatcher(normalizedConfig.blockedWords)
            } else current.matcher
            val nextRevision = if (wordsChanged) current.matcherRevision + 1L else current.matcherRevision
            state = ModuleState(
                policy = policy,
                config = normalizedConfig,
                matcher = nextMatcher,
                matcherRevision = nextRevision
            )
        }
        lastNonEditableEraseSignature = null
        if (!normalizedConfig.isEffectivelyActive()) {
            trailingSlot.cancel()
            postWakeSlot.cancel()
            postSubmitSlot.cancel()
            cancelNavigationSafetyScans()
            cancelPendingTextChange()
            synchronized(sessionLock) { sessionTracker.reset() }
        } else {
            if (wordsChanged) {
                cancelPendingTextChange()
            }
            if (configChanged) {
                cancelNavigationSafetyScans()
            }
        }
        Timber.tag(TAG).i(
            "WordShield policy updated: enabled=%b, wordCount=%d, reaction=%s",
            normalizedConfig.isEnabled, normalizedConfig.blockedWords.size, normalizedConfig.reaction.name
        )
        val activeService = activeServiceProvider() ?: return
        refreshCapabilitiesCallback?.invoke(activeService) ?: (activeService as? HisnAccessibilityService)?.refreshCapabilities()
        if (exitedAllAppsMode) {
            val idlePkg = currentForegroundPackage
                ?: (activeService as? HisnAccessibilityService)?.currentForegroundPackage
                ?: OnDemandA11yController.lastObservedForegroundOrNull()
            OnDemandA11yController.reevaluateStandbyIfIdleOnLauncher(resolveAppContext(activeService), idlePkg)
        }
    }

    override fun onServiceConnected(service: AccessibilityService) {
        appContextRef = service.applicationContext
        Timber.tag(TAG).d("WordShield module connected to AccessibilityService")
    }

    override fun onServiceDisconnected() {
        trailingSlot.cancel()
        postWakeSlot.cancel()
        postSubmitSlot.cancel()
        cancelNavigationSafetyScans()
        cancelPendingTextChange()
        currentForegroundPackage = null
        lastNonEditableEraseSignature = null
        synchronized(sessionLock) { sessionTracker.reset() }
        contentThrottle.clear()
        triggerThrottle.clear()
        urlBarThrottle.clear()
    }

    fun onForegroundStateReset(packageName: String) {
        if (currentForegroundPackage != packageName) {
            lastNonEditableEraseSignature = null
        }
        currentForegroundPackage = packageName
        trailingSlot.cancel()
        postWakeSlot.cancel()
        postSubmitSlot.cancel()
        cancelNavigationSafetyScans()
        cancelPendingTextChange()
        synchronized(sessionLock) { sessionTracker.onPackageChanged(packageName) }
    }

    fun isTargetedForBackgroundScan(service: AccessibilityService, packageName: String): Boolean {
        val snapshot = state
        if (!snapshot.config.isEffectivelyActive() || packageName.isBlank()) return false
        if (packageName == ownPackageProvider(service) || BankingAppRegistry.isAllowed(packageName)) return false
        return WordShieldScopeResolver.isPackageTargeted(resolveAppContext(service), snapshot.config, packageName)
    }

    fun mayBeTargetedForBackgroundScan(service: AccessibilityService, packageName: String): Boolean {
        val snapshot = state
        if (!snapshot.config.isEffectivelyActive() || packageName.isBlank()) return false
        if (packageName == ownPackageProvider(service) || BankingAppRegistry.isAllowed(packageName)) return false
        return WordShieldScopeResolver.mayPackageBeTargetedWithoutIpc(snapshot.config, packageName)
    }

    fun evaluateFromBackground(
        service: AccessibilityService,
        packageName: String,
        requireForegroundMatch: Boolean = true,
        isStillValid: () -> Boolean
    ): ModuleDispatchResult {
        val shouldAbort = {
            !isStillValid() ||
                (requireForegroundMatch && currentForegroundPackage != packageName) ||
                BankingAppRegistry.isAllowed(packageName)
        }
        if (shouldAbort()) return ModuleDispatchResult.IGNORED
        val result = evaluateCurrentState(
            service = service,
            event = null,
            pkg = packageName,
            allowUrlBar = true,
            shouldAbort = shouldAbort,
            requireForegroundForTrigger = requireForegroundMatch
        )
        if (requireForegroundMatch && result != ModuleDispatchResult.ACTION_TAKEN && !shouldAbort()) {
            scheduleNavigationSafetyScans(service, packageName)
        }
        return result
    }

    override fun onForegroundChanged(
        service: AccessibilityService,
        packageName: String,
        className: String?,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        onForegroundStateReset(packageName)
        if (alreadyBlockedByHigherPriority || !state.config.isEffectivelyActive()) return ModuleDispatchResult.IGNORED
        if (!WordShieldScopeResolver.isPackageTargeted(resolveAppContext(service), state.config, packageName)) {
            return ModuleDispatchResult.IGNORED
        }
        val result = evaluateCurrentState(service, event, packageName, allowUrlBar = true)
        if (result != ModuleDispatchResult.ACTION_TAKEN) {
            scheduleNavigationSafetyScans(service, packageName)
        }
        return result
    }

    fun captureAndEnqueueFastEvent(
        service: AccessibilityService,
        event: AccessibilityEvent,
        epoch: Long
    ): Boolean {
        val current = state
        if (!current.config.isEffectivelyActive()) return false
        val pkg = eventPackageNameProvider(event)
        if (pkg.isNullOrBlank() ||
            pkg == ownPackageProvider(service) ||
            BankingAppRegistry.isAllowed(pkg) ||
            !WordShieldScopeResolver.mayPackageBeTargetedWithoutIpc(current.config, pkg)
        ) {
            return false
        }
        val snapshot = WordShieldFastEventEvaluator.captureSnapshot(
            event = event,
            epoch = epoch,
            textMatcher = { current.matcher.containsBlockedWord(it) },
            matcherRevision = current.matcherRevision
        ) ?: return false
        return enqueueEventFromMainThread(service, snapshot)
    }

    fun enqueueEventFromMainThread(
        service: AccessibilityService,
        snapshot: WordShieldAsyncEventSnapshot
    ): Boolean {
        val current = state
        if (!current.config.isEffectivelyActive() || snapshot.isPassword) return false
        val pkg = snapshot.packageName
        if (pkg.isBlank() || pkg == ownPackageProvider(service) || BankingAppRegistry.isAllowed(pkg) ||
            !WordShieldScopeResolver.mayPackageBeTargetedWithoutIpc(current.config, pkg)
        ) return false
        if (selfSuppressionChecker(pkg, snapshot.windowId)) return false
        return asyncCoordinator.enqueue(service, snapshot)
    }

    private fun buildAsyncShouldAbort(
        service: AccessibilityService,
        pkg: String,
        externalShouldAbort: () -> Boolean
    ): () -> Boolean = {
        val current = state
        externalShouldAbort() ||
            activeServiceProvider() !== service ||
            BankingAppRegistry.isAllowed(pkg) ||
            !current.config.isEffectivelyActive() ||
            !WordShieldScopeResolver.isPackageTargeted(resolveAppContext(service), current.config, pkg) ||
            (currentForegroundPackage != null && currentForegroundPackage != pkg)
    }

    internal fun evaluateClickSnapshotAsync(
        service: AccessibilityService,
        snapshot: WordShieldAsyncEventSnapshot,
        externalShouldAbort: () -> Boolean = { false }
    ): ModuleDispatchResult {
        val pkg = snapshot.packageName
        val shouldAbort = buildAsyncShouldAbort(service, pkg, externalShouldAbort)
        if (shouldAbort() || triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)) {
            return ModuleDispatchResult.IGNORED
        }
        val moduleSnapshot = state
        val outcome = WordShieldFastEventEvaluator.evaluateClickAsync(
            snapshot = snapshot,
            matcher = moduleSnapshot.matcher,
            shouldAbort = shouldAbort,
            isFocusedSensitive = { focusedInputSensitiveChecker(service) }
        )
        return when (outcome) {
            ClickEvalOutcome.IGNORED, ClickEvalOutcome.EDITABLE_SKIPPED -> ModuleDispatchResult.IGNORED
            ClickEvalOutcome.MATCHED -> {
                if (shouldAbort()) return ModuleDispatchResult.IGNORED
                currentForegroundPackageRef.compareAndSet(null, pkg)
                if (shouldAbort()) return ModuleDispatchResult.IGNORED
                synchronized(sessionLock) { sessionTracker.onPackageChanged(pkg) }
                completeTrigger(service, null, pkg, moduleSnapshot)
                ModuleDispatchResult.ACTION_TAKEN
            }
            ClickEvalOutcome.OBSERVED_NO_MATCH -> {
                if (shouldAbort()) return ModuleDispatchResult.IGNORED
                currentForegroundPackageRef.compareAndSet(null, pkg)
                if (shouldAbort()) return ModuleDispatchResult.IGNORED
                maybeSchedulePostClickSafetyScan(
                    service = service,
                    pkg = pkg,
                    config = moduleSnapshot.config,
                    isBlankObservation = !snapshot.hasNonBlankClickText &&
                        snapshot.eventText.isBlank() &&
                        snapshot.contentDescription.isNullOrBlank()
                )
                ModuleDispatchResult.OBSERVED
            }
        }
    }

    internal fun evaluateTextChangeSnapshotAsync(
        service: AccessibilityService,
        snapshot: WordShieldAsyncEventSnapshot,
        externalShouldAbort: () -> Boolean = { false }
    ): ModuleDispatchResult {
        val pkg = snapshot.packageName
        val shouldAbort = buildAsyncShouldAbort(service, pkg, externalShouldAbort)
        if (shouldAbort() || triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)) {
            return ModuleDispatchResult.IGNORED
        }
        val moduleSnapshot = state
        val outcome = WordShieldFastEventEvaluator.evaluateTextChangeAsync(
            snapshot = snapshot,
            matcher = moduleSnapshot.matcher,
            shouldAbort = shouldAbort,
            inspectFocus = { focusedInputInspector(service, pkg) },
            onInputObserved = { text, hasEditableFocus ->
                val isImeVisible = if (hasEditableFocus) true else imeVisibleChecker(service)
                if (!shouldAbort()) {
                    synchronized(sessionLock) {
                        if (text.isBlank()) {
                            if (sessionTracker.currentActivePackage == pkg) {
                                sessionTracker.onInputObserved(
                                    pkg = pkg,
                                    text = "",
                                    removedCount = snapshot.removedCount,
                                    addedCount = snapshot.addedCount,
                                    hasEditableFocus = hasEditableFocus,
                                    isImeVisible = isImeVisible
                                )
                            }
                        } else {
                            lastNonEditableEraseSignature = null
                            sessionTracker.onInputObserved(
                                pkg = pkg,
                                text = text,
                                removedCount = snapshot.removedCount,
                                addedCount = snapshot.addedCount,
                                hasEditableFocus = hasEditableFocus,
                                isImeVisible = isImeVisible
                            )
                        }
                    }
                }
            },
            expectedMatcherRevision = moduleSnapshot.matcherRevision
        )
        return when (outcome) {
            TextEvalOutcome.IGNORED -> ModuleDispatchResult.IGNORED
            TextEvalOutcome.OBSERVED -> ModuleDispatchResult.OBSERVED
            TextEvalOutcome.MATCHED -> {
                if (shouldAbort()) return ModuleDispatchResult.IGNORED
                currentForegroundPackageRef.compareAndSet(null, pkg)
                if (shouldAbort()) return ModuleDispatchResult.IGNORED
                completeTrigger(service, null, pkg, moduleSnapshot)
                ModuleDispatchResult.ACTION_TAKEN
            }
            TextEvalOutcome.UNFOCUSED_FALLBACK -> {
                if (shouldAbort()) return ModuleDispatchResult.IGNORED
                evaluateUnfocusedOrPostSubmit(
                    service = service,
                    event = null,
                    pkg = pkg,
                    snapshot = moduleSnapshot,
                    throttleUrlBar = true,
                    shouldAbort = shouldAbort
                )
            }
        }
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

        if (selfSuppressionChecker(pkg, eventWindowIdProvider(event)) || isPasswordEventProvider(event)) {
            return ModuleDispatchResult.IGNORED
        }

        val prevPkg = currentForegroundPackage
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (!contentThrottle.shouldAllow("content:$pkg", CONTENT_THROTTLE_MS)) {
                if (prevPkg == null || prevPkg == pkg) {
                    trailingSlot.schedule(service, pkg, TRAILING_CHECK_DELAY_MS)
                }
                return ModuleDispatchResult.IGNORED
            }
            if (prevPkg != null && prevPkg != pkg) {
                val prevInPostSubmit = synchronized(sessionLock) {
                    sessionTracker.isInPostSubmitWindow(prevPkg, clockMs())
                }
                if (!editableFocusChecker(service, pkg) &&
                    (prevInPostSubmit || editableFocusChecker(service, prevPkg))
                ) {
                    return ModuleDispatchResult.IGNORED
                }
                trailingSlot.cancel()
                postWakeSlot.cancel()
                postSubmitSlot.cancel()
                cancelNavigationSafetyScans()
                lastNonEditableEraseSignature = null
            }
            currentForegroundPackage = pkg
            synchronized(sessionLock) { sessionTracker.onPackageChanged(pkg) }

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

        if (prevPkg != null && prevPkg != pkg) {
            trailingSlot.cancel()
            postWakeSlot.cancel()
            postSubmitSlot.cancel()
            cancelNavigationSafetyScans()
            cancelPendingTextChange()
            lastNonEditableEraseSignature = null
        }
        currentForegroundPackage = pkg
        synchronized(sessionLock) { sessionTracker.onPackageChanged(pkg) }

        if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            return handleClickEvent(service, event, pkg, snapshot)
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
        if (!result.isEditableTarget) {
            maybeSchedulePostClickSafetyScan(
                service = service,
                pkg = pkg,
                config = snapshot.config,
                isBlankObservation = result.extractedText.isBlank()
            )
        }
        return ModuleDispatchResult.OBSERVED
    }

    private fun maybeSchedulePostClickSafetyScan(
        service: AccessibilityService,
        pkg: String,
        config: WordShieldConfig,
        isBlankObservation: Boolean
    ) {
        if (triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)) return
        val isBrowserOrSmart = deepBrowserChecker(resolveAppContext(service), pkg) ||
            pkg in WordShieldScopeResolver.DEFAULT_SMART_SCOPE_PACKAGES
        val isBlankClickInTargetedApp = isBlankObservation &&
            (config.scopeMode == WordShieldScopeMode.ALL_APPS || pkg in config.targetPackages)
        if (!isBrowserOrSmart && !isBlankClickInTargetedApp) return
        val delays = if (isBrowserOrSmart) NAVIGATION_SETTLE_DELAYS_MS else BLANK_CLICK_TARGETED_APP_DELAYS_MS
        scheduleNavigationSafetyScans(service, pkg, delays)
    }

    private fun evaluateFocusedInputText(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        snapshot: ModuleState,
        hasFocus: Boolean,
        isImeVisible: Boolean,
        shouldAbort: () -> Boolean = { false },
        requireForegroundForTrigger: Boolean = true
    ): ModuleDispatchResult {
        if (shouldAbort()) return ModuleDispatchResult.IGNORED
        val inputText = inputTextExtractor(service, event, pkg)
        if (shouldAbort()) return ModuleDispatchResult.IGNORED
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
        if (shouldAbort()) return ModuleDispatchResult.IGNORED
        completeTrigger(service, event, pkg, snapshot, requireForegroundForTrigger)
        return ModuleDispatchResult.ACTION_TAKEN
    }

    private fun evaluateUnfocusedOrPostSubmit(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        snapshot: ModuleState,
        throttleUrlBar: Boolean,
        shouldAbort: () -> Boolean = { false },
        requireForegroundForTrigger: Boolean = true
    ): ModuleDispatchResult {
        if (shouldAbort() || triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)) {
            return ModuleDispatchResult.IGNORED
        }
        val pendingText = synchronized(sessionLock) { sessionTracker.onSessionEnded(pkg, clockMs()) }
        if (pendingText.isNotBlank() && snapshot.matcher.containsBlockedWord(pendingText)) {
            if (shouldAbort()) return ModuleDispatchResult.IGNORED
            completeTrigger(service, event, pkg, snapshot, requireForegroundForTrigger)
            return ModuleDispatchResult.ACTION_TAKEN
        }
        val urlBarAllowed = !throttleUrlBar || urlBarThrottle.shouldAllow("urlbar:$pkg", URL_BAR_THROTTLE_MS)
        if (!urlBarAllowed) {
            if (!shouldAbort()) {
                trailingSlot.schedule(service, pkg, TRAILING_CHECK_DELAY_MS)
            }
        } else {
            if (shouldAbort()) return ModuleDispatchResult.IGNORED
            if (!throttleUrlBar) {
                urlBarThrottle.markAction("urlbar:$pkg")
            }
            if (checkSemanticOrUrlBarMatch(service, pkg, snapshot, shouldAbort)) {
                if (shouldAbort()) return ModuleDispatchResult.IGNORED
                completeTrigger(service, event, pkg, snapshot, requireForegroundForTrigger)
                return ModuleDispatchResult.ACTION_TAKEN
            }
        }
        if (!shouldAbort() && synchronized(sessionLock) { sessionTracker.isInPostSubmitWindow(pkg, clockMs()) }) {
            postSubmitSlot.schedule(service, pkg, POST_SUBMIT_DELAY_MS)
        }
        return ModuleDispatchResult.IGNORED
    }

    private fun checkSemanticOrUrlBarMatch(
        service: AccessibilityService,
        pkg: String,
        snapshot: ModuleState,
        shouldAbort: () -> Boolean = { false }
    ): Boolean {
        if (shouldAbort()) return false
        val ctx = resolveAppContext(service)
        if (deepBrowserChecker(ctx, pkg) || pkg in WordShieldScopeResolver.DEFAULT_SMART_SCOPE_PACKAGES) {
            val urlText = if (urlBarExtractor === DEFAULT_URL_BAR_EXTRACTOR) {
                BrowserUrlBarExtractor.extractUrlBarText(service, pkg, shouldAbort)
            } else {
                urlBarExtractor(service, pkg)
            }
            if (shouldAbort()) return false
            if (!urlText.isNullOrBlank() && snapshot.matcher.containsBlockedWord(urlText)) {
                return checkAndRecordNonEditableMatch(pkg, snapshot.config, urlText)
            }
        }
        if (shouldAbort()) return false
        val semanticText = if (semanticQueryExtractor === DEFAULT_SEMANTIC_EXTRACTOR) {
            SemanticQueryExtractor.extractQueryText(service, pkg, shouldAbort)
        } else {
            semanticQueryExtractor(service, pkg)
        }
        if (shouldAbort()) return false
        if (!semanticText.isNullOrBlank() && snapshot.matcher.containsBlockedWord(semanticText)) {
            return checkAndRecordNonEditableMatch(pkg, snapshot.config, semanticText)
        }
        return false
    }

    private fun checkAndRecordNonEditableMatch(
        pkg: String,
        config: WordShieldConfig,
        matchedText: String
    ): Boolean = synchronized(triggerLock) {
        if (shouldSuppressRepeatedNonEditableErase(pkg, config, matchedText)) {
            return false
        }
        recordNonEditableEraseIfNeeded(pkg, config, matchedText)
        true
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
        allowUrlBar: Boolean,
        shouldAbort: () -> Boolean = { false },
        requireForegroundForTrigger: Boolean = true
    ): ModuleDispatchResult {
        val snapshot = state
        if (shouldAbort() ||
            !snapshot.config.isEffectivelyActive() ||
            !WordShieldScopeResolver.isPackageTargeted(resolveAppContext(service), snapshot.config, pkg) ||
            triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)
        ) return ModuleDispatchResult.IGNORED

        val hasFocus = editableFocusChecker(service, pkg)
        if (shouldAbort()) return ModuleDispatchResult.IGNORED
        val isImeVisible = imeVisibleChecker(service)
        if (shouldAbort()) return ModuleDispatchResult.IGNORED
        val inEndedOrPostSubmit = synchronized(sessionLock) {
            sessionTracker.hasEndedSession(pkg, hasFocus, isImeVisible) ||
                (!isImeVisible && sessionTracker.isInPostSubmitWindow(pkg, clockMs()))
        }
        if (hasFocus && !inEndedOrPostSubmit) {
            val focusedResult = evaluateFocusedInputText(service, event, pkg, snapshot, hasFocus, isImeVisible, shouldAbort, requireForegroundForTrigger)
            if (focusedResult == ModuleDispatchResult.ACTION_TAKEN || shouldAbort()) return focusedResult
            if (allowUrlBar && checkSemanticOrUrlBarMatch(service, pkg, snapshot, shouldAbort)) {
                if (shouldAbort()) return ModuleDispatchResult.IGNORED
                completeTrigger(service, event, pkg, snapshot, requireForegroundForTrigger)
                return ModuleDispatchResult.ACTION_TAKEN
            }
            return ModuleDispatchResult.OBSERVED
        }
        return if (allowUrlBar) evaluateUnfocusedOrPostSubmit(service, event, pkg, snapshot, throttleUrlBar = false, shouldAbort = shouldAbort, requireForegroundForTrigger = requireForegroundForTrigger)
        else ModuleDispatchResult.OBSERVED
    }

    fun schedulePostWakeSafetyScan(service: AccessibilityService, pkg: String) {
        if (pkg.isBlank()) return
        val snapshot = state
        if (!snapshot.config.isEffectivelyActive() ||
            !WordShieldScopeResolver.isPackageTargeted(resolveAppContext(service), snapshot.config, pkg)
        ) return
        currentForegroundPackageRef.compareAndSet(null, pkg)
        if (asyncCoordinator.getBackgroundTaskScheduler() == null) {
            evaluateCurrentState(service, null, pkg, allowUrlBar = true)
        }
        postWakeSlot.schedule(service, pkg, POST_WAKE_SAFETY_DELAY_MS)
        scheduleNavigationSafetyScans(service, pkg, NAVIGATION_SETTLE_DELAYS_MS.filter { it > POST_WAKE_SAFETY_DELAY_MS })
    }

    private fun scheduleNavigationSafetyScans(
        service: AccessibilityService,
        pkg: String,
        delaysMs: List<Long> = NAVIGATION_SETTLE_DELAYS_MS
    ) {
        if (delaysMs.isEmpty()) return
        if (pkg.isBlank() || pkg == ownPackageProvider(service) || BankingAppRegistry.isAllowed(pkg)) return
        val snapshot = state
        val appContext = resolveAppContext(service)
        if (!snapshot.config.isEffectivelyActive() ||
            !WordShieldScopeResolver.isPackageTargeted(appContext, snapshot.config, pkg)
        ) return
        if (currentForegroundPackage != pkg ||
            triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)
        ) return

        val expectedGeneration = synchronized(navigationScanLock) {
            clearPendingNavigationHandlerCallbacksLocked()
            ++navigationScanGeneration
        }
        val serviceRef = WeakReference(service)

        for (delayMs in delaysMs) {
            lateinit var runnable: Runnable
            runnable = Runnable {
                try {
                    val activeSvc = serviceRef.get() ?: return@Runnable
                    val shouldAbort = {
                        val currentState = state
                        navigationScanGeneration != expectedGeneration ||
                            activeServiceProvider() !== activeSvc ||
                            currentForegroundPackage != pkg ||
                            BankingAppRegistry.isAllowed(pkg) ||
                            !currentState.config.isEffectivelyActive() ||
                            !WordShieldScopeResolver.isPackageTargeted(resolveAppContext(activeSvc), currentState.config, pkg)
                    }
                    if (shouldAbort()) return@Runnable
                    evaluateCurrentState(
                        service = activeSvc,
                        event = null,
                        pkg = pkg,
                        allowUrlBar = true,
                        shouldAbort = shouldAbort
                    )
                } finally {
                    synchronized(navigationScanLock) {
                        pendingNavigationRunnables.remove(runnable)
                    }
                }
            }
            val testScheduler = trailingScheduler
            if (testScheduler != null) {
                testScheduler.invoke(delayMs, runnable)
            } else {
                val bgScheduler = asyncCoordinator.getBackgroundTaskScheduler()
                val scheduledInBg = if (bgScheduler != null) {
                    runCatching { bgScheduler.invoke(delayMs, runnable) }
                        .onFailure { e -> Timber.tag(TAG).d(e, "Background navigation scan scheduler failed (delayMs=%d)", delayMs) }
                        .getOrDefault(false)
                } else {
                    false
                }
                if (!scheduledInBg) {
                    synchronized(navigationScanLock) {
                        if (navigationScanGeneration == expectedGeneration &&
                            mainHandler.postDelayed(runnable, delayMs)
                        ) {
                            pendingNavigationRunnables.add(runnable)
                        }
                    }
                }
            }
        }
    }

    private fun cancelNavigationSafetyScans() {
        synchronized(navigationScanLock) {
            navigationScanGeneration++
            clearPendingNavigationHandlerCallbacksLocked()
        }
    }

    private fun clearPendingNavigationHandlerCallbacksLocked() {
        if (pendingNavigationRunnables.isEmpty()) return
        for (runnable in pendingNavigationRunnables) {
            mainHandler.removeCallbacks(runnable)
        }
        pendingNavigationRunnables.clear()
    }

    private fun completeTrigger(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        snapshot: ModuleState,
        requireForegroundForTrigger: Boolean = true
    ) {
        synchronized(sessionLock) { sessionTracker.clearAfterTrigger() }
        trailingSlot.cancel()
        postWakeSlot.cancel()
        postSubmitSlot.cancel()
        cancelNavigationSafetyScans()
        cancelPendingTextChange()
        triggerReaction(service, event, pkg, snapshot.config, snapshot.policy, requireForegroundForTrigger)
    }

    private fun triggerReaction(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        pkg: String,
        config: WordShieldConfig,
        policy: DevicePolicyBundle,
        requireForegroundForTrigger: Boolean = true
    ) {
        val allowed = synchronized(triggerLock) {
            if (!state.config.isEffectivelyActive() ||
                (requireForegroundForTrigger && currentForegroundPackage != pkg) ||
                BankingAppRegistry.isAllowed(pkg) ||
                triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)
            ) {
                false
            } else {
                triggerThrottle.markAction("trigger:$pkg")
                true
            }
        }
        if (!allowed) return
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
        internal val NAVIGATION_SETTLE_DELAYS_MS = listOf(350L, 950L, 1800L, 3200L)
        internal val BLANK_CLICK_TARGETED_APP_DELAYS_MS = listOf(350L, 950L)
        internal const val URL_BAR_THROTTLE_MS = 300L
        internal const val POST_TRIGGER_COOLDOWN_MS = 500L
        internal const val NON_EDITABLE_ERASE_SUPPRESS_TTL_MS = 15_000L

        private val DEFAULT_URL_BAR_EXTRACTOR: (AccessibilityService, String) -> String? = { svc, pkg ->
            BrowserUrlBarExtractor.extractUrlBarText(svc, pkg)
        }
        private val DEFAULT_SEMANTIC_EXTRACTOR: (AccessibilityService, String) -> String? = { svc, pkg ->
            SemanticQueryExtractor.extractQueryText(svc, pkg)
        }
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
