package com.drmohammed.antiporn.plus.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import kotlin.math.max

data class EncodedReceiptImage(
    val bytes: ByteArray,
    val mimeType: String,
    val previewBitmap: Bitmap
)

/**
 * Safely decodes, downscales, and JPEG-compresses optional payment receipt images off the main thread.
 * Ensures the encoded payload never exceeds [MAX_BYTES].
 */
object PlusReceiptImageHelper {

    private const val TAG = "Hisn_PlusReceiptImg"
    private const val MAX_DIMENSION_PX = 1280
    private const val MAX_BYTES = 1_500_000
    private val QUALITY_STEPS = intArrayOf(82, 70, 58, 45, 32)

    suspend fun loadAndCompress(context: Context, uri: Uri): EncodedReceiptImage? = withContext(Dispatchers.IO) {
        val resolver = context.applicationContext.contentResolver
        var rawBitmap: Bitmap? = null
        var scaled: Bitmap? = null
        var returned = false
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            } ?: return@withContext null

            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
            val maxSide = max(bounds.outWidth, bounds.outHeight)

            var sampleSize = 1
            while (maxSide / sampleSize > MAX_DIMENSION_PX * 2) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val decoded = resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: return@withContext null
            rawBitmap = decoded

            val resized = scaleDownIfNeeded(decoded)
            scaled = resized
            if (resized !== decoded && !decoded.isRecycled) {
                decoded.recycle()
                rawBitmap = null
            }

            for (quality in QUALITY_STEPS) {
                val out = ByteArrayOutputStream()
                resized.compress(Bitmap.CompressFormat.JPEG, quality, out)
                val bytes = out.toByteArray()
                if (bytes.size <= MAX_BYTES) {
                    returned = true
                    return@withContext EncodedReceiptImage(
                        bytes = bytes,
                        mimeType = "image/jpeg",
                        previewBitmap = resized
                    )
                }
            }

            null
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Failed decoding/compressing receipt image")
            null
        } finally {
            if (!returned) {
                scaled?.takeIf { !it.isRecycled }?.recycle()
                rawBitmap?.takeIf { !it.isRecycled }?.recycle()
            }
        }
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap): Bitmap {
        val maxSide = max(bitmap.width, bitmap.height)
        if (maxSide <= MAX_DIMENSION_PX) return bitmap
        val ratio = MAX_DIMENSION_PX.toFloat() / maxSide.toFloat()
        val targetW = (bitmap.width * ratio).toInt().coerceAtLeast(1)
        val targetH = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }
}
