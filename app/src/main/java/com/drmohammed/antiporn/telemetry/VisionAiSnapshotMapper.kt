package com.drmohammed.antiporn.telemetry

import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import java.util.Locale

/**
 * Formats [VisionAiMetricsSnapshot] into a sanitized Markdown telemetry section.
 */
internal object VisionAiSnapshotMapper {

    fun formatMarkdownSection(
        snapshot: VisionAiMetricsSnapshot,
        sanitizeCell: (String) -> String
    ): String {
        val fpsText = String.format(Locale.US, "%.2f", snapshot.effectiveFps)
        val errorText = sanitizeCell(snapshot.initError.ifBlank { "None" })
        return buildString {
            appendLine("## 11.5 Vision AI Engine Snapshot (ملخص محرك غض البصر)")
            appendLine("| Metric | Value |")
            appendLine("| :--- | :--- |")
            val probeStatusText = sanitizeCell(snapshot.probeStatus.ifBlank { "UNKNOWN" })
            val probeReasonText = sanitizeCell(snapshot.probeReason.ifBlank { "NONE" })
            val benchmarkText = sanitizeCell("GPU: ${snapshot.benchmarkGpuMs} ms / XNNPACK: ${snapshot.benchmarkXnnpackMs} ms")
            appendLine("| **Active Mode** | `${sanitizeCell(snapshot.mode)}` |")
            appendLine("| **LiteRT Delegate** | `${sanitizeCell(snapshot.delegateName)}` |")
            appendLine("| **Accelerator Probe** | `$probeStatusText` (`$probeReasonText`) — `$benchmarkText` |")
            appendLine("| **Avg Capture / Inference** | `${snapshot.avgCaptureMs} ms` / `${snapshot.avgInferenceMs} ms` |")
            val preFilterMsText = String.format(Locale.US, "%.2f", snapshot.avgPreFilterMicros / 1000.0)
            appendLine("| **Pre-Filter Avg / Skipped (Static / Text)** | `$preFilterMsText ms` / `${snapshot.skippedStaticFrames}` / `${snapshot.skippedTextOnlyFrames}` |")
            appendLine("| **Effective FPS** | `$fpsText fps` (`${snapshot.totalProcessedFrames}` frames) |")
            appendLine("| **Adaptive A11y Interval** | `${snapshot.currentAdaptiveIntervalMs} ms` |")
            appendLine("| **A11y Rate-Limit (Err 3) / Bitmap Fails** | `${snapshot.error3Count}` / `${snapshot.bitmapFailCount}` |")
            appendLine("| **Last Init Error** | `$errorText` |")
        }
    }
}
