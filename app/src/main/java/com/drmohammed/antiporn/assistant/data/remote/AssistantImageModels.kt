package com.drmohammed.antiporn.assistant.data.remote

import androidx.annotation.StringRes

const val MAX_IMAGES_PER_MESSAGE = 2
const val MAX_IMAGE_DECODED_BYTES = 2 * 1024 * 1024
const val MAX_IMAGE_DIMENSION_PX = 1280
const val DEFAULT_JPEG_QUALITY = 82
internal const val THUMBNAIL_MAX_DIMENSION_PX = 256

/**
 * In-memory image attachment prepared for multimodal assistant requests.
 * [toString] intentionally omits raw [previewBytes] and [dataBase64] to prevent log leakage.
 */
data class AssistantImageAttachment(
    val id: String,
    val mimeType: String,
    val dataBase64: String,
    val sizeBytes: Int,
    val previewBytes: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AssistantImageAttachment) return false
        return id == other.id &&
            mimeType == other.mimeType &&
            dataBase64 == other.dataBase64 &&
            sizeBytes == other.sizeBytes &&
            previewBytes.contentEquals(other.previewBytes)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + dataBase64.hashCode()
        result = 31 * result + sizeBytes
        result = 31 * result + previewBytes.contentHashCode()
        return result
    }

    override fun toString(): String =
        "AssistantImageAttachment(id=$id, mimeType=$mimeType, sizeBytes=$sizeBytes, previewBytesSize=${previewBytes.size})"
}

sealed class ImageProcessingResult {
    data class Success(val attachment: AssistantImageAttachment) : ImageProcessingResult()
    data class TooLarge(@StringRes val messageResId: Int) : ImageProcessingResult()
    data class UnsupportedOrInvalid(@StringRes val messageResId: Int) : ImageProcessingResult()
}
