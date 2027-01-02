package com.drmohammed.antiporn.accessibility.control

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.core.AccessibilityModuleRegistry
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardPackages
import com.drmohammed.antiporn.ai.core.policy.AiExemptionRegistry
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.util.UsageStatsAccessChecker
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.waqfa.engine.WaqfaForegroundWatcher
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

@VisibleForTesting
internal data class OnDemandDeps(
    var teardown: (() -> Boolean)? = null,
    var canWriteSecure: ((Context) -> Boolean)? = null,
    var hasUsageStats: ((Context) -> Boolean)? = null,
    var visionAiActive: (() -> Boolean)? = null,
    var sdkInt: (() -> Int)? = null,
    var accessibilityRequired: ((DevicePolicyBundle) -> Boolean)? = null,
    var launcherCheck: ((Context, String?) -> Boolean)? = null,
    var bankingCheck: ((String?) -> Boolean)? = null,
    var policyProvider: ((Context) -> DevicePolicyBundle?)? = null,
    var cloaked: ((Context) -> Boolean)? = null,
    var foregroundProvider: (() -> String?)? = null,
    var bootCount: ((Context) -> Int)? = null,
    var prefsProvider: ((Context) -> SharedPreferences?)? = null,
    var scheduler: OnDemandA11yController.StandbyScheduler? = null,
    var disable: ((Context) -> Boolean)? = null,
    var enable: ((Context) -> Boolean)? = null,
    var wakeWatcher: ((Context) -> Unit)? = null,
    var watcherHealthy: ((Context) -> Boolean)? = null,
    var ensureWatcherAlive: ((Context) -> Unit)? = null,
    var recorder: ((Context, String, Boolean, String?) -> Unit)? = null,
    var latestUsageForeground: ((Context) -> String?)? = null
)

object OnDemandA11yController {
    private const val TAG = "AntiPorn_OnDemandA11y"
    private const val PREFS_NAME = "hisn_ondemand_a11y_prefs"
    private const val KEY_IS_STANDBY_DORMANT = "is_standby_dormant"
    private const val KEY_STANDBY_BOOT_COUNT = "standby_boot_count"
    private const val BOOT_COUNT_CACHE_TTL_MS = 60_000L
    private const val WAKE_TRIGGER_TTL_MS = 10_000L
    internal const val WAKE_PENDING_TIMEOUT_MS = 15_000L
    internal const val WAKE_RETRY_INTERVAL_MS = 2_000L
    internal const val STANDBY_IDLE_DELAY_MS = 15_000L
    internal const val STANDBY_LAUNCHER_IDLE_DELAY_MS = 600L
    internal const val STANDBY_LAUNCHER_VISION_AI_IDLE_DELAY_MS = 1_500L
    internal const val STANDBY_BANKING_IMMEDIATE_DELAY_MS = 0L

    private val BUILTIN_PACKAGE_SCOPED_REASONS = setOf(
        AccessibilityRequirementReason.PAGE_SHIELD,
        AccessibilityRequirementReason.WORD_SHIELD,
        AccessibilityRequirementReason.HIDDEN_BROWSER_SHIELD,
        AccessibilityRequirementReason.UNMANAGED_BROWSER_GUARD,
        AccessibilityRequirementReason.WAQFA_INSTANT,
        AccessibilityRequirementReason.APP_TIMER,
        AccessibilityRequirementReason.VISION_AI,
        AccessibilityRequirementReason.RECENTS_LOCK_GUARD
    )

    @VisibleForTesting @Volatile internal var deps = OnDemandDeps()

    private data class ObservationState(
        val seq: Long,
        val foregroundPkg: String?,
        val visiblePackages: Set<String>
    )

    @Volatile private var standbyDormantMem = false
    @Volatile private var bootCountMem = -1
    private val observationState = java.util.concurrent.atomic.AtomicReference(
        ObservationState(0L, null, emptySet())
    )
    @Volatile private var wakePendingUntilMs: Long = 0L
    @Volatile private var wakePendingPkg: String? = null
    @Volatile private var lastWakeRetryAtMs: Long = 0L
    private val lastWakeTrigger = java.util.concurrent.atomic.AtomicReference<Pair<String, Long>?>(null)
    @Volatile private var standbyGeneration = 0L
    @Volatile private var pendingToken: Any? = null
    @Volatile private var cachedBootCount = -1
    @Volatile private var bootCountCheckedAtMs = 0L
    private val observationSeq = AtomicLong(0L)

