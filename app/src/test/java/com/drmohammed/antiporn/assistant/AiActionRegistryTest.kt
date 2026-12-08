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
}
