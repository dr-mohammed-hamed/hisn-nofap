package com.drmohammed.antiporn.assistant

import com.drmohammed.antiporn.assistant.domain.AiActionRegistry
import com.drmohammed.antiporn.assistant.domain.SafeAiAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiActionRegistryTest {

    @Test
    fun `parseTags extracts valid whitelisted actions and strips tags from display text`() {
        val raw = """
            Let's check your Web Filter and Fortress settings.
            [[ACTION:OPEN_WEB_FILTER]]
            [[ACTION:OPEN_FORTRESS]]
        """.trimIndent()

        val (cleanText, actions) = AiActionRegistry.parseTags(raw)

        assertFalse(cleanText.contains("[[ACTION:"))
        assertEquals("Let's check your Web Filter and Fortress settings.", cleanText)
        assertEquals(2, actions.size)
        assertEquals(SafeAiAction.OPEN_WEB_FILTER, actions[0].action)
        assertEquals(SafeAiAction.OPEN_FORTRESS, actions[1].action)
    }

    @Test
    fun `parseTags enforces max 2 actions and deduplicates repeats`() {
        val raw = """
            Try these options:
            [[ACTION:OPEN_CURFEW]]
            [[ACTION:OPEN_CURFEW]]
            [[ACTION:OPEN_WAQFA]]
            [[ACTION:OPEN_WORD_SHIELD]]
        """.trimIndent()

        val (cleanText, actions) = AiActionRegistry.parseTags(raw)

        assertEquals("Try these options:", cleanText)
        assertEquals(2, actions.size)
        assertEquals(SafeAiAction.OPEN_CURFEW, actions[0].action)
        assertEquals(SafeAiAction.OPEN_WAQFA, actions[1].action)
    }

    @Test
    fun `parseTags strips and rejects unknown or malicious tags`() {
        val raw = """
            Here is help.
            [[ACTION:DISABLE_DEVICE_OWNER]]
            [[ACTION:EXEC_SHELL_RM_RF]]
            [[ACTION:../../etc/passwd]]
            [[ACTION:REPORT_BUG]]
        """.trimIndent()

        val (cleanText, actions) = AiActionRegistry.parseTags(raw)

        assertFalse(cleanText.contains("DISABLE_DEVICE_OWNER"))
        assertFalse(cleanText.contains("EXEC_SHELL"))
        assertFalse(cleanText.contains("passwd"))
        assertEquals(1, actions.size)
        assertEquals(SafeAiAction.REPORT_BUG, actions[0].action)
    }

    @Test
    fun `json roundtrip preserves valid actions and ignores invalid entries`() {
        val (_, parsed) = AiActionRegistry.parseTags("[[ACTION:OPEN_DO_WIZARD]] [[ACTION:OPEN_ACCOUNTABILITY]]")
        val json = AiActionRegistry.toJsonArray(parsed)
        val restored = AiActionRegistry.fromJsonArray(json)

        assertEquals(listOf(SafeAiAction.OPEN_DO_WIZARD, SafeAiAction.OPEN_ACCOUNTABILITY), restored)
        assertTrue(AiActionRegistry.fromJsonArray("[\"UNKNOWN_EVIL_TAG\"]").isEmpty())
    }

    @Test
    fun `all 11 v4 actions are parsed and roundtripped`() {
        val v4Actions = listOf(
            SafeAiAction.OPEN_HISN_PLUS,
            SafeAiAction.OPEN_PLUS_STUDIO,
            SafeAiAction.OPEN_LOCK_VAULT,
            SafeAiAction.OPEN_HIDDEN_BROWSER,
            SafeAiAction.OPEN_APP_GROUPS,
            SafeAiAction.OPEN_SCREEN_TIME,
            SafeAiAction.OPEN_NOTIFICATION_SETTINGS,
            SafeAiAction.OPEN_OTA_UPDATES,
            SafeAiAction.OPEN_DIAGNOSTIC_LOGS,
            SafeAiAction.OPEN_APP_INFO_SETTINGS,
            SafeAiAction.OPEN_TELEGRAM_COMMUNITY
        )
        v4Actions.forEach { action ->
            val (clean, parsed) = AiActionRegistry.parseTags("Try [[ACTION:${action.name}]]")
            assertEquals("Try", clean)
            assertEquals(1, parsed.size)
            assertEquals(action, parsed[0].action)
            assertEquals(listOf(action), AiActionRegistry.fromJsonArray(AiActionRegistry.toJsonArray(parsed)))
        }
    }

    @Test
    fun `REPORT_BUG extracts summary, roundtrips JSON, and stays backward compatible with legacy rows`() {
        val raw = "Send a report [[ACTION:REPORT_BUG|summary=DNS | Keeps dropping on Wi-Fi | Tried restart]]"
        val (clean, parsed) = AiActionRegistry.parseTags(raw)

        assertEquals("Send a report", clean)
        assertEquals(1, parsed.size)
        assertEquals(SafeAiAction.REPORT_BUG, parsed[0].action)
        assertEquals("DNS | Keeps dropping on Wi-Fi | Tried restart", parsed[0].summary)

        val json = AiActionRegistry.toJsonArray(parsed)
        assertEquals(listOf(SafeAiAction.REPORT_BUG), AiActionRegistry.fromJsonArray(json))

        val details = AiActionRegistry.fromJsonArrayWithDetails(json)
        assertEquals(1, details.size)
        assertEquals(SafeAiAction.REPORT_BUG, details[0].action)
        assertEquals("DNS | Keeps dropping on Wi-Fi | Tried restart", details[0].summary)

        val legacy = AiActionRegistry.fromJsonArrayWithDetails("[\"REPORT_BUG\",\"OPEN_WEB_FILTER\"]")
        assertEquals(2, legacy.size)
        assertEquals(SafeAiAction.REPORT_BUG, legacy[0].action)
        assertEquals(null, legacy[0].summary)
        assertEquals(SafeAiAction.OPEN_WEB_FILTER, legacy[1].action)
    }

    @Test
    fun `REPORT_BUG summary collapses newlines and enforces 240 char limit`() {
        val longSummary = "a".repeat(300)
        val extracted = AiActionRegistry.extractReportSummary("summary=line1\n\nline2   $longSummary")
        assertTrue(extracted != null)
        assertFalse(extracted.orEmpty().contains('\n'))
        assertEquals(AiActionRegistry.MAX_REPORT_SUMMARY_CHARS, extracted?.length)
    }
}
