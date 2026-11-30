package com.drmohammed.antiporn.wordshield.engine

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.core.HisnAccessibilityModule
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.accessibility.util.AccessibilityInputHelper
import com.drmohammed.antiporn.accessibility.util.AccessibilityThrottle
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Accessibility module for Word Shield (`priority = 20`).
 *
 * Monitors typed text across browsers and apps locally in O(n) time with zero text logging,
 * zero guardian alerts, and strict immunity for Hisn itself, banking apps, and password/OTP fields.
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
    private val editableFocusChecker: (AccessibilityService) -> Boolean = { service ->
        hasEditableFocusedInput(service)
    },
    private val inputTextExtractor: (AccessibilityService, AccessibilityEvent) -> String? = { service, event ->
        AccessibilityInputHelper.extractInputText(service, event)
    },
    private val reactionExecutor: (AccessibilityService, AccessibilityEvent?, String, WordShieldConfig, DevicePolicyBundle) -> Unit = { service, event, pkg, config, policy ->
        WordShieldReactionExecutor.executeReaction(service, event, pkg, config, policy)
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
        val matcher: WordAhoCorasickMatcher = WordAhoCorasickMatcher.EMPTY
    )

    @Volatile
    private var state: ModuleState = ModuleState()

    @Volatile
    private var appContextRef: Context? = null

    private val matcherBuildLock = Any()
    private val contentThrottle = AccessibilityThrottle(clockMs)
    private val triggerThrottle = AccessibilityThrottle(clockMs)

    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean =
        policy.wordShieldConfig.isEffectivelyActive()

    override fun requiredEventTypes(foregroundPackage: String?): Int {
        val ctx = appContextRef ?: activeServiceProvider()?.applicationContext
        if (!WordShieldScopeResolver.isPackageTargeted(ctx, state.config, foregroundPackage)) {
            return 0
        }
        return AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    }

    override fun onPolicyUpdated(policy: DevicePolicyBundle) {
        val normalizedConfig = policy.wordShieldConfig.normalized()
        synchronized(matcherBuildLock) {
            val current = state
            val wordsChanged = current.config.blockedWords != normalizedConfig.blockedWords
            val nextMatcher = if (wordsChanged) {
                if (normalizedConfig.blockedWords.isEmpty()) {
                    WordAhoCorasickMatcher.EMPTY
                } else {
                    WordAhoCorasickMatcher(normalizedConfig.blockedWords)
                }
            } else {
                current.matcher
            }
            state = ModuleState(
                policy = policy,
                config = normalizedConfig,
                matcher = nextMatcher
            )
        }
        Timber.tag(TAG).i(
            "WordShield policy updated: enabled=%b, wordCount=%d, reaction=%s",
            normalizedConfig.isEnabled,
            normalizedConfig.blockedWords.size,
            normalizedConfig.reaction.name
        )
        val activeService = activeServiceProvider()
        if (activeService != null) {
            if (refreshCapabilitiesCallback != null) {
                refreshCapabilitiesCallback.invoke(activeService)
            } else {
                (activeService as? HisnAccessibilityService)?.refreshCapabilities()
            }
        }
    }

    override fun onServiceConnected(service: AccessibilityService) {
        appContextRef = service.applicationContext
        Timber.tag(TAG).d("WordShield module connected to AccessibilityService")
    }

    override fun onServiceDisconnected() {
        contentThrottle.clear()
        triggerThrottle.clear()
    }

    override fun onEvent(
        service: AccessibilityService,
        event: AccessibilityEvent,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        val snapshot = state
        val config = snapshot.config
        if (alreadyBlockedByHigherPriority || !config.isEffectivelyActive()) {
            return ModuleDispatchResult.IGNORED
        }

        val eventType = eventTypeProvider(event)
        if (eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return ModuleDispatchResult.IGNORED
        }

        val pkg = eventPackageNameProvider(event)
        val ownPkg = ownPackageProvider(service)
        if (pkg.isNullOrBlank() ||
            pkg == ownPkg ||
            BankingAppRegistry.isAllowed(pkg) ||
            !WordShieldScopeResolver.isPackageTargeted(service.applicationContext, config, pkg)
        ) {
            return ModuleDispatchResult.IGNORED
        }

        val windowId = eventWindowIdProvider(event)
        if (selfSuppressionChecker(pkg, windowId)) {
            return ModuleDispatchResult.IGNORED
        }

        if (isPasswordEventProvider(event)) {
            return ModuleDispatchResult.IGNORED
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (!contentThrottle.shouldAllow("content:$pkg", CONTENT_THROTTLE_MS)) {
                return ModuleDispatchResult.IGNORED
            }
            if (!editableFocusChecker(service)) {
                return ModuleDispatchResult.IGNORED
            }
        }

        if (triggerThrottle.isInCooldown("trigger:$pkg", POST_TRIGGER_COOLDOWN_MS)) {
            return ModuleDispatchResult.IGNORED
        }

        val inputText = inputTextExtractor(service, event)
        if (inputText.isNullOrBlank()) {
            return ModuleDispatchResult.OBSERVED
        }

        val currentMatcher = snapshot.matcher
        if (!currentMatcher.containsBlockedWord(inputText)) {
            return ModuleDispatchResult.OBSERVED
        }

        triggerThrottle.markAction("trigger:$pkg")
        Timber.tag(TAG).i("WordShield triggered reaction=%s for pkg=%s", config.reaction.name, pkg)
        reactionExecutor(service, event, pkg, config, snapshot.policy)
        return ModuleDispatchResult.ACTION_TAKEN
    }

    companion object {
        private const val TAG = "AntiPorn_WordShieldMod"
        const val MODULE_ID = "word_shield"
        private const val HISN_PACKAGE = "com.drmohammed.antiporn"
        internal const val CONTENT_THROTTLE_MS = 150L
        internal const val POST_TRIGGER_COOLDOWN_MS = 500L

        private val clockFallbackLogged = AtomicBoolean(false)

        @Volatile
        private var instance: WordShieldAccessibilityModule? = null

        fun getInstance(): WordShieldAccessibilityModule {
            return instance ?: synchronized(this) {
                instance ?: WordShieldAccessibilityModule().also { instance = it }
            }
        }

        private fun hasEditableFocusedInput(service: AccessibilityService): Boolean {
            val focused = try {
                service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed finding focused input node")
                null
            } ?: return false
            return try {
                focused.isEditable && !AccessibilityTreeWalker.isSensitiveInputNode(focused)
            } finally {
                AccessibilityTreeWalker.safeRecycle(focused)
            }
        }

        private fun defaultElapsedRealtime(): Long {
            return try {
                SystemClock.elapsedRealtime()
            } catch (e: Throwable) {
                if (clockFallbackLogged.compareAndSet(false, true)) {
                    Timber.tag(TAG).d(e, "SystemClock.elapsedRealtime unavailable; falling back to System.nanoTime")
                }
                System.nanoTime() / 1_000_000L
            }
        }
    }
}
