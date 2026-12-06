package com.drmohammed.antiporn.shields

import androidx.enterprise.feedback.KeyedAppState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KspFeedbackFormatterTest {

    @Test
    fun formatState_formatsErrorStateWithSanitizedNewlinesAndPipes() {
        val formatted = KspFeedbackFormatter.formatState(
            key = "doAppMgmt|ShowGalaxyStore",
            severity = KeyedAppState.SEVERITY_ERROR,
            message = "Policy failed\r\nCode | 13005",
            data = "err=13005\ndetail|blocked",
            requestSync = true
        )

        assertTrue(formatted.contains("severity=ERROR"))
        assertTrue(formatted.contains("sync=true"))
        assertTrue(formatted.contains("key=doAppMgmt/ShowGalaxyStore"))
        assertTrue(formatted.contains("msg=Policy failed  Code / 13005"))
        assertTrue(formatted.contains("data=err=13005 detail/blocked"))
        assertFalse(formatted.contains("\n"))
        assertFalse(formatted.contains("\r"))
        assertFalse(formatted.contains("|"))
    }

    @Test
    fun formatState_formatsInfoStateAndHandlesNullFields() {
        val formatted = KspFeedbackFormatter.formatState(
            key = null,
            severity = KeyedAppState.SEVERITY_INFO,
            message = "   ",
            data = null,
            requestSync = false
        )

        assertEquals(
            "severity=INFO, sync=false, key=-, msg=-, data=-",
            formatted
        )
    }

    @Test
    fun formatState_truncatesLongPayloadsSafely() {
        val longKey = "k".repeat(150)
        val longMsg = "m".repeat(350)
        val longData = "d".repeat(350)

        val formatted = KspFeedbackFormatter.formatState(
            key = longKey,
            severity = 999,
            message = longMsg,
            data = longData,
            requestSync = false
        )

        assertTrue(formatted.contains("severity=UNKNOWN(999)"))
        assertTrue(formatted.contains("key=" + "k".repeat(100) + "..."))
        assertTrue(formatted.contains("msg=" + "m".repeat(300) + "..."))
        assertTrue(formatted.contains("data=" + "d".repeat(300) + "..."))
    }
}
