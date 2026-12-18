package com.drmohammed.antiporn.ai.service

import com.drmohammed.antiporn.ai.core.inference.AiBackendMode
import com.drmohammed.antiporn.ai.core.inference.AiProbeReason
import com.drmohammed.antiporn.ai.core.inference.AiProbeResult
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class AiProbeExecutionEngineTest {

    private class FakeBackendRunner : ProbeBackendRunner {
        var supportCheck: ProbeGpuSupportCheck = ProbeGpuSupportCheck.Supported
        val invokedModes = mutableListOf<AiBackendMode>()
        var cleanCount = 0
        var sawNaNPoisonOnFp32 = false
        private fun zeroTensor(out: Array<Array<FloatArray>>) {
            for (batch in out) {
                for (ch in batch) {
                    ch.fill(0f)
                }
            }
        }

        var xnnpackBehavior: (Array<Array<FloatArray>>) -> ProbeBackendRunOutcome = { out ->
            zeroTensor(out)
            out[0][0][0] = 200f
            out[0][4][0] = 0.85f
            ProbeBackendRunOutcome.Success(medianMicros = 30_000L)
        }
        var fp16Behavior: (Array<Array<FloatArray>>) -> ProbeBackendRunOutcome = { out ->
            zeroTensor(out)
            out[0][0][0] = 200.5f
            out[0][4][0] = 0.84f
            ProbeBackendRunOutcome.Success(medianMicros = 12_000L)
        }
        var fp32Behavior: (Array<Array<FloatArray>>) -> ProbeBackendRunOutcome = { out ->
            zeroTensor(out)
            out[0][0][0] = 200.1f
            out[0][4][0] = 0.85f
            ProbeBackendRunOutcome.Success(medianMicros = 18_000L)
        }

        override fun checkGpuSupported(): ProbeGpuSupportCheck = supportCheck

        override fun runBackendBenchmark(
            backendMode: AiBackendMode,
            stagingCacheDir: String?,
            modelToken: String?,
            inputBuffer: ByteBuffer,
            outputBuffer: Array<Array<FloatArray>>
        ): ProbeBackendRunOutcome {
            invokedModes.add(backendMode)
            if (backendMode == AiBackendMode.GPU_FP32) {
                sawNaNPoisonOnFp32 = outputBuffer[0][0][0].isNaN()
            }
            return when (backendMode) {
                AiBackendMode.XNNPACK_ONLY -> xnnpackBehavior(outputBuffer)
                AiBackendMode.GPU_FP16 -> fp16Behavior(outputBuffer)
                AiBackendMode.GPU_FP32 -> fp32Behavior(outputBuffer)
            }
        }

        override fun cleanStagingDir(stagingCacheDir: String?) {
            cleanCount++
        }
    }

    @Test
    fun testExecuteProbe_fp16VerifiedFastAndAccurate_skipsFp32AndKeepsStaging() {
        val runner = FakeBackendRunner()
        val engine = AiProbeExecutionEngine(runner, outputChannels = 7, numCandidates = 16)

        val result = engine.executeProbe("key_1", "/tmp/staging")
        assertEquals(AiProbeStatus.GPU_FP16_VERIFIED, result.status)
        assertEquals(AiProbeReason.GPU_VERIFIED_FP16, result.reason)
        assertEquals(12L, result.gpuMedianMs)
        assertEquals(30L, result.xnnpackMedianMs)
        assertEquals(listOf(AiBackendMode.XNNPACK_ONLY, AiBackendMode.GPU_FP16), runner.invokedModes)
        assertEquals(0, runner.cleanCount)
    }

    @Test
    fun testExecuteProbe_fp16Mismatch_cleansStagingPoisonsBufferAndFallsBackToFp32() {
        val runner = FakeBackendRunner().apply {
            fp16Behavior = { out ->
                for (b in out) for (c in b) c.fill(0f)
                out[0][0][0] = 200f
                out[0][4][0] = 0.10f // delta 0.75 > 0.15 confidence limit
                ProbeBackendRunOutcome.Success(medianMicros = 10_000L)
            }
        }
        val engine = AiProbeExecutionEngine(runner, outputChannels = 7, numCandidates = 16)

        val result = engine.executeProbe("key_2", "/tmp/staging")
        assertEquals(AiProbeStatus.GPU_FP32_VERIFIED, result.status)
        assertEquals(AiProbeReason.GPU_VERIFIED_FP32, result.reason)
        assertTrue("Candidate tensor must be poisoned with NaN before FP32 run", runner.sawNaNPoisonOnFp32)
        assertEquals(1, runner.cleanCount)
        assertEquals(listOf(AiBackendMode.XNNPACK_ONLY, AiBackendMode.GPU_FP16, AiBackendMode.GPU_FP32), runner.invokedModes)
    }

    @Test
    fun testExecuteProbe_fp16ValidButSlower_returnsSlowerWithoutTryingFp32() {
        val runner = FakeBackendRunner().apply {
            fp16Behavior = { out ->
                for (b in out) for (c in b) c.fill(0f)
                out[0][0][0] = 200f
                out[0][4][0] = 0.85f
                ProbeBackendRunOutcome.Success(medianMicros = 28_000L) // > 30_000 * 0.85
            }
        }
        val engine = AiProbeExecutionEngine(runner, outputChannels = 7, numCandidates = 16)

        val result = engine.executeProbe("key_3", "/tmp/staging")
        assertEquals(AiProbeStatus.XNNPACK_ONLY, result.status)
        assertEquals(AiProbeReason.GPU_SLOWER_THAN_XNNPACK, result.reason)
        assertEquals(28L, result.gpuMedianMs)
        assertEquals(30L, result.xnnpackMedianMs)
        assertEquals(1, runner.cleanCount)
        assertEquals(listOf(AiBackendMode.XNNPACK_ONLY, AiBackendMode.GPU_FP16), runner.invokedModes)
    }

    @Test
    fun testExecuteProbe_xnnpackBaselineFailure_returnsTransientBaselineReason() {
        val runner = FakeBackendRunner().apply {
            xnnpackBehavior = { ProbeBackendRunOutcome.Failure("OOM allocating CPU interpreter") }
        }
        val engine = AiProbeExecutionEngine(runner, outputChannels = 7, numCandidates = 16)

        val result = engine.executeProbe("key_4", "/tmp/staging")
        assertEquals(AiProbeStatus.XNNPACK_ONLY, result.status)
        assertEquals(AiProbeReason.PROBE_BASELINE_FAILED, result.reason)
        assertEquals(listOf(AiBackendMode.XNNPACK_ONLY), runner.invokedModes)
    }

    @Test
    fun testExecuteProbe_distinguishesGpuUnsupportedVsSupportCheckError() {
        val unsupportedRunner = FakeBackendRunner().apply {
            supportCheck = ProbeGpuSupportCheck.Unsupported
        }
        val unsupportedResult = AiProbeExecutionEngine(unsupportedRunner, 7, 16).executeProbe("k", "/tmp/s")
        assertEquals(AiProbeReason.GPU_UNSUPPORTED, unsupportedResult.reason)

        val errorRunner = FakeBackendRunner().apply {
            supportCheck = ProbeGpuSupportCheck.Error("UnsatisfiedLinkError")
        }
        val errorResult = AiProbeExecutionEngine(errorRunner, 7, 16).executeProbe("k", "/tmp/s")
        assertEquals(AiProbeReason.GPU_INIT_ERROR, errorResult.reason)
        assertTrue(errorResult.details.contains("UnsatisfiedLinkError"))
    }

    @Test
    fun testExecuteProbe_bothFp16AndFp32Fail_preservesGpuMedianAndCombinedDetails() {
        val runner = FakeBackendRunner().apply {
            fp16Behavior = { out ->
                for (b in out) for (c in b) c.fill(0f)
                out[0][0][0] = 200f
                out[0][4][0] = 0.05f // mismatch
                ProbeBackendRunOutcome.Success(medianMicros = 11_000L)
            }
            fp32Behavior = { ProbeBackendRunOutcome.Failure("Shader compile error") }
        }
        val engine = AiProbeExecutionEngine(runner, outputChannels = 7, numCandidates = 16)

        val result = engine.executeProbe("key_5", "/tmp/staging")
        assertEquals(AiProbeStatus.XNNPACK_ONLY, result.status)
        assertEquals(AiProbeReason.GPU_INIT_ERROR, result.reason)
        assertEquals(11L, result.gpuMedianMs)
        assertTrue(result.details.contains("FP16=["))
        assertTrue(result.details.contains("FP32=["))
        assertEquals(2, runner.cleanCount)
    }

    @Test
    fun testResultMapCodec_roundTripsAndHandlesNullOrCorruptValues() {
        val original = AiProbeResult(
            status = AiProbeStatus.GPU_FP16_VERIFIED,
            reason = AiProbeReason.GPU_VERIFIED_FP16,
            gpuMedianMs = 14L,
            xnnpackMedianMs = 42L,
            maxOutputDiff = 0.03f,
            details = "verified"
        )
        val encoded = AiProbeExecutionEngine.encodeResultMap(original)
        assertEquals(original, AiProbeExecutionEngine.decodeResultMap(encoded))

        val missing = AiProbeExecutionEngine.decodeResultMap(null)
        assertEquals(AiProbeStatus.XNNPACK_ONLY, missing.status)
        assertEquals(AiProbeReason.GPU_PROBE_CRASH, missing.reason)

        val corrupt = AiProbeExecutionEngine.decodeResultMap(
            mapOf(
                AiAcceleratorProbeService.EXTRA_STATUS to "FUTURE_ENUM",
                AiAcceleratorProbeService.EXTRA_REASON to "UNKNOWN_REASON"
            )
        )
        assertEquals(AiProbeStatus.XNNPACK_ONLY, corrupt.status)
        assertEquals(AiProbeReason.GPU_INIT_ERROR, corrupt.reason)
    }

    @Test
    fun testExecuteProbe_unwrittenGpuBufferRemainsNaNAndFailsValidation() {
        val runner = FakeBackendRunner().apply {
            // Simulate a broken GPU driver returning success without writing outputBuffer
            fp16Behavior = { ProbeBackendRunOutcome.Success(medianMicros = 8_000L) }
            fp32Behavior = { ProbeBackendRunOutcome.Success(medianMicros = 9_000L) }
        }
        val engine = AiProbeExecutionEngine(runner, outputChannels = 7, numCandidates = 16)

        val result = engine.executeProbe("key_nan", "/tmp/staging")
        assertEquals(AiProbeStatus.XNNPACK_ONLY, result.status)
        assertEquals(AiProbeReason.GPU_OUTPUT_MISMATCH, result.reason)
    }

    @Test
    fun testExecuteProbe_skipsFp32WhenElapsedExceedsBudgetAfterFp16Failure() {
        var fakeNanoTime = 0L
        val runner = FakeBackendRunner().apply {
            fp16Behavior = {
                fakeNanoTime += 23_000_000_000L // 23s cold OpenCL compilation failure
                ProbeBackendRunOutcome.Failure("Cold compile timed out")
            }
        }
        val engine = AiProbeExecutionEngine(
            runner = runner,
            outputChannels = 7,
            numCandidates = 16,
            nanoTimeProvider = { fakeNanoTime }
        )

        val result = engine.executeProbe("key_budget", "/tmp/staging")
        assertEquals(AiProbeStatus.XNNPACK_ONLY, result.status)
        assertEquals(AiProbeReason.GPU_INIT_ERROR, result.reason)
        assertEquals(listOf(AiBackendMode.XNNPACK_ONLY, AiBackendMode.GPU_FP16), runner.invokedModes)
        assertTrue(result.details.contains("SKIPPED_BUDGET_EXCEEDED"))
    }
}
