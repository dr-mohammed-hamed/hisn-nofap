package com.drmohammed.antiporn.provisioning.coach

import com.drmohammed.antiporn.provisioning.coach.data.CoachReplyTextFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoachReplyTextFormatterTest {

    @Test
    fun formatForDisplay_stripsMarkdownAndStabilizesReportedScreenshotReply() {
        val raw = """
            **اضغط على "Pair device with pairing code"**

            1. اضغط على الخيار الأخير **Pair device with pairing code**.
            2. اكتب الرمز المكوّن من 6 أرقام في إشعار حِصْن.
        """.trimIndent()

        val formatted = CoachReplyTextFormatter.formatForDisplay(raw)

        assertFalse("Must strip double asterisks", formatted.contains("**"))
        assertFalse("Must strip single asterisks", formatted.contains("*"))
        val lines = formatted.split("\n").filter { it.isNotBlank() }
        assertEquals(3, lines.size)
        assertTrue("Line 1 must start with RLM", lines[0].startsWith("\u200F"))
        assertTrue(
            "Line 1 must isolate quoted English phrase",
            lines[0].contains("\u2066\"Pair device with pairing code\"\u2069")
        )
        assertTrue("Line 2 must start with RLM", lines[1].startsWith("\u200F"))
        assertTrue(
            "Line 2 must isolate English phrase without trailing period",
            lines[1].contains("\u2066Pair device with pairing code\u2069.")
        )
        assertTrue("Line 3 must start with RLM", lines[2].startsWith("\u200F"))
    }

    @Test
    fun formatForDisplay_stripsHeadingsCodeTicksBulletsAndStrayStars() {
        val raw = """
            ### تفعيل الصلاحية
            * فعّل `USB debugging (Security settings)`
            - أوقف **الحظر التلقائي**
            **code"**
        """.trimIndent()

        val formatted = CoachReplyTextFormatter.formatForDisplay(raw)

        assertFalse(formatted.contains("###"))
        assertFalse(formatted.contains("`"))
        assertFalse(formatted.contains("*"))
        assertTrue(formatted.contains("• "))
        assertTrue(formatted.contains("\u2066USB debugging (Security settings)\u2069"))
    }

    @Test
    fun formatForDisplay_leavesPureEnglishUntouchedAfterMarkdownStrip() {
        val raw = "1. Tap **\"Pair device with pairing code\"**."
        val formatted = CoachReplyTextFormatter.formatForDisplay(raw)

        assertEquals("1. Tap \"Pair device with pairing code\".", formatted)
        assertFalse(formatted.contains("\u200F"))
        assertFalse(formatted.contains("\u2066"))
    }

    @Test
    fun formatForDisplay_isStrictlyIdempotent() {
        val raw = "1. اضغط على **Pair device with pairing code**."
        val once = CoachReplyTextFormatter.formatForDisplay(raw)
        val twice = CoachReplyTextFormatter.formatForDisplay(once)

        assertEquals(once, twice)
    }

    @Test
    fun formatForDisplay_collapsesExcessiveBlankLinesAndHandlesBlankInput() {
        assertEquals("", CoachReplyTextFormatter.formatForDisplay("   \n\n  "))
        val raw = "سطر 1\n\n\n\nسطر 2"
        assertEquals("\u200Fسطر 1\n\n\u200Fسطر 2", CoachReplyTextFormatter.formatForDisplay(raw))
    }
}
