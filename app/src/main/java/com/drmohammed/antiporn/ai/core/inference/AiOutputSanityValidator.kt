package com.drmohammed.antiporn.ai.core.inference

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Pure JVM-testable validator for GPU vs XNNPACK output equivalence, NaN/Inf detection,
 * deterministic probe input generation, and microsecond/millisecond speedup gating.
 */
object AiOutputSanityValidator {

    const val DEFAULT_MIN_SPEEDUP_RATIO = 0.85
    const val DEFAULT_MAX_OUTPUT_DELTA = 0.20f
    const val DEFAULT_MAX_CONFIDENCE_DELTA = 0.15f
    const val DEFAULT_MAX_BOX_RELATIVE_DELTA = 0.02f
    const val PIXEL_SPACE_MIN_BOX_TOLERANCE = 4.0f
    const val MEANINGFUL_DETECTION_CONFIDENCE_THRESHOLD = 0.15f
    private const val PIXEL_SPACE_COORDINATE_THRESHOLD = 2.0f

    private const val CONFIDENCE_CHANNEL_START = 4
    private const val CONFIDENCE_CHANNEL_END = 6

    private const val INPUT_BYTES =
        1 * HalalifyGenderDetector.MODEL_INPUT_SIZE * HalalifyGenderDetector.MODEL_INPUT_SIZE * HalalifyGenderDetector.MODEL_CHANNELS * 4

    data class OutputValidationResult(
        val isValid: Boolean,
        val hasNonFinite: Boolean,
        val maxAbsDelta: Float,
        val reason: String = "",
        val maxConfidenceDelta: Float = 0f
    )

    /**
     * Allocates a direct Float32 NHWC ByteBuffer (`[1, 416, 416, 3]`) populated with a
     * deterministic non-blank RGB gradient + checkerboard pattern in `[0f, 1f]` so GPU
     * convolution, activation, and detection layers are genuinely exercised during probing.
     */
    fun createDeterministicTestInputBuffer(): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(INPUT_BYTES).order(ByteOrder.nativeOrder())
        val floatView = buffer.asFloatBuffer()
        val size = HalalifyGenderDetector.MODEL_INPUT_SIZE
        val maxCoord = (size - 1).toFloat()

