package com.drmohammed.antiporn.assistant

import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.assistant.data.remote.AssistantApiClient
import com.drmohammed.antiporn.assistant.data.remote.AssistantApiResult
import com.drmohammed.antiporn.assistant.data.remote.AssistantImageAttachment
import com.drmohammed.antiporn.assistant.data.remote.MAX_IMAGE_DIMENSION_PX
import com.drmohammed.antiporn.assistant.domain.AssembledContextWindow
import com.drmohammed.antiporn.assistant.domain.DeviceContextSnapshot
import com.drmohammed.antiporn.assistant.domain.SendMessageOutcome
import com.drmohammed.antiporn.assistant.domain.buildImageOnlyPlaceholder
import com.drmohammed.antiporn.assistant.domain.computeInSampleSize
import com.drmohammed.antiporn.assistant.domain.computeScaledDimensions
import com.drmohammed.antiporn.assistant.domain.shouldReuseCompressedThumbnail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantImageSupportTest {

    private fun sampleDeviceContext() = DeviceContextSnapshot(
        manufacturer = "Google",
        model = "Pixel 8",
        androidVersion = "15",
        sdkInt = 35,
        appVersionName = "1.99.7",
        appVersionCode = 66L,
        channel = "beta",
        isDeviceOwner = true,
        isAccessibilityEnabled = true,
        isAccessibilityRequired = false,
        hasWriteSecureSettings = true,
        isPrivateDnsActive = true,
        isVpnActive = false,
        isIgnoringBatteryOptimizations = true,
        isCurfewActive = false,
        isFortressActive = false,
        language = "ar"
    )

    private fun sampleContextWindow() = AssembledContextWindow(
        rollingSummary = "",
        memoryNotes = emptyList(),
        recentMessages = emptyList(),
        approxCharCount = 0
    )

    private fun sampleAttachment(
        id: String = "img-1",
        base64: String = "SECRET_BASE64_PAYLOAD_ABC123",
        preview: ByteArray = byteArrayOf(1, 2, 3, 4)
    ) = AssistantImageAttachment(
        id = id,
        mimeType = "image/jpeg",
        dataBase64 = base64,
        sizeBytes = 1234,
        previewBytes = preview
    )

    @Test
    fun `computeScaledDimensions scales landscape portrait and keeps small or invalid inputs safe`() {
        assertEquals(1280 to 960, computeScaledDimensions(4000, 3000, MAX_IMAGE_DIMENSION_PX))
        assertEquals(576 to 1280, computeScaledDimensions(1080, 2400, MAX_IMAGE_DIMENSION_PX))
        assertEquals(800 to 600, computeScaledDimensions(800, 600, MAX_IMAGE_DIMENSION_PX))
        assertEquals(1280 to 1, computeScaledDimensions(10_000, 5, MAX_IMAGE_DIMENSION_PX))
        assertEquals(0 to 0, computeScaledDimensions(0, 500, MAX_IMAGE_DIMENSION_PX))
        assertEquals(0 to 0, computeScaledDimensions(500, -10, MAX_IMAGE_DIMENSION_PX))
        assertEquals(0 to 0, computeScaledDimensions(500, 500, 0))
    }

    @Test
    fun `computeInSampleSize returns safe powers of two`() {
        assertEquals(1, computeInSampleSize(1200, 800, MAX_IMAGE_DIMENSION_PX))
        assertEquals(1, computeInSampleSize(2559, 1920, MAX_IMAGE_DIMENSION_PX))
        assertEquals(2, computeInSampleSize(2560, 1920, MAX_IMAGE_DIMENSION_PX))
        assertEquals(2, computeInSampleSize(4000, 3000, MAX_IMAGE_DIMENSION_PX))
        assertEquals(8, computeInSampleSize(12_000, 9_000, MAX_IMAGE_DIMENSION_PX))
        assertEquals(1, computeInSampleSize(0, 3000, MAX_IMAGE_DIMENSION_PX))
    }

    @Test
    fun `shouldReuseCompressedThumbnail requires both small dimensions and small byte size`() {
        assertTrue(shouldReuseCompressedThumbnail(256, 192, 40_000, 256, 64 * 1024))
        assertFalse(shouldReuseCompressedThumbnail(1280, 960, 40_000, 256, 64 * 1024))
        assertFalse(shouldReuseCompressedThumbnail(256, 256, 70_000, 256, 64 * 1024))
        assertFalse(shouldReuseCompressedThumbnail(1280, 960, 150_000, 256, 64 * 1024))
    }

    @Test
    fun `normalizeEndpoint enforces https and appends chat path`() {
        assertEquals(
            "https://assistant.example.com/v1/chat",
            AssistantApiClient.normalizeEndpoint("https://assistant.example.com/")
        )
        assertEquals(
            "https://assistant.example.com/v1/chat",
            AssistantApiClient.normalizeEndpoint("https://assistant.example.com/v1/chat")
        )
        assertEquals("", AssistantApiClient.normalizeEndpoint("http://assistant.example.com"))
        assertEquals("", AssistantApiClient.normalizeEndpoint("ftp://assistant.example.com"))
        assertEquals("", AssistantApiClient.normalizeEndpoint("not a valid url"))
        assertEquals("", AssistantApiClient.normalizeEndpoint("   "))
    }

    @Test
    fun `AssistantImageAttachment toString never leaks base64 data`() {
        val secretBase64 = "iVBORw0KGgoAAAANSUhEUgAAA_TOP_SECRET"
        val attachment = sampleAttachment(base64 = secretBase64)

        val rendered = attachment.toString()

        assertFalse("toString leaked base64 payload", rendered.contains(secretBase64))
        assertTrue(rendered.contains("img-1"))
        assertTrue(rendered.contains("image/jpeg"))
    }

    @Test
    fun `AssistantImageAttachment equals and hashCode compare ByteArray contents`() {
        val a = sampleAttachment(preview = byteArrayOf(10, 20, 30))
        val b = sampleAttachment(preview = byteArrayOf(10, 20, 30))
        val c = sampleAttachment(preview = byteArrayOf(10, 20, 99))

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
    }

    @Test
    fun `buildRequestPayload omits images when empty and includes exact shape when present`() {
        val withoutImages = AssistantApiClient.buildRequestPayload(
            sessionId = "s-1",
            userMessage = "مرحبا",
            mode = "chat",
            contextWindow = sampleContextWindow(),
            deviceContext = sampleDeviceContext()
        )
        assertFalse(withoutImages.has("images"))

        val img1 = sampleAttachment(id = "a", base64 = "QUJD")
        val img2 = sampleAttachment(id = "b", base64 = "REVG")
        val withImages = AssistantApiClient.buildRequestPayload(
            sessionId = "s-1",
            userMessage = "",
            mode = "chat",
            contextWindow = sampleContextWindow(),
            deviceContext = sampleDeviceContext(),
            images = listOf(img1, img2)
        )
        assertTrue(withImages.has("images"))
        val array = withImages.getJSONArray("images")
        assertEquals(2, array.length())

        val first = array.getJSONObject(0)
        assertEquals("image/jpeg", first.getString("mimeType"))
        assertEquals("QUJD", first.getString("dataBase64"))
        assertEquals(2, first.length())

        val second = array.getJSONObject(1)
        assertEquals("image/jpeg", second.getString("mimeType"))
        assertEquals("REVG", second.getString("dataBase64"))
        assertEquals(2, second.length())
    }

    @Test
    fun `mapHttpResponseBody parses image quotas error codes and 413 fallback`() {
        val ok = AssistantApiClient.mapHttpResponseBody(
            statusCode = 200,
            body = """{"reply":"ok","remainingToday":18,"imageRemainingToday":0,"dailyLimit":20,"imageDailyLimit":3}""",
            isArabic = false
        ) as AssistantApiResult.Success
        assertEquals(18, ok.remainingToday)
        assertEquals(0, ok.imageRemainingToday)
        assertEquals(20, ok.dailyLimit)
        assertEquals(3, ok.imageDailyLimit)

        val limited = AssistantApiClient.mapHttpResponseBody(
            statusCode = 429,
            body = """{"error":"image_daily_limit_exceeded","messageEn":"Daily image limit reached","retryAfterSeconds":3600,"remainingToday":15,"imageRemainingToday":0}""",
            retryAfterHeader = "-5",
            isArabic = false
        ) as AssistantApiResult.RateLimited
        assertEquals("image_daily_limit_exceeded", limited.errorCode)
        assertEquals(3600, limited.retryAfterSeconds)
        assertEquals(15, limited.remainingToday)
        assertEquals(0, limited.imageRemainingToday)
        assertEquals("Daily image limit reached", limited.message)

        val limitedZeroHeader = AssistantApiClient.mapHttpResponseBody(
            statusCode = 429,
            body = """{"error":"minute_limit_exceeded","retryAfterSeconds":45}""",
            retryAfterHeader = "0",
            isArabic = false
        ) as AssistantApiResult.RateLimited
        assertEquals(45, limitedZeroHeader.retryAfterSeconds)

        val paused = AssistantApiClient.mapHttpResponseBody(
            statusCode = 503,
            body = """{"error":"images_disabled","messageEn":"Images disabled"}""",
            isArabic = false
        ) as AssistantApiResult.ServicePaused
        assertEquals("images_disabled", paused.errorCode)

        val tooLargePayload = AssistantApiClient.mapHttpResponseBody(
            statusCode = 413,
            body = """{"error":"payload_too_large"}""",
            isArabic = true
        ) as AssistantApiResult.Error
        assertEquals(413, tooLargePayload.statusCode)
        assertEquals("payload_too_large", tooLargePayload.errorCode)
        assertEquals("", tooLargePayload.message)

        val tooLargeImage = AssistantApiClient.mapHttpResponseBody(
            statusCode = 413,
            body = """{"error":"image_too_large","messageAr":"الصورة كبيرة"}""",
            isArabic = true
        ) as AssistantApiResult.Error
        assertEquals(413, tooLargeImage.statusCode)
        assertEquals("image_too_large", tooLargeImage.errorCode)
        assertEquals("الصورة كبيرة", tooLargeImage.message)
    }

    @Test
    fun `SendMessageOutcome preserves backward compatibility and carries failedImages`() {
        val img = sampleAttachment()
        val msg = AssistantMessageEntity(
            id = 1L,
            sessionId = "s-1",
            role = AssistantMessageEntity.ROLE_ASSISTANT,
            content = "Done",
            createdAtMs = 1L
        )
        val legacySuccess = SendMessageOutcome.Success(msg, emptyList(), remainingToday = 10)
        assertEquals(null, legacySuccess.imageRemainingToday)

        val imgSuccess = SendMessageOutcome.Success(msg, emptyList(), remainingToday = 10, imageRemainingToday = 2)
        assertEquals(2, imgSuccess.imageRemainingToday)

        val legacyError = SendMessageOutcome.Error(500, "boom", "draft")
        assertTrue(legacyError.failedImages.isEmpty())

        val err = SendMessageOutcome.Error(429, "limit", "draft", failedImages = listOf(img), errorCode = "image_daily_limit_exceeded")
        val paused = SendMessageOutcome.ServicePaused("paused", "draft", failedImages = listOf(img), errorCode = "images_disabled")
        val limited = SendMessageOutcome.RateLimited(
            retryAfterSeconds = 15,
            message = "slow",
            failedUserText = "draft",
            failedImages = listOf(img),
            errorCode = "minute_limit_exceeded",
            remainingToday = 5,
            imageRemainingToday = 1
        )

        assertEquals(listOf(img), err.failedImages)
        assertEquals("image_daily_limit_exceeded", err.errorCode)
        assertEquals(listOf(img), paused.failedImages)
        assertEquals("images_disabled", paused.errorCode)
        assertEquals(listOf(img), limited.failedImages)
        assertEquals(5, limited.remainingToday)
        assertEquals(1, limited.imageRemainingToday)

        assertEquals("صورة مرفقة", buildImageOnlyPlaceholder(1, isArabic = true))
        assertEquals("2 صور مرفقة", buildImageOnlyPlaceholder(2, isArabic = true))
        assertEquals("Attached image", buildImageOnlyPlaceholder(1, isArabic = false))
        assertEquals("2 attached images", buildImageOnlyPlaceholder(2, isArabic = false))
    }
}
