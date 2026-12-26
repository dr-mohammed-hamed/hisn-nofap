package com.drmohammed.antiporn.assistant

import com.drmohammed.antiporn.assistant.data.remote.AssistantApiClient
import com.drmohammed.antiporn.assistant.data.remote.AssistantApiResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantApiClientPlusTest {

    @Test
    fun `applyPlusTokenHeader attaches X-Hisn-Plus-Token only when token is non-blank`() {
        val headers = mutableMapOf<String, String>()
        AssistantApiClient.applyPlusTokenHeader(null) { k, v -> headers[k] = v }
        AssistantApiClient.applyPlusTokenHeader("   ") { k, v -> headers[k] = v }
        assertTrue(headers.isEmpty())

        AssistantApiClient.applyPlusTokenHeader("  signed.plus.jwt  ") { k, v -> headers[k] = v }
        assertEquals("signed.plus.jwt", headers[AssistantApiClient.HEADER_PLUS_TOKEN])
    }

    @Test
    fun `mapHttpResponseBody parses isPlus flag on HTTP 200`() {
        val plusResult = AssistantApiClient.mapHttpResponseBody(
            statusCode = 200,
            body = """{"reply":"Hello","isPlus":true,"remainingToday":59,"dailyLimit":60}"""
        )
        assertTrue(plusResult is AssistantApiResult.Success)
        plusResult as AssistantApiResult.Success
        assertTrue(plusResult.isPlus)
        assertEquals(59, plusResult.remainingToday)
        assertEquals(60, plusResult.dailyLimit)

        val freeResult = AssistantApiClient.mapHttpResponseBody(
            statusCode = 200,
            body = """{"reply":"Hello"}"""
        )
        assertTrue(freeResult is AssistantApiResult.Success)
        freeResult as AssistantApiResult.Success
        assertFalse(freeResult.isPlus)
    }

    @Test
    fun `mapHttpResponseBody preserves Plus fair use error codes on HTTP 429`() {
        val chatResult = AssistantApiClient.mapHttpResponseBody(
            statusCode = 429,
            body = """{"error":"plus_fair_use_reached","remainingToday":0,"retryAfterSeconds":3600}"""
        )
        assertTrue(chatResult is AssistantApiResult.RateLimited)
        chatResult as AssistantApiResult.RateLimited
        assertEquals("plus_fair_use_reached", chatResult.errorCode)
        assertEquals(0, chatResult.remainingToday)

        val imageResult = AssistantApiClient.mapHttpResponseBody(
            statusCode = 429,
            body = """{"error":"plus_image_fair_use_reached","imageRemainingToday":0}"""
        )
        assertTrue(imageResult is AssistantApiResult.RateLimited)
        imageResult as AssistantApiResult.RateLimited
        assertEquals("plus_image_fair_use_reached", imageResult.errorCode)
        assertEquals(0, imageResult.imageRemainingToday)
    }
}
