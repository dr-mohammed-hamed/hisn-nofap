package com.drmohammed.antiporn.assistant

import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantSessionEntity
import com.drmohammed.antiporn.assistant.data.remote.AssistantImageAttachment
import com.drmohammed.antiporn.assistant.domain.SendMessageOutcome
import com.drmohammed.antiporn.assistant.domain.buildImageOnlyPlaceholder
import com.drmohammed.antiporn.assistant.ui.AssistantChatItem
import com.drmohammed.antiporn.assistant.ui.AssistantOutcomeReducer
import com.drmohammed.antiporn.assistant.ui.AssistantUiState
import com.drmohammed.antiporn.assistant.ui.isImageOnlyPlaceholder
import com.drmohammed.antiporn.assistant.ui.lowQuotaMessageResId
import com.drmohammed.antiporn.assistant.ui.resolveActiveSessionTitle
import com.drmohammed.antiporn.assistant.ui.withPlusEntitlement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantUiReducerTest {

    private fun sampleMessage(
        id: Long = 1L,
        content: String = "hello"
    ) = AssistantMessageEntity(
        id = id,
        sessionId = "session-1",
        role = AssistantMessageEntity.ROLE_USER,
        content = content,
        createdAtMs = 1000L
    )

    private fun sampleAttachment(
        id: String = "img-1",
        preview: ByteArray = byteArrayOf(1, 2, 3)
    ) = AssistantImageAttachment(
        id = id,
        mimeType = "image/jpeg",
        dataBase64 = "QUJD",
        sizeBytes = 3,
        previewBytes = preview
    )

    private fun resolveStub(resId: Int, formatArg: Int?): String = when (resId) {
        R.string.assistant_error_offline -> "offline"
        R.string.assistant_error_paused -> "paused"
        R.string.assistant_error_rate_limited -> "retry:$formatArg"
        R.string.assistant_error_rate_limited_generic -> "rate_limited"
        R.string.assistant_error_plus_fair_use -> "plus_fair_use"
        R.string.assistant_error_plus_image_fair_use -> "plus_image_fair_use"
        R.string.assistant_error_payload_too_large -> "payload_too_large_fallback"
        R.string.assistant_error_image_too_large -> "image_too_large_fallback"
        R.string.assistant_error_generic -> "generic_error"
        else -> "res_$resId"
    }

    @Test
    fun `reduce Success updates quotas and preserves existing values when server omits them`() {
        val assistantMsg = sampleMessage(id = 2L, content = "reply").copy(
            role = AssistantMessageEntity.ROLE_ASSISTANT
        )
        val initial = AssistantUiState(
            isLoading = true,
            remainingToday = 10,
            imageRemainingToday = 3,
            errorBanner = "stale"
        )

        val updated = AssistantOutcomeReducer.reduce(
            current = initial,
            outcome = SendMessageOutcome.Success(
                assistantMessage = assistantMsg,
                actions = emptyList(),
                remainingToday = 9,
                imageRemainingToday = 2
            ),
            resolveString = ::resolveStub
        )
        assertFalse(updated.isLoading)
        assertNull(updated.errorBanner)
        assertEquals(9, updated.remainingToday)
        assertEquals(2, updated.imageRemainingToday)

        val preserved = AssistantOutcomeReducer.reduce(
            current = updated,
            outcome = SendMessageOutcome.Success(
                assistantMessage = assistantMsg,
                actions = emptyList(),
                remainingToday = null,
                imageRemainingToday = null
            ),
            resolveString = ::resolveStub
        )
        assertEquals(9, preserved.remainingToday)
        assertEquals(2, preserved.imageRemainingToday)
    }

    @Test
    fun `reduce Error RateLimited and ServicePaused restore draft text and images`() {
        val img1 = sampleAttachment(id = "a", preview = byteArrayOf(5, 6))
        val img2 = sampleAttachment(id = "b", preview = byteArrayOf(7, 8))
        val initial = AssistantUiState(isLoading = true)

        val errorState = AssistantOutcomeReducer.reduce(
            current = initial,
            outcome = SendMessageOutcome.Error(
                statusCode = 500,
                message = "boom",
                failedUserText = "check this screenshot",
                failedImages = listOf(img1)
            ),
            resolveString = ::resolveStub
        )
        assertFalse(errorState.isLoading)
        assertEquals("check this screenshot", errorState.restoredDraftText)
        assertEquals(listOf(img1), errorState.pendingImages)
        assertTrue(errorState.restoredImages.isEmpty())
        assertEquals("boom", errorState.errorBanner)

        val rateLimitedImageOnly = AssistantOutcomeReducer.reduce(
            current = initial,
            outcome = SendMessageOutcome.RateLimited(
                retryAfterSeconds = 30,
                message = "",
                failedUserText = "   ",
                failedImages = listOf(img1, img2),
                errorCode = "minute_limit_exceeded"
            ),
            resolveString = ::resolveStub
        )
        assertFalse(rateLimitedImageOnly.isLoading)
        assertNull(rateLimitedImageOnly.restoredDraftText)
        assertEquals(listOf(img1, img2), rateLimitedImageOnly.pendingImages)
        assertTrue(rateLimitedImageOnly.restoredImages.isEmpty())
        assertEquals("retry:30", rateLimitedImageOnly.errorBanner)

        val pausedImageOnly = AssistantOutcomeReducer.reduce(
            current = initial,
            outcome = SendMessageOutcome.ServicePaused(
                message = "",
                failedUserText = "",
                failedImages = listOf(img2)
            ),
            resolveString = ::resolveStub
        )
        assertFalse(pausedImageOnly.isLoading)
        assertNull(pausedImageOnly.restoredDraftText)
        assertEquals(listOf(img2), pausedImageOnly.pendingImages)
        assertTrue(pausedImageOnly.restoredImages.isEmpty())
        assertEquals("paused", pausedImageOnly.errorBanner)
    }

    @Test
    fun `reduce prefers server message for daily caps updates quotas and drops rejected images`() {
        val img = sampleAttachment(id = "img-rejected")
        val initial = AssistantUiState(isLoading = true, remainingToday = 10, imageRemainingToday = 2)

        val imageDailyLimit = AssistantOutcomeReducer.reduce(
            current = initial,
            outcome = SendMessageOutcome.RateLimited(
                retryAfterSeconds = 3600,
                message = "Daily image quota reached",
                failedUserText = "Check this",
                failedImages = listOf(img),
                errorCode = "image_daily_limit_exceeded",
                remainingToday = 9,
                imageRemainingToday = 0
            ),
            resolveString = ::resolveStub
        )
        assertEquals("Daily image quota reached", imageDailyLimit.errorBanner)
        assertEquals(9, imageDailyLimit.remainingToday)
        assertEquals(0, imageDailyLimit.imageRemainingToday)
        assertEquals("Check this", imageDailyLimit.restoredDraftText)
        assertTrue(imageDailyLimit.pendingImages.isEmpty())
        assertTrue(imageDailyLimit.restoredImages.isEmpty())

        val dailyLimit = AssistantOutcomeReducer.reduce(
            current = initial,
            outcome = SendMessageOutcome.RateLimited(
                retryAfterSeconds = 3600,
                message = "Daily message quota reached",
                failedUserText = "Hi",
                errorCode = "daily_limit_exceeded",
                remainingToday = 0
            ),
            resolveString = ::resolveStub
        )
        assertEquals("Daily message quota reached", dailyLimit.errorBanner)
        assertEquals(0, dailyLimit.remainingToday)

        val globalDailyCap = AssistantOutcomeReducer.reduce(
            current = initial,
            outcome = SendMessageOutcome.RateLimited(
                retryAfterSeconds = 3600,
                message = "Service daily cap reached",
                errorCode = "global_daily_cap_exceeded"
            ),
            resolveString = ::resolveStub
        )
        assertEquals("Service daily cap reached", globalDailyCap.errorBanner)

        val imagesDisabled = AssistantOutcomeReducer.reduce(
            current = initial,
            outcome = SendMessageOutcome.ServicePaused(
                message = "Images disabled",
                failedUserText = "Keep text",
                failedImages = listOf(img),
                errorCode = "images_disabled"
            ),
            resolveString = ::resolveStub
        )
        assertEquals("Keep text", imagesDisabled.restoredDraftText)
        assertTrue(imagesDisabled.pendingImages.isEmpty())
        assertTrue(imagesDisabled.restoredImages.isEmpty())

        val payloadTooLarge = AssistantOutcomeReducer.reduce(
            current = initial,
            outcome = SendMessageOutcome.Error(
                statusCode = 413,
                message = "",
                failedUserText = "Long text",
                failedImages = listOf(img),
                errorCode = "payload_too_large"
            ),
            resolveString = ::resolveStub
        )
        assertEquals("payload_too_large_fallback", payloadTooLarge.errorBanner)
        assertEquals(listOf(img), payloadTooLarge.pendingImages)

        val imageTooLarge = AssistantOutcomeReducer.reduce(
            current = initial,
            outcome = SendMessageOutcome.Error(
                statusCode = 413,
                message = "",
                failedUserText = "Caption",
                failedImages = listOf(img),
                errorCode = "image_too_large"
            ),
            resolveString = ::resolveStub
        )
        assertEquals("image_too_large_fallback", imageTooLarge.errorBanner)
        assertTrue(imageTooLarge.pendingImages.isEmpty())
    }

    @Test
    fun `UserMessage equals and hashCode compare ByteArray thumbnail contents`() {
        val entity = sampleMessage()
        val same1 = AssistantChatItem.UserMessage(entity, listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5)))
        val same2 = AssistantChatItem.UserMessage(entity, listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5)))
        val diffBytes = AssistantChatItem.UserMessage(entity, listOf(byteArrayOf(1, 2, 9), byteArrayOf(4, 5)))
        val diffCount = AssistantChatItem.UserMessage(entity, listOf(byteArrayOf(1, 2, 3)))

        assertEquals(same1, same2)
        assertEquals(same1.hashCode(), same2.hashCode())
        assertNotEquals(same1, diffBytes)
        assertNotEquals(same1, diffCount)
    }

    @Test
    fun `lowQuotaMessageResId returns strings only for 3 2 and 1`() {
        assertNull(lowQuotaMessageResId(null))
        assertNull(lowQuotaMessageResId(-1))
        assertNull(lowQuotaMessageResId(0))
        assertNull(lowQuotaMessageResId(4))
        assertNull(lowQuotaMessageResId(20))
        assertEquals(R.string.assistant_quota_low_3, lowQuotaMessageResId(3))
        assertEquals(R.string.assistant_quota_low_2, lowQuotaMessageResId(2))
        assertEquals(R.string.assistant_quota_low_1, lowQuotaMessageResId(1))
    }

    @Test
    fun `withPlusEntitlement clears stale Free quotas on upgrade and preserves Plus quotas when already active`() {
        val exhaustedFree = AssistantUiState(
            isPlusActive = false,
            remainingToday = 0,
            imageRemainingToday = 0
        )

        val upgraded = exhaustedFree.withPlusEntitlement(isPlusActive = true)
        assertTrue(upgraded.isPlusActive)
        assertNull(upgraded.remainingToday)
        assertNull(upgraded.imageRemainingToday)

        val plusWithFairUseExhausted = AssistantUiState(
            isPlusActive = true,
            remainingToday = 0,
            imageRemainingToday = 0
        )
        val stillPlus = plusWithFairUseExhausted.withPlusEntitlement(isPlusActive = true)
        assertTrue(stillPlus.isPlusActive)
        assertEquals(0, stillPlus.remainingToday)
        assertEquals(0, stillPlus.imageRemainingToday)

        val downgraded = upgraded.copy(remainingToday = 5, imageRemainingToday = 2)
            .withPlusEntitlement(isPlusActive = false)
        assertFalse(downgraded.isPlusActive)
        assertEquals(5, downgraded.remainingToday)
        assertEquals(2, downgraded.imageRemainingToday)
    }

    @Test
    fun `lowQuotaMessageResId suppresses notice for Plus subscribers even at low counts`() {
        assertNull(lowQuotaMessageResId(3, isPlusActive = true))
        assertNull(lowQuotaMessageResId(2, isPlusActive = true))
        assertNull(lowQuotaMessageResId(1, isPlusActive = true))
        assertNull(lowQuotaMessageResId(0, isPlusActive = true))
        assertEquals(R.string.assistant_quota_low_2, lowQuotaMessageResId(2, isPlusActive = false))
    }

    @Test
    fun `reduce maps Plus fair use error codes to calm localized strings and drops rejected image`() {
        val img = sampleAttachment(id = "plus-img-rejected")
        val initial = AssistantUiState(isLoading = true, isPlusActive = true)

        val chatFairUse = AssistantOutcomeReducer.reduce(
            current = initial,
            outcome = SendMessageOutcome.RateLimited(
                retryAfterSeconds = 3600,
                message = "Server message with 60 limit",
                failedUserText = "Hello",
                errorCode = "plus_fair_use_reached",
                remainingToday = 0
            ),
            resolveString = ::resolveStub
        )
        assertFalse(chatFairUse.isLoading)
        assertEquals("plus_fair_use", chatFairUse.errorBanner)
        assertEquals("Hello", chatFairUse.restoredDraftText)
        assertEquals(0, chatFairUse.remainingToday)

        val imageFairUse = AssistantOutcomeReducer.reduce(
            current = initial,
            outcome = SendMessageOutcome.RateLimited(
                retryAfterSeconds = 3600,
                message = "Server message with 15 limit",
                failedUserText = "Check this",
                failedImages = listOf(img),
                errorCode = "plus_image_fair_use_reached",
                imageRemainingToday = 0
            ),
            resolveString = ::resolveStub
        )
        assertFalse(imageFairUse.isLoading)
        assertEquals("plus_image_fair_use", imageFairUse.errorBanner)
        assertEquals("Check this", imageFairUse.restoredDraftText)
        assertTrue(imageFairUse.pendingImages.isEmpty())
        assertEquals(0, imageFairUse.imageRemainingToday)
    }

    @Test
    fun `isImageOnlyPlaceholder matches auto generated and legacy labels only`() {
        assertTrue(isImageOnlyPlaceholder(buildImageOnlyPlaceholder(1, isArabic = true)))
        assertTrue(isImageOnlyPlaceholder(buildImageOnlyPlaceholder(2, isArabic = true)))
        assertTrue(isImageOnlyPlaceholder(buildImageOnlyPlaceholder(1, isArabic = false)))
        assertTrue(isImageOnlyPlaceholder(buildImageOnlyPlaceholder(2, isArabic = false)))
        assertTrue(isImageOnlyPlaceholder("\uD83D\uDCCE صورة مرفقة"))
        assertTrue(isImageOnlyPlaceholder("\uD83D\uDCCE 2 attached images"))
        assertFalse(isImageOnlyPlaceholder("صورة مرفقة مع سؤال"))
        assertFalse(isImageOnlyPlaceholder("\uD83D\uDCCE صورة مرفقة مع سؤال"))
        assertFalse(isImageOnlyPlaceholder("Here is a screenshot"))
    }

    @Test
    fun resolveActiveSessionTitle_keepsEmptyTitleForFreshSessionWhenOldSessionsExist() {
        val oldSessions = listOf(
            AssistantSessionEntity(
                id = "old-session-1",
                title = "أريد سد نقاط الضعف",
                createdAtMs = 1000L,
                updatedAtMs = 2000L
            )
        )

        val resolved = resolveActiveSessionTitle(
            sessions = oldSessions,
            activeSessionId = "fresh-uuid-123",
            currentTitle = ""
        )

        assertEquals("", resolved)
    }

    @Test
    fun resolveActiveSessionTitle_returnsMatchingSessionTitleWhenSelectedFromHistory() {
        val oldSessions = listOf(
            AssistantSessionEntity(
                id = "old-session-1",
                title = "أريد سد نقاط الضعف",
                createdAtMs = 1000L,
                updatedAtMs = 2000L
            )
        )

        val resolved = resolveActiveSessionTitle(
            sessions = oldSessions,
            activeSessionId = "old-session-1",
            currentTitle = ""
        )

        assertEquals("أريد سد نقاط الضعف", resolved)
    }
}
