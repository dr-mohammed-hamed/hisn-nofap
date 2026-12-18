package com.drmohammed.antiporn.ai.core.inference

/**
 * Policy/probe schema version bumped whenever probe heuristics or cache semantics change
 * so stale `XNNPACK_ONLY` locks (e.g. legacy `GPU_PROBE_TIMEOUT`) re-probe cleanly once.
 */
const val PROBE_POLICY_VERSION = 2

/**
 * Execution backend preference for [HalalifyGenderDetector].
 */
enum class AiBackendMode {
    /** Hardware-accelerated LiteRT GPU delegate with FP16 precision loss allowed. */
    GPU_FP16,

    /** Hardware-accelerated LiteRT GPU delegate with strict FP32 precision. */
    GPU_FP32,

    /** Pure CPU execution via LiteRT XNNPACK delegate. */
    XNNPACK_ONLY
}

/**
 * Persistent verification state produced by the isolated GPU compatibility probe.
 */
enum class AiProbeStatus {
    UNKNOWN,
    PROBING,
    GPU_FP16_VERIFIED,
    GPU_FP32_VERIFIED,
    XNNPACK_ONLY
}

/**
 * Detailed outcome or failure reason recorded alongside an [AiAcceleratorDecision].
 */
enum class AiProbeReason {
    NONE,
    GPU_UNSUPPORTED,
    GPU_VERIFIED_FP16,
    GPU_VERIFIED_FP32,
    GPU_PROBE_TIMEOUT,
    GPU_PROBE_CRASH,
    GPU_INIT_ERROR,
    GPU_OUTPUT_MISMATCH,
    GPU_SLOWER_THAN_XNNPACK,
    GPU_RUNTIME_CRASH_LATCH,
    GPU_RUNTIME_HANG,
    TRANSIENT_BIND_FAILED,
    PROBE_BASELINE_FAILED
}

/**
 * Persisted accelerator policy decision bound to a specific device OS fingerprint and model binary.
 */
data class AiAcceleratorDecision(
    val status: AiProbeStatus,
    val reason: AiProbeReason,
    val deviceModelKey: String,
    val gpuMedianMs: Long = 0L,
    val xnnpackMedianMs: Long = 0L,
    val transientFailures: Int = 0,
    val updatedAtMs: Long = 0L
)

/**
 * Single-run result returned by the isolated GPU probe service.
 */
data class AiProbeResult(
    val status: AiProbeStatus,
    val reason: AiProbeReason,
    val gpuMedianMs: Long = 0L,
    val xnnpackMedianMs: Long = 0L,
    val maxOutputDiff: Float = 0f,
    val details: String = ""
)

/**
 * Maps a persisted [AiProbeStatus] to the runtime [AiBackendMode] used by [HalalifyGenderDetector].
 */
fun AiProbeStatus.toPreferredBackend(): AiBackendMode = when (this) {
    AiProbeStatus.GPU_FP16_VERIFIED -> AiBackendMode.GPU_FP16
    AiProbeStatus.GPU_FP32_VERIFIED -> AiBackendMode.GPU_FP32
    AiProbeStatus.UNKNOWN,
    AiProbeStatus.PROBING,
    AiProbeStatus.XNNPACK_ONLY -> AiBackendMode.XNNPACK_ONLY
}

/**
 * Returns true if this [AiProbeStatus] represents a terminal decision that does not require probing.
 */
fun AiProbeStatus.isPermanentlyDecided(): Boolean = when (this) {
    AiProbeStatus.GPU_FP16_VERIFIED,
    AiProbeStatus.GPU_FP32_VERIFIED,
    AiProbeStatus.XNNPACK_ONLY -> true
    AiProbeStatus.UNKNOWN,
    AiProbeStatus.PROBING -> false
}

/**
 * Returns true if this failure reason is transient (e.g. IPC bind failure or probe-process
 * baseline OOM) and may be retried up to [AiAcceleratorPolicyStore.MAX_TRANSIENT_FAILURES]
 * before locking [AiProbeStatus.XNNPACK_ONLY].
 */
fun AiProbeReason.isTransientFailure(): Boolean =
    this == AiProbeReason.TRANSIENT_BIND_FAILED || this == AiProbeReason.PROBE_BASELINE_FAILED
