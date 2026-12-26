package com.drmohammed.antiporn.telemetry

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import timber.log.Timber
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-polling, event-driven performance diagnostic monitor for [BlackBoxRecorder.TAG_PERF].
 *
 * Captures three orthogonal signals without background pollers or timers:
 * 1. In-app [FrameMetrics] frozen frames and jank bursts while a Hisn Activity is resumed.
 * 2. OS-pushed [ComponentCallbacks2.onTrimMemory] memory pressure with Java/Native heap & thermal state.
 * 3. Inline [HisnAccessibilityService] event latency and 1-second event storm detection.
 */
class PerformanceBlackBoxMonitor(
    context: Context
) : Application.ActivityLifecycleCallbacks {

    private val appContext: Context = (context as? Application)
        ?: runCatching { context.applicationContext }.getOrNull()
        ?: context

    private var clockElapsedMs: () -> Long = { SystemClock.elapsedRealtime() }
    private var perfSink: (action: String, isSuccess: Boolean, executionTimeMs: Long, details: String) -> Unit =
        { action, isSuccess, durationMs, details ->
            BlackBoxRecorder.recordPerf(
                context = appContext,
                action = action,
                isSuccess = isSuccess,
                executionTimeMs = durationMs,
                details = details
            )
        }

    internal constructor(
        appContext: Context,
        clockElapsedMs: () -> Long,
        perfSink: (action: String, executionTimeMs: Long, details: String) -> Unit
    ) : this(appContext) {
        this.clockElapsedMs = clockElapsedMs
        this.perfSink = { action, _, durationMs, details ->
            perfSink(action, durationMs, details)
        }
    }

    internal constructor(
        appContext: Context,
        clockElapsedMs: () -> Long,
        perfEventSink: (action: String, isSuccess: Boolean, executionTimeMs: Long, details: String) -> Unit
    ) : this(appContext) {
        this.clockElapsedMs = clockElapsedMs
        this.perfSink = perfEventSink
    }

    @Volatile
    private var currentActivityName: String = "NONE"

    private val frameListenersLock = Any()
    private val frameListeners = WeakHashMap<Activity, Window.OnFrameMetricsAvailableListener>()
    private val resumedActivities = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())
    private var frameMetricsThread: HandlerThread? = null
    private var frameMetricsHandler: Handler? = null

    private val jankBurstLock = Any()
    private var consecutiveJankCount = 0
    private var maxBurstFrameMs = 0L
    private val lastUiEventMs = AtomicLong(UNSET_TIMESTAMP)
    private val lastMildJankEventMs = AtomicLong(UNSET_TIMESTAMP)
    private val lastMemoryEventMs = AtomicLong(UNSET_TIMESTAMP)
    private val lastOsMemoryEventMs = AtomicLong(UNSET_TIMESTAMP)
    private val lastA11ySlowEventMs = AtomicLong(UNSET_TIMESTAMP)
    private val lastA11yStormEventMs = AtomicLong(UNSET_TIMESTAMP)

    private val a11yWindowLock = Any()
    private var a11yWindowStartMs: Long = -1L
    private var a11yWindowCount: Int = 0

    override fun onActivityResumed(activity: Activity) {
        val activityName = activity.javaClass.simpleName
        synchronized(frameListenersLock) {
            resumedActivities.add(activity)
            currentActivityName = activityName
        }
        resetJankBurstState()
        val window = activity.window ?: return
        detachFrameMetricsListener(activity)
        val handler = getOrCreateFrameMetricsHandler() ?: return
        val listener = Window.OnFrameMetricsAvailableListener { _, frameMetrics, _ ->
            val totalNs = frameMetrics?.getMetric(FrameMetrics.TOTAL_DURATION) ?: return@OnFrameMetricsAvailableListener
            val totalMs = totalNs / 1_000_000L
            onFrameMeasured(activityName, totalMs)
        }
        val attached = runCatching {
            window.addOnFrameMetricsAvailableListener(listener, handler)
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed attaching FrameMetrics listener for $activityName")
        }.isSuccess
        if (attached) {
            synchronized(frameListenersLock) {
                frameListeners[activity] = listener
            }
        }
    }

    override fun onActivityPaused(activity: Activity) {
        detachFrameMetricsListener(activity)
        resetJankBurstState()
        synchronized(frameListenersLock) {
            resumedActivities.remove(activity)
            if (resumedActivities.isEmpty()) {
                currentActivityName = "BACKGROUND"
            }
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = detachFrameMetricsListener(activity)

    private fun detachFrameMetricsListener(activity: Activity) {
        val listener = synchronized(frameListenersLock) { frameListeners.remove(activity) } ?: return
        runCatching { activity.window?.removeOnFrameMetricsAvailableListener(listener) }
            .onFailure { Timber.tag(TAG).w(it, "Failed detaching FrameMetrics listener") }
    }

    private fun resetJankBurstState() {
        synchronized(jankBurstLock) {
            consecutiveJankCount = 0
            maxBurstFrameMs = 0L
        }
    }

    internal fun onFrameMeasured(
        activityName: String,
        totalDurationMs: Long,
        mainThreadStackProvider: () -> String = ::captureMainThreadStackExcerpt
    ) {
        if (totalDurationMs >= FROZEN_FRAME_THRESHOLD_MS) {
            resetJankBurstState()
            if (tryAcquireCooldown(lastUiEventMs, clockElapsedMs(), UI_EVENT_COOLDOWN_MS)) {
                perfSink(
                    "UI_FROZEN_FRAME",
                    false,
                    totalDurationMs,
                    "activity=$activityName totalMs=$totalDurationMs stack=${mainThreadStackProvider()}"
                )
            }
            return
        }

        if (totalDurationMs >= JANK_FRAME_THRESHOLD_MS) {
            val completedBurstPeakMs = synchronized(jankBurstLock) {
                maxBurstFrameMs = maxOf(maxBurstFrameMs, totalDurationMs)
                consecutiveJankCount += 1
                if (consecutiveJankCount >= JANK_BURST_COUNT) {
                    val peak = maxBurstFrameMs
                    consecutiveJankCount = 0
                    maxBurstFrameMs = 0L
                    peak
                } else {
                    null
                }
            }
            if (completedBurstPeakMs != null) {
                val isSevereJank = completedBurstPeakMs >= SEVERE_JANK_FRAME_THRESHOLD_MS
                val cooldownTarget = if (isSevereJank) lastUiEventMs else lastMildJankEventMs
                if (tryAcquireCooldown(cooldownTarget, clockElapsedMs(), UI_EVENT_COOLDOWN_MS)) {
                    val severity = if (isSevereJank) "SEVERE" else "MILD"
                    perfSink(
                        "UI_JANK_BURST",
                        !isSevereJank,
                        completedBurstPeakMs,
                        "activity=$activityName maxFrameMs=$completedBurstPeakMs lastFrameMs=$totalDurationMs consecutiveJank=$JANK_BURST_COUNT severity=$severity"
                    )
                }
            }
        } else {
            resetJankBurstState()
        }
    }

    fun onTrimMemory(level: Int) {
        if (!isActionableTrimLevel(level)) return
        val nowMs = clockElapsedMs()
        val appCooldownReady = isCooldownReady(lastMemoryEventMs, nowMs, MEMORY_EVENT_COOLDOWN_MS)
        val osCooldownReady = isCooldownReady(lastOsMemoryEventMs, nowMs, OS_MEMORY_EVENT_COOLDOWN_MS)
        if (!appCooldownReady && !osCooldownReady) return
        val runtime = Runtime.getRuntime()
        val javaUsedMb = (runtime.totalMemory() - runtime.freeMemory()) / BYTES_PER_MB
        val javaMaxMb = runtime.maxMemory() / BYTES_PER_MB
        val nativeHeapMb = Debug.getNativeHeapAllocatedSize() / BYTES_PER_MB
        val thermalLabel = readThermalStatusLabel()
        evaluateMemoryPressure(level, javaUsedMb, javaMaxMb, nativeHeapMb, thermalLabel)
    }

    internal fun evaluateMemoryPressure(
        level: Int,
        javaUsedMb: Long,
        javaMaxMb: Long,
        nativeHeapMb: Long,
        thermalStatusLabel: String
    ) {
        val levelName = trimLevelName(level) ?: return
        val isAppHighHeap = javaUsedMb >= APP_HIGH_JAVA_HEAP_MB || nativeHeapMb >= APP_HIGH_NATIVE_HEAP_MB
        val cooldownTarget = if (isAppHighHeap) lastMemoryEventMs else lastOsMemoryEventMs
        val cooldownMs = if (isAppHighHeap) MEMORY_EVENT_COOLDOWN_MS else OS_MEMORY_EVENT_COOLDOWN_MS
        if (!tryAcquireCooldown(cooldownTarget, clockElapsedMs(), cooldownMs)) return
        val action = if (isAppHighHeap) "MEMORY_PRESSURE" else "OS_MEMORY_PRESSURE"
        val scope = if (isAppHighHeap) "APP_HIGH_HEAP" else "OS_WIDE_LOW_RAM"
        perfSink(
            action,
            !isAppHighHeap,
            0L,
            "scope=$scope level=$levelName javaHeap=${javaUsedMb}/${javaMaxMb}MB nativeHeap=${nativeHeapMb}MB screen=$currentActivityName thermal=$thermalStatusLabel"
        )
    }

    fun recordA11yEventTiming(packageName: String?, eventType: Int, durationMs: Long) {
        val safeDurationMs = durationMs.coerceAtLeast(0L)
        val nowMs = clockElapsedMs()
        val isSlow = safeDurationMs >= A11Y_SLOW_EVENT_THRESHOLD_MS
        val stormCooldownReady = isCooldownReady(lastA11yStormEventMs, nowMs, A11Y_EVENT_COOLDOWN_MS)
        if (!isSlow && !stormCooldownReady) {
            return
        }

        val countInWindow = if (stormCooldownReady) {
            synchronized(a11yWindowLock) {
                if (a11yWindowStartMs < 0L || nowMs - a11yWindowStartMs >= A11Y_STORM_WINDOW_MS) {
                    a11yWindowStartMs = nowMs
                    a11yWindowCount = 1
                } else {
                    a11yWindowCount += 1
                }
                a11yWindowCount
            }
        } else {
            0
        }

        if (isSlow) {
            if (tryAcquireCooldown(lastA11ySlowEventMs, nowMs, A11Y_EVENT_COOLDOWN_MS)) {
                val safePkg = packageName ?: "unknown"
                val eventHex = "0x${Integer.toHexString(eventType)}"
                perfSink(
                    "A11Y_SLOW_EVENT",
                    false,
                    safeDurationMs,
                    "pkg=$safePkg eventType=$eventHex durationMs=$safeDurationMs thermal=${readThermalStatusLabel()}"
                )
            }
        }

        if (countInWindow >= A11Y_STORM_THRESHOLD_COUNT) {
            if (tryAcquireCooldown(lastA11yStormEventMs, nowMs, A11Y_EVENT_COOLDOWN_MS)) {
                val safePkg = packageName ?: "unknown"
                val eventHex = "0x${Integer.toHexString(eventType)}"
                perfSink(
                    "A11Y_EVENT_STORM",
                    false,
                    safeDurationMs,
                    "pkg=$safePkg eventType=$eventHex eventsPerSec=$countInWindow lastDurationMs=$safeDurationMs"
                )
            }
        }
    }

    internal fun formatStackExcerpt(frames: Array<StackTraceElement>): String {
        if (frames.isEmpty()) return "none"
        val appFrames = frames.filter { it.className.startsWith(APP_PACKAGE_PREFIX) }
        val selected = (if (appFrames.isNotEmpty()) appFrames else frames.toList()).take(MAX_STACK_FRAMES)
        val joined = selected.joinToString(separator = "<-") { frame ->
            val simpleClass = frame.className.substringAfterLast('.')
            "$simpleClass.${frame.methodName}:${frame.lineNumber}"
        }
        return if (joined.length <= MAX_STACK_EXCERPT_CHARS) joined else joined.take(MAX_STACK_EXCERPT_CHARS)
    }

    private fun captureMainThreadStackExcerpt(): String {
        val frames = runCatching { Looper.getMainLooper()?.thread?.stackTrace }
            .onFailure { Timber.tag(TAG).w(it, "Failed capturing main thread stack trace") }
            .getOrNull()
            ?: return "unavailable"
        return formatStackExcerpt(frames)
    }

    private fun getOrCreateFrameMetricsHandler(): Handler? {
        synchronized(frameListenersLock) {
            val existing = frameMetricsHandler
            if (existing != null) return existing
            val thread = HandlerThread("HisnFrameMetrics", Process.THREAD_PRIORITY_BACKGROUND).apply {
                start()
            }
            val looper = thread.looper ?: run {
                Timber.tag(TAG).w("HisnFrameMetrics HandlerThread looper was null")
                thread.quitSafely()
                return null
            }
            val handler = Handler(looper)
            frameMetricsThread = thread
            frameMetricsHandler = handler
            return handler
        }
    }

    internal fun shutdown() {
        synchronized(frameListenersLock) {
            frameListeners.clear()
            resumedActivities.clear()
            frameMetricsHandler = null
            frameMetricsThread?.quitSafely()
            frameMetricsThread = null
        }
    }

    private fun readThermalStatusLabel(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "UNSUPPORTED"
        val pm = runCatching {
            appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed resolving PowerManager for thermal status")
        }.getOrNull() ?: return "UNKNOWN"
        val status = runCatching { pm.currentThermalStatus }
            .onFailure { Timber.tag(TAG).w(it, "Failed reading currentThermalStatus") }
            .getOrNull()
        return when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN"
        }
    }

    private fun isCooldownReady(lastTimestamp: AtomicLong, nowMs: Long, cooldownMs: Long): Boolean {
        val prev = lastTimestamp.get()
        return prev == UNSET_TIMESTAMP || nowMs - prev >= cooldownMs
    }

    private fun tryAcquireCooldown(lastTimestamp: AtomicLong, nowMs: Long, cooldownMs: Long): Boolean {
        while (true) {
            val prev = lastTimestamp.get()
            if (prev != UNSET_TIMESTAMP && nowMs - prev < cooldownMs) {
                return false
            }
            if (lastTimestamp.compareAndSet(prev, nowMs)) {
                return true
            }
        }
    }

    private fun isActionableTrimLevel(level: Int): Boolean = trimLevelName(level) != null

    @Suppress("DEPRECATION")
    private fun trimLevelName(level: Int): String? = when (level) {
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
        ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
        else -> null
    }

    companion object {
        const val FROZEN_FRAME_THRESHOLD_MS = 700L
        const val SEVERE_JANK_FRAME_THRESHOLD_MS = 100L
        const val JANK_FRAME_THRESHOLD_MS = 32L
        const val JANK_BURST_COUNT = 5
        const val APP_HIGH_JAVA_HEAP_MB = 64L
        const val APP_HIGH_NATIVE_HEAP_MB = 128L
        const val A11Y_SLOW_EVENT_THRESHOLD_MS = 30L
        const val A11Y_STORM_WINDOW_MS = 1_000L
        const val A11Y_STORM_THRESHOLD_COUNT = 60
        const val UI_EVENT_COOLDOWN_MS = 60_000L
        const val MEMORY_EVENT_COOLDOWN_MS = 120_000L
        const val OS_MEMORY_EVENT_COOLDOWN_MS = 600_000L
        const val A11Y_EVENT_COOLDOWN_MS = 60_000L
        const val MAX_STACK_FRAMES = 8

        private const val TAG = "PerformanceBlackBoxMonitor"
        private const val MAX_STACK_EXCERPT_CHARS = 360
        private const val APP_PACKAGE_PREFIX = "com.drmohammed.antiporn."
        private const val BYTES_PER_MB = 1024L * 1024L
        private const val UNSET_TIMESTAMP = Long.MIN_VALUE / 4
    }
}
