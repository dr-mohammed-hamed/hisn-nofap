package com.drmohammed.antiporn.provisioning.coach.notification

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoachNotificationReplyHandlerTest {

    @Test
    fun extractStandalonePairingCode_acceptsAsciiArabicPersianAndFormattedCodes() {
        assertEquals("123456", CoachNotificationReplyHandler.extractStandalonePairingCode("123456"))
        assertEquals("123456", CoachNotificationReplyHandler.extractStandalonePairingCode("١٢٣٤٥٦"))
        assertEquals("123456", CoachNotificationReplyHandler.extractStandalonePairingCode("۱۲۳۴۵۶"))
        assertEquals("123456", CoachNotificationReplyHandler.extractStandalonePairingCode(" ١٢٣ ٤٥٦ "))
        assertEquals("123456", CoachNotificationReplyHandler.extractStandalonePairingCode("123-456"))
        assertEquals("123456", CoachNotificationReplyHandler.extractStandalonePairingCode("\u200F١٢٣٤٥٦\u200E"))
    }

    @Test
    fun extractStandalonePairingCode_rejectsNonCodeTextAndWrongLengths() {
        assertNull(CoachNotificationReplyHandler.extractStandalonePairingCode(""))
        assertNull(CoachNotificationReplyHandler.extractStandalonePairingCode("   "))
        assertNull(CoachNotificationReplyHandler.extractStandalonePairingCode("12345"))
        assertNull(CoachNotificationReplyHandler.extractStandalonePairingCode("1234567"))
        assertNull(CoachNotificationReplyHandler.extractStandalonePairingCode("الرمز 123456 لا يعمل"))
        assertNull(CoachNotificationReplyHandler.extractStandalonePairingCode("Code 123456 failed"))
    }

    @Test
    fun handleQuestionWithDeps_blocksSixDigitCodeFromAiAndForwardsWhenAccepted() = runBlocking {
        var aiCalled = false
        var forwardedCode: String? = null
        val replies = mutableListOf<String>()

        CoachNotificationReplyHandler.handleQuestionWithDeps(
            question = "١٢٣ ٤٥٦",
            onPairingCodeDetected = { code ->
                forwardedCode = code
                true
            },
            askAi = {
                aiCalled = true
                "AI reply"
            },
            onReply = { replies.add(it) },
            redirectMessage = "redirect"
        )

        assertFalse("AI must NEVER be called for standalone 6-digit code", aiCalled)
        assertEquals("123456", forwardedCode)
        assertTrue("No redirect reply needed when forwarding succeeds", replies.isEmpty())
    }

    @Test
    fun handleQuestionWithDeps_redirectsLocallyWhenPairingPortUnavailable() = runBlocking {
        var aiCalled = false
        var analyzingMarked = false
        val replies = mutableListOf<String>()

        CoachNotificationReplyHandler.handleQuestionWithDeps(
            question = "۱۲۳۴۵۶",
            onPairingCodeDetected = { false },
            askAi = {
                aiCalled = true
                "AI reply"
            },
            onReply = { replies.add(it) },
            redirectMessage = "Use pairing notification",
            onMarkAnalyzing = { analyzingMarked = true }
        )

        assertFalse("AI must NEVER be called for standalone 6-digit code", aiCalled)
        assertFalse("AI analyzing state must not be triggered for pairing code", analyzingMarked)
        assertEquals(listOf("Use pairing notification"), replies)
    }

    @Test
    fun handleQuestionWithDeps_redactsCodesInsideQuestionsBeforeReachingAi() = runBlocking {
        var aiReceivedAr: String? = null
        var aiReceivedEn: String? = null
        var forwardingCalled = false
        val replies = mutableListOf<String>()

        CoachNotificationReplyHandler.handleQuestionWithDeps(
            question = "الرمز 123456 لا يعمل، ماذا أفعل؟",
            onPairingCodeDetected = {
                forwardingCalled = true
                true
            },
            askAi = { q ->
                aiReceivedAr = q
                "Check Wi-Fi and reopen pairing dialog"
            },
            onReply = { replies.add(it) },
            redirectMessage = "redirect"
        )

        CoachNotificationReplyHandler.handleQuestionWithDeps(
            question = "Code ٦٥٤ ٣٢١ failed",
            onPairingCodeDetected = {
                forwardingCalled = true
                true
            },
            askAi = { q ->
                aiReceivedEn = q
                "Try reopening pairing code dialog"
            },
            onReply = { replies.add(it) },
            redirectMessage = "redirect"
        )

        val anySixDigits = Regex("""[0-9\u0660-\u0669\u06F0-\u06F9]{6,}""")
        assertFalse("Normal text question must not be intercepted as standalone pairing code", forwardingCalled)
        assertEquals("الرمز [REDACTED] لا يعمل، ماذا أفعل؟", aiReceivedAr)
        assertEquals("Code [REDACTED] failed", aiReceivedEn)
        assertFalse(anySixDigits.containsMatchIn(aiReceivedAr.orEmpty()))
        assertFalse(anySixDigits.containsMatchIn(aiReceivedEn.orEmpty()))
        assertEquals(listOf("Check Wi-Fi and reopen pairing dialog", "Try reopening pairing code dialog"), replies)
    }

    @Test
    fun redactPairingCodes_handlesAllDigitScriptsFormattingAndPreservesShortNumbers() {
        assertEquals("[REDACTED]", CoachNotificationReplyHandler.redactPairingCodes("123456"))
        assertEquals("[REDACTED]", CoachNotificationReplyHandler.redactPairingCodes("١٢٣٤٥٦"))
        assertEquals("[REDACTED]", CoachNotificationReplyHandler.redactPairingCodes("۱۲۳۴۵۶"))
        assertEquals("[REDACTED]", CoachNotificationReplyHandler.redactPairingCodes("123 456"))
        assertEquals("[REDACTED]", CoachNotificationReplyHandler.redactPairingCodes("123-456"))
        assertEquals("Code [REDACTED]", CoachNotificationReplyHandler.redactPairingCodes("Code 123  456"))
        assertEquals("Code [REDACTED]", CoachNotificationReplyHandler.redactPairingCodes("Code 123 - 456"))
        assertEquals("الرمز [REDACTED] لا يعمل", CoachNotificationReplyHandler.redactPairingCodes("الرمز ١٢٣ - ٤٥٦ لا يعمل"))
        assertEquals("[REDACTED]", CoachNotificationReplyHandler.redactPairingCodes("123\u00A0456"))
        assertEquals("[REDACTED]", CoachNotificationReplyHandler.redactPairingCodes("123\t456"))
        assertEquals("[REDACTED]", CoachNotificationReplyHandler.redactPairingCodes("12345678"))
        assertEquals("[REDACTED]", CoachNotificationReplyHandler.redactPairingCodes("123\u200F456"))
        assertEquals("Android 14 port 5555", CoachNotificationReplyHandler.redactPairingCodes("Android 14 port 5555"))
        assertEquals(
            "first [REDACTED] and second [REDACTED] on port 5555",
            CoachNotificationReplyHandler.redactPairingCodes("first 123456 and second ٦٥٤-٣٢١ on port 5555")
        )
        assertEquals(
            "المساعد Android 14 رمز [REDACTED] و [REDACTED]",
            CoachNotificationReplyHandler.redactPairingCodes("المساعد Android 14 رمز ١٢٣ ٤٥٦ و ۱۲۳۴۵۶")
        )
    }

    @Test(timeout = 1000L)
    fun redactPairingCodes_longBidiRunBetweenDigitsDoesNotHang() {
        val bidiFlood = "\u200F".repeat(500)
        val input = "1${bidiFlood}2${bidiFlood}3${bidiFlood}4${bidiFlood}5${bidiFlood}6"
        assertEquals("[REDACTED]", CoachNotificationReplyHandler.redactPairingCodes(input))
    }

    @Test
    fun u09_coachReplyBoxWithNullForwarder_redirectsSixDigitCodeWithoutCallingAiOrActivation() = runBlocking {
        var aiCalled = false
        val replies = mutableListOf<String>()

        CoachNotificationReplyHandler.handleQuestionWithDeps(
            question = "٠١٢٣٤٥",
            onPairingCodeDetected = null,
            askAi = {
                aiCalled = true
                "AI response"
            },
            onReply = { replies.add(it) },
            redirectMessage = "Use dedicated pairing box"
        )

        assertFalse("AI must never receive standalone 6-digit pairing code", aiCalled)
        assertEquals(listOf("Use dedicated pairing box"), replies)
    }
}
