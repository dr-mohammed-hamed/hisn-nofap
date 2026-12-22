package com.drmohammed.antiporn.browserguard.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.core.HisnAccessibilityModule
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.accessibility.util.AccessibilityInputHelper
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserGuardConfig
import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.BrowserComplianceClassifier
import com.drmohammed.antiporn.core.policy.BrowserComplianceTier
import com.drmohammed.antiporn.wordshield.engine.BrowserUrlBarExtractor
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * On-demand Accessibility module (`priority = 25`) that enforces custom website rules
 * inside unmanaged browsers (such as Via Browser or Quetta) when Local VPN filtering is off.
 *
 * Strictly obeys Zero-Accessibility-When-Unused: returns `isRequired() == false` whenever
 * no unmanaged browsers are installed or when Local VPN is enabled.
 */
class UnmanagedBrowserUrlGuardModule internal constructor(
    private val clockMs: () -> Long = { defaultElapsedRealtime() },
    private val eventPackageNameProvider: (AccessibilityEvent) -> String? = { it.packageName?.toString() },
    private val urlHostExtractor: (AccessibilityService, String) -> String? = { service, pkg ->
        BrowserUrlBarExtractor.extractUrlTarget(service, pkg, allowHeuristicFallback = true)
    },
    private val focusedInputChecker: (AccessibilityService, String) -> Boolean = { service, pkg ->
        AccessibilityInputHelper.hasEditableFocusedInput(service, pkg)
    },
    private val reactionExecutor: (
        AccessibilityService,
        String,
        String,
        UnmanagedBrowserReaction,
        Long,
        ((Long, Runnable) -> Boolean)?,
        () -> UnmanagedBrowserUrlEvaluator?
    ) -> Boolean = { service, pkg, host, reaction, nowMs, scheduler, evalProvider ->
        UnmanagedBrowserReactionExecutor.execute(
            service = service,
            packageName = pkg,
            matchedHost = host,
            reaction = reaction,
            nowMs = nowMs,
            delayedScheduler = scheduler,
            urlHostExtractor = urlHostExtractor,
            evaluatorProvider = evalProvider
        )
    }
) : HisnAccessibilityModule {

    override val moduleId: String = MODULE_ID
    override val priority: Int = 25
    override val requirementReason: AccessibilityRequirementReason =
        AccessibilityRequirementReason.UNMANAGED_BROWSER_GUARD
    override val displayNameResId: Int = R.string.feature_name_unmanaged_browser_guard
    override val onboardingReasonResId: Int = R.string.a11y_onboarding_reason_unmanaged_browser_guard

    private data class ModuleState(
        val policy: DevicePolicyBundle = DevicePolicyBundle.defaultPolicy(),
        val config: UnmanagedBrowserGuardConfig = UnmanagedBrowserGuardConfig(),
        val evaluator: UnmanagedBrowserUrlEvaluator = UnmanagedBrowserUrlEvaluator(DevicePolicyBundle.defaultPolicy())
    )

    @Volatile private var state: ModuleState = ModuleState()
    @Volatile private var installedUnmanagedPackages: Set<String> = emptySet()
    @Volatile private var backgroundDelayedScheduler: ((Long, Runnable) -> Boolean)? = null
    private val lastEvalAtByPackage = ConcurrentHashMap<String, Long>()
    private val debounceGenerationByPackage = ConcurrentHashMap<String, AtomicLong>()

    fun setBackgroundDelayedScheduler(scheduler: ((Long, Runnable) -> Boolean)?) {
        backgroundDelayedScheduler = scheduler
    }

    fun refreshInstalledBrowsers(context: Context) {
        val discoveryResult = runCatching {
            BrowserComplianceClassifier.discoverAll(context, includeManifestCheck = true)
                .filter { it.tier == BrowserComplianceTier.UNMANAGED }
                .map { it.packageName }
                .toSet()
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed discovering unmanaged browsers; preserving previous cache")
        }
        // Preserve previous discovered set on transient PackageManager errors so protection isn't silently dropped.
        discoveryResult.getOrNull()?.let { discovered ->
            installedUnmanagedPackages = discovered
        }
    }

    fun onPackageRemoved(packageName: String) {
        installedUnmanagedPackages = installedUnmanagedPackages - packageName
        lastEvalAtByPackage.remove(packageName)
        debounceGenerationByPackage.remove(packageName)?.incrementAndGet()
        UnmanagedBrowserReactionExecutor.removePackage(packageName)
    }

    fun resetForTeardown() {
        installedUnmanagedPackages = emptySet()
        lastEvalAtByPackage.clear()
        debounceGenerationByPackage.values.forEach { it.incrementAndGet() }
        debounceGenerationByPackage.clear()
        state = ModuleState()
        UnmanagedBrowserReactionExecutor.clearState()
    }

    @VisibleForTesting
    internal fun setInstalledUnmanagedPackagesForTesting(packages: Set<String>) {
        installedUnmanagedPackages = packages
    }

    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int): Boolean {
        val config = policy.unmanagedBrowserGuardConfig
        if (!config.isEffectivelyActiveForUrlGuard(policy)) return false
        return installedUnmanagedPackages.any { config.needsAccessibilityFor(it) }
    }

    override fun requiredEventTypes(foregroundPackage: String?): Int {
        if (!isActivelyGuardingPackage(foregroundPackage)) return 0
        return AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    }

    override fun requiredFlags(foregroundPackage: String?): Int {
        if (!isActivelyGuardingPackage(foregroundPackage)) return 0
        return AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
    }

    override fun onPolicyUpdated(policy: DevicePolicyBundle) {
        state = ModuleState(
            policy = policy,
            config = policy.unmanagedBrowserGuardConfig,
            evaluator = UnmanagedBrowserUrlEvaluator(policy)
        )
    }

    override fun onServiceDisconnected() {
        debounceGenerationByPackage.values.forEach { it.incrementAndGet() }
        lastEvalAtByPackage.clear()
        UnmanagedBrowserReactionExecutor.clearState()
    }

    fun evaluateFromBackground(
        service: AccessibilityService,
        packageName: String,
        throttle: Boolean,
        isStillValid: () -> Boolean = { true }
    ): ModuleDispatchResult {
        if (!isStillValid()) return ModuleDispatchResult.IGNORED
        return inspectPackage(service, packageName, throttle = throttle, isStillValid = isStillValid)
    }

    override fun onForegroundChanged(
        service: AccessibilityService,
        packageName: String,
        className: String?,
        event: AccessibilityEvent?,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        if (alreadyBlockedByHigherPriority) return ModuleDispatchResult.IGNORED
        return inspectPackage(service, packageName, throttle = false)
    }

    override fun onEvent(
        service: AccessibilityService,
        event: AccessibilityEvent,
        alreadyBlockedByHigherPriority: Boolean
    ): ModuleDispatchResult {
        if (alreadyBlockedByHigherPriority) return ModuleDispatchResult.IGNORED
        val pkg = eventPackageNameProvider(event) ?: return ModuleDispatchResult.IGNORED
        return inspectPackage(service, pkg, throttle = true)
    }

    fun isTargetedForBackgroundScan(packageName: String?): Boolean =
        isActivelyGuardingPackage(packageName)

    private fun isActivelyGuardingPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (BankingAppRegistry.isAllowed(packageName)) return false
        if (packageName !in installedUnmanagedPackages) return false
        val snapshot = state
        if (!snapshot.config.isEffectivelyActiveForUrlGuard(snapshot.policy)) return false
        return snapshot.config.needsAccessibilityFor(packageName)
    }

    private fun inspectPackage(
        service: AccessibilityService,
        packageName: String,
        throttle: Boolean,
        isStillValid: () -> Boolean = { true }
    ): ModuleDispatchResult {
        if (!isStillValid() || !isActivelyGuardingPackage(packageName)) return ModuleDispatchResult.IGNORED
        val nowMs = clockMs()
        if (focusedInputChecker(service, packageName)) {
            val counter = debounceGenerationByPackage.computeIfAbsent(packageName) { AtomicLong(0L) }
            val gen = counter.incrementAndGet()
            val scheduler = backgroundDelayedScheduler
            if (scheduler != null) {
                scheduler(TYPING_DEBOUNCE_MS) {
                    if (counter.get() == gen && isStillValid() && isActivelyGuardingPackage(packageName)) {
                        val evalNow = clockMs()
                        lastEvalAtByPackage[packageName] = evalNow
                        evaluateAndReact(service, packageName, evalNow)
                    }
                }
            }
            return ModuleDispatchResult.OBSERVED
        }
        if (throttle) {
            val lastAt = lastEvalAtByPackage[packageName]
            if (lastAt != null && nowMs - lastAt in 0L until CONTENT_THROTTLE_MS) {
                return ModuleDispatchResult.IGNORED
            }
        }
        lastEvalAtByPackage[packageName] = nowMs
        return evaluateAndReact(service, packageName, nowMs)
    }

    private fun evaluateAndReact(
        service: AccessibilityService,
        packageName: String,
        nowMs: Long
    ): ModuleDispatchResult {
        val snapshot = state
        val host = runCatching { urlHostExtractor(service, packageName) }
            .onFailure { Timber.tag(TAG).d(it, "URL extraction failed for %s", packageName) }
            .getOrNull()
            ?: return ModuleDispatchResult.OBSERVED
        return when (val result = snapshot.evaluator.evaluate(host)) {
            is UnmanagedBrowserUrlEvaluator.EvaluationResult.Allowed -> ModuleDispatchResult.OBSERVED
            is UnmanagedBrowserUrlEvaluator.EvaluationResult.Blocked -> {
                val reaction = snapshot.config.reactionFor(packageName)
                val acted = reactionExecutor(
                    service,
                    packageName,
                    result.matchedHost,
                    reaction,
                    nowMs,
                    backgroundDelayedScheduler
                ) { state.evaluator }
                if (acted) ModuleDispatchResult.ACTION_TAKEN else ModuleDispatchResult.OBSERVED
            }
        }
    }

    companion object {
        const val MODULE_ID = "unmanaged_browser_url_guard"
        private const val TAG = "AntiPorn_UnmanagedGuard"
        private const val TYPING_DEBOUNCE_MS = 450L
        private const val CONTENT_THROTTLE_MS = 250L

        @Volatile
        private var instance: UnmanagedBrowserUrlGuardModule? = null

        fun getInstance(): UnmanagedBrowserUrlGuardModule {
            return instance ?: synchronized(this) {
                instance ?: UnmanagedBrowserUrlGuardModule().also { instance = it }
            }
        }

        private fun defaultElapsedRealtime(): Long = runCatching {
            SystemClock.elapsedRealtime()
        }.onFailure {
            Timber.tag(TAG).d(it, "SystemClock.elapsedRealtime unavailable; falling back to nanoTime")
        }.getOrDefault(System.nanoTime() / 1_000_000L)
    }
}
