package com.drmohammed.antiporn.assistant.domain

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.util.Base64
import androidx.annotation.RequiresApi
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.remote.AssistantImageAttachment
import com.drmohammed.antiporn.assistant.data.remote.DEFAULT_JPEG_QUALITY
import com.drmohammed.antiporn.assistant.data.remote.ImageProcessingResult
import com.drmohammed.antiporn.assistant.data.remote.MAX_IMAGE_DECODED_BYTES
import com.drmohammed.antiporn.assistant.data.remote.MAX_IMAGE_DIMENSION_PX
import com.drmohammed.antiporn.assistant.data.remote.THUMBNAIL_MAX_DIMENSION_PX
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

internal fun computeScaledDimensions(srcW: Int, srcH: Int, maxDim: Int): Pair<Int, Int> {
    if (srcW <= 0 || srcH <= 0 || maxDim <= 0) return 0 to 0
    if (srcW <= maxDim && srcH <= maxDim) return srcW to srcH
    val scale = maxDim.toDouble() / maxOf(srcW, srcH).toDouble()
    return (srcW * scale).roundToInt().coerceIn(1, maxDim) to (srcH * scale).roundToInt().coerceIn(1, maxDim)
}

internal fun computeInSampleSize(srcW: Int, srcH: Int, maxDim: Int): Int {
    if (srcW <= 0 || srcH <= 0 || maxDim <= 0) return 1
    var sampleSize = 1
    val maxLong = maxDim.toLong()
    var halfLargest = maxOf(srcW, srcH).toLong() / 2L
    while (halfLargest >= maxLong && sampleSize < (1 shl 15)) {
        sampleSize *= 2
        halfLargest /= 2L
    }
    return sampleSize
}

internal fun shouldReuseCompressedThumbnail(
    width: Int,
    height: Int,
    compressedByteSize: Int,
    maxDimPx: Int,
    maxReuseBytes: Int
): Boolean = maxOf(width, height) <= maxDimPx && compressedByteSize <= maxReuseBytes

/**
 * Safely decodes compressed thumbnail bytes bounded by [maxDimPx] using `inJustDecodeBounds`
 * and [computeInSampleSize], logging decode or OOM failures instead of swallowing them.
 */
internal fun decodeSampledBitmap(bytes: ByteArray, maxDimPx: Int, tag: String): Bitmap? {
    if (bytes.isEmpty() || maxDimPx <= 0) return null
    return try {
        val boundsOpts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, maxDimPx)
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    } catch (oom: OutOfMemoryError) {
        Timber.tag(tag).w(oom, "Out of memory decoding thumbnail bitmap")
        null
    } catch (e: Exception) {
        Timber.tag(tag).w(e, "Failed to decode thumbnail bitmap")
        null
    }
}

/**
 * Safely decodes, downscales, strips EXIF/GPS metadata by re-encoding to JPEG,
 * and builds an in-memory thumbnail + Base64 payload for assistant multimodal requests.
 */
class AssistantImageProcessor(context: Context) {

    private class RawImageTooLargeException : Exception()

    private val appContext: Context = context.applicationContext

    companion object {
        private const val TAG = "Hisn_ImageProcessor"
        private const val JPEG_MIME_TYPE = "image/jpeg"
        private const val THUMBNAIL_JPEG_QUALITY = 70
        private const val THUMBNAIL_REUSE_BYTE_THRESHOLD = 64 * 1024
        private const val MAX_RAW_IMAGE_BYTES = 25 * 1024 * 1024
        private val JPEG_QUALITY_LADDER = intArrayOf(DEFAULT_JPEG_QUALITY, 68, 55, 42)
    }

    suspend fun processUri(uri: Uri): ImageProcessingResult = withContext(Dispatchers.IO) {
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != ContentResolver.SCHEME_CONTENT) {
            return@withContext unsupportedResult()
        }

