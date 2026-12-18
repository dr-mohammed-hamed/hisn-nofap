package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.os.Handler
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorDecision
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorPolicyStore
import com.drmohammed.antiporn.ai.core.inference.AiBackendMode
import com.drmohammed.antiporn.ai.core.inference.AiOutputSanityValidator
import com.drmohammed.antiporn.ai.core.inference.AiProbeReason
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.inference.isPermanentlyDecided
import com.drmohammed.antiporn.ai.core.inference.toPreferredBackend
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import timber.log.Timber
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages LiteRT accelerator policy initialization, crash-on-load latch handling,
 * GPU warmup, deferred idle/static hot-swapping, live-frame GPU error downgrading,
 * and XNNPACK fallback persistence — extracted from [AiInferenceCoordinator] per Constitution III.4.
 */
internal class AiAcceleratorLifecycleHandler(
    private val appContext: Context,
    private val metricsTracker: VisionAiMetricsTracker,
    private val sceneCommitLock: Any,
    private val isStopped: () -> Boolean,
    private val isRunning: () -> Boolean,
    private val isTargetAppForeground: () -> Boolean,
    private val isHalalifyInferring: () -> Boolean,
    private val getInferenceHandler: () -> Handler?,
    private val getCurrentDetector: () -> HalalifyGenderDetector?,
    private val swapDetectorLocked: (HalalifyGenderDetector) -> HalalifyGenderDetector?,
    private val onMetricsUpdated: (VisionAiMetricsSnapshot) -> Unit,
    private val onInferenceAttemptStarted: (String) -> Unit,
    private val onInferenceAttemptFinished: () -> Unit,
    private val readPolicyDecision: () -> AiAcceleratorDecision = { AiAcceleratorPolicyStore.readDecision(appContext) },
    private val savePolicyDecision: (AiAcceleratorDecision) -> Unit = {
        AiAcceleratorPolicyStore.saveDecision(
            appContext,
            it,
            clearLatch = it.status == AiProbeStatus.XNNPACK_ONLY
        )
    },
    private val purgeAllGpuCaches: () -> Unit = { AiAcceleratorPolicyStore.purgeAllGpuCaches(appContext) },
    private val setRuntimeGpuLoadInProgress: (Boolean) -> Unit = { AiAcceleratorPolicyStore.setRuntimeGpuLoadInProgress(appContext, it) },
    private val getProductionCacheDirPath: (String) -> String = { AiAcceleratorPolicyStore.getProductionCacheDir(appContext, it).absolutePath },
    private val ensureProbedIfNeeded: ((AiAcceleratorDecision) -> Unit) -> Unit = { cb ->
        AiAcceleratorProbeCoordinator.ensureProbedIfNeeded(appContext, cb)
    },
    private val createDetector: () -> HalalifyGenderDetector = { HalalifyGenderDetector() },
    private val nowTrustedTimeMs: () -> Long = {
        runCatching { TrustedTimeProvider.currentTimeMillis(appContext) }
            .getOrElse { System.currentTimeMillis() }
    },
    private val isCaptureDue: () -> Boolean = { false }
) {
    @Volatile
    internal var pendingGpuHotSwapDecision: AiAcceleratorDecision? = null

    private var probeInputScratch: ByteBuffer? = null
    private var probeOutputScratch: Array<Array<FloatArray>>? = null
    private val consecutiveLiveGpuErrors = AtomicInteger(0)
    private val lifecycleGeneration = AtomicLong(0L)

    fun resetState() {
        lifecycleGeneration.incrementAndGet()
        pendingGpuHotSwapDecision = null
        consecutiveLiveGpuErrors.set(0)
    }

    fun clearPendingHotSwap() {
        pendingGpuHotSwapDecision = null
    }

    fun clearScratch() {
        probeInputScratch = null
        probeOutputScratch = null
    }

    fun hydrateMetricsDiagnosticsIfUnknown() {
        if (isStopped()) return
        if (metricsTracker.snapshot().probeStatus != "UNKNOWN") return
        try {
            val decision = readPolicyDecision()
            metricsTracker.setAcceleratorDiagnostics(
                probeStatus = decision.status.name,
                probeReason = decision.reason.name,
                gpuMedianMs = decision.gpuMedianMs,
                xnnpackMedianMs = decision.xnnpackMedianMs
            )
            if (!isStopped()) {
                onMetricsUpdated(metricsTracker.snapshot())
            }
        } catch (t: Throwable) {
            safeLogW("Failed hydrating accelerator diagnostics: ${t.message}")
        }
    }

    fun initializeDetectorWithPolicy(): HalalifyGenderDetector? {
        val generation = lifecycleGeneration.get()
        val decision = readPolicyDecision()
        metricsTracker.setAcceleratorDiagnostics(
            probeStatus = decision.status.name,
            probeReason = decision.reason.name,
            gpuMedianMs = decision.gpuMedianMs,
            xnnpackMedianMs = decision.xnnpackMedianMs
        )

        return if (decision.status == AiProbeStatus.GPU_FP16_VERIFIED ||
            decision.status == AiProbeStatus.GPU_FP32_VERIFIED
        ) {
            tryInitializeVerifiedGpuDetector(decision, generation)
        } else {
            val detector = createDetector().apply {
                initialize(
                    context = appContext,
                    backendMode = AiBackendMode.XNNPACK_ONLY,
                    allowXnnpackFallback = false
                )
            }
            if (isStopped() || lifecycleGeneration.get() != generation) {
                detector.close()
                return null
            }
            if (detector.isInitialized && !decision.status.isPermanentlyDecided()) {
                metricsTracker.setAcceleratorDiagnostics(
                    probeStatus = AiProbeStatus.PROBING.name,
                    probeReason = decision.reason.name,
                    gpuMedianMs = decision.gpuMedianMs,
                    xnnpackMedianMs = decision.xnnpackMedianMs
                )
                ensureProbedIfNeeded { finalDecision ->
                    if (lifecycleGeneration.get() == generation) {
                        onProbeCompleted(finalDecision)
                    }
                }
            }
            detector
        }
    }

    internal fun onProbeCompleted(finalDecision: AiAcceleratorDecision) {
        if (isStopped()) return
        metricsTracker.setAcceleratorDiagnostics(
            probeStatus = finalDecision.status.name,
            probeReason = finalDecision.reason.name,
            gpuMedianMs = finalDecision.gpuMedianMs,
            xnnpackMedianMs = finalDecision.xnnpackMedianMs
        )
        onMetricsUpdated(metricsTracker.snapshot())

        if (finalDecision.status == AiProbeStatus.GPU_FP16_VERIFIED ||
            finalDecision.status == AiProbeStatus.GPU_FP32_VERIFIED
        ) {
            pendingGpuHotSwapDecision = finalDecision
            scheduleIdleHotSwapIfNeeded(isTargetForeground = isTargetAppForeground())
        }
    }

    fun scheduleIdleHotSwapIfNeeded(
        isTargetForeground: Boolean,
        allowStaticIdleFallback: Boolean = false
    ) {
        if (isStopped()) return
        val currentDelegate = getCurrentDetector()?.activeDelegateName ?: ""
        val effectiveTargetFg = if (allowStaticIdleFallback) false else isTargetForeground
        if (shouldExecuteIdleHotSwap(
                isRunning = isRunning(),
                isTargetForeground = effectiveTargetFg,
                hasPendingDecision = pendingGpuHotSwapDecision != null,
                currentDelegateName = currentDelegate
            )
        ) {
            getInferenceHandler()?.post {
                performIdleHotSwapIfPending(
                    retryCount = 0,
                    allowWhileTargetStatic = allowStaticIdleFallback
                )
            }
        }
    }

    internal fun performIdleHotSwapIfPending(
        retryCount: Int = 0,
        allowWhileTargetStatic: Boolean = false
    ) {
        val generation = lifecycleGeneration.get()
        if (isStopped() || !isRunning()) return
        if (!allowWhileTargetStatic && isTargetAppForeground()) return
        if (allowWhileTargetStatic && isTargetAppForeground() && isCaptureDue()) {
            if (retryCount < MAX_HOT_SWAP_INFERENCE_RETRIES) {
                getInferenceHandler()?.postDelayed(
                    { performIdleHotSwapIfPending(retryCount + 1, allowWhileTargetStatic) },
                    HOT_SWAP_RETRY_DELAY_MS
                )
            }
            return
        }
        if (isHalalifyInferring()) {
            if (retryCount < MAX_HOT_SWAP_INFERENCE_RETRIES) {
                getInferenceHandler()?.postDelayed(
                    { performIdleHotSwapIfPending(retryCount + 1, allowWhileTargetStatic) },
                    HOT_SWAP_RETRY_DELAY_MS
                )
            }
            return
        }
        val currentDet = getCurrentDetector()
        if (currentDet != null && currentDet.activeDelegateName.startsWith("GPU")) {
            pendingGpuHotSwapDecision = null
            return
        }
        val target = pendingGpuHotSwapDecision ?: return
        pendingGpuHotSwapDecision = null

        try {
            val outcome = initializeAndWarmupGpuDetector(target, allowXnnpackFallback = false) ?: return
            val newDetector = outcome.detector
            if (!isRunning() || isStopped() || lifecycleGeneration.get() != generation) {
                newDetector.close()
                return
            }

            if (outcome.isGpuActive && outcome.warmupMicros > 0L) {
                var swapped = false
                var oldDetector: HalalifyGenderDetector? = null
                synchronized(sceneCommitLock) {
                    if (!isStopped() && isRunning() && lifecycleGeneration.get() == generation) {
                        oldDetector = swapDetectorLocked(newDetector)
                        consecutiveLiveGpuErrors.set(0)
                        metricsTracker.setDelegateName(newDetector.activeDelegateName)
                        onMetricsUpdated(metricsTracker.snapshot())
                        swapped = true
                    }
                }
                if (swapped) {
                    // Close old native interpreter OUTSIDE sceneCommitLock to avoid blocking frame commits.
                    runCatching { oldDetector?.close() }.onFailure { err ->
                        safeLogW("Error closing previous detector after hot-swap: ${err.message}")
                    }
                    safeLogI("Hot-swapped detector to ${newDetector.activeDelegateName} during idle")
                } else {
                    newDetector.close()
                }
            } else {
                newDetector.close()
                persistXnnpackDowngrade(target, AiProbeReason.GPU_INIT_ERROR)
                onMetricsUpdated(metricsTracker.snapshot())
                safeLogW(
                    "Idle GPU hot-swap failed (initOk=${outcome.initOk}, warmupUs=${outcome.warmupMicros}); keeping XNNPACK"
                )
            }
        } catch (t: Throwable) {
            if (!isStopped()) {
                persistXnnpackDowngrade(target, AiProbeReason.GPU_INIT_ERROR)
                onMetricsUpdated(metricsTracker.snapshot())
            }
            safeLogE("Idle GPU hot-swap threw exception; keeping XNNPACK", t)
        }
    }

    fun onLiveInferenceSucceeded() {
        if (consecutiveLiveGpuErrors.get() > 0) {
            consecutiveLiveGpuErrors.set(0)
        }
    }

    fun onLiveGpuInferenceError(delegateName: String, error: Throwable) {
        if (!delegateName.startsWith("GPU") || isStopped()) return
        val errorCount = consecutiveLiveGpuErrors.incrementAndGet()
        safeLogW("Live GPU inference error #$errorCount on $delegateName: ${error.message}")
        if (errorCount < MAX_CONSECUTIVE_LIVE_GPU_ERRORS) return

        consecutiveLiveGpuErrors.set(0)
        getInferenceHandler()?.post {
            downgradeLiveGpuDetectorToXnnpack(AiProbeReason.GPU_INIT_ERROR)
        }
    }

    internal fun downgradeLiveGpuDetectorToXnnpack(reason: AiProbeReason) {
        if (isStopped()) return
        val currentDet = getCurrentDetector()
        if (currentDet != null && !currentDet.activeDelegateName.startsWith("GPU")) return

        safeLogW("Downgrading live GPU detector to XNNPACK_ONLY (reason=${reason.name})")
        val replacement = createDetector()
        val ok = replacement.initialize(
            context = appContext,
            backendMode = AiBackendMode.XNNPACK_ONLY,
            allowXnnpackFallback = false
        )
        if (!ok || isStopped()) {
            replacement.close()
            safeLogW("Live downgrade to XNNPACK_ONLY failed or coordinator stopped (ok=$ok)")
            return
        }

        var oldDetector: HalalifyGenderDetector? = null
        synchronized(sceneCommitLock) {
            if (!isStopped()) {
                oldDetector = swapDetectorLocked(replacement)
                metricsTracker.setDelegateName(replacement.activeDelegateName)
            } else {
                replacement.close()
                return
            }
        }
        runCatching { oldDetector?.close() }.onFailure { err ->
            safeLogW("Error closing downgraded GPU detector: ${err.message}")
        }

        try {
            val currentDecision = readPolicyDecision()
            persistXnnpackDowngrade(currentDecision, reason)
            if (!isStopped()) {
                onMetricsUpdated(metricsTracker.snapshot())
            }
        } catch (t: Throwable) {
            safeLogE("Failed persisting live GPU downgrade", t)
        }
    }

    fun persistHangDowngrade() {
        try {
            clearGpuLoadLatchSafely()
            val current = readPolicyDecision()
            persistXnnpackDowngrade(current, AiProbeReason.GPU_RUNTIME_HANG)
        } catch (t: Throwable) {
            safeLogE("Failed persisting GPU runtime hang downgrade", t)
        }
    }

    internal fun persistXnnpackDowngrade(
        baseDecision: AiAcceleratorDecision,
        reason: AiProbeReason
    ): AiAcceleratorDecision {
        val downgraded = AiAcceleratorDecision(
            status = AiProbeStatus.XNNPACK_ONLY,
            reason = reason,
            deviceModelKey = baseDecision.deviceModelKey,
            gpuMedianMs = baseDecision.gpuMedianMs,
            xnnpackMedianMs = baseDecision.xnnpackMedianMs,
            transientFailures = 0,
            updatedAtMs = nowTrustedTimeMs()
        )
        savePolicyDecision(downgraded)
        purgeAllGpuCaches()
        metricsTracker.setAcceleratorDiagnostics(
            probeStatus = downgraded.status.name,
            probeReason = downgraded.reason.name,
            gpuMedianMs = downgraded.gpuMedianMs,
            xnnpackMedianMs = downgraded.xnnpackMedianMs
        )
        return downgraded
    }

    private fun tryInitializeVerifiedGpuDetector(
        decision: AiAcceleratorDecision,
        generation: Long
    ): HalalifyGenderDetector? {
        val outcome = try {
            initializeAndWarmupGpuDetector(decision, allowXnnpackFallback = true)
        } catch (t: Throwable) {
            safeLogE("Startup verified GPU init threw exception; downgrading to XNNPACK_ONLY", t)
            if (isStopped() || lifecycleGeneration.get() != generation) return null
            persistXnnpackDowngrade(decision, AiProbeReason.GPU_INIT_ERROR)
            return createXnnpackFallbackDetector()
        } ?: return null

        val detector = outcome.detector
        if (lifecycleGeneration.get() != generation || isStopped()) {
            detector.close()
            return null
        }
        if (outcome.isGpuActive && outcome.warmupMicros <= 0L) {
            safeLogW("Startup GPU warmup inference failed; closing GPU delegate and downgrading to XNNPACK_ONLY")
            detector.close()
            persistXnnpackDowngrade(decision, AiProbeReason.GPU_INIT_ERROR)
            val fallbackOk = detector.initialize(
                context = appContext,
                backendMode = AiBackendMode.XNNPACK_ONLY,
                allowXnnpackFallback = false
            )
            if (!fallbackOk) {
                safeLogW("Fallback XNNPACK_ONLY initialization failed after GPU warmup failure")
            }
        } else if (!outcome.initOk) {
            safeLogW("Startup GPU+fallback initialization failed; downgrading to XNNPACK_ONLY and retrying clean XNNPACK")
            detector.close()
            persistXnnpackDowngrade(decision, AiProbeReason.GPU_INIT_ERROR)
            return createXnnpackFallbackDetector()
        } else if (!outcome.isGpuActive) {
            safeLogW("Startup GPU fell back to ${detector.activeDelegateName}; downgrading to XNNPACK_ONLY")
            persistXnnpackDowngrade(decision, AiProbeReason.GPU_INIT_ERROR)
        }
        if (isStopped()) {
            detector.close()
            return null
        }
        return detector
    }

    private fun createXnnpackFallbackDetector(): HalalifyGenderDetector? {
        val fallback = createDetector()
        val ok = fallback.initialize(
            context = appContext,
            backendMode = AiBackendMode.XNNPACK_ONLY,
            allowXnnpackFallback = false
        )
        if (!ok) {
            safeLogW("Clean XNNPACK_ONLY fallback initialization failed")
        }
        if (isStopped()) {
            fallback.close()
            return null
        }
        return fallback
    }

    private fun initializeAndWarmupGpuDetector(
        decision: AiAcceleratorDecision,
        allowXnnpackFallback: Boolean
    ): GpuInitOutcome? {
        val detector = createDetector()
        val prodCacheDir = getProductionCacheDirPath(decision.deviceModelKey)
        setRuntimeGpuLoadInProgress(true)
        onInferenceAttemptStarted("GPU")
        var latchCleared = false
        try {
            val initOk = detector.initialize(
                context = appContext,
                backendMode = decision.status.toPreferredBackend(),
                serializationDir = prodCacheDir,
                modelToken = decision.deviceModelKey,
                allowXnnpackFallback = allowXnnpackFallback
            )
            val isGpuActive = initOk && detector.activeDelegateName.startsWith("GPU")
            val warmupMicros = if (isGpuActive && !isStopped()) {
                val inputBuf = getOrAllocateProbeInputScratch().apply { rewind() }
                detector.runRawInferenceMicrosForProbe(
                    inputBuf,
                    getOrAllocateProbeOutputScratch()
                )
            } else {
                -1L
            }
            clearGpuLoadLatchSafely()
            latchCleared = true
            if (isStopped()) {
                detector.close()
                return null
            }
            return GpuInitOutcome(detector, initOk, isGpuActive, warmupMicros)
        } catch (t: Throwable) {
            runCatching { detector.close() }.onFailure { closeErr ->
                safeLogW("Error closing detector after GPU init throwable: ${closeErr.message}")
            }
            if (!latchCleared) {
                clearGpuLoadLatchSafely()
                latchCleared = true
            }
            throw t
        } finally {
            onInferenceAttemptFinished()
            if (!latchCleared) {
                clearGpuLoadLatchSafely()
            }
        }
    }

    private fun clearGpuLoadLatchSafely() {
        try {
            setRuntimeGpuLoadInProgress(false)
        } catch (t: Throwable) {
            safeLogE("Failed clearing runtime GPU crash-on-load latch", t)
        }
    }

    private fun getOrAllocateProbeInputScratch(): ByteBuffer {
        return probeInputScratch ?: AiOutputSanityValidator.createDeterministicTestInputBuffer()
            .also { probeInputScratch = it }
    }

    private fun getOrAllocateProbeOutputScratch(): Array<Array<FloatArray>> {
        return probeOutputScratch ?: Array(1) {
            Array(HalalifyGenderDetector.OUTPUT_CHANNELS) {
                FloatArray(HalalifyGenderDetector.NUM_CANDIDATES)
            }
        }.also { probeOutputScratch = it }
    }

    private data class GpuInitOutcome(
        val detector: HalalifyGenderDetector,
        val initOk: Boolean,
        val isGpuActive: Boolean,
        val warmupMicros: Long
    )

    private fun safeLogI(msg: String) {
        try {
            Timber.tag(TAG).i(msg)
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

    companion object {
        private const val TAG = "AiAcceleratorLifecycle"
        private const val HOT_SWAP_RETRY_DELAY_MS = 150L
        private const val MAX_HOT_SWAP_INFERENCE_RETRIES = 6
        private const val MAX_CONSECUTIVE_LIVE_GPU_ERRORS = 2
        internal const val STATIC_IDLE_HOT_SWAP_SKIP_THRESHOLD = 6

        internal fun shouldExecuteIdleHotSwap(
            isRunning: Boolean,
            isTargetForeground: Boolean,
            hasPendingDecision: Boolean,
            currentDelegateName: String
        ): Boolean {
            return isRunning &&
                !isTargetForeground &&
                hasPendingDecision &&
                !currentDelegateName.startsWith("GPU")
        }
    }
}