        for (y in 0 until size) {
            val ny = y.toFloat() / maxCoord
            for (x in 0 until size) {
                val nx = x.toFloat() / maxCoord
                val checker = if (((x / 16) + (y / 16)) % 2 == 0) 0.25f else 0.75f
                val r = (nx * 0.7f + checker * 0.3f).coerceIn(0f, 1f)
                val g = (ny * 0.7f + (1f - checker) * 0.3f).coerceIn(0f, 1f)
                val b = (((nx + ny) * 0.5f) * 0.6f + checker * 0.4f).coerceIn(0f, 1f)
                floatView.put(r)
                floatView.put(g)
                floatView.put(b)
            }
        }
        buffer.rewind()
        return buffer
    }

    /**
     * Validates that [candidateOutput] (e.g., GPU) has the same shape as [referenceOutput] (XNNPACK),
     * contains zero NaN/Infinite elements, is non-degenerate (not all zeros), satisfies
     * [maxConfidenceDelta] on YOLO class confidence channels `4..6`, and satisfies scale-aware
     * FP16-safe tolerance on box coordinate channels `0..3` (supporting both normalized `[0..1]`
     * and pixel-space `[0..832]` coordinates where IEEE-754 FP16 1 ULP reaches `0.25–0.50`).
     */
    @JvmOverloads
    fun validateOutput(
        referenceOutput: Array<Array<FloatArray>>,
        candidateOutput: Array<Array<FloatArray>>,
        maxDelta: Float = DEFAULT_MAX_OUTPUT_DELTA,
        maxConfidenceDelta: Float = DEFAULT_MAX_CONFIDENCE_DELTA,
        maxBoxRelativeDelta: Float = DEFAULT_MAX_BOX_RELATIVE_DELTA
    ): OutputValidationResult {
        if (referenceOutput.isEmpty() || referenceOutput.size != candidateOutput.size) {
            return OutputValidationResult(
                isValid = false,
                hasNonFinite = false,
                maxAbsDelta = Float.POSITIVE_INFINITY,
                reason = "Batch dimension mismatch or empty output"
            )
        }
        if (!maxDelta.isFinite() || maxDelta < 0f ||
            !maxConfidenceDelta.isFinite() || maxConfidenceDelta < 0f ||
            !maxBoxRelativeDelta.isFinite() || maxBoxRelativeDelta < 0f
        ) {
            return OutputValidationResult(
                isValid = false,
                hasNonFinite = false,
                maxAbsDelta = Float.POSITIVE_INFINITY,
                reason = "Invalid delta thresholds: maxDelta=$maxDelta, maxConfidenceDelta=$maxConfidenceDelta, maxBoxRelativeDelta=$maxBoxRelativeDelta"
            )
        }

        val effectiveConfidenceLimit = minOf(maxDelta, maxConfidenceDelta)

        // First validate shape, finiteness, non-zero activity, and detect coordinate scale (normalized vs pixel space).
        var maxRefBoxAbs = 0f
        var refMaxAbs = 0f
        var candMaxAbs = 0f

        for (b in referenceOutput.indices) {
            val refBatch = referenceOutput[b]
            val candBatch = candidateOutput[b]
            if (refBatch.isEmpty() || refBatch.size != candBatch.size) {
                return OutputValidationResult(
                    isValid = false,
                    hasNonFinite = false,
                    maxAbsDelta = Float.POSITIVE_INFINITY,
                    reason = "Channel dimension mismatch at batch $b"
                )
            }
            for (ch in refBatch.indices) {
                val refChannel = refBatch[ch]
                val candChannel = candBatch[ch]
                if (refChannel.isEmpty() || refChannel.size != candChannel.size) {
                    return OutputValidationResult(
                        isValid = false,
                        hasNonFinite = false,
                        maxAbsDelta = Float.POSITIVE_INFINITY,
                        reason = "Candidate count mismatch at [$b][$ch]"
                    )
                }
                val isBoxChannel = ch !in CONFIDENCE_CHANNEL_START..CONFIDENCE_CHANNEL_END
                for (i in refChannel.indices) {
                    val refVal = refChannel[i]
                    val candVal = candChannel[i]
                    if (!refVal.isFinite() || !candVal.isFinite()) {
                        return OutputValidationResult(
                            isValid = false,
                            hasNonFinite = true,
                            maxAbsDelta = Float.POSITIVE_INFINITY,
                            reason = "Non-finite tensor value at [$b][$ch][$i]"
                        )
                    }
                    val absRef = abs(refVal)
                    val absCand = abs(candVal)
                    if (absRef > refMaxAbs) refMaxAbs = absRef
                    if (absCand > candMaxAbs) candMaxAbs = absCand
                    if (isBoxChannel && absRef > maxRefBoxAbs) {
                        maxRefBoxAbs = absRef
                    }
                }
            }
        }

        if (refMaxAbs == 0f || candMaxAbs == 0f) {
            return OutputValidationResult(
                isValid = false,
                hasNonFinite = false,
                maxAbsDelta = if (refMaxAbs == 0f && candMaxAbs == 0f) 0f else maxOf(refMaxAbs, candMaxAbs),
                reason = "Degenerate all-zero output tensor (refMaxAbs=$refMaxAbs, candMaxAbs=$candMaxAbs)"
            )
        }

        val isPixelSpaceBoxes = maxRefBoxAbs > PIXEL_SPACE_COORDINATE_THRESHOLD
        val baseBoxFloor = if (isPixelSpaceBoxes) maxOf(maxDelta, PIXEL_SPACE_MIN_BOX_TOLERANCE) else maxDelta

        var maxAbsDelta = 0f
        var maxObservedConfidenceDelta = 0f
        var worstBoxDelta = 0f
        var worstBoxLimit = 0f

        for (b in referenceOutput.indices) {
            val refBatch = referenceOutput[b]
            val candBatch = candidateOutput[b]
            val hasFullConfidenceChannels = refBatch.size > CONFIDENCE_CHANNEL_END
            val numCandidates = refBatch[0].size

            for (i in 0 until numCandidates) {
                var maxAnchorConfidence = 0f
                if (hasFullConfidenceChannels) {
                    for (confCh in CONFIDENCE_CHANNEL_START..CONFIDENCE_CHANNEL_END) {
                        val refConf = refBatch[confCh][i]
                        val candConf = candBatch[confCh][i]
                        val absRefConf = abs(refConf)
                        val absCandConf = abs(candConf)
                        if (absRefConf > maxAnchorConfidence) maxAnchorConfidence = absRefConf
                        if (absCandConf > maxAnchorConfidence) maxAnchorConfidence = absCandConf
                    }
                }
                val isMeaningfulAnchor = !hasFullConfidenceChannels ||
                    maxAnchorConfidence >= MEANINGFUL_DETECTION_CONFIDENCE_THRESHOLD

                for (ch in refBatch.indices) {
                    val refVal = refBatch[ch][i]
                    val candVal = candBatch[ch][i]
                    val delta = abs(candVal - refVal)
                    val isConfidenceChannel = ch in CONFIDENCE_CHANNEL_START..CONFIDENCE_CHANNEL_END

                    if (isConfidenceChannel) {
                        if (delta > maxAbsDelta) {
                            maxAbsDelta = delta
                        }
                        if (delta > maxObservedConfidenceDelta) {
                            maxObservedConfidenceDelta = delta
                        }
                    } else if (isMeaningfulAnchor) {
                        if (delta > maxAbsDelta) {
                            maxAbsDelta = delta
                        }
                        val boxLimit = if (isPixelSpaceBoxes) {
                            maxOf(baseBoxFloor, abs(refVal) * maxBoxRelativeDelta)
                        } else {
                            maxDelta
                        }
                        if (delta > boxLimit && delta > worstBoxDelta) {
                            worstBoxDelta = delta
                            worstBoxLimit = boxLimit
                        }
                    }
                }
            }
        }

        if (maxObservedConfidenceDelta > effectiveConfidenceLimit) {
            return OutputValidationResult(
                isValid = false,
                hasNonFinite = false,
                maxAbsDelta = maxAbsDelta,
                reason = "Class confidence delta $maxObservedConfidenceDelta exceeds limit $effectiveConfidenceLimit",
                maxConfidenceDelta = maxObservedConfidenceDelta
            )
        }

        if (worstBoxDelta > 0f) {
            return OutputValidationResult(
                isValid = false,
                hasNonFinite = false,
                maxAbsDelta = maxAbsDelta,
                reason = "Box output delta $worstBoxDelta exceeds limit $worstBoxLimit",
                maxConfidenceDelta = maxObservedConfidenceDelta
            )
        }

        return OutputValidationResult(
            isValid = true,
            hasNonFinite = false,
            maxAbsDelta = maxAbsDelta,
            reason = "OK",
            maxConfidenceDelta = maxObservedConfidenceDelta
        )
    }

    /**
     * Returns true when GPU median latency (in microseconds) beats XNNPACK by at least the required
     * speedup ratio (`gpuMedianUs <= xnnpackMedianUs * speedupRatio`).
     * Rejects zero/negative timings so sub-millisecond truncation or stubbed runs never mis-gate.
     */
    @JvmOverloads
    fun isGpuMeaningfullyFasterMicros(
        gpuMedianUs: Long,
        xnnpackMedianUs: Long,
        speedupRatio: Double = DEFAULT_MIN_SPEEDUP_RATIO
    ): Boolean {
        if (gpuMedianUs <= 0L || xnnpackMedianUs <= 0L) return false
        if (!speedupRatio.isFinite() || speedupRatio <= 0.0) return false
        return gpuMedianUs.toDouble() <= (xnnpackMedianUs.toDouble() * speedupRatio)
    }

    /**
     * Returns true when GPU median latency (in milliseconds) beats XNNPACK by at least the required
     * speedup ratio (`gpuMedianMs <= xnnpackMedianMs * speedupRatio`).
     */
    @JvmOverloads
    fun isGpuMeaningfullyFaster(
        gpuMedianMs: Long,
        xnnpackMedianMs: Long,
        speedupRatio: Double = DEFAULT_MIN_SPEEDUP_RATIO
    ): Boolean {
        if (gpuMedianMs <= 0L || xnnpackMedianMs <= 0L) return false
        if (!speedupRatio.isFinite() || speedupRatio <= 0.0) return false
        return gpuMedianMs.toDouble() <= (xnnpackMedianMs.toDouble() * speedupRatio)
    }
}