        val declaredMime = try {
            appContext.contentResolver.getType(uri)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to query MIME type for image attachment")
            null
        }
        if (declaredMime != null &&
            !declaredMime.startsWith("image/", ignoreCase = true) &&
            !declaredMime.equals("application/octet-stream", ignoreCase = true)
        ) {
            return@withContext unsupportedResult()
        }

        var bitmap: Bitmap? = null
        try {
            bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                decodeWithImageDecoder(uri)
            } else {
                decodeWithBitmapFactory(uri)
            } ?: return@withContext unsupportedResult()

            if (bitmap.width <= 0 || bitmap.height <= 0) {
                return@withContext unsupportedResult()
            }

            return@withContext encodeProcessedBitmap(bitmap)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: RawImageTooLargeException) {
            tooLargeResult()
        } catch (oom: OutOfMemoryError) {
            Timber.tag(TAG).w(oom, "Out of memory while processing image attachment")
            tooLargeResult()
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "Permission denied while reading image attachment")
            unsupportedResult()
        } catch (ioe: IOException) {
            Timber.tag(TAG).w(ioe, "I/O error while decoding image attachment")
            unsupportedResult()
        } catch (e: RuntimeException) {
            Timber.tag(TAG).w(e, "Failed to decode image attachment")
            unsupportedResult()
        } finally {
            if (bitmap != null && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    /**
     * Scales down (if needed), re-encodes strictly in RAM as JPEG (stripping metadata),
     * generates preview bytes and Base64 payload, and safely recycles temporary bitmaps.
     */
    suspend fun processBitmap(
        source: Bitmap,
        recycleSource: Boolean = true
    ): ImageProcessingResult = withContext(Dispatchers.IO) {
        var scaled: Bitmap? = null
        try {
            if (source.isRecycled || source.width <= 0 || source.height <= 0) {
                return@withContext unsupportedResult()
            }
            val (targetW, targetH) = computeScaledDimensions(
                source.width,
                source.height,
                MAX_IMAGE_DIMENSION_PX
            )
            val working = if (targetW > 0 && targetH > 0 && (targetW != source.width || targetH != source.height)) {
                Bitmap.createScaledBitmap(source, targetW, targetH, true).also {
                    if (it !== source) scaled = it
                }
            } else {
                source
            }
            encodeProcessedBitmap(working)
        } catch (ce: CancellationException) {
            throw ce
        } catch (oom: OutOfMemoryError) {
            Timber.tag(TAG).w(oom, "Out of memory while processing bitmap")
            tooLargeResult()
        } catch (e: RuntimeException) {
            Timber.tag(TAG).w(e, "Failed to process bitmap")
            unsupportedResult()
        } finally {
            scaled?.takeIf { !it.isRecycled }?.recycle()
            if (recycleSource && !source.isRecycled) {
                source.recycle()
            }
        }
    }

    private fun encodeProcessedBitmap(bitmap: Bitmap): ImageProcessingResult {
        // Re-encoding to JPEG strips all EXIF/GPS/camera metadata for privacy.
        val jpegBytes = compressWithinLimit(bitmap) ?: return tooLargeResult()
        if (jpegBytes.isEmpty()) return unsupportedResult()
        val previewBytes = createThumbnailBytes(bitmap, jpegBytes)
        val dataBase64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        return ImageProcessingResult.Success(
            AssistantImageAttachment(
                id = UUID.randomUUID().toString(),
                mimeType = JPEG_MIME_TYPE,
                dataBase64 = dataBase64,
                sizeBytes = jpegBytes.size,
                previewBytes = previewBytes
            )
        )
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun decodeWithImageDecoder(uri: Uri): Bitmap {
        val source = ImageDecoder.createSource(appContext.contentResolver, uri)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val srcW = info.size.width
            val srcH = info.size.height
            require(srcW > 0 && srcH > 0) { "Invalid image dimensions" }
            val (targetW, targetH) = computeScaledDimensions(srcW, srcH, MAX_IMAGE_DIMENSION_PX)
            if (targetW > 0 && targetH > 0 && (targetW != srcW || targetH != srcH)) {
                decoder.setTargetSize(targetW, targetH)
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
        }
    }

    private fun decodeWithBitmapFactory(uri: Uri): Bitmap? {
        val bytes = readBoundedBytes(uri) ?: return null
        if (bytes.isEmpty()) return null

        val orientation = readExifOrientation(bytes)
        val boundsOpts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)

        val srcW = boundsOpts.outWidth
        val srcH = boundsOpts.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(srcW, srcH, MAX_IMAGE_DIMENSION_PX)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var current = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
        var returned = false
        try {
            val oriented = applyExifOrientation(current, orientation)
            if (oriented !== current) {
                current.recycle()
                current = oriented
            }

            val (targetW, targetH) = computeScaledDimensions(
                current.width,
                current.height,
                MAX_IMAGE_DIMENSION_PX
            )
            if (targetW > 0 && targetH > 0 && (targetW != current.width || targetH != current.height)) {
                val scaled = Bitmap.createScaledBitmap(current, targetW, targetH, true)
                if (scaled !== current) {
                    current.recycle()
                    current = scaled
                }
            }
            returned = true
            return current
        } finally {
            if (!returned && !current.isRecycled) {
                current.recycle()
            }
        }
    }

    private fun readBoundedBytes(uri: Uri): ByteArray? {
        val stream = appContext.contentResolver.openInputStream(uri) ?: return null
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                if (total > MAX_RAW_IMAGE_BYTES) {
                    throw RawImageTooLargeException()
                }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun readExifOrientation(bytes: ByteArray): Int = try {
        ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    } catch (e: IOException) {
        Timber.tag(TAG).w(e, "Failed to read EXIF orientation")
        ExifInterface.ORIENTATION_NORMAL
    } catch (e: RuntimeException) {
        Timber.tag(TAG).w(e, "Failed to parse EXIF orientation")
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(-90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(-90f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun compressWithinLimit(bitmap: Bitmap): ByteArray? {
        for (quality in JPEG_QUALITY_LADDER) {
            val out = ByteArrayOutputStream()
            val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (!ok) return ByteArray(0)
            val bytes = out.toByteArray()
            if (bytes.size <= MAX_IMAGE_DECODED_BYTES) {
                return bytes
            }
        }
        return null
    }

    private fun createThumbnailBytes(source: Bitmap, compressedBytes: ByteArray): ByteArray {
        if (shouldReuseCompressedThumbnail(
                width = source.width,
                height = source.height,
                compressedByteSize = compressedBytes.size,
                maxDimPx = THUMBNAIL_MAX_DIMENSION_PX,
                maxReuseBytes = THUMBNAIL_REUSE_BYTE_THRESHOLD
            )
        ) {
            return compressedBytes
        }
        val (thumbW, thumbH) = computeScaledDimensions(
            source.width,
            source.height,
            THUMBNAIL_MAX_DIMENSION_PX
        )
        if (thumbW <= 0 || thumbH <= 0) return ByteArray(0)

        var thumb: Bitmap? = null
        return try {
            thumb = Bitmap.createScaledBitmap(source, thumbW, thumbH, true)
            val out = ByteArrayOutputStream()
            if (thumb.compress(Bitmap.CompressFormat.JPEG, THUMBNAIL_JPEG_QUALITY, out)) {
                out.toByteArray()
            } else {
                ByteArray(0)
            }
        } catch (oom: OutOfMemoryError) {
            Timber.tag(TAG).w(oom, "Out of memory while generating image thumbnail")
            ByteArray(0)
        } finally {
            if (thumb != null && thumb !== source && !thumb.isRecycled) {
                thumb.recycle()
            }
        }
    }

    private fun tooLargeResult(): ImageProcessingResult.TooLarge =
        ImageProcessingResult.TooLarge(R.string.assistant_image_too_large)

    private fun unsupportedResult(): ImageProcessingResult.UnsupportedOrInvalid =
        ImageProcessingResult.UnsupportedOrInvalid(R.string.assistant_image_unsupported)
}
