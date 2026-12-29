package com.drmohammed.antiporn.pageshield.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.core.HisnAccessibilityModule
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.accessibility.util.AccessibilityThrottle
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.pageshield.registry.PageEvaluationContext
import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import timber.log.Timber

/**
 * خطاف خدمة الوصول لدرع الصفحات (Page Shield Accessibility Module).
 * يراقب ويتعرف على الصفحات المحظورة داخل التطبيقات المستهدفة بأقصى كفاءة للبطارية وخنق زمني دقيق.
 */
class PageShieldAccessibilityHook internal constructor(
    private val activeServiceProvider: () -> AccessibilityService? = { HisnAccessibilityService.instance },
    private val refreshCapabilitiesCallback: ((AccessibilityService) -> Unit)? = null,
    private val clockMs: () -> Long = { defaultElapsedRealtime() },
    private val eventPackageNameProvider: (AccessibilityEvent) -> String? = { it.packageName?.toString() },
    private val isPasswordEventProvider: (AccessibilityEvent) -> Boolean = { it.isPassword },
    private val pageDetector: (AccessibilityService, AccessibilityEvent?, String, String, Int, Int) -> Boolean = DEFAULT_PAGE_DETECTOR,
    private val reactionExecutor: (AccessibilityService, String, String, AppPageShieldPolicy) -> Unit = { service, packageName, pageId, policy ->
        PageShieldReactionExecutor.executeReaction(service, packageName, pageId, policy)
    },
    private val displaySizeProvider: (AccessibilityService) -> Pair<Int, Int>? = { service ->
        val metrics = try {
            service.resources?.displayMetrics
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading displayMetrics from AccessibilityService")
            null
        }
        if (metrics == null || metrics.widthPixels <= 0 || metrics.heightPixels <= 0) {
            null
        } else {
            metrics.widthPixels to metrics.heightPixels
        }
    }
) : HisnAccessibilityModule {

    override val moduleId: String = MODULE_ID
    override val priority: Int = 30
    override val requirementReason: AccessibilityRequirementReason = AccessibilityRequirementReason.PAGE_SHIELD

    private val retryScheduler = PageShieldRetryScheduler()

    @Volatile
    private var cachedConfig: PageShieldConfig = PageShieldConfig()

    @Volatile
    private var currentForegroundPackage: String? = null

    private val eventThrottle = AccessibilityThrottle(clockMs)
    private val lastTriggerTime = ConcurrentHashMap<String, Long>()

    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean =
        policy.pageShieldConfig.isEnabled && policy.pageShieldConfig.getTargetPackages().isNotEmpty()

    override fun requiredEventTypes(foregroundPackage: String?): Int {
        return if (foregroundPackage != null && cachedConfig.hasActiveRulesForPackage(foregroundPackage)) {
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_CLICKED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED
        } else {
            0
        }
    }

    override fun requiredFlags(foregroundPackage: String?): Int {
        return if (foregroundPackage != null && cachedConfig.hasActiveRulesForPackage(foregroundPackage)) {
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        } else {
            0
        }
    }

    override fun onPolicyUpdated(policy: DevicePolicyBundle) {
        updateConfig(policy.pageShieldConfig)
    }

    fun updateConfig(config: PageShieldConfig) {
        cachedConfig = config
        Timber.tag(TAG).i(
            "PageShield config updated: isEnabled=%b, targets=%s",
            config.isEnabled,
            config.getTargetPackages()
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
        Timber.tag(TAG).d("PageShield module connected to AccessibilityService")
    }

    override fun onServiceDisconnected() {
        currentForegroundPackage = null
        retryScheduler.cancelAll()
        PageShieldReactionExecutor.cancelPendingForServiceDisconnect()
    }

    fun hasActiveRulesForPackage(packageName: String): Boolean =
        cachedConfig.hasActiveRulesForPackage(packageName)

    fun isPackageInForeground(packageName: String): Boolean =
        currentForegroundPackage.equals(packageName, ignoreCase = true)

    fun onForegroundStateReset(packageName: String) {
        currentForegroundPackage = packageName
        retryScheduler.cancelOtherPackages(
            activePackage = packageName,
            keepActive = cachedConfig.hasActiveRulesForPackage(packageName)
        )
    }

    override fun onForegroundChanged(
        service: AccessibilityService,
        packageName: String,
        className: String?,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        currentForegroundPackage = packageName
        if (alreadyBlockedByHigherPriority ||
            (event != null && isPasswordEventProvider(event)) ||
            !cachedConfig.hasActiveRulesForPackage(packageName)
        ) {
            retryScheduler.cancelForPackage(packageName)
            return ModuleDispatchResult.IGNORED
        }
        return evaluatePackageEvents(service, event, packageName)
    }

    override fun onEvent(
        service: AccessibilityService,
        event: AccessibilityEvent,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        if (alreadyBlockedByHigherPriority || isPasswordEventProvider(event)) {
            return ModuleDispatchResult.IGNORED
        }
        val packageName = eventPackageNameProvider(event) ?: return ModuleDispatchResult.IGNORED

        // O(1) Package Gate: Reject immediately if package has no active rules in current policy
        if (!cachedConfig.hasActiveRulesForPackage(packageName)) {
            return ModuleDispatchResult.IGNORED
        }
        val eventClassName = try {
            event.className?.toString()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading event.className in PageShieldHook")
            null
        }
        if (isNoisyEventClass(eventClassName)) {
            return ModuleDispatchResult.IGNORED
        }

        // Throttle check frequency to once every 300ms
        if (!eventThrottle.shouldAllow(THROTTLE_KEY, THROTTLE_INTERVAL_MS)) {
            return ModuleDispatchResult.IGNORED
        }

        return evaluatePackageEvents(service, event, packageName)
    }

    fun evaluateFromBackground(
        service: AccessibilityService,
        packageName: String,
        className: String? = null,
        scheduleRetryIfAbsent: Boolean = false,
        bypassThrottle: Boolean = false,
        isStillValid: () -> Boolean = { true }
    ): ModuleDispatchResult {
        if (!isStillValid() || packageName.isBlank()) return ModuleDispatchResult.IGNORED
        val config = cachedConfig
        if (!config.hasActiveRulesForPackage(packageName)) return ModuleDispatchResult.IGNORED
        val policy = config.policyForPackage(packageName) ?: return ModuleDispatchResult.IGNORED

        val now = clockMs()
        val key = packageName.lowercase()
        val lastTrigger = lastTriggerTime[key]
        if (lastTrigger != null && now - lastTrigger < POST_TRIGGER_COOLDOWN_MS) {
            return ModuleDispatchResult.OBSERVED
        }
        if (!bypassThrottle && !eventThrottle.shouldAllow("$THROTTLE_KEY:$key", THROTTLE_INTERVAL_MS)) {
            return ModuleDispatchResult.OBSERVED
        }
        val (width, height) = displaySizeProvider(service) ?: return ModuleDispatchResult.IGNORED
        if (!isStillValid()) return ModuleDispatchResult.IGNORED
        if (checkAndExecuteMatch(service, null, packageName, policy, width, height, className, isStillValid)) {
            retryScheduler.cancelForPackage(packageName)
            return ModuleDispatchResult.ACTION_TAKEN
        }
        if (scheduleRetryIfAbsent && isStillValid()) {
            scheduleAsyncRetry(service, packageName, isStillValid)
        }
        return ModuleDispatchResult.OBSERVED
    }

    /** Evaluates settled coalesced `TYPE_WINDOW_CONTENT_CHANGED` events on the background dispatcher. */
    fun evaluateSettledContent(
        service: AccessibilityService,
        packageName: String,
        className: String? = null,
        isStillValid: () -> Boolean = { true }
    ): ModuleDispatchResult {
        if (!isStillValid() || packageName.isBlank()) return ModuleDispatchResult.IGNORED
        val config = cachedConfig
        if (!config.hasActiveRulesForPackage(packageName)) return ModuleDispatchResult.IGNORED
        val policy = config.policyForPackage(packageName) ?: return ModuleDispatchResult.IGNORED
        val lastTrigger = lastTriggerTime[packageName.lowercase()]
        if (lastTrigger != null && clockMs() - lastTrigger < POST_TRIGGER_COOLDOWN_MS) {
            return ModuleDispatchResult.OBSERVED
        }
        if (!eventThrottle.shouldAllow(SETTLED_THROTTLE_KEY, THROTTLE_INTERVAL_MS)) {
            return ModuleDispatchResult.OBSERVED
        }
        val (width, height) = displaySizeProvider(service) ?: return ModuleDispatchResult.IGNORED
        if (!isStillValid()) return ModuleDispatchResult.IGNORED
        if (checkAndExecuteMatch(service, null, packageName, policy, width, height, className, isStillValid)) {
            retryScheduler.cancelForPackage(packageName)
            return ModuleDispatchResult.ACTION_TAKEN
        }
        return ModuleDispatchResult.OBSERVED
    }

    private fun evaluatePackageEvents(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        packageName: String
    ): ModuleDispatchResult {
        // Post-Trigger Cooldown check
        val now = clockMs()
        val lastTrigger = lastTriggerTime[packageName.lowercase()]
        if (lastTrigger != null && now - lastTrigger < POST_TRIGGER_COOLDOWN_MS) {
            return ModuleDispatchResult.OBSERVED
        }

        val policy = cachedConfig.policyForPackage(packageName) ?: return ModuleDispatchResult.IGNORED
        val (width, height) = displaySizeProvider(service) ?: return ModuleDispatchResult.IGNORED

        // 1. Direct Evaluation
        if (checkAndExecuteMatch(service, event, packageName, policy, width, height)) {
            retryScheduler.cancelForPackage(packageName)
            return ModuleDispatchResult.ACTION_TAKEN
        }

        // 2. Incremental Retry after 150ms for asynchronous UI rendering (without retaining AccessibilityEvent)
        scheduleAsyncRetry(service, packageName) { true }

        return ModuleDispatchResult.OBSERVED
    }

    private fun scheduleAsyncRetry(
        service: AccessibilityService,
        packageName: String,
        isStillValid: () -> Boolean
    ) {
        retryScheduler.schedule(packageName) {
            if (!isStillValid() || !currentForegroundPackage.equals(packageName, ignoreCase = true) || activeServiceProvider() !== service) {
                return@schedule
            }
            val freshConfig = cachedConfig
            if (!freshConfig.hasActiveRulesForPackage(packageName)) return@schedule
            val freshPolicy = freshConfig.policyForPackage(packageName) ?: return@schedule
            val retrySize = displaySizeProvider(service) ?: return@schedule
            checkAndExecuteMatch(
                service, null, packageName, freshPolicy, retrySize.first, retrySize.second, null, isStillValid
            )
        }
    }

    private fun checkAndExecuteMatch(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        packageName: String,
        policy: AppPageShieldPolicy,
        screenWidth: Int,
        screenHeight: Int,
        className: String? = null,
        isStillValid: () -> Boolean = { true }
    ): Boolean {
        val key = packageName.lowercase()
        val now = clockMs()
        val lastTrigger = lastTriggerTime[key]
        if (lastTrigger != null && now - lastTrigger < POST_TRIGGER_COOLDOWN_MS) {
            return false
        }

        val matchedPageId = if (pageDetector === DEFAULT_PAGE_DETECTOR) {
            PageEvaluationContext(service, event, screenWidth, screenHeight, className).use { evalCtx ->
                var found: String? = null
                for (pageId in policy.enabledPageIds) {
                    if (!isStillValid()) return false
                    if (PageShieldRegistry.findPage(packageName, pageId)?.let { PageShieldRegistry.isPageDetected(it, evalCtx) } == true) {
                        found = pageId
                        break
                    }
                }
                found
            }
        } else {
            var found: String? = null
            for (pageId in policy.enabledPageIds) {
                if (!isStillValid()) return false
                if (pageDetector(service, event, packageName, pageId, screenWidth, screenHeight)) {
                    found = pageId
                    break
                }
            }
            found
        }

        if (matchedPageId != null) {
            if (!isStillValid() || activeServiceProvider() !== service) return false
            var claimed = false
            lastTriggerTime.compute(key) { _, existing ->
                val triggerNow = clockMs()
                if (existing != null && triggerNow - existing in 0L until POST_TRIGGER_COOLDOWN_MS) {
                    existing
                } else {
                    claimed = true
                    triggerNow
                }
            }
            if (!claimed || !isStillValid() || activeServiceProvider() !== service) {
                return false
            }
            Timber.tag(TAG).i("Target page %s DETECTED in %s!", matchedPageId, packageName)
            reactionExecutor(service, packageName, matchedPageId, policy)
            return true
        }
        return false
    }

    companion object {
        internal fun isNoisyEventClass(className: String?): Boolean {
            if (className.isNullOrBlank()) return false
            return className.endsWith("SeekBar", ignoreCase = true) ||
                className.endsWith("ProgressBar", ignoreCase = true)
        }
        const val MODULE_ID = "page_shield"
        private const val TAG = "AntiPorn_PageShieldHook"
        private const val THROTTLE_KEY = "page_shield_event"
        private const val SETTLED_THROTTLE_KEY = "page_shield_settled"
        private const val THROTTLE_INTERVAL_MS = 300L
        private const val POST_TRIGGER_COOLDOWN_MS = 1200L
        private val clockFallbackLogged = AtomicBoolean(false)
        private val DEFAULT_PAGE_DETECTOR: (AccessibilityService, AccessibilityEvent?, String, String, Int, Int) -> Boolean =
            { service, event, packageName, pageId, width, height ->
                PageShieldRegistry.findPage(packageName, pageId)?.detectorStrategy?.isPageDetected(
                    service = service,
                    event = event,
                    screenWidth = width,
                    screenHeight = height
                ) == true
            }

        private fun defaultElapsedRealtime(): Long {
            return try {
                SystemClock.elapsedRealtime()
            } catch (e: RuntimeException) {
                if (clockFallbackLogged.compareAndSet(false, true)) {
                    Timber.tag(TAG).d(e, "SystemClock.elapsedRealtime unavailable; falling back to nanoTime")
                }
                System.nanoTime() / 1_000_000L
            }
        }

        @Volatile
        private var instance: PageShieldAccessibilityHook? = null

        fun getInstance(): PageShieldAccessibilityHook {
            return instance ?: synchronized(this) {
                instance ?: PageShieldAccessibilityHook().also {
                    instance = it
                }
            }
        }
    }
}
