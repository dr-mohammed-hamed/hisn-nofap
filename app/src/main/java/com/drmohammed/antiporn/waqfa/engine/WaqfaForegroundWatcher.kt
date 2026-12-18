package com.drmohammed.antiporn.waqfa.engine

import android.annotation.SuppressLint
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.banking.BankingCloakManager
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * مراقب التطبيق النشط في الواجهة لنظام «وَقْفَة».
 * يعمل بنمط هجين ذكي متوافق تماماً مع المادة 8 من الدستور (قانون الصفر بولينج):
 * - طالما أن [HisnAccessibilityService] متصلة ونشطة: يدخل في سبات تام (0% CPU / Zero Polling).
 * - في حال انقطاع الخدمة: ينشط كـ Fallback احتياطي بمعدل 400ms حصراً أثناء إضاءة الشاشة.
 * - عند تفعيل وضع التخفي البنكي (BankingCloakManager.isCloaked)، يستمر المراقب بالعمل
 *   حتى لو كان نظام «وَقْفَة» معطلاً، لرصد مغادرة تطبيق البنك واستعادة الحماية فوراً.
 */
class WaqfaForegroundWatcher internal constructor(
    context: Context,
    private val checkIntervalMs: Long = 400L,
    injectedUsageStatsManager: UsageStatsManager? = null,
    injectedEventBus: ForegroundAppEventBus? = null,
    private val injectedScheduler: WatcherScheduler? = null,
    private val sessionManagerProvider: ((Context) -> WaqfaSessionManager)? = null,
    private val configProvider: ((Context) -> WaqfaConfig)? = null
) {
    constructor(context: Context, checkIntervalMs: Long = 400L) : this(
        context = context,
        checkIntervalMs = checkIntervalMs,
        injectedUsageStatsManager = null,
        injectedEventBus = null,
        injectedScheduler = null,
        sessionManagerProvider = null,
        configProvider = null
    )

    private val context = context.applicationContext ?: context
    private var handlerThread: HandlerThread? = null
    private var dynamicScheduler: WatcherScheduler? = injectedScheduler

    @Volatile
    private var lastUsageQueryMonoMs = 0L

    @Volatile
    internal var lastPollMonoMs = 0L

    @Volatile
    private var isInitialQueryAfterWake: Boolean = true

    @Volatile
    private var fastPollUntilMs: Long = 0L

    private fun monotonicNowMs(): Long =
        try {
            SystemClock.elapsedRealtime()
        } catch (e: RuntimeException) {
            Timber.tag(TAG).w(e, "SystemClock.elapsedRealtime() failed; falling back to nanoTime")
            System.nanoTime() / 1_000_000L
        }

    private fun extendFastPollWindow() {
        fastPollUntilMs = monotonicNowMs() + ON_DEMAND_FAST_WINDOW_MS
    }

    internal fun computeOnDemandPollDelayMs(): Long {
        val nowMono = monotonicNowMs()
        if (nowMono < fastPollUntilMs) {
            return ON_DEMAND_FAST_POLL_INTERVAL_MS
        }
        val onLauncher = lastForegroundPackage.isNotBlank() &&
            try {
                LauncherPackageCache.isDefaultLauncher(context, lastForegroundPackage)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "LauncherPackageCache check failed for $lastForegroundPackage")
                false
            }
        return if (onLauncher) {
            ON_DEMAND_LAUNCHER_IDLE_POLL_INTERVAL_MS
        } else {
            ON_DEMAND_STEADY_POLL_INTERVAL_MS
        }
    }

    @Synchronized
    private fun getOrCreateSchedulerLocked(): WatcherScheduler? {
        if (!isRunning) return null
        return dynamicScheduler ?: run {
            val ht = HandlerThread("WaqfaWatcherThread").apply { start() }
            handlerThread = ht
            HandlerWatcherScheduler(Handler(ht.looper)).also { dynamicScheduler = it }
        }
    }

    private val usageStatsManager: UsageStatsManager? =
        injectedUsageStatsManager ?: (this.context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager)

    private val eventBus: ForegroundAppEventBus =
        injectedEventBus ?: ForegroundAppEventBus.getInstance(this.context)

    private fun getSessionManager(): WaqfaSessionManager =
        sessionManagerProvider?.invoke(context) ?: WaqfaSessionManager.getInstance(context)

    private fun getConfig(): WaqfaConfig =
        configProvider?.invoke(context) ?: getSessionManager().getConfig()

    private var watcherScope: CoroutineScope? = null
    private var stateCollectorJob: Job? = null

    @Volatile
    internal var isRunning = false
        internal set

    @Volatile
    internal var isScreenOn = false
        internal set

    @Volatile
    internal var lastForegroundPackage: String = ""
        internal set

    @Volatile
    private var watcherGeneration: Long = 0L

    internal val checkRunnable = object : Runnable {
        override fun run() {
            val runGen: Long
            synchronized(this@WaqfaForegroundWatcher) {
                if (!isRunning || !isScreenOn) return
                runGen = watcherGeneration
                lastPollMonoMs = monotonicNowMs()
            }

            // قانون الصفر بولينج: إذا كانت خدمة الوصول نشطة، يتوقف الفحص الدوري تماماً
            if (eventBus.isAccessibilityActive.value) {
                Timber.tag(TAG).d("HisnAccessibilityService is active; WaqfaForegroundWatcher dormant (Zero-Polling)")
                return
            }

            val config = getConfig()
            val isCloaked = BankingCloakManager.isCloaked(context)
            val isOnDemand = OnDemandA11yController.isStandbyOrWakePending(context)
            if ((!config.isEnabled || config.targetPackages.isEmpty()) && !isCloaked && !isOnDemand) {
                Timber.tag(TAG).d("Waqfa is disabled or has no targets; pausing foreground watcher loop")
                return
            }

            evaluateForegroundPackage(config, runGen)
            synchronized(this@WaqfaForegroundWatcher) {
                if (isRunning && runGen == watcherGeneration && isScreenOn && !eventBus.isAccessibilityActive.value) {
                    val delayMs = if (isOnDemand) computeOnDemandPollDelayMs() else checkIntervalMs
                    val sched = getOrCreateSchedulerLocked()
                    sched?.removeCallbacks(this)
                    sched?.postDelayed(this, delayMs)
                }
            }
        }
    }

    @Synchronized
    fun start() {
        if (isRunning) return
        watcherGeneration++
        isRunning = true
        isInitialQueryAfterWake = true
        lastPollMonoMs = monotonicNowMs()
        extendFastPollWindow()

        stateCollectorJob?.cancel()
        stateCollectorJob = null
        watcherScope?.cancel()

        val scope = CoroutineScope(Dispatchers.Default)
        watcherScope = scope

        // مراقبة تفاعلية لحالة خدمة الوصول المركزية
        var wasA11yActive = eventBus.isAccessibilityActive.value
        stateCollectorJob = scope.launch {
            eventBus.isAccessibilityActive.collect { active ->
                synchronized(this@WaqfaForegroundWatcher) {
                    if (!isRunning) return@collect
                    if (active) {
                        dynamicScheduler?.removeCallbacks(checkRunnable)
                        Timber.tag(TAG).i("HisnAccessibilityService connected: Waqfa polling stopped (Zero-Polling Active)")
                    } else {
                        if (wasA11yActive) {
                            isInitialQueryAfterWake = true
                            extendFastPollWindow()
                        }
                        if (isScreenOn) {
                            Timber.tag(TAG).w("HisnAccessibilityService disconnected: Activating Waqfa fallback polling loop")
                            val sched = getOrCreateSchedulerLocked()
                            sched?.removeCallbacks(checkRunnable)
                            sched?.post(checkRunnable)
                        }
                    }
                    wasA11yActive = active
                }
            }
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val interactive = pm?.isInteractive ?: false
        isScreenOn = interactive

        if (!interactive) {
            Timber.tag(TAG).i("WaqfaForegroundWatcher started in standby: screen is not interactive")
            return
        }

        if (!eventBus.isAccessibilityActive.value) {
            val sched = getOrCreateSchedulerLocked()
            sched?.removeCallbacks(checkRunnable)
            sched?.post(checkRunnable)
            Timber.tag(TAG).i("WaqfaForegroundWatcher fallback started (interval: ${checkIntervalMs}ms)")
        } else {
            Timber.tag(TAG).i("WaqfaForegroundWatcher started in dormant state (Accessibility 0ms active)")
        }
    }

    @Synchronized
    fun stop() {
        watcherGeneration++
        isRunning = false
        dynamicScheduler?.removeCallbacks(checkRunnable)
        stateCollectorJob?.cancel()
        stateCollectorJob = null
        watcherScope?.cancel()
        watcherScope = null
        lastForegroundPackage = ""
        lastUsageQueryMonoMs = 0L
        lastPollMonoMs = 0L
        isInitialQueryAfterWake = true
        fastPollUntilMs = 0L
        handlerThread?.quitSafely()
        handlerThread = null
        if (injectedScheduler == null) {
            dynamicScheduler = null
        }
        Timber.tag(TAG).i("WaqfaForegroundWatcher stopped")
    }

    @Synchronized
    fun notifyConfigChanged() {
        if (isRunning && isScreenOn && !eventBus.isAccessibilityActive.value) {
            watcherGeneration++
            isInitialQueryAfterWake = true
            extendFastPollWindow()
            val sched = getOrCreateSchedulerLocked() ?: return
            sched.removeCallbacks(checkRunnable)
            val config = getConfig()
            val isCloaked = BankingCloakManager.isCloaked(context)
            val isOnDemand = OnDemandA11yController.isStandbyOrWakePending(context)
            if ((config.isEnabled && config.targetPackages.isNotEmpty()) || isCloaked || isOnDemand) {
                sched.post(checkRunnable)
            }
        }
    }

    fun isPollLoopHealthy(maxStaleMs: Long = DEFAULT_MAX_POLL_STALE_MS): Boolean {
        if (!isRunning) return false
        if (!isScreenOn) return true
        if (eventBus.isAccessibilityActive.value) return true
        val last = lastPollMonoMs
        if (last == 0L) return false
        return (monotonicNowMs() - last) in 0L..maxStaleMs
    }

    @Synchronized
    fun ensureRunningAndSyncScreenState() {
        if (!isRunning) {
            start()
            return
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null) {
            val interactive = pm.isInteractive
            if (interactive != isScreenOn) {
                onScreenStateChanged(interactive)
                return
            }
        }
        if (isScreenOn && !eventBus.isAccessibilityActive.value && !isPollLoopHealthy()) {
            Timber.tag(TAG).w("WaqfaForegroundWatcher poll loop stale; restarting")
            watcherGeneration++
            extendFastPollWindow()
            val sched = getOrCreateSchedulerLocked()
            if (sched != null) {
                sched.removeCallbacks(checkRunnable)
                sched.post(checkRunnable)
                lastPollMonoMs = monotonicNowMs()
            } else {
                lastPollMonoMs = 0L
            }
        }
    }

    @Synchronized
    fun onScreenStateChanged(screenOn: Boolean) {
        isScreenOn = screenOn
        if (screenOn) {
            watcherGeneration++
            isInitialQueryAfterWake = true
            lastPollMonoMs = monotonicNowMs()
            extendFastPollWindow()
            if (isRunning && !eventBus.isAccessibilityActive.value) {
                val sched = getOrCreateSchedulerLocked()
                sched?.removeCallbacks(checkRunnable)
                sched?.post(checkRunnable)
            }
        } else {
            dynamicScheduler?.removeCallbacks(checkRunnable)
            if (BankingCloakManager.isCloaked(context)) {
                Timber.tag(TAG).d("Screen turned off while banking cloak active; keeping cloak active until user navigates away")
            }
        }
        Timber.tag(TAG).d("WaqfaForegroundWatcher screen state: screenOn=$screenOn, a11yActive=${eventBus.isAccessibilityActive.value}")
    }

    internal fun evaluateForegroundPackage(
        config: WaqfaConfig,
        expectedGen: Long = watcherGeneration
    ) {
        synchronized(this) {
            if (!isRunning || !isScreenOn || expectedGen != watcherGeneration) return
        }
        val usm = usageStatsManager ?: return
        val isCloaked = BankingCloakManager.isCloaked(context)
        val isOnDemand = OnDemandA11yController.isStandbyOrWakePending(context)
        if ((!config.isEnabled || config.targetPackages.isEmpty()) && !isCloaked && !isOnDemand) {
            return
        }

        val delayMs = if (isOnDemand) computeOnDemandPollDelayMs() else checkIntervalMs
        val nowWall = System.currentTimeMillis()
        val nowMono = monotonicNowMs()
        lastPollMonoMs = nowMono
        val minLookbackMs = if (isOnDemand || isCloaked) MIN_ONDEMAND_LOOKBACK_MS else delayMs * 3L
        val lookbackMs = if (lastUsageQueryMonoMs == 0L) {
            maxOf(delayMs * 3L, minLookbackMs)
        } else {
            maxOf(
                delayMs * 3L,
                minLookbackMs,
                (nowMono - lastUsageQueryMonoMs).coerceAtLeast(0L) + USAGE_QUERY_OVERLAP_BUFFER_MS
            ).coerceAtMost(30_000L)
        }
        lastUsageQueryMonoMs = nowMono

        var latestForeground = queryLatestForegroundPackage(usm, (nowWall - lookbackMs).coerceAtLeast(0L), nowWall)
            ?: return

        synchronized(this) {
            if (!isRunning || !isScreenOn || expectedGen != watcherGeneration) return
        }

        var queriedInitialWindow = false
        if (isInitialQueryAfterWake) {
            isInitialQueryAfterWake = false
            if (latestForeground.isBlank()) {
                queriedInitialWindow = true
                latestForeground = queryLatestForegroundPackage(
                    usm,
                    (nowWall - INITIAL_WAKE_LOOKBACK_MS).coerceAtLeast(0L),
                    nowWall
                ) ?: return
            }
        }

        if (latestForeground.isBlank() && isOnDemand) {
            if (!queriedInitialWindow) {
                latestForeground = queryLatestForegroundPackage(
                    usm,
                    (nowWall - INITIAL_WAKE_LOOKBACK_MS).coerceAtLeast(0L),
                    nowWall
                ) ?: return
            }
            if (latestForeground.isBlank()) {
                latestForeground = queryMostRecentUsedPackage(
                    usm,
                    (nowWall - QUERY_STATS_FALLBACK_LOOKBACK_MS).coerceAtLeast(0L),
                    nowWall
                ).ifBlank {
                    lastForegroundPackage.ifBlank { eventBus.activePackage.value.orEmpty() }
                }
            }
        }

        synchronized(this) {
            if (!isRunning || !isScreenOn || expectedGen != watcherGeneration) return
        }

        if (latestForeground.isNotBlank()) {
            if (latestForeground != lastForegroundPackage) {
                extendFastPollWindow()
            }
            // Wake Accessibility FIRST so Android starts binding in parallel with UsageStats fallback.
            OnDemandA11yController.onForegroundObservedByUsageStats(context, latestForeground)
            onForegroundPackageDetected(latestForeground)
        }
    }

    private fun queryMostRecentUsedPackage(
        usm: UsageStatsManager,
        startTimeMs: Long,
        endTimeMs: Long
    ): String {
        return try {
            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, startTimeMs, endTimeMs)
            stats?.asSequence()
                ?.filter { !it.packageName.isNullOrBlank() && it.lastTimeUsed > 0L }
                ?.maxByOrNull { it.lastTimeUsed }
                ?.packageName
                .orEmpty()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Error querying fallback usage stats in WaqfaForegroundWatcher")
            ""
        }
    }

    @SuppressLint("InlinedApi")
    private fun queryLatestForegroundPackage(
        usm: UsageStatsManager,
        startTimeMs: Long,
        endTimeMs: Long
    ): String? {
        return try {
            val events = usm.queryEvents(startTimeMs, endTimeMs)
            if (events == null) {
                OnDemandA11yController.onUsageStatsUnavailable(context)
                return null
            }
            var latestForeground = ""
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                @Suppress("DEPRECATION")
                val isForeground = event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                    event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                if (isForeground) {
                    val pkg = event.packageName ?: ""
                    if (pkg.isNotBlank()) {
                        latestForeground = pkg
                    }
                }
            }
            latestForeground
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error querying usage events in WaqfaForegroundWatcher")
            OnDemandA11yController.onUsageStatsUnavailable(context)
            null
        }
    }

    internal fun onForegroundPackageDetected(latestForeground: String) {
        if (latestForeground.isNotBlank()) {
            lastForegroundPackage = latestForeground
            eventBus.emitFromFallbackWatcher(latestForeground)
            BankingCloakManager.onForegroundPackageChanged(context, latestForeground)
        }
    }

    companion object {
        private const val TAG = "AntiPorn_WaqfaWatcher"
        internal const val ON_DEMAND_FAST_POLL_INTERVAL_MS = 250L
        internal const val ON_DEMAND_LAUNCHER_IDLE_POLL_INTERVAL_MS = 500L
        internal const val ON_DEMAND_STEADY_POLL_INTERVAL_MS = 850L
        internal const val ON_DEMAND_FAST_WINDOW_MS = 5_000L
        internal const val MIN_ONDEMAND_LOOKBACK_MS = 5_000L
        internal const val USAGE_QUERY_OVERLAP_BUFFER_MS = 3_000L
        internal const val DEFAULT_MAX_POLL_STALE_MS = 12_000L
        internal const val INITIAL_WAKE_LOOKBACK_MS = 5L * 60_000L
        internal const val QUERY_STATS_FALLBACK_LOOKBACK_MS = 30L * 60_000L

        @Volatile
        private var instance: WaqfaForegroundWatcher? = null

        fun getInstance(context: Context): WaqfaForegroundWatcher {
            val appContext = context.applicationContext ?: context
            return instance ?: synchronized(this) {
                instance ?: WaqfaForegroundWatcher(appContext).also { instance = it }
            }
        }

        fun setInstance(watcher: WaqfaForegroundWatcher?) {
            instance = watcher
        }
    }
}

/**
 * واجهة مجردة لجدولة المهام لتسهيل اختبار WaqfaForegroundWatcher دون الارتباط بـ Android Looper.
 */
interface WatcherScheduler {
    fun post(runnable: Runnable)
    fun postDelayed(runnable: Runnable, delayMs: Long)
    fun removeCallbacks(runnable: Runnable)
}

private class HandlerWatcherScheduler(private val handler: Handler) : WatcherScheduler {
    override fun post(runnable: Runnable) {
        handler.post(runnable)
    }

    override fun postDelayed(runnable: Runnable, delayMs: Long) {
        handler.postDelayed(runnable, delayMs)
    }

    override fun removeCallbacks(runnable: Runnable) {
        handler.removeCallbacks(runnable)
    }
}
