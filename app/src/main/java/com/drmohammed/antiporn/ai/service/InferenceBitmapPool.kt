package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.graphics.createBitmap
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reusable scratch buffers and bitmaps for copying MediaProjection [Image] frames
 * and tiles on the inference worker thread without per-frame allocations.
 *
 * Also supports bounded owned snapshots ([OwnedSnapshot]) so a sweep can complete all
 * planned stages from one snapshot after the original [Image] is immediately closed.
 */
internal class InferenceBitmapPool {

    /**
     * Deterministically releasable owned snapshot holding a copied ARGB [Bitmap].
     * Single-release is guaranteed via [AtomicBoolean].
     */
    internal class OwnedSnapshot(
        val bitmap: Bitmap?,
        val width: Int,
        val height: Int,
        val workerId: Long,
        internal val poolEpoch: Long = 0L,
        private val onRelease: (OwnedSnapshot) -> Unit
    ) {
        @Volatile
        var captureScrollX: Float = 0f

        @Volatile
        var captureScrollY: Float = 0f

        private val released = AtomicBoolean(false)

        fun isReleased(): Boolean = released.get()

        fun release() {
            if (released.compareAndSet(false, true)) {
                onRelease(this)
            }
        }
    }

    private val poolLock = Any()
    private var poolEpoch: Long = 0L
    private var inferenceBitmap: Bitmap? = null
    private var tileBitmap: Bitmap? = null
    private var scratchPixels: IntArray? = null
    private var scratchTilePixels: IntArray? = null
    private var scratchRowBytes: ByteArray? = null
    private val snapshotSlots = ArrayDeque<Bitmap>(MAX_OWNED_SNAPSHOTS_PER_WORKER)
    private val activeOwnedSnapshotsByWorker = HashMap<Long, Int>()
    private val isolatedWorkerIds = HashSet<Long>()

    fun markWorkerIsolated(workerId: Long) = synchronized(poolLock) {
        isolatedWorkerIds.add(workerId)
        // Abandon pooled mutable buffers that belonged to or were shared with an isolated/hung GPU worker.
        snapshotSlots.clear()
        inferenceBitmap = null
        tileBitmap = null
    }

    internal fun activeOwnedCountForWorker(workerId: Long): Int = synchronized(poolLock) {
        activeOwnedSnapshotsByWorker[workerId] ?: 0
    }

    internal fun isWorkerIsolated(workerId: Long): Boolean = synchronized(poolLock) {
        workerId in isolatedWorkerIds
    }

    internal fun currentPoolEpoch(): Long = synchronized(poolLock) { poolEpoch }

    internal fun pooledSlotCount(): Int = synchronized(poolLock) { snapshotSlots.size }

    fun acquireOwnedSnapshot(image: Image, workerId: Long): OwnedSnapshot? {
        val plane = image.planes.firstOrNull() ?: return null
        return acquireOwnedSnapshotFromBuffer(
            buffer = plane.buffer,
            width = image.width,
            height = image.height,
            rowStride = plane.rowStride,
            pixelStride = plane.pixelStride,
            workerId = workerId
        )
    }

    internal fun acquireOwnedSnapshotFromBuffer(
        buffer: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        workerId: Long
    ): OwnedSnapshot? {
        if (width !in 1..MAX_SNAPSHOT_DIM ||
            height !in 1..MAX_SNAPSHOT_DIM ||
            pixelStride !in 3..4 ||
            rowStride.toLong() < width.toLong() * pixelStride.toLong()
        ) return null

        return synchronized(poolLock) {
            if (workerId in isolatedWorkerIds) return null
            val currentActive = activeOwnedSnapshotsByWorker[workerId] ?: 0
            if (currentActive >= MAX_OWNED_SNAPSHOTS_PER_WORKER) return null

            var reusable: Bitmap? = null
            while (snapshotSlots.isNotEmpty()) {
                val candidate = snapshotSlots.removeFirst()
                if (!candidate.isRecycled && candidate.width == width && candidate.height == height) {
                    reusable = candidate
                    break
                } else {
                    runCatching { if (!candidate.isRecycled) candidate.recycle() }
                }
            }
            val allocatedNew = reusable == null
            val targetBitmap = reusable ?: try {
                createBitmap(width, height)
            } catch (oom: OutOfMemoryError) {
                Timber.tag(TAG).e(oom, "OOM allocating owned snapshot %dx%d", width, height)
                return null
            }

            val (pixels, rowBytes) = try {
                val requiredPixelCount = width * height
                var existingPx = scratchPixels
                if (existingPx == null || existingPx.size != requiredPixelCount) {
                    existingPx = IntArray(requiredPixelCount)
                    scratchPixels = existingPx
                }
                val requiredRowBytes = width * pixelStride
                var existingRb = scratchRowBytes
                if (existingRb == null || existingRb.size < requiredRowBytes) {
                    existingRb = ByteArray(requiredRowBytes.coerceAtLeast(rowStride))
                    scratchRowBytes = existingRb
                }
                existingPx to existingRb
            } catch (oom: OutOfMemoryError) {
                Timber.tag(TAG).e(oom, "OOM allocating scratch buffers for %dx%d", width, height)
                if (allocatedNew) {
                    runCatching { if (!targetBitmap.isRecycled) targetBitmap.recycle() }
                } else if (!targetBitmap.isRecycled && snapshotSlots.size < MAX_OWNED_SNAPSHOTS_PER_WORKER) {
                    snapshotSlots.addLast(targetBitmap)
                }
                return null
            }

            val copied = copyRegionToBitmapLocked(
                buffer = buffer,
                bitmap = targetBitmap,
                pixels = pixels,
                rowBytes = rowBytes,
                offsetX = 0,
                offsetY = 0,
                width = width,
                height = height,
                pixelStride = pixelStride,
                rowStride = rowStride,
                errorContext = "ownedSnapshot"
            )
            if (copied == null) {
                if (allocatedNew) {
                    runCatching { if (!targetBitmap.isRecycled) targetBitmap.recycle() }
                } else if (!targetBitmap.isRecycled && snapshotSlots.size < MAX_OWNED_SNAPSHOTS_PER_WORKER) {
                    snapshotSlots.addLast(targetBitmap)
                }
                return null
            }

            val epoch = poolEpoch
            activeOwnedSnapshotsByWorker[workerId] = currentActive + 1
            OwnedSnapshot(
                bitmap = targetBitmap,
                width = width,
                height = height,
                workerId = workerId,
                poolEpoch = epoch,
                onRelease = { snap ->
                    val bmp = snap.bitmap ?: return@OwnedSnapshot
                    releaseSnapshotBitmap(bmp, snap.workerId, snap.poolEpoch)
                }
            )
        }
    }

