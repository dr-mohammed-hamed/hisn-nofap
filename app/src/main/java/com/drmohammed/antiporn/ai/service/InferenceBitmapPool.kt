package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager

/**
 * Reusable scratch buffers and bitmaps for copying MediaProjection [Image] frames
 * and tiles on the inference worker thread without per-frame allocations.
 */
internal class InferenceBitmapPool {

    private val poolLock = Any()
    private var inferenceBitmap: Bitmap? = null
    private var tileBitmap: Bitmap? = null
    private var scratchPixels: IntArray? = null
    private var scratchTilePixels: IntArray? = null
    private var scratchRowBytes: ByteArray? = null

    fun copyTileToBitmap(
        image: Image,
        offsetX: Int,
        offsetY: Int,
        tileWidth: Int,
        tileHeight: Int
    ): Bitmap? = synchronized(poolLock) {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        var bitmap = tileBitmap
        if (bitmap == null || bitmap.isRecycled || bitmap.width != tileWidth || bitmap.height != tileHeight) {
            try {
                bitmap?.recycle()
            } catch (e: Exception) {
                Log.d(TAG, "Non-critical: ${e.message}")
            }
            bitmap = Bitmap.createBitmap(tileWidth, tileHeight, Bitmap.Config.ARGB_8888)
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

        return copyRegionToBitmap(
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
                Log.d(TAG, "Non-critical: ${e.message}")
            }
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            inferenceBitmap = bitmap
        }

        return copyRegionToBitmap(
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
        try {
            inferenceBitmap?.recycle()
        } catch (e: Exception) {
            Log.d(TAG, "Non-critical: ${e.message}")
        }
        try {
            tileBitmap?.recycle()
        } catch (e: Exception) {
            Log.d(TAG, "Non-critical: ${e.message}")
        }
        inferenceBitmap = null
        tileBitmap = null
        scratchPixels = null
        scratchTilePixels = null
        scratchRowBytes = null
    }

    private fun copyRegionToBitmap(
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
        val requiredRowBytes = width * pixelStride
        val savedPos = buffer.position()
        return synchronized(poolLock) {
            if (bitmap.isRecycled) return@synchronized null
            try {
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
                        pixels[outRowOffset + tx] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                if (bitmap.isRecycled) return@synchronized null
                bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
                bitmap
            } catch (e: Exception) {
                Log.e(TAG, "Failed to copy $errorContext to inference bitmap", e)
                null
            } finally {
                try {
                    buffer.position(savedPos)
                } catch (e: Exception) {
                    Log.d(TAG, "Non-critical: ${e.message}")
                }
            }
        }
    }

    companion object {
        private const val TAG = "InferenceBitmapPool"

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
