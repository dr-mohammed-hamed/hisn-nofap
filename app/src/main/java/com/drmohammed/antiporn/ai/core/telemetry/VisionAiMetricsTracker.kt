package com.drmohammed.antiporn.ai.core.telemetry

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Immutable point-in-time snapshot of the Vision AI engine's health and latency.
 * Read on-demand by SettingsViewModel and AiTelemetryReporter (zero per-frame DB writes).
 */
data class VisionAiMetricsSnapshot(
    val mode: String = "IDLE",
    val delegateName: String = "UNKNOWN",
    val avgCaptureMs: Long = 0L,
    val avgInferenceMs: Long = 0L,
    val effectiveFps: Float = 0f,
    val currentAdaptiveIntervalMs: Long = 0L,
    val error3Count: Int = 0,
    val bitmapFailCount: Int = 0,
    val totalProcessedFrames: Long = 0L,
    val initError: String = "",
    val avgPreFilterMicros: Long = 0L,
    val skippedStaticFrames: Long = 0L,
    val skippedTextOnlyFrames: Long = 0L,
    val probeStatus: String = "UNKNOWN",
    val probeReason: String = "NONE",
    val benchmarkGpuMs: Long = 0L,
    val benchmarkXnnpackMs: Long = 0L,
    val incompleteSweeps: Long = 0L,
    val completedSweeps: Long = 0L,
    val thermalDegradedSweeps: Long = 0L,
    val lastStageLatencyMs: Long = 0L,
    val skipReasonCounts: Map<String, Long> = emptyMap(),
    val curtainActiveDurationMs: Long = 0L,
    val curtainActiveRatio: Float = 0f,
    val effectiveProtectionLevel: String = "BALANCED",
    val protectionFallbackReason: String = "NONE"
)

/**
 * Thread-safe, allocation-free rolling metrics collector for the Vision AI pipeline.
 */