    internal enum class SnapshotReleaseDisposition {
        ABANDON_ISOLATED,
        RECYCLE_STALE_OR_FULL,
        RETURN_TO_POOL
    }

    internal fun releaseSnapshotBitmap(
        bitmap: Bitmap?,
        workerId: Long,
        snapshotEpoch: Long
    ): SnapshotReleaseDisposition {
        return synchronized(poolLock) {
            if (snapshotEpoch == poolEpoch) {
                val remaining = (activeOwnedSnapshotsByWorker[workerId] ?: 0) - 1
                if (remaining > 0) {
                    activeOwnedSnapshotsByWorker[workerId] = remaining
                } else {
                    activeOwnedSnapshotsByWorker.remove(workerId)
                }
            }
            when {
                workerId in isolatedWorkerIds -> {
                    // Hung GPU worker may still hold native references; abandon cleanly without pooling or recycling.
                    SnapshotReleaseDisposition.ABANDON_ISOLATED
                }
                snapshotEpoch != poolEpoch || snapshotSlots.size >= MAX_OWNED_SNAPSHOTS_PER_WORKER -> {
                    bitmap?.let { runCatching { if (!it.isRecycled) it.recycle() } }
                    SnapshotReleaseDisposition.RECYCLE_STALE_OR_FULL
                }
                else -> {
                    if (bitmap != null && !bitmap.isRecycled) {
                        snapshotSlots.addLast(bitmap)
                    }
                    SnapshotReleaseDisposition.RETURN_TO_POOL
                }
            }
        }
    }

    fun copyTileToBitmap(
        image: Image,
        offsetX: Int,
        offsetY: Int,
        tileWidth: Int,
        tileHeight: Int
    ): Bitmap? = synchronized(poolLock) {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val imgW = image.width
        val imgH = image.height
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        if (imgW !in 1..MAX_SNAPSHOT_DIM ||
            imgH !in 1..MAX_SNAPSHOT_DIM ||
            tileWidth !in 1..imgW ||
            tileHeight !in 1..imgH ||
            offsetX < 0 ||
            offsetY < 0 ||
            offsetX.toLong() + tileWidth.toLong() > imgW.toLong() ||
            offsetY.toLong() + tileHeight.toLong() > imgH.toLong() ||
            pixelStride !in 3..4 ||
            rowStride.toLong() < imgW.toLong() * pixelStride.toLong()
        ) return null

        var bitmap = tileBitmap
        if (bitmap == null || bitmap.isRecycled || bitmap.width != tileWidth || bitmap.height != tileHeight) {
            try {
                bitmap?.recycle()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Non-critical recycling tileBitmap")
            }
            bitmap = createBitmap(tileWidth, tileHeight)
            tileBitmap = bitmap
        }

        val requiredPixelCount = tileWidth * tileHeight
        var pixels = scratchTilePixels
        if (pixels == null || pixels.size != requiredPixelCount) {
            pixels = IntArray(requiredPixelCount)
            scratchTilePixels = pixels
        }

        val requiredRowBytes = tileWidth * pixelStride
        var rowBytes = scratchRowBytes
        if (rowBytes == null || rowBytes.size < requiredRowBytes) {
            rowBytes = ByteArray(requiredRowBytes.coerceAtLeast(rowStride))
            scratchRowBytes = rowBytes
        }

        return copyRegionToBitmapLocked(
            buffer = buffer,
            bitmap = bitmap,
            pixels = pixels,
            rowBytes = rowBytes,
            offsetX = offsetX,
            offsetY = offsetY,
            width = tileWidth,
            height = tileHeight,
            pixelStride = pixelStride,
            rowStride = rowStride,
            errorContext = "tile"
        )
    }

