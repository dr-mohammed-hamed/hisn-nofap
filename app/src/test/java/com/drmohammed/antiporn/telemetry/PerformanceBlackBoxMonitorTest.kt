package com.drmohammed.antiporn.telemetry

import android.content.ComponentCallbacks2
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceBlackBoxMonitorTest {

    private data class RecordedPerf(
        val action: String,
        val executionTimeMs: Long,
        val details: String
    )

    private fun createMonitor(
        initialNowMs: Long = 1_000L
    ): Triple<PerformanceBlackBoxMonitor, () -> Long, MutableList<RecordedPerf>> {
        var nowMs = initialNowMs
        val recorded = mutableListOf<RecordedPerf>()
        val monitor = PerformanceBlackBoxMonitor(
            appContext = ContextWrapper(null),
            clockElapsedMs = { nowMs },
            perfSink = { action, durationMs, details ->
                recorded += RecordedPerf(action, durationMs, details)
            }
        )
        return Triple(monitor, { nowMs }, recorded)
    }

    @Test
    fun frozenFrameEmitsEventAndRespectsCooldown() {
        var nowMs = 1_000L
        val recorded = mutableListOf<RecordedPerf>()
        val monitor = PerformanceBlackBoxMonitor(
            appContext = ContextWrapper(null),
            clockElapsedMs = { nowMs },
            perfSink = { action, durationMs, details ->
                recorded += RecordedPerf(action, durationMs, details)
            }
        )

        monitor.onFrameMeasured("HomeActivity", 750L) { "HomeActivity.render:42" }
        assertEquals(1, recorded.size)
        assertEquals("UI_FROZEN_FRAME", recorded[0].action)
        assertEquals(750L, recorded[0].executionTimeMs)
        assertTrue(recorded[0].details.contains("activity=HomeActivity"))
        assertTrue(recorded[0].details.contains("stack=HomeActivity.render:42"))

        // 5s later -> suppressed by 60s cooldown
        nowMs += 5_000L
        monitor.onFrameMeasured("HomeActivity", 820L) { "HomeActivity.render:99" }
        assertEquals(1, recorded.size)

        // 61s after first event -> emits again
        nowMs += 56_000L
        monitor.onFrameMeasured("HomeActivity", 910L) { "HomeActivity.render:120" }
        assertEquals(2, recorded.size)
        assertEquals(910L, recorded[1].executionTimeMs)
    }

    @Test
    fun jankBurstRequiresFiveConsecutiveFramesAndResetsOnSmoothFrame() {
        val (monitor, _, recorded) = createMonitor()

        repeat(4) { monitor.onFrameMeasured("SettingsActivity", 40L) }
        monitor.onFrameMeasured("SettingsActivity", 10L)
        repeat(4) { monitor.onFrameMeasured("SettingsActivity", 40L) }
        assertEquals(0, recorded.size)

        // 5th consecutive janky frame triggers UI_JANK_BURST
        monitor.onFrameMeasured("SettingsActivity", 45L)
        assertEquals(1, recorded.size)
        assertEquals("UI_JANK_BURST", recorded[0].action)
        assertEquals(45L, recorded[0].executionTimeMs)
        assertTrue(recorded[0].details.contains("consecutiveJank=5"))
    }

    @Test
    fun memoryPressureIgnoresUiHiddenAndEmitsOnRunningLowWithCooldown() {
        var nowMs = 5_000L
        val recorded = mutableListOf<RecordedPerf>()
        val monitor = PerformanceBlackBoxMonitor(
            appContext = ContextWrapper(null),
            clockElapsedMs = { nowMs },
            perfSink = { action, durationMs, details ->
                recorded += RecordedPerf(action, durationMs, details)
            }
        )

        @Suppress("DEPRECATION")
        monitor.evaluateMemoryPressure(
            level = ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            javaUsedMb = 64L,
            javaMaxMb = 256L,
            nativeHeapMb = 48L,
            thermalStatusLabel = "NONE"
        )
        assertEquals(0, recorded.size)

        @Suppress("DEPRECATION")
        monitor.evaluateMemoryPressure(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            javaUsedMb = 128L,
            javaMaxMb = 256L,
            nativeHeapMb = 90L,
            thermalStatusLabel = "LIGHT"
        )
        assertEquals(1, recorded.size)
        assertEquals("MEMORY_PRESSURE", recorded[0].action)
        assertTrue(recorded[0].details.contains("level=RUNNING_LOW"))
        assertTrue(recorded[0].details.contains("javaHeap=128/256MB"))
        assertTrue(recorded[0].details.contains("nativeHeap=90MB"))
        assertTrue(recorded[0].details.contains("thermal=LIGHT"))

        // Within 120s cooldown -> suppressed
        nowMs += 60_000L
        @Suppress("DEPRECATION")
        monitor.evaluateMemoryPressure(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            javaUsedMb = 180L,
            javaMaxMb = 256L,
            nativeHeapMb = 110L,
            thermalStatusLabel = "MODERATE"
        )
        assertEquals(1, recorded.size)

        // Past 120s cooldown -> emits
        nowMs += 61_000L
        @Suppress("DEPRECATION")
        monitor.evaluateMemoryPressure(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            javaUsedMb = 180L,
            javaMaxMb = 256L,
            nativeHeapMb = 110L,
            thermalStatusLabel = "MODERATE"
        )
        assertEquals(2, recorded.size)
    }

    @Test
    fun a11ySlowEventAndStormDetectionEnforceThresholdsAndCooldown() {
        var nowMs = 10_000L
        val recorded = mutableListOf<RecordedPerf>()
        val monitor = PerformanceBlackBoxMonitor(
            appContext = ContextWrapper(null),
            clockElapsedMs = { nowMs },
            perfSink = { action, durationMs, details ->
                recorded += RecordedPerf(action, durationMs, details)
            }
        )

        monitor.recordA11yEventTiming("com.whatsapp", AccessibilityEvent.TYPE_VIEW_SCROLLED, 10L)
        assertEquals(0, recorded.size)

        monitor.recordA11yEventTiming("com.whatsapp", AccessibilityEvent.TYPE_VIEW_SCROLLED, 45L)
        assertEquals(1, recorded.size)
        assertEquals("A11Y_SLOW_EVENT", recorded[0].action)
        assertEquals(45L, recorded[0].executionTimeMs)
        assertTrue(recorded[0].details.contains("pkg=com.whatsapp"))

        // Advance past 60s cooldown and trigger a 60-event storm within <1s
        nowMs += 61_000L
        repeat(60) { index ->
            nowMs += 10L // 600ms total window
            monitor.recordA11yEventTiming(
                "com.instagram.android",
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                2L + (index % 3)
            )
        }
        assertEquals(2, recorded.size)
        assertEquals("A11Y_EVENT_STORM", recorded[1].action)
        assertTrue(recorded[1].details.contains("eventsPerSec=60"))
    }

    @Test
    fun formatStackExcerptPrioritizesAppFramesAndCapsLength() {
        val (monitor, _, _) = createMonitor()
        val frames = arrayOf(
            StackTraceElement("android.os.Handler", "handleCallback", "Handler.java", 958),
            StackTraceElement("com.drmohammed.antiporn.ui.home.HomeActivity", "onCreateWithVeryLongMethodNameForTesting", "HomeActivity.kt", 120),
            StackTraceElement("com.drmohammed.antiporn.data.repository.PolicyRepository", "loadExtremelyLongMethodNameToVerifyTruncationBehaviorAcrossMultipleFrames", "PolicyRepository.kt", 240),
            StackTraceElement("com.drmohammed.antiporn.telemetry.BlackBoxRecorder", "recordAnotherVeryLongMethodNameToPushTotalStringOverTheCharacterLimit", "BlackBoxRecorder.kt", 88),
            StackTraceElement("com.drmohammed.antiporn.ui.settings.DiagnosticLogViewerActivity", "renderAnotherLongMethodNameToExceedThreeHundredSixtyCharacters", "DiagnosticLogViewerActivity.kt", 55),
            StackTraceElement("com.drmohammed.antiporn.core.policy.AppPolicyRegistry", "resolveAnotherLongMethodNameToGuaranteeCapIsExercised", "AppPolicyRegistry.kt", 19)
        )

        val excerpt = monitor.formatStackExcerpt(frames)
        assertTrue(excerpt.startsWith("HomeActivity.onCreateWithVeryLongMethodNameForTesting:120"))
        assertTrue("Expected <= 360 chars, got ${excerpt.length}", excerpt.length <= 360)
    }

    @Test
    fun edgeCases_nullPackageAndNegativeDurationAndIndependentA11yCooldowns() {
        var nowMs = 1_000L
        val recorded = mutableListOf<RecordedPerf>()
        val monitor = PerformanceBlackBoxMonitor(
            appContext = ContextWrapper(null),
            clockElapsedMs = { nowMs },
            perfSink = { action, durationMs, details ->
                recorded += RecordedPerf(action, durationMs, details)
            }
        )

        // Slow event with null package -> pkg=unknown
        monitor.recordA11yEventTiming(null, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, 30L)
        assertEquals(1, recorded.size)
        assertEquals("A11Y_SLOW_EVENT", recorded[0].action)
        assertTrue(recorded[0].details.contains("pkg=unknown"))

        // Independent storm cooldown: storm within same second still fires even after slow event
        repeat(60) {
            nowMs += 5L
            monitor.recordA11yEventTiming(null, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, -4L)
        }
        assertEquals(2, recorded.size)
        assertEquals("A11Y_EVENT_STORM", recorded[1].action)
        assertEquals(0L, recorded[1].executionTimeMs)
        assertTrue(recorded[1].details.contains("lastDurationMs=0"))

        // Window resets after >= 1000ms
        nowMs += 1_500L
        monitor.recordA11yEventTiming("com.example", AccessibilityEvent.TYPE_VIEW_SCROLLED, 1L)
        assertEquals(2, recorded.size)
    }

    @Test
    fun edgeCases_frameBoundariesAndTrimCompleteAndStackFallbacks() {
        val (monitor, _, recorded) = createMonitor()

        // 31ms is smooth, 32ms is jank, 700ms is frozen
        repeat(5) { monitor.onFrameMeasured("MainActivity", 31L) }
        assertEquals(0, recorded.size)

        repeat(4) { monitor.onFrameMeasured("MainActivity", 32L) }
        assertEquals(0, recorded.size)

        monitor.onFrameMeasured("MainActivity", 700L) { "MainActivity.draw:10" }
        assertEquals(1, recorded.size)
        assertEquals("UI_FROZEN_FRAME", recorded[0].action)

        // TRIM_MEMORY_BACKGROUND ignored, TRIM_MEMORY_COMPLETE accepted
        @Suppress("DEPRECATION")
        monitor.evaluateMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, 10L, 100L, 10L, "NONE")
        assertEquals(1, recorded.size)

        @Suppress("DEPRECATION")
        monitor.evaluateMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_COMPLETE, 90L, 100L, 80L, "SEVERE")
        assertEquals(2, recorded.size)
        assertTrue(recorded[1].details.contains("level=COMPLETE"))

        assertEquals("none", monitor.formatStackExcerpt(emptyArray()))
        val nonAppFrames = arrayOf(
            StackTraceElement("android.os.Looper", "loop", "Looper.java", 100),
            StackTraceElement("android.app.ActivityThread", "main", "ActivityThread.java", 200)
        )
        assertEquals("Looper.loop:100<-ActivityThread.main:200", monitor.formatStackExcerpt(nonAppFrames))
    }

    private data class RecordedStatusPerf(
        val action: String,
        val isSuccess: Boolean,
        val executionTimeMs: Long,
        val details: String
    )

    @Test
    fun memoryPressure_lowAppHeapEmitsOsMemoryPressureAsSuccess() {
        val recorded = mutableListOf<RecordedStatusPerf>()
        val monitor = PerformanceBlackBoxMonitor(
            appContext = ContextWrapper(null),
            clockElapsedMs = { 5_000L },
            perfEventSink = { action, isSuccess, durationMs, details ->
                recorded += RecordedStatusPerf(action, isSuccess, durationMs, details)
            },
            includeStatus = true
        )

        @Suppress("DEPRECATION")
        monitor.evaluateMemoryPressure(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            javaUsedMb = 6L,
            javaMaxMb = 256L,
            nativeHeapMb = 18L,
            thermalStatusLabel = "NONE"
        )

        assertEquals(1, recorded.size)
        assertEquals("OS_MEMORY_PRESSURE", recorded[0].action)
        assertTrue(recorded[0].isSuccess)
        assertTrue(recorded[0].details.contains("scope=OS_WIDE_LOW_RAM"))
    }

    @Test
    fun memoryPressure_highAppHeapEmitsMemoryPressureAsFailure() {
        var nowMs = 5_000L
        val recorded = mutableListOf<RecordedStatusPerf>()
        val monitor = PerformanceBlackBoxMonitor(
            appContext = ContextWrapper(null),
            clockElapsedMs = { nowMs },
            perfEventSink = { action, isSuccess, durationMs, details ->
                recorded += RecordedStatusPerf(action, isSuccess, durationMs, details)
            },
            includeStatus = true
        )

        @Suppress("DEPRECATION")
        monitor.evaluateMemoryPressure(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            javaUsedMb = 80L,
            javaMaxMb = 256L,
            nativeHeapMb = 40L,
            thermalStatusLabel = "NONE"
        )
        assertEquals(1, recorded.size)
        assertEquals("MEMORY_PRESSURE", recorded[0].action)
        assertTrue(!recorded[0].isSuccess)
        assertTrue(recorded[0].details.contains("scope=APP_HIGH_HEAP"))

        nowMs += 121_000L
        @Suppress("DEPRECATION")
        monitor.evaluateMemoryPressure(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            javaUsedMb = 20L,
            javaMaxMb = 256L,
            nativeHeapMb = 140L,
            thermalStatusLabel = "NONE"
        )
        assertEquals(2, recorded.size)
        assertEquals("MEMORY_PRESSURE", recorded[1].action)
        assertTrue(!recorded[1].isSuccess)
        assertTrue(recorded[1].details.contains("scope=APP_HIGH_HEAP"))
    }

    @Test
    fun memoryPressure_osPressureDoesNotSuppressSubsequentAppHighHeapFailure() {
        var nowMs = 5_000L
        val recorded = mutableListOf<RecordedStatusPerf>()
        val monitor = PerformanceBlackBoxMonitor(
            appContext = ContextWrapper(null),
            clockElapsedMs = { nowMs },
            perfEventSink = { action, isSuccess, durationMs, details ->
                recorded += RecordedStatusPerf(action, isSuccess, durationMs, details)
            },
            includeStatus = true
        )

        @Suppress("DEPRECATION")
        monitor.evaluateMemoryPressure(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            javaUsedMb = 8L,
            javaMaxMb = 256L,
            nativeHeapMb = 18L,
            thermalStatusLabel = "NONE"
        )
        assertEquals(1, recorded.size)
        assertEquals("OS_MEMORY_PRESSURE", recorded[0].action)
        assertTrue(recorded[0].isSuccess)

        // 10s later, Hisn itself spikes -> must NOT be suppressed by OS_MEMORY_PRESSURE cooldown
        nowMs += 10_000L
        @Suppress("DEPRECATION")
        monitor.evaluateMemoryPressure(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            javaUsedMb = 96L,
            javaMaxMb = 256L,
            nativeHeapMb = 40L,
            thermalStatusLabel = "LIGHT"
        )
        assertEquals(2, recorded.size)
        assertEquals("MEMORY_PRESSURE", recorded[1].action)
        assertTrue(!recorded[1].isSuccess)
    }

    @Test
    fun jankBurst_distinguishesMildVsSeverePeakFrameAndIndependentCooldowns() {
        var nowMs = 1_000L
        val recorded = mutableListOf<RecordedStatusPerf>()
        val monitor = PerformanceBlackBoxMonitor(
            appContext = ContextWrapper(null),
            clockElapsedMs = { nowMs },
            perfEventSink = { action, isSuccess, durationMs, details ->
                recorded += RecordedStatusPerf(action, isSuccess, durationMs, details)
            },
            includeStatus = true
        )

        // 5 consecutive mild frames -> MILD, isSuccess = true
        repeat(5) { monitor.onFrameMeasured("HomeActivity", 45L) }
        assertEquals(1, recorded.size)
        assertEquals("UI_JANK_BURST", recorded[0].action)
        assertTrue(recorded[0].isSuccess)
        assertTrue(recorded[0].details.contains("severity=MILD"))

        // 5s later: severe peak in early frame (220ms) followed by 40ms 5th frame -> SEVERE, isSuccess = false,
        // and NOT suppressed by MILD cooldown
        nowMs += 5_000L
        monitor.onFrameMeasured("HomeActivity", 220L)
        repeat(4) { monitor.onFrameMeasured("HomeActivity", 40L) }
        assertEquals(2, recorded.size)
        assertEquals("UI_JANK_BURST", recorded[1].action)
        assertTrue(!recorded[1].isSuccess)
        assertEquals(220L, recorded[1].executionTimeMs)
        assertTrue(recorded[1].details.contains("severity=SEVERE"))
        assertTrue(recorded[1].details.contains("maxFrameMs=220"))
    }
}