class VisionAiMetricsTracker(
    private val windowSize: Int = DEFAULT_WINDOW_SIZE,
    private val criticalEventCooldownMs: Long = DEFAULT_CRITICAL_COOLDOWN_MS
) {
    init {
        require(windowSize > 0) { "windowSize must be > 0, got $windowSize" }
        require(criticalEventCooldownMs >= 0L) {
            "criticalEventCooldownMs must be >= 0, got $criticalEventCooldownMs"
        }
    }

    private val lock = Any()
    private val captureSamples = LongArray(windowSize)
    private val inferenceSamples = LongArray(windowSize)
    private val frameTimestampsMs = LongArray(windowSize)
    private val preFilterMicrosSamples = LongArray(windowSize)

    private var captureCount = 0
    private var captureIndex = 0
    private var inferenceCount = 0
    private var inferenceIndex = 0
    private var timestampCount = 0
    private var timestampIndex = 0
    private var preFilterCount = 0
    private var preFilterIndex = 0

    private val totalFrames = AtomicLong(0L)
    private val skippedStaticCounter = AtomicLong(0L)
    private val skippedTextOnlyCounter = AtomicLong(0L)
    private val incompleteSweepsCounter = AtomicLong(0L)
    private val completedSweepsCounter = AtomicLong(0L)
    private val thermalDegradedSweepsCounter = AtomicLong(0L)
    private val lastStageLatencyCounter = AtomicLong(0L)
    private val skipReasonCounters = ConcurrentHashMap<String, AtomicLong>()
    private val error3Counter = AtomicInteger(0)
    private val bitmapFailCounter = AtomicInteger(0)
    private val lastCriticalEventMs = ConcurrentHashMap<String, Long>()

    @Volatile
    private var currentMode: String = "IDLE"

    @Volatile
    private var currentDelegate: String = "UNKNOWN"

    @Volatile
    private var currentAdaptiveIntervalMs: Long = 0L

    @Volatile
    private var currentInitError: String = ""

    @Volatile
    private var currentProbeStatus: String = "UNKNOWN"

    @Volatile
    private var currentProbeReason: String = "NONE"

    @Volatile
    private var currentBenchmarkGpuMs: Long = 0L

    @Volatile
    private var currentBenchmarkXnnpackMs: Long = 0L

    @Volatile
    private var currentCurtainActiveDurationMs: Long = 0L

    @Volatile
    private var currentCurtainActiveRatio: Float = 0f

    @Volatile
    private var currentEffectiveProtectionLevel: String = "BALANCED"

    @Volatile
    private var currentProtectionFallbackReason: String = "NONE"

    fun setMode(mode: String) {
        currentMode = mode
    }

    fun setDelegateName(delegateName: String) {
        currentDelegate = delegateName
    }

    fun setAdaptiveIntervalMs(intervalMs: Long) {
        currentAdaptiveIntervalMs = intervalMs
    }

    fun setInitError(error: String) {
        currentInitError = error
    }

    /**
     * Atomically updates accelerator probe status, reason, and median benchmark latencies.
     */
    fun setAcceleratorDiagnostics(
        probeStatus: String,
        probeReason: String,
        gpuMedianMs: Long,
        xnnpackMedianMs: Long
    ) {
        synchronized(lock) {
            currentProbeStatus = probeStatus
            currentProbeReason = probeReason
            currentBenchmarkGpuMs = gpuMedianMs
            currentBenchmarkXnnpackMs = xnnpackMedianMs
        }
    }

    fun recordCaptureDuration(durationMs: Long) {
        if (durationMs < 0L) return
        synchronized(lock) {
            captureSamples[captureIndex] = durationMs
            captureIndex = (captureIndex + 1) % windowSize
            if (captureCount < windowSize) captureCount++
        }
    }

    fun recordInferenceCompleted(durationMs: Long, nowElapsedMs: Long) {
        if (durationMs < 0L) return
        synchronized(lock) {
            totalFrames.incrementAndGet()
            inferenceSamples[inferenceIndex] = durationMs
            inferenceIndex = (inferenceIndex + 1) % windowSize
            if (inferenceCount < windowSize) inferenceCount++

            frameTimestampsMs[timestampIndex] = nowElapsedMs
            timestampIndex = (timestampIndex + 1) % windowSize
            if (timestampCount < windowSize) timestampCount++
        }
    }

    fun recordError3() {
        error3Counter.incrementAndGet()
    }

    fun recordBitmapConversionFailure() {
        bitmapFailCounter.incrementAndGet()
    }

    fun recordPreFilterDurationMicros(durationMicros: Long) {
        if (durationMicros < 0L) return
        synchronized(lock) {
            preFilterMicrosSamples[preFilterIndex] = durationMicros
            preFilterIndex = (preFilterIndex + 1) % windowSize
            if (preFilterCount < windowSize) preFilterCount++
        }
    }

    fun recordSkippedStaticFrame() {
        skippedStaticCounter.incrementAndGet()
    }

    fun recordSkippedTextOnlyFrame() {
        skippedTextOnlyCounter.incrementAndGet()
        recordSkipReason("SKIPPED_TEXT_ONLY")
    }

    fun recordSkipReason(reason: String) {
        if (reason.isBlank()) return
        skipReasonCounters.computeIfAbsent(reason) { AtomicLong(0L) }.incrementAndGet()
    }

    fun recordStageLatency(durationMs: Long) {
        if (durationMs >= 0L) {
            lastStageLatencyCounter.set(durationMs)
        }
    }

    fun recordSweepCompleted(thermalDegraded: Boolean = false) {
        completedSweepsCounter.incrementAndGet()
        if (thermalDegraded) {
            thermalDegradedSweepsCounter.incrementAndGet()
        }
    }

    fun recordSweepIncomplete(reason: String = "INCOMPLETE") {
        incompleteSweepsCounter.incrementAndGet()
        recordSkipReason(reason)
    }

    fun setCurtainTelemetry(activeDurationMs: Long, activeRatio: Float) {
        synchronized(lock) {
            currentCurtainActiveDurationMs = activeDurationMs.coerceAtLeast(0L)
            currentCurtainActiveRatio = activeRatio.coerceIn(0f, 1f)
        }
    }

    fun setRuntimeProtectionStatus(effectiveLevel: String, fallbackReason: String) {
        synchronized(lock) {
            currentEffectiveProtectionLevel = effectiveLevel
            currentProtectionFallbackReason = fallbackReason
        }
    }

    /**
     * Returns true at most once per [criticalEventCooldownMs] for a given [eventKey].
     */
    fun shouldEmitCriticalEvent(eventKey: String, nowElapsedMs: Long): Boolean {
        var shouldEmit = false
        lastCriticalEventMs.compute(eventKey) { _, previous ->
            if (previous != null && (nowElapsedMs - previous) < criticalEventCooldownMs) {
                previous
            } else {
                shouldEmit = true
                nowElapsedMs
            }
        }
        return shouldEmit
    }

    fun reset() {
        synchronized(lock) {
            captureCount = 0
            captureIndex = 0
            inferenceCount = 0
            inferenceIndex = 0
            timestampCount = 0
            timestampIndex = 0
            preFilterCount = 0
            preFilterIndex = 0
            totalFrames.set(0L)
            skippedStaticCounter.set(0L)
            skippedTextOnlyCounter.set(0L)
            incompleteSweepsCounter.set(0L)
            completedSweepsCounter.set(0L)
            thermalDegradedSweepsCounter.set(0L)
            lastStageLatencyCounter.set(0L)
            skipReasonCounters.clear()
            error3Counter.set(0)
            bitmapFailCounter.set(0)
            lastCriticalEventMs.clear()
            currentMode = "IDLE"
            currentDelegate = "UNKNOWN"
            currentAdaptiveIntervalMs = 0L
            currentInitError = ""
            currentProbeStatus = "UNKNOWN"
            currentProbeReason = "NONE"
            currentBenchmarkGpuMs = 0L
            currentBenchmarkXnnpackMs = 0L
            currentCurtainActiveDurationMs = 0L
            currentCurtainActiveRatio = 0f
            currentEffectiveProtectionLevel = "BALANCED"
            currentProtectionFallbackReason = "NONE"
        }
    }

    fun snapshot(): VisionAiMetricsSnapshot {
        synchronized(lock) {
            val avgCap = if (captureCount == 0) 0L else {
                var sum = 0L
                for (i in 0 until captureCount) sum += captureSamples[i]
                sum / captureCount
            }
            val avgInf = if (inferenceCount == 0) 0L else {
                var sum = 0L
                for (i in 0 until inferenceCount) sum += inferenceSamples[i]
                sum / inferenceCount
            }
            val avgPreFilter = if (preFilterCount == 0) 0L else {
                var sum = 0L
                for (i in 0 until preFilterCount) sum += preFilterMicrosSamples[i]
                sum / preFilterCount
            }
            val fps = computeEffectiveFpsLocked()
            return VisionAiMetricsSnapshot(
                mode = currentMode,
                delegateName = currentDelegate,
                avgCaptureMs = avgCap,
                avgInferenceMs = avgInf,
                effectiveFps = fps,
                currentAdaptiveIntervalMs = currentAdaptiveIntervalMs,
                error3Count = error3Counter.get(),
                bitmapFailCount = bitmapFailCounter.get(),
                totalProcessedFrames = totalFrames.get(),
                initError = currentInitError,
                avgPreFilterMicros = avgPreFilter,
                skippedStaticFrames = skippedStaticCounter.get(),
                skippedTextOnlyFrames = skippedTextOnlyCounter.get(),
                probeStatus = currentProbeStatus,
                probeReason = currentProbeReason,
                benchmarkGpuMs = currentBenchmarkGpuMs,
                benchmarkXnnpackMs = currentBenchmarkXnnpackMs,
                incompleteSweeps = incompleteSweepsCounter.get(),
                completedSweeps = completedSweepsCounter.get(),
                thermalDegradedSweeps = thermalDegradedSweepsCounter.get(),
                lastStageLatencyMs = lastStageLatencyCounter.get(),
                skipReasonCounts = skipReasonCounters.mapValues { it.value.get() },
                curtainActiveDurationMs = currentCurtainActiveDurationMs,
                curtainActiveRatio = currentCurtainActiveRatio,
                effectiveProtectionLevel = currentEffectiveProtectionLevel,
                protectionFallbackReason = currentProtectionFallbackReason
            )
        }
    }

    private fun computeEffectiveFpsLocked(): Float {
        if (timestampCount < 2) return 0f
        val oldestIdx = if (timestampCount < windowSize) 0 else timestampIndex
        val newestIdx = (timestampIndex - 1 + windowSize) % windowSize
        val spanMs = frameTimestampsMs[newestIdx] - frameTimestampsMs[oldestIdx]
        if (spanMs <= 0L) return 0f
        return ((timestampCount - 1) * 1000f) / spanMs.toFloat()
    }

    companion object {
        const val DEFAULT_WINDOW_SIZE = 20
        const val DEFAULT_CRITICAL_COOLDOWN_MS = 5 * 60 * 1000L
    }
}