    fun copyFrameToInferenceBitmap(image: Image): Bitmap? = synchronized(poolLock) {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val width = image.width
        val height = image.height
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        if (width !in 1..MAX_SNAPSHOT_DIM ||
            height !in 1..MAX_SNAPSHOT_DIM ||
            pixelStride !in 3..4 ||
            rowStride.toLong() < width.toLong() * pixelStride.toLong()
        ) return null

        val requiredPixelCount = width * height
        var pixels = scratchPixels
        if (pixels == null || pixels.size != requiredPixelCount) {
            pixels = IntArray(requiredPixelCount)
            scratchPixels = pixels
        }

        val requiredRowBytes = width * pixelStride
        var rowBytes = scratchRowBytes
        if (rowBytes == null || rowBytes.size < requiredRowBytes) {
            rowBytes = ByteArray(requiredRowBytes)
            scratchRowBytes = rowBytes
        }

        var bitmap = inferenceBitmap
        if (bitmap == null || bitmap.isRecycled || bitmap.width != width || bitmap.height != height) {
            try {
                bitmap?.recycle()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Non-critical recycling inferenceBitmap")
            }
            bitmap = createBitmap(width, height)
            inferenceBitmap = bitmap
        }

        return copyRegionToBitmapLocked(
            buffer = buffer,
            bitmap = bitmap,
            pixels = pixels,
            rowBytes = rowBytes,
            offsetX = 0,
            offsetY = 0,
            width = width,
            height = height,
            pixelStride = pixelStride,
            rowStride = rowStride,
            errorContext = "frame"
        )
    }

    fun recycleAll() = synchronized(poolLock) {
        poolEpoch++
        try {
            inferenceBitmap?.recycle()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Non-critical recycling inferenceBitmap")
        }
        try {
            tileBitmap?.recycle()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Non-critical recycling tileBitmap")
        }
        inferenceBitmap = null
        tileBitmap = null
        while (snapshotSlots.isNotEmpty()) {
            val bmp = snapshotSlots.removeFirst()
            runCatching { if (!bmp.isRecycled) bmp.recycle() }
        }
        activeOwnedSnapshotsByWorker.clear()
        scratchPixels = null
        scratchTilePixels = null
        scratchRowBytes = null
    }

    private fun copyRegionToBitmapLocked(
        buffer: java.nio.ByteBuffer,
        bitmap: Bitmap,
        pixels: IntArray,
        rowBytes: ByteArray,
        offsetX: Int,
        offsetY: Int,
        width: Int,
        height: Int,
        pixelStride: Int,
        rowStride: Int,
        errorContext: String
    ): Bitmap? {
        val savedPos = buffer.position()
        if (bitmap.isRecycled) return null
        return try {
            copyRgbaToArgb(buffer, pixels, rowBytes, offsetX, offsetY, width, height, pixelStride, rowStride)
            if (bitmap.isRecycled) return null
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            bitmap
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to copy %s to inference bitmap", errorContext)
            null
        } finally {
            runCatching { buffer.position(savedPos) }
        }
    }

    companion object {
        private const val TAG = "InferenceBitmapPool"
        const val MAX_OWNED_SNAPSHOTS_PER_WORKER = 2
        internal const val MAX_SNAPSHOT_DIM = 4096

        internal fun copyRgbaToArgb(
            buffer: java.nio.ByteBuffer, outPixels: IntArray, rowBytes: ByteArray,
            offsetX: Int, offsetY: Int, width: Int, height: Int, pixelStride: Int, rowStride: Int
        ) {
            val requiredRowBytes = width * pixelStride
            for (ty in 0 until height) {
                val fullY = offsetY + ty
                val startPos = fullY * rowStride + offsetX * pixelStride
                buffer.position(startPos)
                buffer.get(rowBytes, 0, requiredRowBytes)
                val outRowOffset = ty * width
                for (tx in 0 until width) {
                    val px = tx * pixelStride
                    val r = rowBytes[px].toInt() and 0xFF
                    val g = rowBytes[px + 1].toInt() and 0xFF
                    val b = rowBytes[px + 2].toInt() and 0xFF
                    val a = if (pixelStride >= 4) (rowBytes[px + 3].toInt() and 0xFF) else 0xFF
                    outPixels[outRowOffset + tx] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        fun getPhysicalScreenSize(context: Context): Pair<Int, Int> {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
                val bounds = wm.currentWindowMetrics.bounds
                Pair(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1))
            } else if (wm != null) {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.getRealMetrics(dm)
                Pair(dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1))
            } else {
                val dm = context.resources.displayMetrics
                Pair(dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1))
            }
        }
    }
}