    private val standbyLock = Any()
    private var pendingStandby: Runnable? = null

    internal interface StandbyScheduler {
        fun postDelayed(runnable: Runnable, delayMs: Long): Boolean
        fun removeCallbacks(runnable: Runnable)
    }

    private object StandbyThreadScheduler : StandbyScheduler {
        private val thread: HandlerThread by lazy { HandlerThread("OnDemandA11yStandby").apply { start() } }
        private val handler: Handler? by lazy { try { Handler(thread.looper) } catch (e: Exception) { null } }
        override fun postDelayed(runnable: Runnable, delayMs: Long): Boolean =
            try { handler?.postDelayed(runnable, delayMs) == true } catch (e: Exception) { false }
        override fun removeCallbacks(runnable: Runnable) {
            try { handler?.removeCallbacks(runnable) } catch (_: Exception) { }
        }
    }

    private fun app(c: Context): Context = c.applicationContext ?: c
    private fun scheduler(): StandbyScheduler = deps.scheduler ?: StandbyThreadScheduler

    private fun prefs(c: Context): SharedPreferences? {
        val o = deps.prefsProvider
        if (o != null) return o(c)
        return try { app(c).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) } catch (e: Exception) { null }
    }

    private fun monotonicNowMs(): Long =
        try { SystemClock.elapsedRealtime() } catch (e: RuntimeException) { System.nanoTime() / 1_000_000L }

    private fun bootCount(c: Context): Int {
        val o = deps.bootCount
        if (o != null) return o(c)
        val now = monotonicNowMs()
        if (cachedBootCount != -1 && now - bootCountCheckedAtMs < BOOT_COUNT_CACHE_TTL_MS) return cachedBootCount
        return try {
            val resolver = app(c).contentResolver ?: return -1
            val value = Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT, -1)
            cachedBootCount = value
            bootCountCheckedAtMs = now
            value
        } catch (e: Exception) { -1 }
    }

    private fun persist(c: Context, dormant: Boolean) {
        synchronized(standbyLock) {
            standbyDormantMem = dormant
            bootCountMem = if (dormant) bootCount(c) else -1
            try {
                prefs(c)?.edit()?.putBoolean(KEY_IS_STANDBY_DORMANT, dormant)
                    ?.putInt(KEY_STANDBY_BOOT_COUNT, bootCountMem)?.apply()
            } catch (e: Exception) { Timber.tag(TAG).w(e, "Failed persisting standby state") }
        }
    }

    fun isStandbyDormant(context: Context): Boolean {
        val c = app(context)
        return synchronized(standbyLock) {
            val stored = prefs(c)
            if (stored == null) {
                standbyDormantMem
            } else {
                val saved = try { stored.getInt(KEY_STANDBY_BOOT_COUNT, -1) } catch (e: Exception) { -1 }
                val current = bootCount(c)
                if (saved != -1 && current != -1 && saved != current) {
                    clearStandbyState(c)
                    false
                } else {
                    val dormant = standbyDormantMem ||
                        try { stored.getBoolean(KEY_IS_STANDBY_DORMANT, false) } catch (e: Exception) { false }
                    if (!dormant) {
                        false
                    } else if (!hasUsageAccess(c)) {
                        // A latched standby is only safe while Usage Stats can still wake the service.
                        clearStandbyState(c)
                        false
                    } else {
                        true
                    }
                }
            }
        }
    }

    /** True only while standby is genuinely supervised by a live waker and a still-valid policy. */
    fun isStandbyHealthy(context: Context, clearIfIneligible: Boolean = true): Boolean {
        val c = app(context)
        if (!isStandbyDormant(c)) return false
        if (!isEligibleForOnDemand(c, policy(c))) {
            if (clearIfIneligible) {
                clearStandbyState(c)
            }
            return false
        }
        deps.watcherHealthy?.let { return it(c) }
        return try {
            val watcher = WaqfaForegroundWatcher.getInstance(c)
            watcher.isRunning && watcher.isPollLoopHealthy()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking OnDemand waker state")
            false
        }
    }

    /**
     * Ensures the standby UsageStats waker is running and healthy without enabling Accessibility.
     * Returns true if standby remains healthy, false if standby could not be maintained.
     */
    fun ensureStandbyWatcherAlive(context: Context): Boolean {
        val c = app(context)
        if (!isStandbyDormant(c)) return false
        if (!isEligibleForOnDemand(c, policy(c))) {
            clearStandbyState(c)
            return false
        }
        try {
            val override = deps.ensureWatcherAlive
            if (override != null) {
                override(c)
            } else {
                WaqfaForegroundWatcher.getInstance(c).ensureRunningAndSyncScreenState()
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed ensuring OnDemand standby watcher alive")
        }
        return isStandbyHealthy(c)
    }

    fun pruneStaleStandbyOnBoot(context: Context) {
        val c = app(context)
        val stored = prefs(c) ?: return
        val saved = try { stored.getInt(KEY_STANDBY_BOOT_COUNT, -1) } catch (e: Exception) { -1 }
        val current = bootCount(c)
        if (saved != -1 && current != -1 && saved != current) {
            Timber.tag(TAG).i("Pruning stale OnDemand standby after boot count change")
            clearStandbyState(c)
        }
    }

    fun clearStandbyState(context: Context) {
        synchronized(standbyLock) {
            observationSeq.incrementAndGet()
            standbyGeneration++
            cancelPendingStandby()
            standbyDormantMem = false
            bootCountMem = -1
            wakePendingUntilMs = 0L
            wakePendingPkg = null
            lastWakeRetryAtMs = 0L
            try {
                prefs(context)?.edit()?.remove(KEY_IS_STANDBY_DORMANT)
                    ?.remove(KEY_STANDBY_BOOT_COUNT)?.apply()
            } catch (e: Exception) { Timber.tag(TAG).w(e, "Failed clearing standby state") }
        }
    }

    fun isWakePending(): Boolean {
        val until = wakePendingUntilMs
        if (until <= 0L) return false
        if (HisnAccessibilityService.instance != null) {
            wakePendingUntilMs = 0L
            wakePendingPkg = null
            return false
        }
        val now = monotonicNowMs()
        if (now >= until) {
            wakePendingUntilMs = 0L
            wakePendingPkg = null
            return false
        }
        return true
    }

    fun isStandbyOrWakePending(context: Context): Boolean =
        isStandbyDormant(context) || isWakePending()

    internal fun lastObservedForegroundOrNull(): String? = observationState.get().foregroundPkg

    private fun updateObservationIfNewer(
        seq: Long,
        foregroundPkg: String?,
        visiblePackages: Set<String>
    ): Boolean {
        while (true) {
            val current = observationState.get()
            if (seq < current.seq) return false
            val next = ObservationState(seq, foregroundPkg, visiblePackages)
            if (observationState.compareAndSet(current, next)) return true
        }
    }

    internal fun recordWakeTriggerForReconcile(packageName: String) {
        if (packageName.isNotBlank()) {
            lastWakeTrigger.set(packageName to monotonicNowMs())
        }
    }

    fun cancelPendingStandby() {
        synchronized(standbyLock) {
            observationSeq.incrementAndGet()
            standbyGeneration++
            pendingStandby?.let { scheduler().removeCallbacks(it) }
            pendingStandby = null
            pendingToken = null
        }
    }

    /** Emergency recovery when the only waker cannot read usage events. */
    fun onUsageStatsUnavailable(context: Context) {
        val c = app(context)
        if (!isStandbyDormant(c)) return
        clearStandbyState(c)
        AccessibilityPolicyCoordinator.reconcile(c)
        record(c, "ON_DEMAND_STANDBY_EMERGENCY_WAKE", true, "usage stats unavailable")
    }

    private fun isWordShieldAllAppsActive(bundle: DevicePolicyBundle): Boolean =
        bundle.wordShieldConfig.isEffectivelyActive() &&
            bundle.wordShieldConfig.scopeMode == WordShieldScopeMode.ALL_APPS

    fun onServiceReconnected(context: Context) {
        val c = app(context)
        pruneStaleStandbyOnBoot(c)
        clearStandbyState(c)
        val fg = HisnAccessibilityService.instance?.currentForegroundPackage
        updateObservationIfNewer(observationSeq.incrementAndGet(), fg, emptySet())
        if (!fg.isNullOrBlank()) {
            val bundle = policy(c)
            val isBanking = deps.bankingCheck?.invoke(fg) ?: BankingAppRegistry.isAllowed(fg)
            val keepAliveForAllAppsIdle = !isBanking &&
                isWordShieldAllAppsActive(bundle) &&
                (fg == c.packageName ||
                    (deps.launcherCheck?.invoke(c, fg) ?: LauncherPackageCache.isDefaultLauncher(c, fg)))
            if (!isBanking && (requiresAccessibilityForPackage(c, bundle, fg) || bundle.isRecentsLockGuardEnabled || keepAliveForAllAppsIdle)) {
                cancelPendingStandby()
            } else {
                scheduleIdle(c, computeIdleDelayMs(c, fg))
            }
        }
    }

    fun consumeLastWakeTriggerPackage(): String? {
        val (pkg, atMs) = lastWakeTrigger.getAndSet(null) ?: return null
        val age = monotonicNowMs() - atMs
        return if (age in 0L..WAKE_TRIGGER_TTL_MS) pkg else null
    }

    private fun policy(c: Context): DevicePolicyBundle {
        val o = deps.policyProvider
        val resolved = if (o != null) o(c) else try { PolicyRepository.getInstance(app(c)).getCurrentPolicy() } catch (e: Exception) { null }
        return resolved ?: DevicePolicyBundle.defaultPolicy()
    }

    private fun hasUsageAccess(c: Context): Boolean {
        val o = deps.hasUsageStats
        if (o != null) return o(c)
        return UsageStatsAccessChecker.hasUsageStatsPermission(c)
    }

    fun isEligibleForOnDemand(context: Context, bundle: DevicePolicyBundle): Boolean {
        if (deps.teardown?.invoke() ?: ProtectionTransitionGuard.isTeardownInProgress) return false
        val c = app(context)
        val canWrite = deps.canWriteSecure?.invoke(c) ?: AccessibilitySelfActivator.canWriteSecureSettings(c)
        if (!canWrite || !hasUsageAccess(c)) return false
        return deps.accessibilityRequired?.invoke(bundle) ?: AccessibilityPolicyCoordinator.isAccessibilityRequired(bundle)
    }

    fun requiresAccessibilityForPackage(context: Context, bundle: DevicePolicyBundle, pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val c = app(context)
        if (pkg == c.packageName || pkg == "android") return false
        val banking = deps.bankingCheck?.invoke(pkg) ?: BankingAppRegistry.isAllowed(pkg)
        if (banking) return false
        val launcher = deps.launcherCheck?.invoke(c, pkg) ?: LauncherPackageCache.isDefaultLauncher(c, pkg)
        if (bundle.isRecentsLockGuardEnabled &&
            (RecentsLockGuardPackages.isLauncherOrRecentsPackage(pkg, launcher) ||
                RecentsLockGuardPackages.isSecurityOrSettingsPackage(pkg))
        ) {
            return true
        }
        if (pkg == "com.android.systemui") return false
        if (launcher) return false
        val w = bundle.waqfaConfig
        if (w.isEnabled && w.useInstantAccessibilityMode && w.targetPackages.contains(pkg)) return true
        val appTimer = bundle.appTimerConfig
        if (appTimer.isEnabled && (
                appTimer.limitMinutesFor(pkg) != null ||
                appTimer.maxSessionMinutesFor(pkg) != null ||
                appTimer.activeGroupsFor(pkg).isNotEmpty()
            )
        ) return true
        if (bundle.pageShieldConfig.isEnabled && bundle.pageShieldConfig.hasActiveRulesForPackage(pkg)) return true
        val sdkInt = deps.sdkInt?.invoke() ?: Build.VERSION.SDK_INT
        if (bundle.isScreenAiEnabledGlobally &&
            sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            AiExemptionRegistry.isVisionAiTargetForPolicy(pkg, c.packageName, bundle, c)
        ) return true
        if (WordShieldScopeResolver.isPackageTargeted(c, bundle.wordShieldConfig, pkg)) return true
        val hbConfig = bundle.hiddenBrowserShieldConfig
        if (hbConfig.modeForPackage(pkg) != null) return true
        if (hbConfig.hasAnyCustomTabsTarget() &&
            (InstalledBrowsersCache.isInstalledBrowser(c, pkg) || pkg in AppPolicyRegistry.getTargetBrowserPackages())
        ) return true
        if (bundle.unmanagedBrowserGuardConfig.isEffectivelyActiveForUrlGuard(bundle) &&
            bundle.unmanagedBrowserGuardConfig.needsAccessibilityFor(pkg) &&
            (InstalledBrowsersCache.isInstalledBrowser(c, pkg) ||
                pkg in com.drmohammed.antiporn.core.policy.BrowserComplianceClassifier.NON_COMPLIANT_BROWSERS) &&
            com.drmohammed.antiporn.core.policy.BrowserComplianceClassifier.classifyTier(pkg) ==
            com.drmohammed.antiporn.core.policy.BrowserComplianceTier.UNMANAGED
        ) {
            return true
        }
        if (AccessibilityModuleRegistry.anyExtraModuleRequiresPackage(
                context = c,
                policy = bundle,
                packageName = pkg,
                sdkInt = sdkInt,
                builtinReasons = BUILTIN_PACKAGE_SCOPED_REASONS
            )
        ) {
            return true
        }
        return false
    }

    private fun cloaked(c: Context) = deps.cloaked?.invoke(c) ?: AccessibilitySelfActivator.isCloaked(c)
    private fun disable(c: Context) = deps.disable?.invoke(c) ?: AccessibilitySelfActivator.disableCleanly(c, isTemporaryCloak = false)
    private fun enable(c: Context) = deps.enable?.invoke(c) ?: AccessibilitySelfActivator.enableSilently(c)
    private fun record(c: Context, action: String, ok: Boolean, details: String?) {
        val o = deps.recorder
        if (o != null) o(c, action, ok, details) else BlackBoxRecorder.recordA11y(c, action = action, isSuccess = ok, details = details)
    }
    private fun wake(c: Context) {
        val o = deps.wakeWatcher
        if (o != null) o(c) else try { WaqfaForegroundWatcher.getInstance(c).notifyConfigChanged() } catch (e: Exception) { Timber.tag(TAG).w(e, "Failed waking WaqfaForegroundWatcher") }
    }

    private fun computeIdleDelayMs(c: Context, packageName: String): Long {
        val isBanking = deps.bankingCheck?.invoke(packageName) ?: BankingAppRegistry.isAllowed(packageName)
        if (isBanking) return STANDBY_BANKING_IMMEDIATE_DELAY_MS
        val isLauncher = deps.launcherCheck?.invoke(c, packageName) ?: LauncherPackageCache.isDefaultLauncher(c, packageName)
        if (isLauncher) {
            val visionAiActive = deps.visionAiActive?.invoke() ?: HisnAccessibilityService.isStandaloneAiActive
            return if (visionAiActive) STANDBY_LAUNCHER_VISION_AI_IDLE_DELAY_MS else STANDBY_LAUNCHER_IDLE_DELAY_MS
        }
        return STANDBY_IDLE_DELAY_MS
    }

    private fun scheduleIdle(c: Context, delayMs: Long = STANDBY_IDLE_DELAY_MS) {
        synchronized(standbyLock) {
            cancelPendingStandby()
            val gen = ++standbyGeneration
            val token = Any()
            val r = Runnable {
                synchronized(standbyLock) {
                    if (pendingToken !== token || gen != standbyGeneration) return@Runnable
                    pendingStandby = null
                    pendingToken = null
                }
                enterIfIdle(c, gen)
            }
            pendingStandby = r
            pendingToken = token
            if (!scheduler().postDelayed(r, delayMs)) {
                pendingStandby = null
                pendingToken = null
            }
        }
    }

    private fun enterIfIdle(context: Context, expectedGen: Long) {
        val c = app(context)
        val bundle = policy(c)
        if (!isEligibleForOnDemand(c, bundle)) return
        val obs = observationState.get()
        val fg = deps.foregroundProvider?.invoke() ?: obs.foregroundPkg
            ?: HisnAccessibilityService.instance?.currentForegroundPackage
        if (fg.isNullOrBlank()) return
        val isBanking = deps.bankingCheck?.invoke(fg) ?: BankingAppRegistry.isAllowed(fg)
        val anyVisibleRequires = !isBanking && obs.visiblePackages.any { requiresAccessibilityForPackage(c, bundle, it) }
        if (requiresAccessibilityForPackage(c, bundle, fg) || anyVisibleRequires || cloaked(c)) return
        if (bundle.isRecentsLockGuardEnabled && !isBanking) return
        // في وضع WordShield الشامل (ALL_APPS) لا نُدخل الخدمة في السبات على الشاشة الرئيسية أو داخل حصن أو التطبيقات غير المستثناة
        // لتجنب دورات disableSelf/enableSilently، بينما يستمر الإخفاء الفوري للتطبيقات البنكية (0ms).
        if (isWordShieldAllAppsActive(bundle) && !isBanking) return
        val isLauncher = !isBanking && (deps.launcherCheck?.invoke(c, fg) ?: LauncherPackageCache.isDefaultLauncher(c, fg))
        if (!isBanking && !isLauncher) {
            val recentUsagePkg = deps.latestUsageForeground?.invoke(c)
                ?: UsageStatsForegroundResolver.resolveLatestForegroundPackage(c)
            if (!recentUsagePkg.isNullOrBlank() &&
                recentUsagePkg != fg &&
                requiresAccessibilityForPackage(c, bundle, recentUsagePkg)
            ) {
                Timber.tag(TAG).d(
                    "Aborting OnDemand standby: non-launcher fg=%s masks targeted UsageStats pkg=%s",
                    fg,
                    recentUsagePkg
                )
                return
            }
        }
        val (shouldWakeWatcher, loggedFg) = synchronized(standbyLock) {
            if (expectedGen != standbyGeneration) return
            persist(c, true)
            if (!disable(c)) {
                clearStandbyState(c)
                return
            }
            if (expectedGen != standbyGeneration) {
                clearStandbyState(c)
                enable(c)
                return
            }
            true to fg
        }
        if (shouldWakeWatcher) {
            wake(c)
            record(c, "ON_DEMAND_STANDBY_ENTER", true, "pkg=$loggedFg")
        }
    }

    fun onForegroundObservedByA11y(context: Context, packageName: String) {
        onForegroundObservedByA11y(context, packageName, emptySet())
    }

    /**
     * Lock-free, zero-IPC banking fast-path invoked from the Accessibility main thread.
     * Immediately supersedes any in-flight non-banking observation via [observationSeq] so
     * stale background calls can never cancel or overwrite banking standby, then executes
     * immediate standby entry on the dedicated standby thread.
     */
    fun scheduleBankingStandbyAsync(context: Context, packageName: String) {
        val c = app(context)
        val obsSeq = observationSeq.incrementAndGet()
        updateObservationIfNewer(obsSeq, packageName, emptySet())
        val runnable = Runnable {
            val gen = synchronized(standbyLock) {
                if (obsSeq != observationSeq.get()) return@Runnable
                pendingStandby?.let { scheduler().removeCallbacks(it) }
                pendingStandby = null
                pendingToken = null
                updateObservationIfNewer(obsSeq, packageName, emptySet())
                ++standbyGeneration
            }
            enterIfIdle(c, gen)
        }
        val posted = scheduler().postDelayed(runnable, STANDBY_BANKING_IMMEDIATE_DELAY_MS)
        if (!posted) {
            Timber.tag(TAG).w("Failed posting async banking standby for %s", packageName)
        }
    }

    fun onForegroundObservedByA11y(
        context: Context,
        packageName: String,
        visiblePackages: Set<String>
    ) {
        val c = app(context)
        val obsSeq = observationSeq.incrementAndGet()
        val isBanking = deps.bankingCheck?.invoke(packageName) ?: BankingAppRegistry.isAllowed(packageName)
        if (isBanking) {
            synchronized(standbyLock) {
                if (obsSeq != observationSeq.get()) return
                if (!updateObservationIfNewer(obsSeq, packageName, emptySet())) return
                scheduleIdle(c, STANDBY_BANKING_IMMEDIATE_DELAY_MS)
            }
            return
        }
        val bundle = policy(c)
        if (obsSeq != observationSeq.get()) return
        val anyRequiresA11y = requiresAccessibilityForPackage(c, bundle, packageName) ||
            visiblePackages.any { requiresAccessibilityForPackage(c, bundle, it) }
        val keepAliveForAllAppsIdle = !anyRequiresA11y &&
            !bundle.isRecentsLockGuardEnabled &&
            isWordShieldAllAppsActive(bundle) &&
            (packageName == c.packageName ||
                (deps.launcherCheck?.invoke(c, packageName) ?: LauncherPackageCache.isDefaultLauncher(c, packageName)))
        val shouldCancel = anyRequiresA11y || bundle.isRecentsLockGuardEnabled || keepAliveForAllAppsIdle
        val idleDelayMs = if (shouldCancel) -1L else computeIdleDelayMs(c, packageName)
        synchronized(standbyLock) {
            if (obsSeq != observationSeq.get()) return
            if (!updateObservationIfNewer(obsSeq, packageName, visiblePackages)) return
            if (shouldCancel) {
                cancelPendingStandby()
                return
            }
            scheduleIdle(c, idleDelayMs)
        }
    }

    fun onForegroundObservedByUsageStats(context: Context, packageName: String) {
        val c = app(context)
        var actionLabel: String? = null
        var wokeSuccess = false
        synchronized(standbyLock) {
            val dormant = isStandbyDormant(c)
            val wakePending = !dormant && isWakePending()
            if (!dormant && !wakePending) return
            val bundle = policy(c)
            if (!requiresAccessibilityForPackage(c, bundle, packageName)) return

            if (wakePending) {
                val now = monotonicNowMs()
                if (now - lastWakeRetryAtMs < WAKE_RETRY_INTERVAL_MS) return
                lastWakeRetryAtMs = now
                lastWakeTrigger.set(packageName to now)
                wokeSuccess = enable(c)
                actionLabel = "ON_DEMAND_STANDBY_WAKE_RETRY"
                if (wokeSuccess) {
                    wakePendingPkg = packageName
                }
            } else {
                val now = monotonicNowMs()
                lastWakeTrigger.set(packageName to now)
                val enabled = enable(c)
                actionLabel = "ON_DEMAND_STANDBY_WAKE"
                if (!enabled) {
                    // Keep the latch so a later usage event retries instead of stranding protection.
                    wokeSuccess = false
                } else {
                    clearStandbyState(c)
                    wakePendingUntilMs = now + WAKE_PENDING_TIMEOUT_MS
                    wakePendingPkg = packageName
                    lastWakeRetryAtMs = now
                    wokeSuccess = true
                }
            }
        }
        val action = actionLabel ?: return
        if (wokeSuccess) {
            record(c, action, true, "pkg=$packageName")
        } else {
            record(c, action, false, "pkg=$packageName; enable failed")
        }
    }

    /**
     * Re-evaluates standby scheduling when a policy transition leaves `ALL_APPS` mode
     * while the device is idling on the launcher.
     */
    fun reevaluateStandbyIfIdleOnLauncher(context: Context, packageName: String?) {
        if (packageName.isNullOrBlank()) return
        val c = app(context)
        val isLauncher = deps.launcherCheck?.invoke(c, packageName)
            ?: LauncherPackageCache.isDefaultLauncher(c, packageName)
        if (isLauncher) {
            onForegroundObservedByA11y(c, packageName)
        }
    }

    @VisibleForTesting
    fun resetForTesting() {
        cancelPendingStandby()
        synchronized(standbyLock) {
            standbyDormantMem = false
            bootCountMem = -1
            val nextSeq = observationSeq.incrementAndGet()
            observationState.set(ObservationState(nextSeq, null, emptySet()))
            wakePendingUntilMs = 0L
            wakePendingPkg = null
            lastWakeRetryAtMs = 0L
            lastWakeTrigger.set(null)
            standbyGeneration++
            cachedBootCount = -1
            bootCountCheckedAtMs = 0L
        }
        deps = OnDemandDeps()
    }
}
