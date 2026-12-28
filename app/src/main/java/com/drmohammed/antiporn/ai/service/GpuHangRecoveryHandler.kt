package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import com.drmohammed.antiporn.ai.core.inference.AiBackendMode
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handles GPU runtime hang detection telemetry, policy downgrade persistence,
 * and recovery to a fresh XNNPACK worker/detector without blocking on wedged GPU resources.
 */
internal class GpuHangRecoveryHandler(
    private val appContext: Context,
    private val metricsTracker: VisionAiMetricsTracker,
    private val sceneCommitLock: Any,
    private val isStopped: () -> Boolean,
    private val isDetectorWedgedOnGpu: AtomicBoolean,
    private val getWorkerGeneration: () -> Long,
    private val getConfidenceThreshold: () -> Float,
    private val persistHangDowngrade: () -> Unit,
    private val onMetricsUpdated: (VisionAiMetricsSnapshot) -> Unit,
    private val canIsolateWorker: () -> Boolean = { true },
    private val onRecoveryExhausted: () -> Unit = {},
    private val commitRecoveredWorker: (
        expectedWorkerGen: Long,
        recoveryThread: HandlerThread,
        recoveryHandler: Handler,
        recoveryDetector: HalalifyGenderDetector
    ) -> Boolean
) {
    fun handleGpuRuntimeHang(elapsedMs: Long) {
        isDetectorWedgedOnGpu.set(true)
        BlackBoxRecorder.record(
            context = appContext,
            tag = BlackBoxRecorder.TAG_VISION_AI,
            actionName = "GPU_RUNTIME_HANG",
            isSuccess = false,
            executionTimeMs = elapsedMs,
            errorDetails = "GPU inference exceeded ${AiInferenceCoordinator.GPU_RUNTIME_HANG_THRESHOLD_MS}ms"
        )
        Timber.tag(TAG).e(
            "GPU runtime hang detected (%dms >= %dms); downgrading policy and recovering to XNNPACK_ONLY",
            elapsedMs,
            AiInferenceCoordinator.GPU_RUNTIME_HANG_THRESHOLD_MS
        )
        GpuRuntimeHangWatcher.watchdogIoExecutor.execute {
            persistHangDowngrade()
            recoverToFreshXnnpackWorkerAfterHang()
        }
    }

    fun recoverToFreshXnnpackWorkerAfterHang() {
        if (isStopped()) return
        if (!canIsolateWorker()) {
            Timber.tag(TAG).e("Isolated worker limit reached; skipping unbounded recovery worker spawn")
            onRecoveryExhausted()
            if (!isStopped()) {
                onMetricsUpdated(metricsTracker.snapshot())
            }
            return
        }
        try {
            val expectedWorkerGen = synchronized(sceneCommitLock) { getWorkerGeneration() }
            val recoveryDetector = HalalifyGenderDetector(
                context = appContext,
                backendMode = AiBackendMode.XNNPACK_ONLY,
                allowXnnpackFallback = false
            ).apply {
                confidenceThreshold = getConfidenceThreshold()
            }
            if (!recoveryDetector.isInitialized || isStopped()) {
                recoveryDetector.close()
                if (!isStopped()) {
                    onMetricsUpdated(metricsTracker.snapshot())
                }
                return
            }

            val recoveryThread = HandlerThread(
                "AiInferenceWorker-Recovery",
                android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE
            )
            recoveryThread.start()
            val recoveryHandler = Handler(recoveryThread.looper)

            val recovered = commitRecoveredWorker(
                expectedWorkerGen,
                recoveryThread,
                recoveryHandler,
                recoveryDetector
            )
            if (recovered) {
                onMetricsUpdated(metricsTracker.snapshot())
                Timber.tag(TAG).i("Recovered live Vision AI to fresh XNNPACK worker after GPU runtime hang")
            } else {
                recoveryDetector.close()
                recoveryThread.quitSafely()
            }
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Failed recovering fresh XNNPACK worker after GPU runtime hang")
            if (!isStopped()) {
                onMetricsUpdated(metricsTracker.snapshot())
            }
        }
    }

    private companion object {
        private const val TAG = "AiInferenceCoord"
    }
}
