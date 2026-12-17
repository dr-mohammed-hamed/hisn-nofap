package com.drmohammed.antiporn.ai.service

import com.drmohammed.antiporn.ai.core.inference.AiBackendMode
import com.drmohammed.antiporn.ai.core.inference.AiOutputSanityValidator
import com.drmohammed.antiporn.ai.core.inference.AiProbeReason
import com.drmohammed.antiporn.ai.core.inference.AiProbeResult
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import java.nio.ByteBuffer

internal sealed interface ProbeGpuSupportCheck {
    data object Supported : ProbeGpuSupportCheck
    data object Unsupported : ProbeGpuSupportCheck
    data class Error(val details: String) : ProbeGpuSupportCheck
}

internal sealed interface ProbeBackendRunOutcome {
    data class Success(val medianMicros: Long) : ProbeBackendRunOutcome
    data class Failure(val details: String) : ProbeBackendRunOutcome
}

internal interface ProbeBackendRunner {
    fun checkGpuSupported(): ProbeGpuSupportCheck
    fun runBackendBenchmark(
        backendMode: AiBackendMode,
        stagingCacheDir: String?,
        modelToken: String?,
        inputBuffer: ByteBuffer,
        outputBuffer: Array<Array<FloatArray>>
    ): ProbeBackendRunOutcome

    fun cleanStagingDir(stagingCacheDir: String?)
}

/**
 * Pure JVM-testable execution engine driving the isolated GPU probe pipeline:
 * XNNPACK baseline -> GPU hardware support check -> GPU_FP16 -> optional GPU_FP32 fallback,
 * with NaN output-buffer poisoning, microsecond speedup gating, and full failure diagnostics.
 */
