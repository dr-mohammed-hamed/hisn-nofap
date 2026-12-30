package com.drmohammed.antiporn.ai.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.core.StandaloneVisionAiDelegate
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.pipeline.AccessibilityMediaPreGate
import com.drmohammed.antiporn.ai.core.pipeline.VisionThermalGovernor
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Abstraction over Android 14+ clean-window Accessibility capture so [A11yCaptureHandler]
 * can be deterministically unit-tested without an active Android AccessibilityService.
 */
internal interface A11yCleanCaptureGateway {
    fun isCleanCaptureAvailable(): Boolean
    fun captureCleanWindowBitmap(onResult: (Bitmap?, Rect, Int) -> Unit)
    fun releaseCleanWindowBitmap(bitmap: Bitmap)
}

internal object DefaultA11yCleanCaptureGateway : A11yCleanCaptureGateway {
    private const val TAG = "A11yCaptureHandler"

    override fun isCleanCaptureAvailable(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val a11y = HisnAccessibilityService.instance ?: return false
        return a11y.isCleanWindowCaptureSupported()
    }

    override fun captureCleanWindowBitmap(onResult: (Bitmap?, Rect, Int) -> Unit) {
        val a11y = HisnAccessibilityService.instance
        if (a11y == null) {
            onResult(null, Rect(), -1)
            return
        }
        a11y.captureCleanWindowBitmap(onResult)
    }

    override fun releaseCleanWindowBitmap(bitmap: Bitmap) {
        val a11y = HisnAccessibilityService.instance
        if (a11y != null) {
            a11y.releaseCleanWindowBitmap(bitmap)
        } else {
            try {
                if (!bitmap.isRecycled) bitmap.recycle()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Ignored error recycling detached clean bitmap")
            }
        }
    }
}

/**
 * Handles adaptive Android 14+ AccessibilityService clean window captures,
 * post-scroll settle sweeps, watchdog recovery, and safe bitmap release/rescheduling.
 */
