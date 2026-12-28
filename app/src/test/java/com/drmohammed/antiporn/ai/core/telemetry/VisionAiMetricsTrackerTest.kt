package com.drmohammed.antiporn.ai.core.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionAiMetricsTrackerTest {

    @Test
    fun testSnapshot_rollingAveragesAndEffectiveFps() {
        val tracker = VisionAiMetricsTracker()
        tracker.setMode("STANDALONE_A11Y")
        tracker.setDelegateName("GPU_FP16")
        tracker.setAdaptiveIntervalMs(450L)

        for (i in 0 until 5) {
            tracker.recordCaptureDuration(20L + i * 10L) // 20, 30, 40, 50, 60 -> avg 40
            tracker.recordInferenceCompleted(80L + i * 10L, 1000L + i * 500L) // 80..120 -> avg 100
        }
        tracker.recordError3()
        tracker.recordBitmapConversionFailure()

        val snap = tracker.snapshot()
        assertEquals("STANDALONE_A11Y", snap.mode)
        assertEquals("GPU_FP16", snap.delegateName)
        assertEquals(450L, snap.currentAdaptiveIntervalMs)
        assertEquals(40L, snap.avgCaptureMs)
        assertEquals(100L, snap.avgInferenceMs)
        assertEquals(2.0f, snap.effectiveFps, 0.05f)
        assertEquals(5L, snap.totalProcessedFrames)
        assertEquals(1, snap.error3Count)
        assertEquals(1, snap.bitmapFailCount)
    }

    @Test
    fun testCriticalEventCooldown_throttlesRepeatedEventsWithinWindow() {
        val cooldown = 300_000L
        val tracker = VisionAiMetricsTracker(criticalEventCooldownMs = cooldown)

        assertTrue(tracker.shouldEmitCriticalEvent("A11Y_RATE_LIMIT_MAX", 10_000L))
        assertFalse(tracker.shouldEmitCriticalEvent("A11Y_RATE_LIMIT_MAX", 11_000L))
        assertTrue(tracker.shouldEmitCriticalEvent("A11Y_RATE_LIMIT_MAX", 10_000L + cooldown))
    }

    @Test
    fun testReset_clearsCountersAndRollingBuffers() {
        val tracker = VisionAiMetricsTracker()
        tracker.setMode("STANDALONE_A11Y")
        tracker.setDelegateName("GPU_FP16")
        tracker.setAdaptiveIntervalMs(500L)
        tracker.setInitError("Some error")
        tracker.recordCaptureDuration(50L)
        tracker.recordInferenceCompleted(100L, 1000L)
        tracker.recordInferenceCompleted(100L, 1500L)
        tracker.recordError3()
        tracker.recordBitmapConversionFailure()
        tracker.recordPreFilterDurationMicros(1000L)
        tracker.recordSkippedStaticFrame()
        tracker.recordSkippedTextOnlyFrame()
        tracker.setAcceleratorDiagnostics("GPU_FP16_VERIFIED", "GPU_VERIFIED_FP16", 24L, 78L)

        tracker.reset()
        val snap = tracker.snapshot()

        assertEquals("IDLE", snap.mode)
        assertEquals("UNKNOWN", snap.delegateName)
        assertEquals(0L, snap.avgCaptureMs)
        assertEquals(0L, snap.avgInferenceMs)
        assertEquals(0f, snap.effectiveFps, 0.001f)
        assertEquals(0L, snap.currentAdaptiveIntervalMs)
        assertEquals(0, snap.error3Count)
        assertEquals(0, snap.bitmapFailCount)
        assertEquals(0L, snap.totalProcessedFrames)
        assertEquals("", snap.initError)
        assertEquals(0L, snap.avgPreFilterMicros)
        assertEquals(0L, snap.skippedStaticFrames)
        assertEquals(0L, snap.skippedTextOnlyFrames)
        assertEquals("UNKNOWN", snap.probeStatus)
        assertEquals("NONE", snap.probeReason)
        assertEquals(0L, snap.benchmarkGpuMs)
        assertEquals(0L, snap.benchmarkXnnpackMs)
    }

    @Test
    fun testSetAcceleratorDiagnostics_updatesSnapshotAndResetRestoresDefaults() {
        val tracker = VisionAiMetricsTracker()
        tracker.setAcceleratorDiagnostics(
            probeStatus = "GPU_FP16_VERIFIED",
            probeReason = "GPU_VERIFIED_FP16",
            gpuMedianMs = 19L,
            xnnpackMedianMs = 64L
        )

        val snap = tracker.snapshot()
        assertEquals("GPU_FP16_VERIFIED", snap.probeStatus)
        assertEquals("GPU_VERIFIED_FP16", snap.probeReason)
        assertEquals(19L, snap.benchmarkGpuMs)
        assertEquals(64L, snap.benchmarkXnnpackMs)

        tracker.reset()
        val resetSnap = tracker.snapshot()
        assertEquals("UNKNOWN", resetSnap.probeStatus)
        assertEquals("NONE", resetSnap.probeReason)
        assertEquals(0L, resetSnap.benchmarkGpuMs)
        assertEquals(0L, resetSnap.benchmarkXnnpackMs)
    }

    @Test
    fun testSnapshot_recordsPreFilterMicrosAndSkipCounters() {
        val tracker = VisionAiMetricsTracker()
        tracker.recordPreFilterDurationMicros(600L)
        tracker.recordPreFilterDurationMicros(1000L)
        tracker.recordPreFilterDurationMicros(1400L)
        tracker.recordPreFilterDurationMicros(-50L)
        repeat(4) { tracker.recordSkippedStaticFrame() }
        repeat(2) { tracker.recordSkippedTextOnlyFrame() }

        val snap = tracker.snapshot()
        assertEquals(1000L, snap.avgPreFilterMicros)
        assertEquals(4L, snap.skippedStaticFrames)
        assertEquals(2L, snap.skippedTextOnlyFrames)
    }

    @Test
    fun testSnapshot_tracksSweepStageSkipAndThermalCountersAndReset() {
        val tracker = VisionAiMetricsTracker()
        tracker.recordStageLatency(112L)
        tracker.recordSweepCompleted(thermalDegraded = false)
        tracker.recordSweepCompleted(thermalDegraded = true)
        tracker.recordSweepIncomplete("STALE_TOKEN")
        tracker.recordSkipReason("SKIPPED_CACHED")

        val snap = tracker.snapshot()
        assertEquals(112L, snap.lastStageLatencyMs)
        assertEquals(2L, snap.completedSweeps)
        assertEquals(1L, snap.thermalDegradedSweeps)
        assertEquals(1L, snap.incompleteSweeps)
        assertEquals(1L, snap.skipReasonCounts["STALE_TOKEN"])
        assertEquals(1L, snap.skipReasonCounts["SKIPPED_CACHED"])

        tracker.reset()
        val resetSnap = tracker.snapshot()
        assertEquals(0L, resetSnap.lastStageLatencyMs)
        assertEquals(0L, resetSnap.completedSweeps)
        assertEquals(0L, resetSnap.thermalDegradedSweeps)
        assertEquals(0L, resetSnap.incompleteSweeps)
        assertTrue(resetSnap.skipReasonCounts.isEmpty())
    }

    @Test
    fun testSnapshot_tracksCurtainTelemetryAndRuntimeProtectionStatusAndReset() {
        val tracker = VisionAiMetricsTracker()
        tracker.setCurtainTelemetry(activeDurationMs = 320L, activeRatio = 0.16f)
        tracker.setRuntimeProtectionStatus("STRICT", "CLEAN_CAPTURE_UNAVAILABLE")

        val snap = tracker.snapshot()
        assertEquals(320L, snap.curtainActiveDurationMs)
        assertEquals(0.16f, snap.curtainActiveRatio, 0.001f)
        assertEquals("STRICT", snap.effectiveProtectionLevel)
        assertEquals("CLEAN_CAPTURE_UNAVAILABLE", snap.protectionFallbackReason)

        tracker.reset()
        val resetSnap = tracker.snapshot()
        assertEquals(0L, resetSnap.curtainActiveDurationMs)
        assertEquals(0f, resetSnap.curtainActiveRatio, 0.001f)
        assertEquals("BALANCED", resetSnap.effectiveProtectionLevel)
        assertEquals("NONE", resetSnap.protectionFallbackReason)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testConstructor_rejectsNonPositiveWindowSize() {
        VisionAiMetricsTracker(windowSize = 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testConstructor_rejectsNegativeCooldown() {
        VisionAiMetricsTracker(criticalEventCooldownMs = -1L)
    }
}