internal class AiProbeExecutionEngine(
    private val runner: ProbeBackendRunner,
    private val outputChannels: Int = HalalifyGenderDetector.OUTPUT_CHANNELS,
    private val numCandidates: Int = HalalifyGenderDetector.NUM_CANDIDATES
) {

    fun executeProbe(deviceModelKey: String, stagingCacheDir: String?): AiProbeResult {
        val inputBuffer = AiOutputSanityValidator.createDeterministicTestInputBuffer()
        val refOutput = allocateOutputTensor()
        val candOutput = allocateOutputTensor()

        // Step A: XNNPACK CPU baseline (1 warmup + 3 timed runs in microseconds)
        val xnnpackOutcome = runner.runBackendBenchmark(
            backendMode = AiBackendMode.XNNPACK_ONLY,
            stagingCacheDir = null,
            modelToken = null,
            inputBuffer = inputBuffer,
            outputBuffer = refOutput
        )
        val xnnpackMedianUs = when (xnnpackOutcome) {
            is ProbeBackendRunOutcome.Success -> xnnpackOutcome.medianMicros
            is ProbeBackendRunOutcome.Failure -> {
                return AiProbeResult(
                    status = AiProbeStatus.XNNPACK_ONLY,
                    reason = AiProbeReason.PROBE_BASELINE_FAILED,
                    details = "XNNPACK baseline failed: ${xnnpackOutcome.details}"
                )
            }
        }
        val xnnpackMedianMs = microsToRoundedMs(xnnpackMedianUs)

        // Step B: Hardware GPU delegate support check (distinguish unsupported vs JNI/packaging errors)
        when (val support = runner.checkGpuSupported()) {
            ProbeGpuSupportCheck.Supported -> Unit
            ProbeGpuSupportCheck.Unsupported -> {
                return AiProbeResult(
                    status = AiProbeStatus.XNNPACK_ONLY,
                    reason = AiProbeReason.GPU_UNSUPPORTED,
                    xnnpackMedianMs = xnnpackMedianMs,
                    details = "CompatibilityList reports GPU delegate unsupported on this device"
                )
            }
            is ProbeGpuSupportCheck.Error -> {
                return AiProbeResult(
                    status = AiProbeStatus.XNNPACK_ONLY,
                    reason = AiProbeReason.GPU_INIT_ERROR,
                    xnnpackMedianMs = xnnpackMedianMs,
                    details = "GPU support check error: ${support.details}"
                )
            }
        }

        // Step C: Try GPU_FP16 first; only try GPU_FP32 if FP16 fails validation or throws init/inference error
        val modelToken = deviceModelKey.ifBlank { null }
        val fp16Outcome = tryGpuBackend(
            backendMode = AiBackendMode.GPU_FP16,
            verifiedStatus = AiProbeStatus.GPU_FP16_VERIFIED,
            verifiedReason = AiProbeReason.GPU_VERIFIED_FP16,
            stagingCacheDir = stagingCacheDir,
            modelToken = modelToken,
            inputBuffer = inputBuffer,
            refOutput = refOutput,
            candOutput = candOutput,
            xnnpackMedianUs = xnnpackMedianUs,
            xnnpackMedianMs = xnnpackMedianMs
        )
        val fp16Failure = when (fp16Outcome) {
            is GpuAttemptOutcome.Success -> return fp16Outcome.result
            is GpuAttemptOutcome.SlowerThanXnnpack -> {
                runner.cleanStagingDir(stagingCacheDir)
                return fp16Outcome.result
            }
            is GpuAttemptOutcome.Failed -> {
                runner.cleanStagingDir(stagingCacheDir)
                fp16Outcome
            }
        }

        // Step D: Fallback to strict FP32 GPU
        val fp32Outcome = tryGpuBackend(
            backendMode = AiBackendMode.GPU_FP32,
            verifiedStatus = AiProbeStatus.GPU_FP32_VERIFIED,
            verifiedReason = AiProbeReason.GPU_VERIFIED_FP32,
            stagingCacheDir = stagingCacheDir,
            modelToken = modelToken,
            inputBuffer = inputBuffer,
            refOutput = refOutput,
            candOutput = candOutput,
            xnnpackMedianUs = xnnpackMedianUs,
            xnnpackMedianMs = xnnpackMedianMs
        )
        return when (fp32Outcome) {
            is GpuAttemptOutcome.Success -> fp32Outcome.result
            is GpuAttemptOutcome.SlowerThanXnnpack -> {
                runner.cleanStagingDir(stagingCacheDir)
                fp32Outcome.result
            }
            is GpuAttemptOutcome.Failed -> {
                runner.cleanStagingDir(stagingCacheDir)
                val combinedDetails = "FP16=[${fp16Failure.details}]; FP32=[${fp32Outcome.details}]"
                val reportedGpuMs = if (fp32Outcome.gpuMedianMs > 0L) fp32Outcome.gpuMedianMs else fp16Failure.gpuMedianMs
                val reportedMaxDiff = if (fp32Outcome.maxDiff > 0f) fp32Outcome.maxDiff else fp16Failure.maxDiff
                AiProbeResult(
                    status = AiProbeStatus.XNNPACK_ONLY,
                    reason = fp32Outcome.reason,
                    gpuMedianMs = reportedGpuMs,
                    xnnpackMedianMs = xnnpackMedianMs,
                    maxOutputDiff = reportedMaxDiff,
                    details = combinedDetails
                )
            }
        }
    }

    private fun tryGpuBackend(
        backendMode: AiBackendMode,
        verifiedStatus: AiProbeStatus,
        verifiedReason: AiProbeReason,
        stagingCacheDir: String?,
        modelToken: String?,
        inputBuffer: ByteBuffer,
        refOutput: Array<Array<FloatArray>>,
        candOutput: Array<Array<FloatArray>>,
        xnnpackMedianUs: Long,
        xnnpackMedianMs: Long
    ): GpuAttemptOutcome {
        // Poison candidate buffer before each attempt so stale/unwritten outputs always fail sanity validation.
        fillTensorWithNaN(candOutput)

        val runOutcome = runner.runBackendBenchmark(
            backendMode = backendMode,
            stagingCacheDir = stagingCacheDir,
            modelToken = modelToken,
            inputBuffer = inputBuffer,
            outputBuffer = candOutput
        )
        val gpuMedianUs = when (runOutcome) {
            is ProbeBackendRunOutcome.Success -> runOutcome.medianMicros
            is ProbeBackendRunOutcome.Failure -> {
                return GpuAttemptOutcome.Failed(
                    reason = AiProbeReason.GPU_INIT_ERROR,
                    gpuMedianMs = 0L,
                    maxDiff = 0f,
                    details = "$backendMode failed: ${runOutcome.details}"
                )
            }
        }
        val gpuMedianMs = microsToRoundedMs(gpuMedianUs)

        val validation = AiOutputSanityValidator.validateOutput(refOutput, candOutput)
        if (!validation.isValid) {
            return GpuAttemptOutcome.Failed(
                reason = AiProbeReason.GPU_OUTPUT_MISMATCH,
                gpuMedianMs = gpuMedianMs,
                maxDiff = validation.maxAbsDelta,
                details = "$backendMode output mismatch: ${validation.reason}"
            )
        }

        if (!AiOutputSanityValidator.isGpuMeaningfullyFasterMicros(gpuMedianUs, xnnpackMedianUs)) {
            return GpuAttemptOutcome.SlowerThanXnnpack(
                AiProbeResult(
                    status = AiProbeStatus.XNNPACK_ONLY,
                    reason = AiProbeReason.GPU_SLOWER_THAN_XNNPACK,
                    gpuMedianMs = gpuMedianMs,
                    xnnpackMedianMs = xnnpackMedianMs,
                    maxOutputDiff = validation.maxAbsDelta,
                    details = "$backendMode valid but slower than XNNPACK (gpu=${gpuMedianUs}us/${gpuMedianMs}ms, xnnpack=${xnnpackMedianUs}us/${xnnpackMedianMs}ms)"
                )
            )
        }

        return GpuAttemptOutcome.Success(
            AiProbeResult(
                status = verifiedStatus,
                reason = verifiedReason,
                gpuMedianMs = gpuMedianMs,
                xnnpackMedianMs = xnnpackMedianMs,
                maxOutputDiff = validation.maxAbsDelta,
                details = "$backendMode verified (gpu=${gpuMedianUs}us/${gpuMedianMs}ms, xnnpack=${xnnpackMedianUs}us/${xnnpackMedianMs}ms)"
            )
        )
    }

    private fun allocateOutputTensor(): Array<Array<FloatArray>> = Array(1) {
        Array(outputChannels) {
            FloatArray(numCandidates)
        }
    }

    private sealed interface GpuAttemptOutcome {
        data class Success(val result: AiProbeResult) : GpuAttemptOutcome
        data class SlowerThanXnnpack(val result: AiProbeResult) : GpuAttemptOutcome
        data class Failed(
            val reason: AiProbeReason,
            val gpuMedianMs: Long,
            val maxDiff: Float,
            val details: String
        ) : GpuAttemptOutcome
    }

    companion object {
        internal fun fillTensorWithNaN(tensor: Array<Array<FloatArray>>) {
            for (batch in tensor) {
                for (channel in batch) {
                    channel.fill(Float.NaN)
                }
            }
        }

        internal fun microsToRoundedMs(micros: Long): Long {
            if (micros <= 0L) return 0L
            return ((micros + 500L) / 1_000L).coerceAtLeast(1L)
        }

        internal fun computeMedian(samples: LongArray): Long {
            require(samples.isNotEmpty()) { "samples must not be empty" }
            val sorted = samples.sortedArray()
            return sorted[sorted.size / 2]
        }

        internal fun encodeResultMap(result: AiProbeResult): Map<String, Any> = mapOf(
            AiAcceleratorProbeService.EXTRA_STATUS to result.status.name,
            AiAcceleratorProbeService.EXTRA_REASON to result.reason.name,
            AiAcceleratorProbeService.EXTRA_GPU_MEDIAN_MS to result.gpuMedianMs,
            AiAcceleratorProbeService.EXTRA_XNNPACK_MEDIAN_MS to result.xnnpackMedianMs,
            AiAcceleratorProbeService.EXTRA_MAX_OUTPUT_DIFF to result.maxOutputDiff,
            AiAcceleratorProbeService.EXTRA_DETAILS to result.details
        )

        internal fun decodeResultMap(values: Map<String, Any?>?): AiProbeResult {
            if (values == null) {
                return AiProbeResult(
                    status = AiProbeStatus.XNNPACK_ONLY,
                    reason = AiProbeReason.GPU_PROBE_CRASH,
                    details = "Missing probe result bundle"
                )
            }
            val status = parseEnum(values[AiAcceleratorProbeService.EXTRA_STATUS] as? String, AiProbeStatus.XNNPACK_ONLY)
            val reason = parseEnum(values[AiAcceleratorProbeService.EXTRA_REASON] as? String, AiProbeReason.GPU_INIT_ERROR)
            val gpuMs = (values[AiAcceleratorProbeService.EXTRA_GPU_MEDIAN_MS] as? Number)?.toLong() ?: 0L
            val xnnMs = (values[AiAcceleratorProbeService.EXTRA_XNNPACK_MEDIAN_MS] as? Number)?.toLong() ?: 0L
            val maxDiff = (values[AiAcceleratorProbeService.EXTRA_MAX_OUTPUT_DIFF] as? Number)?.toFloat() ?: 0f
            val details = (values[AiAcceleratorProbeService.EXTRA_DETAILS] as? String).orEmpty()
            return AiProbeResult(
                status = status,
                reason = reason,
                gpuMedianMs = gpuMs,
                xnnpackMedianMs = xnnMs,
                maxOutputDiff = maxDiff,
                details = details
            )
        }

        private inline fun <reified T : Enum<T>> parseEnum(raw: String?, fallback: T): T {
            if (raw.isNullOrBlank()) return fallback
            return enumValues<T>().firstOrNull { it.name == raw } ?: fallback
        }
    }
}
