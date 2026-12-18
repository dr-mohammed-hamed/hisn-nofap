package com.drmohammed.antiporn.ai.core.pipeline

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.ai.core.policy.AiExemptionRegistry
import com.drmohammed.antiporn.banking.BankingAppRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * مراقب السياق وصمام الأمان الهجين لحماية شاشة الذكاء الاصطناعي.
 * - عند اتصال [HisnAccessibilityService]: يستقبل التغيرات لحظياً في 0ms عبر [ForegroundAppEventBus]
 *   مع إيقاف حلقة الفحص الدوري تماماً (Zero-Polling).
 * - عند انقطاع خدمة الوصول: ينشط كـ Fallback احتياطي عبر [UsageStatsManager] كل 1000ms.
 */
class ContextualGatingWatcher internal constructor(
    context: Context,
    private val checkIntervalMs: Long = 1000L,
    private val onStateChanged: ((Boolean, String) -> Unit)? = null,
    injectedUsageStatsManager: UsageStatsManager? = null,
    injectedEventBus: ForegroundAppEventBus? = null,
    private val targetCheckerOverride: ((String) -> Boolean)? = null
) {
    constructor(
        context: Context,
        checkIntervalMs: Long = 1000L,
        onStateChanged: ((Boolean, String) -> Unit)? = null
    ) : this(
        context = context,
        checkIntervalMs = checkIntervalMs,
        onStateChanged = onStateChanged,
        injectedUsageStatsManager = null,
        injectedEventBus = null,
        targetCheckerOverride = null
    )

    init {
        require(checkIntervalMs >= 500L) { "checkIntervalMs must be >= 500ms" }
    }

    private val context = context.applicationContext ?: context
    private var watcherThread: HandlerThread? = null
    private var handler: Handler? = null
    private val usageStatsManager =
        injectedUsageStatsManager ?: (this.context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager)
    private val eventBus = injectedEventBus ?: ForegroundAppEventBus.getInstance(this.context)

    private var watcherScope: CoroutineScope? = null
    private var busCollectorJob: Job? = null
    private var stateCollectorJob: Job? = null

    @Volatile
    var isTargetAppForeground: Boolean = false
        private set

    @Volatile
    var currentForegroundPackage: String = ""
        private set

    @Volatile
    var lastQueryFailed: Boolean = false
        private set

    @Volatile
    var lastQueryTimeMs: Long = 0L
        private set

    @Volatile
    private var isRunning = false

    private val checkRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return

            // قانون الصفر بولينج: إذا كانت خدمة الوصول نشطة، يتوقف الفحص الدوري تماماً
            if (eventBus.isAccessibilityActive.value) {
                return
            }

            evaluateForegroundPackage()
            handler?.postDelayed(this, checkIntervalMs)
        }
    }

    companion object {
        private const val TAG = "ContextualGatingWatcher"
        private const val MIN_FALLBACK_LOOKBACK_MS = 5_000L
        private const val WIDE_FALLBACK_LOOKBACK_MS = 5L * 60_000L
        private const val USAGE_STATS_FALLBACK_LOOKBACK_MS = 30L * 60_000L
    }

    @Synchronized
    fun start() {
        if (isRunning) return
        isRunning = true

        // Initialize HandlerThread/Handler BEFORE launching collectors so immediate emissions can post safely.
        val thread = HandlerThread("AiGatingWatcher", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        watcherThread = thread
        val h = Handler(thread.looper)
        handler = h

        val scope = CoroutineScope(Dispatchers.Default)
        watcherScope = scope

        // مراقبة تفاعلية لحالة خدمة الوصول المركزية
        stateCollectorJob = scope.launch {
            eventBus.isAccessibilityActive.collect { active ->
                if (active) {
                    handler?.removeCallbacks(checkRunnable)
                    Timber.tag(TAG).d("HisnAccessibilityService connected: AI Gating loop stopped (Zero-Polling Active)")
                    val currentPkg = eventBus.activePackage.value
                    if (!currentPkg.isNullOrBlank() && isRunning) {
                        evaluatePackageDirectly(currentPkg, eventBus.visiblePackages.value)
                    }
                } else if (isRunning) {
                    Timber.tag(TAG).d("HisnAccessibilityService disconnected: Starting AI Gating fallback loop")
                    handler?.removeCallbacks(checkRunnable)
                    handler?.post(checkRunnable)
                }
            }
        }

        // استقبال أحداث التطبيق النشط والنوافذ المرئية اللحظية من الناقل المركزي في 0ms
        busCollectorJob = scope.launch {
            combine(eventBus.activePackage, eventBus.visiblePackages) { pkg, visible ->
                pkg to visible
            }.collect { (pkg, visible) ->
                if (!pkg.isNullOrBlank() && eventBus.isAccessibilityActive.value && isRunning) {
                    evaluatePackageDirectly(pkg, visible)
                }
            }
        }

        if (!eventBus.isAccessibilityActive.value) {
            h.post(checkRunnable)
            Timber.tag(TAG).d("Contextual gating watcher started in fallback mode on background HandlerThread")
        } else {
            Timber.tag(TAG).d("Contextual gating watcher started in dormant event-driven mode (0ms Active)")
        }
    }

    @Synchronized
    fun stop() {
        isRunning = false
        handler?.removeCallbacks(checkRunnable)
        handler = null
        watcherThread?.quitSafely()
        watcherThread = null

        busCollectorJob?.cancel()
        busCollectorJob = null
        stateCollectorJob?.cancel()
        stateCollectorJob = null
        watcherScope?.cancel()
        watcherScope = null

        isTargetAppForeground = false
        currentForegroundPackage = ""
        Timber.tag(TAG).d("Contextual gating watcher stopped")
    }

    @VisibleForTesting
    internal fun evaluatePackageDirectly(
        pkg: String,
        visiblePackages: Set<String> = eventBus.visiblePackages.value
    ) {
        var stateChangeToNotify: Pair<Boolean, String>? = null
        synchronized(this) {
            lastQueryFailed = false
            lastQueryTimeMs = System.currentTimeMillis()

            val isBanking = BankingAppRegistry.isAllowed(pkg)
            val hasVisibleTargetWindow = if (isBanking) {
                false
            } else {
                hasAnyVisibleTargetWindow(visiblePackages)
            }

            currentForegroundPackage = pkg
            val newIsTarget = if (isBanking) {
                false
            } else {
                hasVisibleTargetWindow || try {
                    isTargetPackage(pkg)
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Policy check failed, fail-closed")
                    true
                }
            }

            if (newIsTarget != isTargetAppForeground) {
                isTargetAppForeground = newIsTarget
                Timber.tag(TAG).d(
                    "Foreground changed -> Target: $newIsTarget (pkg: $pkg, multiWindowTarget=$hasVisibleTargetWindow)"
                )
                stateChangeToNotify = newIsTarget to pkg
            }
        }
        // Invoke callback outside this monitor to eliminate AB-BA deadlock with AiInferenceCoordinator.stop().
        stateChangeToNotify?.let { (isTarget, notifiedPkg) ->
            onStateChanged?.invoke(isTarget, notifiedPkg)
        }
    }

    private fun hasAnyVisibleTargetWindow(visiblePackages: Set<String>): Boolean {
        val a11y = HisnAccessibilityService.instance
        if (a11y != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                val wins = a11y.windows
                if (!wins.isNullOrEmpty()) {
                    var inspectedAppWindows = false
                    val foundTargetInWindows = wins.any { win ->
                        if (win == null || win.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) {
                            return@any false
                        }
                        inspectedAppWindows = true
                        val root = win.root ?: return@any false
                        val winPkg = try {
                            root.packageName?.toString()
                        } finally {
                            AccessibilityTreeWalker.safeRecycle(root)
                        }
                        !winPkg.isNullOrBlank() && isTargetPackage(winPkg)
                    }
                    if (inspectedAppWindows) {
                        return foundTargetInWindows
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed inspecting accessibility windows for multi-window gating")
            }
        }
        return visiblePackages.any { visiblePkg ->
            visiblePkg.isNotBlank() && isTargetPackage(visiblePkg)
        }
    }

    private fun evaluateForegroundPackage() {
        val usm = usageStatsManager ?: run {
            failClosed("usageStatsManager null")
            return
        }
        val now = System.currentTimeMillis()
        val initialLookback = maxOf(checkIntervalMs * 3L, MIN_FALLBACK_LOOKBACK_MS)
        var latestEventPackage = queryLatestEventPackage(usm, (now - initialLookback).coerceAtLeast(0L), now)
            ?: return

        if (latestEventPackage.isEmpty()) {
            if (currentForegroundPackage.isNotEmpty()) {
                synchronized(this) {
                    lastQueryFailed = false
                    lastQueryTimeMs = now
                }
                return
            }
            latestEventPackage = queryLatestEventPackage(usm, (now - WIDE_FALLBACK_LOOKBACK_MS).coerceAtLeast(0L), now)
                ?: return
            if (latestEventPackage.isEmpty()) {
                latestEventPackage = queryMostRecentUsageStatPackage(
                    usm,
                    (now - USAGE_STATS_FALLBACK_LOOKBACK_MS).coerceAtLeast(0L),
                    now
                )
            }
            if (latestEventPackage.isEmpty()) {
                failClosed("empty foreground signal")
                return
            }
        }

        evaluatePackageDirectly(latestEventPackage, emptySet())
    }

    private fun queryLatestEventPackage(
        usm: UsageStatsManager,
        startTimeMs: Long,
        endTimeMs: Long
    ): String? {
        val events = try {
            usm.queryEvents(startTimeMs, endTimeMs)
        } catch (e: SecurityException) {
            failClosed("usage permission revoked: ${e.message}")
            return null
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to query usage events")
            synchronized(this) {
                lastQueryFailed = true
            }
            null
        } ?: run {
            failClosed("null events")
            return null
        }
        synchronized(this) {
            lastQueryFailed = false
            lastQueryTimeMs = endTimeMs
        }

        var latestEventPackage = ""
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            @Suppress("DEPRECATION")
            val isForeground = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) ||
                event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            if (isForeground) {
                val pkg = event.packageName ?: ""
                if (pkg.isNotBlank()) {
                    latestEventPackage = pkg
                }
            }
        }
        return latestEventPackage
    }

    private fun queryMostRecentUsageStatPackage(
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
            Timber.tag(TAG).d(e, "Failed querying fallback usage stats in ContextualGatingWatcher")
            ""
        }
    }

    /** Fail CLOSED (keep scanning) — safe direction for a protection feature. */
    private fun failClosed(reason: String) {
        Timber.tag(TAG).w("Gating fail-closed: $reason")
        val stateChangeToNotify: Pair<Boolean, String>? = synchronized(this) {
            lastQueryFailed = true
            if (currentForegroundPackage == context.packageName) {
                if (isTargetAppForeground) {
                    isTargetAppForeground = false
                    false to currentForegroundPackage
                } else {
                    null
                }
            } else if (!isTargetAppForeground) {
                isTargetAppForeground = true
                true to currentForegroundPackage
            } else {
                null
            }
        }
        stateChangeToNotify?.let { (isTarget, pkg) ->
            onStateChanged?.invoke(isTarget, pkg)
        }
    }

    private fun isTargetPackage(pkg: String): Boolean {
        targetCheckerOverride?.let { return it(pkg) }
        val policy = try {
            com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(context).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to load policy for AI gating target check")
            null
        }
        return AiExemptionRegistry.isVisionAiTargetForPolicy(pkg, context.packageName, policy, context)
    }
}
