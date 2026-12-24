package com.drmohammed.antiporn.provisioning.coach

import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachRepository
import com.drmohammed.antiporn.provisioning.coach.model.CoachAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivationCoachRepositoryTest {

    @Test
    fun parseCoachReply_extractsFirstValidActionAndStripsAllTags() {
        val raw = """
            افتح خيارات المطور ثم فعّل التصحيح اللاسلكي.
            [[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]
            [[ACTION:COACH_OPEN_ACCOUNTS]]
        """.trimIndent()

        val parsed = ActivationCoachRepository.parseCoachReply(
            rawReply = raw,
            usedWebSearch = true,
            remainingToday = 7
        )

        assertEquals(CoachAction.OPEN_WIRELESS_DEBUGGING, parsed.action)
        assertFalse(parsed.cleanText.contains("[[ACTION:"))
        assertEquals("\u200Fافتح خيارات المطور ثم فعّل التصحيح اللاسلكي.", parsed.cleanText)
        assertTrue(parsed.usedWebSearch)
        assertEquals(7, parsed.remainingToday)
    }

    @Test
    fun parseCoachReply_ignoresUnknownActionAndStillStripsIt() {
        val raw = "جرّب إعادة فتح الإعدادات. [[ACTION:UNKNOWN_DANGEROUS_TAG|arg=1]]"

        val parsed = ActivationCoachRepository.parseCoachReply(raw)

        assertNull(parsed.action)
        assertEquals("\u200Fجرّب إعادة فتح الإعدادات.", parsed.cleanText)
        assertFalse(parsed.usedWebSearch)
        assertNull(parsed.remainingToday)
    }

    @Test
    fun parseCoachReply_fallsBackToSecondTagWhenFirstUnknown() {
        val raw = "خطوة سريعة [[ACTION:NON_EXISTENT]] [[ACTION:COACH_OPEN_PERMISSION_MONITOR|hint]]"

        val parsed = ActivationCoachRepository.parseCoachReply(raw)

        assertEquals(CoachAction.OPEN_PERMISSION_MONITOR, parsed.action)
        assertEquals("\u200Fخطوة سريعة", parsed.cleanText)
    }

    @Test
    fun parseCoachReply_collapsesExcessiveBlankLines() {
        val raw = "سطر 1\n\n\n\n[[ACTION:COACH_OPEN_PAIRING_KEYPAD]]\n\nسطر 2"

        val parsed = ActivationCoachRepository.parseCoachReply(raw)

        assertEquals(CoachAction.OPEN_PAIRING_KEYPAD, parsed.action)
        assertEquals("\u200Fسطر 1\n\n\u200Fسطر 2", parsed.cleanText)
    }

    @Test
    fun parseCoachReply_stripsMarkdownAndIsolatesEnglishLabels() {
        val raw = "**اضغط على \"Pair device with pairing code\"**\n[[ACTION:COACH_OPEN_WIRELESS_DEBUGGING]]"
        val parsed = ActivationCoachRepository.parseCoachReply(raw)

        assertEquals(CoachAction.OPEN_WIRELESS_DEBUGGING, parsed.action)
        assertFalse(parsed.cleanText.contains("**"))
        assertTrue(parsed.cleanText.startsWith("\u200F"))
        assertTrue(parsed.cleanText.contains("\u2066\"Pair device with pairing code\"\u2069"))
    }
}