internal class A11yCaptureHandler(
    private val context: Context,
    private val metricsTracker: VisionAiMetricsTracker,
    private val cleanBitmapHandler: CleanBitmapInferenceHandler,
    private val isCoordinatorRunning: () -> Boolean,
    private val isTargetForeground: () -> Boolean,
    private val getInferenceHandler: () -> Handler?,
    private val getSceneGenerationId: () -> Long,
    private val getScrollDelta: () -> Pair<Float, Float>,
    private val getFrameDimensions: () -> Pair<Int, Int> = { InferenceBitmapPool.getPhysicalScreenSize(context) },
    private val getDetector: () -> HalalifyGenderDetector?,
    private val getKltTracker: () -> KltOpticalFlowTracker?,
    private val retainOverlayRegions: () -> Unit,
    private val onStaticScreenFallback: () -> Unit,
    private val captureGateway: A11yCleanCaptureGateway = DefaultA11yCleanCaptureGateway,
    private val nowElapsedMsProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val postToWorker: ((Runnable) -> Boolean)? = null,
    private val postDelayedToWorker: ((Runnable, Long) -> Boolean)? = null,
    private val removeFromWorker: ((Runnable) -> Unit)? = null,
    private val recordCriticalRateLimitEvent: (Long) -> Unit = { intervalMs ->
        BlackBoxRecorder.record(
            context,
            BlackBoxRecorder.TAG_VISION_AI,
            "A11Y_RATE_LIMIT_MAX",
            isSuccess = false,
            metadata = "intervalMs=$intervalMs"
        )
    },
    private val isScreenInteractive: () -> Boolean = { true },
    private val isSystemUiObscuring: () -> Boolean = { false },
    private val getTargetPackage: () -> String? = { null },
    private val thermalBudgetProvider: (Context) -> VisionThermalGovernor.ThermalBudget = { VisionThermalGovernor.evaluate(it) },
    private val mediaPreGate: AccessibilityMediaPreGate = AccessibilityMediaPreGate(),
    private val accessibilityServiceProvider: () -> AccessibilityService? = { HisnAccessibilityService.instance },
    private val hasSuspicionOrActiveTracks: () -> Boolean = { false },
    private val onCleanWindowResult: (Long, Rect?) -> Unit = { _, _ -> }
) {
    companion object {
        private const val TAG = "A11yCaptureHandler"
        internal const val IN_FLIGHT_WATCHDOG_TIMEOUT_MS = 5_000L
        internal const val MIN_OS_COOLDOWN_FLOOR_MS = 350L
        internal const val POST_SCROLL_COOLDOWN_MS = 360L
        internal const val CANDIDATE_CONFIRM_INTERVAL_MS = 450L

        private fun safeLogD(msg: String) {
            try {
                Timber.tag(TAG).d(msg)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }

        private fun safeLogW(msg: String) {
            try {
                Timber.tag(TAG).w(msg)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }

        private fun safeLogE(msg: String, tr: Throwable) {
            try {
                Timber.tag(TAG).e(tr, msg)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }
    }

    val isCaptureInFlight = AtomicBoolean(false)
    private val activeCaptureToken = AtomicLong(0L)
    private val nextCaptureToken = AtomicLong(0L)
    private val pendingPostScrollSweepFlag = AtomicBoolean(false)

    private val isCaptureScheduled = AtomicBoolean(false)
    private val pendingSceneEntryBypass = AtomicBoolean(true)

    val pendingPostScrollSweep: Boolean
        get() = pendingPostScrollSweepFlag.get()

    @Volatile
    private var captureInFlightSinceMs: Long = 0L

    @Volatile
    var lastCaptureInvokedMs: Long = 0L

    @Volatile
    var adaptiveIntervalMs: Long = AiInferenceCoordinator.BASE_ADAPTIVE_INTERVAL_MS

    @Volatile
    var lastAnchorCheckTimeMs: Long = 0L

    private val a11yCaptureRunnable = Runnable {
        isCaptureScheduled.set(false)
        triggerAdaptiveA11yCapture()
    }
    private val postScrollSettleRunnable = Runnable { executePostScrollSettleSweep() }

    fun markSceneEntryForBypass() {
        pendingSceneEntryBypass.set(true)
    }

    fun reset() {
        activeCaptureToken.set(0L)
        captureInFlightSinceMs = 0L
        lastCaptureInvokedMs = 0L
        isCaptureInFlight.set(false)
        isCaptureScheduled.set(false)
        pendingPostScrollSweepFlag.set(false)
        pendingSceneEntryBypass.set(true)
        adaptiveIntervalMs = AiInferenceCoordinator.BASE_ADAPTIVE_INTERVAL_MS
        lastAnchorCheckTimeMs = 0L
        mediaPreGate.reset()
    }

    fun cancelPendingCaptures() {
        pendingPostScrollSweepFlag.set(false)
        isCaptureScheduled.set(false)
        removeRunnable(a11yCaptureRunnable)
        removeRunnable(postScrollSettleRunnable)
    }

    private fun canScheduleCapture(): Boolean =
        isCoordinatorRunning() && isTargetForeground() && isScreenInteractive() && !isSystemUiObscuring()

    fun scheduleNextA11yCapture(delayMs: Long) {
        if (!canScheduleCapture()) return
        removeRunnable(a11yCaptureRunnable)
        isCaptureScheduled.set(true)
        val posted = if (delayMs <= 0L) {
            postRunnable(a11yCaptureRunnable)
        } else {
            postDelayedRunnable(a11yCaptureRunnable, delayMs)
        }
        if (!posted) {
            isCaptureScheduled.set(false)
        }
    }

    fun scheduleNextA11yCaptureIfNotScheduled(delayMs: Long) {
        if (!canScheduleCapture()) return
        if (!isCaptureScheduled.compareAndSet(false, true)) return
        val posted = if (delayMs <= 0L) {
            postRunnable(a11yCaptureRunnable)
        } else {
            postDelayedRunnable(a11yCaptureRunnable, delayMs)
        }
        if (!posted) {
            isCaptureScheduled.set(false)
        }
    }

    fun schedulePostScrollSettleSweep(delayMs: Long) {
        if (!canScheduleCapture()) return
        removeRunnable(postScrollSettleRunnable)
        if (delayMs <= 0L) {
            postRunnable(postScrollSettleRunnable)
        } else {
            postDelayedRunnable(postScrollSettleRunnable, delayMs)
        }
    }

    fun triggerHeartbeatIfIdle(now: Long, isHalalifyInferring: Boolean) {
        val startedAt = captureInFlightSinceMs
        if (isCaptureInFlight.get() &&
            startedAt > 0L &&
            (now - startedAt) >= IN_FLIGHT_WATCHDOG_TIMEOUT_MS
        ) {
            safeLogW("A11y capture wedged >= ${IN_FLIGHT_WATCHDOG_TIMEOUT_MS}ms; resetting in-flight lock")
            activeCaptureToken.set(0L)
            captureInFlightSinceMs = 0L
            isCaptureInFlight.set(false)
        }

        if (canScheduleCapture() && !isCaptureInFlight.get() && !isHalalifyInferring) {
            val effectiveDelayMs = computeTargetIntervalMs()
            val minIntervalMs = maxOf(effectiveDelayMs + 100L, AiInferenceCoordinator.HEARTBEAT_INTERVAL_MS)
            if (now - lastAnchorCheckTimeMs >= minIntervalMs) {
                scheduleNextA11yCapture(0L)
            }
        }
    }

    private fun postRunnable(runnable: Runnable): Boolean {
        val custom = postToWorker
        if (custom != null) return custom(runnable)
        return getInferenceHandler()?.post(runnable) == true
    }

    private fun postDelayedRunnable(runnable: Runnable, delayMs: Long): Boolean {
        val custom = postDelayedToWorker
        if (custom != null) return custom(runnable, delayMs)
        return getInferenceHandler()?.postDelayed(runnable, delayMs) == true
    }

    private fun removeRunnable(runnable: Runnable) {
        val custom = removeFromWorker
        if (custom != null) {
            custom(runnable)
        } else {
            getInferenceHandler()?.removeCallbacks(runnable)
        }
    }

    private fun acquireCaptureSlot(nowMs: Long): Long {
        if (!isCaptureInFlight.compareAndSet(false, true)) return 0L
        val token = nextCaptureToken.incrementAndGet()
        activeCaptureToken.set(token)
        captureInFlightSinceMs = nowMs
        lastCaptureInvokedMs = nowMs
        return token
    }

    private fun releaseCaptureSlot(token: Long, completedAtMs: Long) {
        if (activeCaptureToken.compareAndSet(token, 0L)) {
            lastAnchorCheckTimeMs = completedAtMs
            captureInFlightSinceMs = 0L
            isCaptureInFlight.set(false)
        }
    }

    private fun computeTargetIntervalMs(): Long {
        val baseDelayMs = AiInferenceCoordinator.computeEffectiveCaptureDelayMs(
            baseAdaptiveIntervalMs = adaptiveIntervalMs,
            consecutiveStaticSkips = cleanBitmapHandler.consecutiveStaticSkips
        )
        val thermalBudget = thermalBudgetProvider(context)
        cleanBitmapHandler.maxCropsOverride = thermalBudget.maxCropsPerFrame
        val requestedBase = if (getKltTracker()?.hasPendingCandidates() == true) {
            minOf(baseDelayMs, CANDIDATE_CONFIRM_INTERVAL_MS)
        } else {
            baseDelayMs
        }
        val thermalScaled = (requestedBase * thermalBudget.intervalMultiplier).toLong()
        return maxOf(MIN_OS_COOLDOWN_FLOOR_MS, thermalScaled)
    }

    private fun computePostScrollCooldownRemainingMs(nowMs: Long): Long {
        val invokedAt = lastCaptureInvokedMs
        if (invokedAt <= 0L || nowMs < invokedAt) return 0L
        return maxOf(0L, (invokedAt + POST_SCROLL_COOLDOWN_MS) - nowMs)
    }

    private fun scheduleNextPeriodicCaptureIfActive() {
        if (canScheduleCapture()) {
            val targetIntervalMs = computeTargetIntervalMs()
            val now = nowElapsedMsProvider()
            val invokedAt = lastCaptureInvokedMs
            val elapsedSinceInvoke = if (invokedAt > 0L && now >= invokedAt) {
                now - invokedAt
            } else {
                targetIntervalMs
            }
            val delayMs = maxOf(0L, targetIntervalMs - elapsedSinceInvoke)
            scheduleNextA11yCapture(delayMs)
        }
    }

    private fun handleCaptureFailureErrorCode(errorCode: Int, captureDoneMs: Long) {
        if (errorCode == 3) {
            metricsTracker.recordError3()
            adaptiveIntervalMs = AiInferenceCoordinator.computeNextAdaptiveIntervalMs(
                adaptiveIntervalMs,
                succeeded = false,
                errorCode = errorCode
            )
            metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
            if (adaptiveIntervalMs >= AiInferenceCoordinator.MAX_CONSTRAINED_ADAPTIVE_INTERVAL_MS &&
                metricsTracker.shouldEmitCriticalEvent("A11Y_RATE_LIMIT_MAX", captureDoneMs)
            ) {
                recordCriticalRateLimitEvent(adaptiveIntervalMs)
            }
            safeLogD("A11y capture constrained (error 3), adaptive interval increased to ${adaptiveIntervalMs}ms")
        } else {
            if (errorCode == StandaloneVisionAiDelegate.ERROR_BITMAP_CONVERSION_FAILED) {
                metricsTracker.recordBitmapConversionFailure()
            }
            metricsTracker.recordSkipReason(CleanBitmapInferenceHandler.EvaluationOutcome.CAPTURE_ERROR.name)
            safeLogD("A11y capture null (code $errorCode), ignoring silently")
        }
    }

    /**
     * فحص استقرار ما بعد التمرير (Post-Scroll Settle Sweep):
     * يعمل بعد 150ms من توقف التمرير ويفحص جميع الشرائح المتبقية للشاشة المستقرة بغض النظر عن وصول إطارات جديدة.
     */
    internal fun executePostScrollSettleSweep() {
        if (!canScheduleCapture()) return

        if (captureGateway.isCleanCaptureAvailable()) {
            val captureTimestamp = nowElapsedMsProvider()
            if (!isCaptureInFlight.get()) {
                val cooldownRemaining = computePostScrollCooldownRemainingMs(captureTimestamp)
                if (cooldownRemaining > 0L) {
                    schedulePostScrollSettleSweep(cooldownRemaining)
                    return
                }
            }
            val token = acquireCaptureSlot(captureTimestamp)
            if (token == 0L) {
                pendingPostScrollSweepFlag.set(true)
                if (!isCaptureInFlight.get() && pendingPostScrollSweepFlag.compareAndSet(true, false)) {
                    val cooldownRemaining = computePostScrollCooldownRemainingMs(nowElapsedMsProvider())
                    schedulePostScrollSettleSweep(cooldownRemaining)
                }
                return
            }
            val captureGen = getSceneGenerationId()
            val (startScrollX, startScrollY) = getScrollDelta()

            try {
                captureGateway.captureCleanWindowBitmap { cleanBitmap, windowBounds, errorCode ->
                    handleCaptureResult(
                        token = token,
                        isFullSweep = true,
                        cleanBitmap = cleanBitmap,
                        windowBounds = windowBounds,
                        errorCode = errorCode,
                        captureTimestamp = captureTimestamp,
                        captureGen = captureGen,
                        startScrollX = startScrollX,
                        startScrollY = startScrollY
                    )
                }
            } catch (t: Throwable) {
                safeLogE("Error invoking captureCleanWindowBitmap during post-scroll sweep", t)
                releaseCaptureSlot(token, nowElapsedMsProvider())
                scheduleNextCaptureOrPendingSweep()
            }
        } else {
            onStaticScreenFallback()
        }
    }

    internal fun triggerAdaptiveA11yCapture() {
        if (!canScheduleCapture()) return
        if (!captureGateway.isCleanCaptureAvailable()) return
        if (isCaptureInFlight.get()) return

        val captureTimestamp = nowElapsedMsProvider()
        val isSceneEntry = pendingSceneEntryBypass.get()
        val bypassPreGate = isSceneEntry || hasSuspicionOrActiveTracks()
        if (!bypassPreGate) {
            val gateDecision = mediaPreGate.evaluateActiveWindow(
                service = accessibilityServiceProvider(),
                targetPackage = getTargetPackage(),
                nowMs = captureTimestamp
            )
            if (gateDecision == AccessibilityMediaPreGate.MediaGateDecision.TEXT_OR_UI_ONLY) {
                metricsTracker.recordSkippedTextOnlyFrame()
                // Never treat a heuristic text-only pre-gate skip as a confirmed clean negative.
                lastAnchorCheckTimeMs = captureTimestamp
                scheduleNextA11yCapture(computeTargetIntervalMs())
                return
            }
        }

        val token = acquireCaptureSlot(captureTimestamp)
        if (token == 0L) return
        if (isSceneEntry) {
            pendingSceneEntryBypass.set(false)
        }

        val captureGen = getSceneGenerationId()
        val (startScrollX, startScrollY) = getScrollDelta()

        try {
            captureGateway.captureCleanWindowBitmap { cleanBitmap, windowBounds, errorCode ->
                handleCaptureResult(
                    token = token,
                    isFullSweep = isSceneEntry,
                    cleanBitmap = cleanBitmap,
                    windowBounds = windowBounds,
                    errorCode = errorCode,
                    captureTimestamp = captureTimestamp,
                    captureGen = captureGen,
                    startScrollX = startScrollX,
                    startScrollY = startScrollY
                )
            }
        } catch (t: Throwable) {
            safeLogE("Error invoking captureCleanWindowBitmap during periodic capture", t)
            releaseCaptureSlot(token, nowElapsedMsProvider())
            scheduleNextCaptureOrPendingSweep()
        }
    }

    private fun handleCaptureResult(
        token: Long,
        isFullSweep: Boolean,
        cleanBitmap: Bitmap?,
        windowBounds: Rect,
        errorCode: Int,
        captureTimestamp: Long,
        captureGen: Long,
        startScrollX: Float,
        startScrollY: Float
    ) {
        try {
            val captureDoneMs = nowElapsedMsProvider()
            if (activeCaptureToken.get() != token) {
                cleanBitmap?.let(::releaseCleanBitmap)
                return
            }
            if (!canScheduleCapture() || captureGen != getSceneGenerationId()) {
                cleanBitmap?.let(::releaseCleanBitmap)
                releaseCaptureSlot(token, captureDoneMs)
                if (canScheduleCapture()) scheduleNextCaptureOrPendingSweep()
                return
            }
            metricsTracker.recordCaptureDuration(captureDoneMs - captureTimestamp)

            if (cleanBitmap == null) {
                onCleanWindowResult(captureGen, null)
                handleCaptureFailureErrorCode(errorCode, captureDoneMs)
                releaseCaptureSlot(token, captureDoneMs)
                scheduleNextCaptureOrPendingSweep()
                return
            }
            onCleanWindowResult(captureGen, windowBounds)

            adaptiveIntervalMs = AiInferenceCoordinator.computeNextAdaptiveIntervalMs(
                adaptiveIntervalMs,
                succeeded = true,
                errorCode = 0
            )
            metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)

            if (!isCoordinatorRunning() || captureGen != getSceneGenerationId()) {
                releaseCleanBitmap(cleanBitmap)
                releaseCaptureSlot(token, captureDoneMs)
                scheduleNextCaptureOrPendingSweep()
                return
            }

            val posted = postRunnable(Runnable {
                try {
                    if (activeCaptureToken.get() == token && canScheduleCapture() && captureGen == getSceneGenerationId()) {
                        val (frameW, frameH) = getFrameDimensions()
                        val (curScrollX, curScrollY) = getScrollDelta()
                        val dtXPx = com.drmohammed.antiporn.ai.core.tracking.MotionResolver.toPixelDelta(
                            curScrollX - startScrollX,
                            frameW
                        )
                        val dtYPx = com.drmohammed.antiporn.ai.core.tracking.MotionResolver.toPixelDelta(
                            curScrollY - startScrollY,
                            frameH
                        )
                        if (isFullSweep) {
                            cleanBitmapHandler.runFullSweep(
                                cleanBitmap = cleanBitmap,
                                windowBounds = windowBounds,
                                captureGen = captureGen,
                                captureTimestamp = captureTimestamp,
                                dtX = dtXPx,
                                dtY = dtYPx,
                                frameWidth = frameW,
                                frameHeight = frameH,
                                adaptiveIntervalMs = adaptiveIntervalMs,
                                isActive = isCoordinatorRunning,
                                isCurrentGen = { it == getSceneGenerationId() },
                                detector = getDetector(),
                                kltTracker = getKltTracker()
                            )
                            if (getKltTracker()?.hasActiveTracks() == true) {
                                retainOverlayRegions()
                            }
                        } else {
                            cleanBitmapHandler.runSingleStage(
                                cleanBitmap = cleanBitmap,
                                windowBounds = windowBounds,
                                captureGen = captureGen,
                                captureTimestamp = captureTimestamp,
                                dtX = dtXPx,
                                dtY = dtYPx,
                                frameWidth = frameW,
                                frameHeight = frameH,
                                adaptiveIntervalMs = adaptiveIntervalMs,
                                isActive = isCoordinatorRunning,
                                isCurrentGen = { it == getSceneGenerationId() },
                                detector = getDetector(),
                                kltTracker = getKltTracker()
                            )
                        }
                    }
                } catch (e: Exception) {
                    safeLogE("Error in dispatched A11y inference (fullSweep=$isFullSweep)", e)
                } catch (oom: OutOfMemoryError) {
                    safeLogE("OutOfMemoryError in dispatched A11y inference (fullSweep=$isFullSweep)", oom)
                } finally {
                    releaseCleanBitmap(cleanBitmap)
                    releaseCaptureSlot(token, nowElapsedMsProvider())
                    scheduleNextCaptureOrPendingSweep()
                }
            })

            if (!posted) {
                releaseCleanBitmap(cleanBitmap)
                pendingPostScrollSweepFlag.set(false)
                releaseCaptureSlot(token, captureDoneMs)
            }
        } catch (t: Throwable) {
            safeLogE("Unhandled error handling A11y capture result (fullSweep=$isFullSweep)", t)
            if (cleanBitmap != null) {
                releaseCleanBitmap(cleanBitmap)
            }
            releaseCaptureSlot(token, nowElapsedMsProvider())
            scheduleNextCaptureOrPendingSweep()
        }
    }

    private fun scheduleNextCaptureOrPendingSweep() {
        if (!canScheduleCapture()) {
            pendingPostScrollSweepFlag.set(false)
            return
        }
        if (pendingPostScrollSweepFlag.getAndSet(false)) {
            val cooldownRemaining = computePostScrollCooldownRemainingMs(nowElapsedMsProvider())
            schedulePostScrollSettleSweep(cooldownRemaining)
        } else {
            scheduleNextPeriodicCaptureIfActive()
        }
    }

    private fun releaseCleanBitmap(bitmap: Bitmap) {
        captureGateway.releaseCleanWindowBitmap(bitmap)
    }
}
