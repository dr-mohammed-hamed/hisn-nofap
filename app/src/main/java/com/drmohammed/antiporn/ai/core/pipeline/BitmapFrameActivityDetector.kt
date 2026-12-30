package com.drmohammed.antiporn.ai.core.pipeline

import android.graphics.Bitmap
import android.os.Build
import kotlin.math.abs

/**
 * Atomic evaluation outcome of [BitmapFrameActivityDetector].
 */
internal enum class ActivityCheckResult {
    UNCHANGED,
    CHANGED_VISUAL,
    CHANGED_HEARTBEAT
}

/**
 * Zero-allocation static-screen activity detector for clean Accessibility window bitmaps.
 *
 * Samples a uniform 20x24 RGB grid (480 points) and compares per-channel max delta against
 * the last *scanned* baseline so gradual fade-ins and isoluminant placeholder-to-skin
 * transitions accumulate instead of drifting undetected.
 * Fails closed on invalid inputs, HARDWARE bitmaps, dimension changes, forced rescans, or safety heartbeats.
 */
internal class BitmapFrameActivityDetector(
    private val gridCols: Int = DEFAULT_GRID_COLS,
    private val gridRows: Int = DEFAULT_GRID_ROWS,
    private val lumaDiffThreshold: Int = DEFAULT_LUMA_DIFF_THRESHOLD,
    private val minChangeRatio: Float = DEFAULT_MIN_CHANGE_RATIO,
    private val safetyHeartbeatMs: Long = DEFAULT_SAFETY_HEARTBEAT_MS,
    private val shortVerificationHeartbeatMs: Long = DEFAULT_SHORT_VERIFICATION_HEARTBEAT_MS
) {
    init {
        require(gridCols > 0) { "gridCols must be > 0" }
        require(gridRows > 0) { "gridRows must be > 0" }
        require(gridCols.toLong() * gridRows.toLong() <= MAX_TOTAL_SAMPLES.toLong()) {
            "gridCols * gridRows must be <= $MAX_TOTAL_SAMPLES"
        }
        require(lumaDiffThreshold > 0) { "lumaDiffThreshold must be > 0" }
        require(minChangeRatio in 0f..1f) { "minChangeRatio must be in [0, 1]" }
        require(safetyHeartbeatMs > 0L) { "safetyHeartbeatMs must be > 0" }
        require(shortVerificationHeartbeatMs > 0L) { "shortVerificationHeartbeatMs must be > 0" }
    }

    private val totalSamples = gridCols * gridRows
    private val previousRgb = IntArray(totalSamples)
    private val currentRgbScratch = IntArray(totalSamples)
    private var rowScratch = IntArray(0)

    private var hasBaseline = false
    private var cutArmed = true
    @Volatile
    var lastHardCutDetected = false
        private set
    private var forceNext = false
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastActiveTimestampMs = 0L

    @Volatile
    var lastChangeRatio: Float = 0f
        private set

    @Volatile
    var consecutiveStaticSkips: Int = 0
        private set

    @Volatile
    var lastTriggerWasHeartbeat: Boolean = false
        private set

    @Synchronized
    fun hasChanged(
        bitmap: Bitmap,
        nowElapsedMs: Long,
        shortHeartbeatActive: Boolean = false
    ): Boolean = evaluate(bitmap, nowElapsedMs, shortHeartbeatActive) != ActivityCheckResult.UNCHANGED

    @Synchronized
    fun evaluate(
        bitmap: Bitmap,
        nowElapsedMs: Long,
        shortHeartbeatActive: Boolean = false
    ): ActivityCheckResult {
        if (bitmap.isRecycled) {
            return failClosed()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) {
            return failClosed()
        }
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) {
            return failClosed()
        }
        if (rowScratch.size < width) {
            rowScratch = IntArray(width)
        }

        val denomY = gridRows.toLong() * 2L
        val denomX = gridCols.toLong() * 2L
        var idx = 0
        try {
            for (row in 0 until gridRows) {
                val sampleY = (((row.toLong() * 2L + 1L) * height.toLong()) / denomY)
                    .toInt()
                    .coerceIn(0, height - 1)
                bitmap.getPixels(rowScratch, 0, width, 0, sampleY, width, 1)
                for (col in 0 until gridCols) {
                    val sampleX = (((col.toLong() * 2L + 1L) * width.toLong()) / denomX)
                        .toInt()
                        .coerceIn(0, width - 1)
                    currentRgbScratch[idx++] = rowScratch[sampleX] and 0x00FFFFFF
                }
            }
        } catch (_: Exception) {
            return failClosed()
        }

        return evaluateSampledGrid(width, height, nowElapsedMs, shortHeartbeatActive)
    }

    @Synchronized
    fun hasChanged(
        pixels: IntArray,
        width: Int,
        height: Int,
        nowElapsedMs: Long,
        shortHeartbeatActive: Boolean = false
    ): Boolean = evaluate(pixels, width, height, nowElapsedMs, shortHeartbeatActive) != ActivityCheckResult.UNCHANGED

    @Synchronized
    fun evaluate(
        pixels: IntArray,
        width: Int,
        height: Int,
        nowElapsedMs: Long,
        shortHeartbeatActive: Boolean = false
    ): ActivityCheckResult {
        if (width <= 0 || height <= 0 || pixels.size.toLong() < width.toLong() * height.toLong()) {
            return failClosed()
        }

        val denomY = gridRows.toLong() * 2L
        val denomX = gridCols.toLong() * 2L
        var idx = 0
        for (row in 0 until gridRows) {
            val sampleY = (((row.toLong() * 2L + 1L) * height.toLong()) / denomY)
                .toInt()
                .coerceIn(0, height - 1)
            val rowOffset = sampleY * width
            for (col in 0 until gridCols) {
                val sampleX = (((col.toLong() * 2L + 1L) * width.toLong()) / denomX)
                    .toInt()
                    .coerceIn(0, width - 1)
                currentRgbScratch[idx++] = pixels[rowOffset + sampleX] and 0x00FFFFFF
            }
        }

        return evaluateSampledGrid(width, height, nowElapsedMs, shortHeartbeatActive)
    }

    @Synchronized
    fun forceNextFrame() {
        forceNext = true
        consecutiveStaticSkips = 0
    }

    @Synchronized
    fun reset() {
        hasBaseline = false
        cutArmed = true
        lastHardCutDetected = false
        forceNext = false
        lastWidth = 0
        lastHeight = 0
        lastActiveTimestampMs = 0L
        lastChangeRatio = 0f
        consecutiveStaticSkips = 0
        lastTriggerWasHeartbeat = false
        rowScratch = IntArray(0)
    }

    private fun evaluateSampledGrid(
        width: Int,
        height: Int,
        nowElapsedMs: Long,
        shortHeartbeatActive: Boolean
    ): ActivityCheckResult {
        lastHardCutDetected = false
        if (!hasBaseline || width != lastWidth || height != lastHeight || forceNext) {
            if (!hasBaseline || width != lastWidth || height != lastHeight) cutArmed = true
            System.arraycopy(currentRgbScratch, 0, previousRgb, 0, totalSamples)
            hasBaseline = true
            forceNext = false
            lastWidth = width
            lastHeight = height
            lastActiveTimestampMs = nowElapsedMs
            lastChangeRatio = 1f
            consecutiveStaticSkips = 0
            lastTriggerWasHeartbeat = false
            return ActivityCheckResult.CHANGED_VISUAL
        }

        var changedCount = 0
        for (i in 0 until totalSamples) {
            val curr = currentRgbScratch[i]
            val prev = previousRgb[i]
            val dr = abs(((curr ushr 16) and 0xFF) - ((prev ushr 16) and 0xFF))
            val dg = abs(((curr ushr 8) and 0xFF) - ((prev ushr 8) and 0xFF))
            val db = abs((curr and 0xFF) - (prev and 0xFF))
            if (maxOf(dr, maxOf(dg, db)) >= lumaDiffThreshold) {
                changedCount++
            }
        }

        val ratio = changedCount.toFloat() / totalSamples.toFloat()
        lastChangeRatio = ratio
        // Continuous video motion must not repeatedly clear tracks or restart the curtain.
        lastHardCutDetected = cutArmed && ratio >= FrameDifferencer.HARD_CUT_THRESHOLD
        if (lastHardCutDetected) cutArmed = false
        if (ratio < CUT_REARM_RATIO) cutArmed = true

        val activeHeartbeatMs = if (shortHeartbeatActive) {
            shortVerificationHeartbeatMs
        } else {
            safetyHeartbeatMs
        }
        val elapsed = nowElapsedMs - lastActiveTimestampMs
        val heartbeatDue = elapsed >= activeHeartbeatMs || elapsed < 0L

        if (ratio >= minChangeRatio || heartbeatDue) {
            System.arraycopy(currentRgbScratch, 0, previousRgb, 0, totalSamples)
            lastActiveTimestampMs = nowElapsedMs
            val isHeartbeatOnly = ratio < minChangeRatio && heartbeatDue
            lastTriggerWasHeartbeat = isHeartbeatOnly
            consecutiveStaticSkips = 0
            return if (isHeartbeatOnly) {
                ActivityCheckResult.CHANGED_HEARTBEAT
            } else {
                ActivityCheckResult.CHANGED_VISUAL
            }
        }

        lastTriggerWasHeartbeat = false
        consecutiveStaticSkips++
        return ActivityCheckResult.UNCHANGED
    }

    private fun failClosed(): ActivityCheckResult {
        lastHardCutDetected = false
        lastChangeRatio = 1f
        consecutiveStaticSkips = 0
        lastTriggerWasHeartbeat = false
        return ActivityCheckResult.CHANGED_VISUAL
    }

    companion object {
        private const val MAX_TOTAL_SAMPLES = 4096
        private const val CUT_REARM_RATIO = 0.20f
        const val DEFAULT_GRID_COLS = 20
        const val DEFAULT_GRID_ROWS = 24
        const val DEFAULT_LUMA_DIFF_THRESHOLD = 24
        const val DEFAULT_MIN_CHANGE_RATIO = 0.006f
        const val DEFAULT_SAFETY_HEARTBEAT_MS = 4_000L
        const val DEFAULT_SHORT_VERIFICATION_HEARTBEAT_MS = 1_500L
    }
}
