package com.drmohammed.antiporn.ai.core.pipeline

import android.graphics.Bitmap
import android.os.Build

/**
 * Zero-allocation visual region-of-interest (ROI) pre-filter using dual histograms:
 * - RGB333 (512 bins) for colorful photographic content
 * - 32-bin Luma (32 bins) so monochrome, grayscale, and low-contrast portraits are never dropped
 */
internal class VisualRoiPreFilter(
    private val minCropSize: Int = DEFAULT_MIN_CROP_SIZE,
    private val safetyFallbackInterval: Int = DEFAULT_SAFETY_FALLBACK_INTERVAL,
    private val defaultMaxCrops: Int = DEFAULT_MAX_CROPS
) {
    init {
        require(minCropSize > 0) { "minCropSize must be > 0" }
        require(safetyFallbackInterval > 0) { "safetyFallbackInterval must be > 0" }
        require(defaultMaxCrops > 0) { "defaultMaxCrops must be > 0" }
    }
    private val rgb333Histogram = IntArray(RGB_BINS)
    private val touchedRgbBins = IntArray(RGB_BINS)
    private val lumaHistogram = IntArray(LUMA_BINS)
    private val activeGrid = BooleanArray(MAX_GRID_CELLS)
    private val visitedGrid = BooleanArray(MAX_GRID_CELLS)
    private val bfsQueue = IntArray(MAX_GRID_CELLS)
    private var pixelBuffer = IntArray(0)

    private var consecutiveSkippedFrames = 0

    @Synchronized
    fun reset() {
        consecutiveSkippedFrames = 0
        rgb333Histogram.fill(0)
        lumaHistogram.fill(0)
    }

    @Synchronized
    fun extractRois(bitmap: Bitmap, maxCrops: Int = defaultMaxCrops): RoiFilterResult {
        if (bitmap.isRecycled) {
            return RoiFilterResult(emptyList(), isTextOrBlankOnly = false, usedSafetyFallback = false, activeCellCount = 0)
        }
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) {
            return RoiFilterResult(emptyList(), isTextOrBlankOnly = false, usedSafetyFallback = false, activeCellCount = 0)
        }
        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE
        val requiredLong = width.toLong() * height.toLong()
        if (isHardware || requiredLong > MAX_PIXEL_BUFFER_ELEMENTS.toLong()) {
            consecutiveSkippedFrames = 0
            return RoiFilterResult(
                crops = buildFullFrameFallbackCrops(width, height),
                isTextOrBlankOnly = false,
                usedSafetyFallback = true,
                activeCellCount = 0
            )
        }
        val required = requiredLong.toInt()
        if (pixelBuffer.size < required) {
            pixelBuffer = IntArray(required)
        }
        try {
            bitmap.getPixels(pixelBuffer, 0, width, 0, 0, width, height)
        } catch (_: Exception) {
            consecutiveSkippedFrames = 0
            return RoiFilterResult(
                crops = buildFullFrameFallbackCrops(width, height),
                isTextOrBlankOnly = false,
                usedSafetyFallback = true,
                activeCellCount = 0
            )
        }
        return extractRois(pixelBuffer, width, height, maxCrops)
    }

    @Synchronized
    fun extractRois(
        pixels: IntArray,
        width: Int,
        height: Int,
        maxCrops: Int = defaultMaxCrops
    ): RoiFilterResult {
        if (width <= 0 || height <= 0) {
            return RoiFilterResult(emptyList(), isTextOrBlankOnly = false, usedSafetyFallback = false, activeCellCount = 0)
        }
        if (pixels.size.toLong() < width.toLong() * height.toLong()) {
            consecutiveSkippedFrames = 0
            return RoiFilterResult(
                crops = buildFullFrameFallbackCrops(width, height),
                isTextOrBlankOnly = false,
                usedSafetyFallback = true,
                activeCellCount = 0
            )
        }

        val isPortrait = height >= width
        val cols = if (isPortrait) PORTRAIT_COLS else PORTRAIT_ROWS
        val rows = if (isPortrait) PORTRAIT_ROWS else PORTRAIT_COLS
        val totalCells = cols * rows

        // Fail closed on tiny / PiP windows where cell sampling cannot satisfy histogram floors
        if ((width / cols) < MIN_RELIABLE_CELL_PX || (height / rows) < MIN_RELIABLE_CELL_PX) {
            consecutiveSkippedFrames = 0
            return RoiFilterResult(
                crops = buildFullFrameFallbackCrops(width, height),
                isTextOrBlankOnly = false,
                usedSafetyFallback = true,
                activeCellCount = 0
            )
        }

        var activeCellCount = 0
        for (r in 0 until rows) {
            val y0 = ((r.toLong() * height) / rows).toInt()
            val y1 = (((r + 1L) * height) / rows).toInt()
            for (c in 0 until cols) {
                val x0 = ((c.toLong() * width) / cols).toInt()
                val x1 = (((c + 1L) * width) / cols).toInt()
                val isVisual = classifyCell(pixels, width, x0, y0, x1, y1)
                val cellIdx = r * cols + c
                activeGrid[cellIdx] = isVisual
                if (isVisual) activeCellCount++
            }
        }

        if (activeCellCount == 0) {
            consecutiveSkippedFrames++
            if (safetyFallbackInterval > 0 && consecutiveSkippedFrames >= safetyFallbackInterval) {
                consecutiveSkippedFrames = 0
                return RoiFilterResult(
                    crops = buildFullFrameFallbackCrops(width, height),
                    isTextOrBlankOnly = false,
                    usedSafetyFallback = true,
                    activeCellCount = 0
                )
            }
            return RoiFilterResult(
                crops = emptyList(),
                isTextOrBlankOnly = true,
                usedSafetyFallback = false,
                activeCellCount = 0
            )
        }

        consecutiveSkippedFrames = 0

        val rawComponents = extractConnectedComponents(cols, rows, totalCells, width, height)
        val cellW = (width / cols).coerceAtLeast(1)
        val cellH = (height / rows).coerceAtLeast(1)
        val padded = rawComponents.mapTo(ArrayList(rawComponents.size)) { box ->
            RoiCropGeometry.applyPaddingAndMinSize(box, width, height, cellW, cellH, minCropSize)
        }

        val merged = RoiCropGeometry.mergeOverlappingBoxes(padded)
        val splitCrops = ArrayList<RoiCropRect>(merged.size * 2)
        for (box in merged) {
            RoiCropGeometry.splitIfElongated(box, splitCrops)
        }

        val effectiveMaxCrops = maxCrops.coerceAtLeast(1)
        val overflowFallback = splitCrops.size > effectiveMaxCrops
        val finalCrops = if (overflowFallback) {
            buildFullFrameFallbackCrops(width, height)
        } else {
            splitCrops
        }

        return RoiFilterResult(
            crops = finalCrops,
            isTextOrBlankOnly = false,
            usedSafetyFallback = overflowFallback,
            activeCellCount = activeCellCount
        )
    }

    internal fun buildFullFrameFallbackCrops(width: Int, height: Int): List<RoiCropRect> =
        RoiCropGeometry.buildFullFrameFallbackCrops(width, height)

    private fun classifyCell(
        pixels: IntArray,
        frameWidth: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int
    ): Boolean {
        var sampleCount = 0
        var touchedRgbCount = 0

        try {
            var y = y0
            while (y < y1) {
                val rowOffset = y * frameWidth
                var x = x0
                while (x < x1) {
                    val pixel = pixels[rowOffset + x]
                    val r = (pixel ushr 16) and 0xFF
                    val g = (pixel ushr 8) and 0xFF
                    val b = pixel and 0xFF

                    val rgbBin = ((r ushr 5) shl 6) or ((g ushr 5) shl 3) or (b ushr 5)
                    if (rgb333Histogram[rgbBin] == 0) {
                        touchedRgbBins[touchedRgbCount++] = rgbBin
                    }
                    rgb333Histogram[rgbBin]++

                    val luma = (r * 77 + g * 150 + b * 29) ushr 8
                    lumaHistogram[luma ushr LUMA_SHIFT]++

                    sampleCount++
                    x += SAMPLE_STRIDE
                }
                y += SAMPLE_STRIDE
            }
        } catch (t: Throwable) {
            for (i in 0 until touchedRgbCount) rgb333Histogram[touchedRgbBins[i]] = 0
            lumaHistogram.fill(0)
            throw t
        }

        if (sampleCount == 0) {
            for (i in 0 until touchedRgbCount) rgb333Histogram[touchedRgbBins[i]] = 0
            lumaHistogram.fill(0)
            return false
        }

        var rgbActiveBins = 0
        var top1Rgb = 0
        var top2Rgb = 0
        for (i in 0 until touchedRgbCount) {
            val bin = touchedRgbBins[i]
            val count = rgb333Histogram[bin]
            rgb333Histogram[bin] = 0
            if (count >= MIN_BIN_SAMPLES) rgbActiveBins++
            if (count >= top1Rgb) {
                top2Rgb = top1Rgb
                top1Rgb = count
            } else if (count > top2Rgb) {
                top2Rgb = count
            }
        }

        val minLumaBinSamples = maxOf(MIN_BIN_SAMPLES, sampleCount / 64)
        var lumaActiveBins = 0
        var top1Luma = 0
        var top2Luma = 0
        for (bin in 0 until LUMA_BINS) {
            val count = lumaHistogram[bin]
            lumaHistogram[bin] = 0
            if (count >= minLumaBinSamples) lumaActiveBins++
            if (count >= top1Luma) {
                top2Luma = top1Luma
                top1Luma = count
            } else if (count > top2Luma) {
                top2Luma = count
            }
        }

        val invSamples = 1f / sampleCount.toFloat()
        val rgbTop2Ratio = (top1Rgb + top2Rgb) * invSamples
        val lumaTop2Ratio = (top1Luma + top2Luma) * invSamples

        val isColorPhoto = (rgbActiveBins >= 7) || (rgbActiveBins >= 4 && rgbTop2Ratio < 0.78f)
        val isGrayscaleOrLowContrastPhoto =
            (lumaActiveBins >= 8 && lumaTop2Ratio < 0.85f) ||
                (lumaActiveBins >= 4 && lumaTop2Ratio < 0.72f)
        return isColorPhoto || isGrayscaleOrLowContrastPhoto
    }

    private fun extractConnectedComponents(
        cols: Int,
        rows: Int,
        totalCells: Int,
        frameWidth: Int,
        frameHeight: Int
    ): List<RoiCropRect> {
        visitedGrid.fill(false, 0, totalCells)
        val components = ArrayList<RoiCropRect>(8)

        for (startIdx in 0 until totalCells) {
            if (!activeGrid[startIdx] || visitedGrid[startIdx]) continue

            var head = 0
            var tail = 0
            bfsQueue[tail++] = startIdx
            visitedGrid[startIdx] = true

            var minCol = startIdx % cols
            var maxCol = minCol
            var minRow = startIdx / cols
            var maxRow = minRow

            while (head < tail) {
                val curr = bfsQueue[head++]
                val r = curr / cols
                val c = curr % cols
                if (c < minCol) minCol = c
                if (c > maxCol) maxCol = c
                if (r < minRow) minRow = r
                if (r > maxRow) maxRow = r

                if (c > 0) {
                    val leftIdx = curr - 1
                    if (activeGrid[leftIdx] && !visitedGrid[leftIdx]) {
                        visitedGrid[leftIdx] = true
                        bfsQueue[tail++] = leftIdx
                    }
                }
                if (c + 1 < cols) {
                    val rightIdx = curr + 1
                    if (activeGrid[rightIdx] && !visitedGrid[rightIdx]) {
                        visitedGrid[rightIdx] = true
                        bfsQueue[tail++] = rightIdx
                    }
                }
                if (r > 0) {
                    val upIdx = curr - cols
                    if (activeGrid[upIdx] && !visitedGrid[upIdx]) {
                        visitedGrid[upIdx] = true
                        bfsQueue[tail++] = upIdx
                    }
                }
                if (r + 1 < rows) {
                    val downIdx = curr + cols
                    if (activeGrid[downIdx] && !visitedGrid[downIdx]) {
                        visitedGrid[downIdx] = true
                        bfsQueue[tail++] = downIdx
                    }
                }
            }

            val expandedMaxRow = (maxRow + 1).coerceAtMost(rows - 1)
            val left = ((minCol.toLong() * frameWidth) / cols).toInt()
            val right = (((maxCol + 1L) * frameWidth) / cols).toInt()
            val top = ((minRow.toLong() * frameHeight) / rows).toInt()
            val bottom = (((expandedMaxRow + 1L) * frameHeight) / rows).toInt()
            components.add(RoiCropRect(left, top, right, bottom))
        }
        return components
    }

    companion object {
        private const val PORTRAIT_COLS = 8
        private const val PORTRAIT_ROWS = 18
        private const val MAX_GRID_CELLS = PORTRAIT_COLS * PORTRAIT_ROWS
        private const val RGB_BINS = 512
        private const val LUMA_BINS = 32
        private const val LUMA_SHIFT = 3
        private const val SAMPLE_STRIDE = 2
        private const val MIN_BIN_SAMPLES = 2
        private const val MIN_RELIABLE_CELL_PX = 16
        private const val MAX_PIXEL_BUFFER_ELEMENTS = 1_048_576

        const val DEFAULT_MIN_CROP_SIZE = 220
        const val DEFAULT_SAFETY_FALLBACK_INTERVAL = 6
        const val DEFAULT_MAX_CROPS = 3
    }
}
