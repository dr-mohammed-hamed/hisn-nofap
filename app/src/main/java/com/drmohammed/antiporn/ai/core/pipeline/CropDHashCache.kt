package com.drmohammed.antiporn.ai.core.pipeline

import android.graphics.Bitmap
import android.os.Build
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import kotlin.math.abs

/**
 * Thread-safe 64-bit Perceptual dHash (9x8 luma grid) LRU cache for ROI crop detections.
 *
 * Avoids redundant YOLO inference on identical or near-identical crops across consecutive frames
 * (e.g., cached thumbnails, static feeds, or small sub-pixel shifts) within a bounded TTL.
 */
class CropDHashCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxHammingDistance: Int = DEFAULT_MAX_HAMMING_DISTANCE,
    private val maxAspectDiffRatio: Float = DEFAULT_MAX_ASPECT_DIFF_RATIO
) {
    init {
        require(maxEntries > 0) { "maxEntries must be > 0" }
        require(ttlMs > 0L) { "ttlMs must be > 0" }
        require(maxHammingDistance >= 0) { "maxHammingDistance must be >= 0" }
    }

    private data class CacheEntry(
        val dHash: Long,
        val cropWidth: Int,
        val cropHeight: Int,
        val detections: List<HalalifyDetection>,
        val timestampMs: Long
    )

    private val lock = Any()
    private val cache = object : LinkedHashMap<Long, CacheEntry>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, CacheEntry>?): Boolean {
            return size > maxEntries
        }
    }

    /**
     * Computes a 64-bit horizontal-gradient dHash over a 9x8 luma grid inside `[left, top, right, bottom]`
     * with zero heap array allocations.
     */
    fun computeDHash(bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Long {
        if (bitmap.isRecycled) return 0L
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) {
            return 0L
        }
        val bmpW = bitmap.width
        val bmpH = bitmap.height
        if (bmpW <= 0 || bmpH <= 0) return 0L

        val cl = left.coerceIn(0, bmpW)
        val ct = top.coerceIn(0, bmpH)
        val cr = right.coerceIn(cl, bmpW)
        val cb = bottom.coerceIn(ct, bmpH)
        val cropW = cr - cl
        val cropH = cb - ct
        if (cropW <= 0 || cropH <= 0) return 0L

        var hash = 0L
        var bitIndex = 0
        for (row in 0 until GRID_ROWS) {
            val y = ct + (((row + 0.5f) / GRID_ROWS.toFloat()) * cropH).toInt().coerceIn(0, cropH - 1)
            var prevLuma = 0
            for (col in 0 until GRID_COLS) {
                val x = cl + (((col + 0.5f) / GRID_COLS.toFloat()) * cropW).toInt().coerceIn(0, cropW - 1)
                val pixel = bitmap.getPixel(x, y)
                val r = (pixel ushr 16) and 0xFF
                val g = (pixel ushr 8) and 0xFF
                val b = pixel and 0xFF
                val luma = (r * 77 + g * 150 + b * 29) ushr 8
                if (col > 0) {
                    if (prevLuma > luma) {
                        hash = hash or (1L shl bitIndex)
                    }
                    bitIndex++
                }
                prevLuma = luma
            }
        }
        return hash
    }

    /**
     * Looks up a cached detection list matching [dHash] within [maxHammingDistance] (default <= 4)
     * and compatible aspect ratio (within 15%) that has not expired relative to [nowMs].
     */
    fun lookup(dHash: Long, cropWidth: Int, cropHeight: Int, nowMs: Long): List<HalalifyDetection>? {
        if (cropWidth <= 0 || cropHeight <= 0) return null
        val queryAspect = cropWidth.toFloat() / cropHeight.toFloat()

        synchronized(lock) {
            if (cache.isEmpty()) return null

            var bestKey: Long? = null
            var bestEntry: CacheEntry? = null
            var bestDistance = Int.MAX_VALUE

            val iterator = cache.entries.iterator()
            while (iterator.hasNext()) {
                val mapEntry = iterator.next()
                val entry = mapEntry.value
                if ((nowMs - entry.timestampMs) > ttlMs || nowMs < entry.timestampMs) {
                    iterator.remove()
                    continue
                }
                if (entry.cropWidth <= 0 || entry.cropHeight <= 0) continue

                val entryAspect = entry.cropWidth.toFloat() / entry.cropHeight.toFloat()
                val maxAspect = maxOf(queryAspect, entryAspect)
                val aspectDiff = abs(queryAspect - entryAspect) / maxAspect
                if (aspectDiff > maxAspectDiffRatio) continue

                val distance = hammingDistance(dHash, entry.dHash)
                if (distance <= maxHammingDistance && distance < bestDistance) {
                    bestDistance = distance
                    bestKey = mapEntry.key
                    bestEntry = entry
                    if (distance == 0) break
                }
            }

            if (bestKey != null && bestEntry != null) {
                // Touch LRU entry outside active iteration
                cache[bestKey]
                return bestEntry.detections
            }
            return null
        }
    }

    fun put(
        dHash: Long,
        cropWidth: Int,
        cropHeight: Int,
        detections: List<HalalifyDetection>,
        nowMs: Long
    ) {
        if (cropWidth <= 0 || cropHeight <= 0) return
        synchronized(lock) {
            cache[dHash] = CacheEntry(
                dHash = dHash,
                cropWidth = cropWidth,
                cropHeight = cropHeight,
                detections = detections.toList(),
                timestampMs = nowMs
            )
        }
    }

    fun clear() {
        synchronized(lock) {
            cache.clear()
        }
    }

    internal fun size(): Int = synchronized(lock) { cache.size }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 32
        const val DEFAULT_TTL_MS = 8_000L
        const val DEFAULT_MAX_HAMMING_DISTANCE = 4
        const val DEFAULT_MAX_ASPECT_DIFF_RATIO = 0.15f

        private const val GRID_COLS = 9
        private const val GRID_ROWS = 8

        internal fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

        /**
         * Pure-JVM helper matching [computeDHash] over an ARGB [IntArray] buffer for unit testing.
         */
        internal fun computeDHashFromPixels(
            pixels: IntArray,
            frameWidth: Int,
            frameHeight: Int,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int
        ): Long {
            if (frameWidth <= 0 || frameHeight <= 0) return 0L
            if (pixels.size.toLong() < frameWidth.toLong() * frameHeight.toLong()) return 0L

            val cl = left.coerceIn(0, frameWidth)
            val ct = top.coerceIn(0, frameHeight)
            val cr = right.coerceIn(cl, frameWidth)
            val cb = bottom.coerceIn(ct, frameHeight)
            val cropW = cr - cl
            val cropH = cb - ct
            if (cropW <= 0 || cropH <= 0) return 0L

            var hash = 0L
            var bitIndex = 0
            for (row in 0 until GRID_ROWS) {
                val y = ct + (((row + 0.5f) / GRID_ROWS.toFloat()) * cropH).toInt().coerceIn(0, cropH - 1)
                val rowOffset = y * frameWidth
                var prevLuma = 0
                for (col in 0 until GRID_COLS) {
                    val x = cl + (((col + 0.5f) / GRID_COLS.toFloat()) * cropW).toInt().coerceIn(0, cropW - 1)
                    val pixel = pixels[rowOffset + x]
                    val r = (pixel ushr 16) and 0xFF
                    val g = (pixel ushr 8) and 0xFF
                    val b = pixel and 0xFF
                    val luma = (r * 77 + g * 150 + b * 29) ushr 8
                    if (col > 0) {
                        if (prevLuma > luma) {
                            hash = hash or (1L shl bitIndex)
                        }
                        bitIndex++
                    }
                    prevLuma = luma
                }
            }
            return hash
        }
    }
}
