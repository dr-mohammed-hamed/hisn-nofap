package com.drmohammed.antiporn.ai.service

import android.content.Context
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorDecision
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorPolicyStore
import com.drmohammed.antiporn.ai.core.inference.AiProbeReason
import com.drmohammed.antiporn.ai.core.inference.AiProbeResult
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private class AndroidProbePolicyStorage(
    private val appContext: Context
) : ProbePolicyStorage {
    override fun readDecision(): AiAcceleratorDecision =
        AiAcceleratorPolicyStore.readDecision(appContext)
    override fun saveDecision(decision: AiAcceleratorDecision) =
        AiAcceleratorPolicyStore.saveDecision(appContext, decision)
    override fun markProbing(): Boolean =
        AiAcceleratorPolicyStore.markProbing(appContext)
    override fun recordTransientFailure(reason: AiProbeReason): AiAcceleratorDecision =
        AiAcceleratorPolicyStore.recordTransientFailure(appContext, reason)
    override fun prepareStagingCacheDir(deviceModelKey: String): File =
        AiAcceleratorPolicyStore.prepareStagingCacheDir(appContext, deviceModelKey)
    override fun promoteStagingCacheToProduction(deviceModelKey: String): Boolean =
        AiAcceleratorPolicyStore.promoteStagingCacheToProduction(appContext, deviceModelKey)
    override fun purgeAllGpuCaches() =
        AiAcceleratorPolicyStore.purgeAllGpuCaches(appContext)
}

private class AndroidProbeTelemetrySink(
    private val appContext: Context
) : ProbeTelemetrySink {
    override fun recordVerified(result: AiProbeResult, deviceModelKey: String) {
        BlackBoxRecorder.record(
            context = appContext,
            tag = BlackBoxRecorder.TAG_VISION_AI,
            actionName = "GPU_PROBE_VERIFIED",
            isSuccess = true,
            executionTimeMs = result.gpuMedianMs,
            metadata = "status=${result.status.name};gpuMs=${result.gpuMedianMs};xnnpackMs=${result.xnnpackMedianMs};maxDiff=${result.maxOutputDiff};key=$deviceModelKey"
        )
    }

    override fun recordFallback(result: AiProbeResult, deviceModelKey: String) {
        BlackBoxRecorder.record(
            context = appContext,
            tag = BlackBoxRecorder.TAG_VISION_AI,
            actionName = "GPU_PROBE_FALLBACK",
            isSuccess = true,
            executionTimeMs = result.xnnpackMedianMs,
            errorDetails = result.reason.name,
            metadata = "status=${result.status.name};gpuMs=${result.gpuMedianMs};xnnpackMs=${result.xnnpackMedianMs};details=${result.details};key=$deviceModelKey"
        )
    }

    override fun recordTimeout(timeoutMs: Long, knownPid: Int, deviceModelKey: String) {
        BlackBoxRecorder.record(
            context = appContext,
            tag = BlackBoxRecorder.TAG_VISION_AI,
            actionName = "GPU_PROBE_TIMEOUT",
            isSuccess = false,
            executionTimeMs = timeoutMs,
            errorDetails = AiProbeReason.GPU_PROBE_TIMEOUT.name,
            metadata = "pid=$knownPid;key=$deviceModelKey"
        )
    }

    override fun recordCrash(details: String, knownPid: Int, deviceModelKey: String) {
        BlackBoxRecorder.record(
            context = appContext,
            tag = BlackBoxRecorder.TAG_VISION_AI,
            actionName = "GPU_PROBE_CRASH",
            isSuccess = false,
            errorDetails = AiProbeReason.GPU_PROBE_CRASH.name,
            metadata = "pid=$knownPid;details=$details;key=$deviceModelKey"
        )
    }

    override fun recordTransientBindFailure(decision: AiAcceleratorDecision) {
        BlackBoxRecorder.record(
            context = appContext,
            tag = BlackBoxRecorder.TAG_VISION_AI,
            actionName = "GPU_PROBE_BIND_FAILED",
            isSuccess = false,
            errorDetails = decision.reason.name,
            metadata = "transientFailures=${decision.transientFailures};status=${decision.status.name};key=${decision.deviceModelKey}"
        )
    }
}

/**
 * Main-process coordinator for the isolated `:ai_probe` GPU compatibility benchmark.
 * Deduplicates concurrent requests, enforces a bind timeout (8s) + probe timeout (35s) for cold
 * OpenCL shader compilation, reaps wedged probe processes on timeout/crash, and atomically promotes
 * verified GPU shader caches into production.
 */
object AiAcceleratorProbeCoordinator {

    const val DEFAULT_BIND_TIMEOUT_MS = 8_000L
    const val DEFAULT_PROBE_TIMEOUT_MS = 35_000L

    private val engineLock = Any()

    @Volatile
    private var sharedEngine: ProbeCoordinatorEngine? = null

    private val probeIoExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "AiProbe-IO").apply {
                isDaemon = true
            }
        }
    }

    private val timeoutExecutor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "AiProbe-Timeout").apply {
                isDaemon = true
            }
        }
    }

    private val androidScheduler = ProbeScheduler { delayMs, task ->
        val future: ScheduledFuture<*> = timeoutExecutor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        ProbeScheduledHandle { future.cancel(false) }
    }

    /**
     * Triggers an isolated GPU probe if no permanent decision is stored for the current
     * device/model key and protection teardown is not active. Concurrent calls join the
     * active in-flight probe and receive the final [AiAcceleratorDecision] via [onComplete].
     */
    @JvmOverloads
    fun ensureProbedIfNeeded(
        context: Context,
        onComplete: ((AiAcceleratorDecision) -> Unit)? = null
    ) {
        val engine = getOrCreateEngine(context)
        probeIoExecutor.execute {
            engine.ensureProbedIfNeeded(onComplete)
        }
    }

    /**
     * Clears persisted GPU policy/caches and forces a fresh isolated probe on the next run
     * (or immediately via [ensureProbedIfNeeded]).
     */
    @JvmOverloads
    fun resetAndReprobe(
        context: Context,
        onComplete: ((AiAcceleratorDecision) -> Unit)? = null
    ) {
        val appContext = context.applicationContext ?: context
        val engine = getOrCreateEngine(appContext)
        probeIoExecutor.execute {
            engine.resetAndEnsureProbed(
                resetAction = { AiAcceleratorPolicyStore.resetForReprobe(appContext) },
                onComplete = onComplete
            )
        }
    }

    private fun getOrCreateEngine(context: Context): ProbeCoordinatorEngine {
        sharedEngine?.let { return it }
        return synchronized(engineLock) {
            sharedEngine ?: run {
                val appContext = context.applicationContext ?: context
                ProbeCoordinatorEngine(
                    policyStorage = AndroidProbePolicyStorage(appContext),
                    gateway = AiProbeProcessBridge(appContext, probeIoExecutor),
                    telemetry = AndroidProbeTelemetrySink(appContext),
                    scheduler = androidScheduler,
                    clock = ProbeClock {
                        runCatching { TrustedTimeProvider.currentTimeMillis(appContext) }
                            .getOrElse { System.currentTimeMillis() }
                    }
                ).also { sharedEngine = it }
            }
        }
    }
}
