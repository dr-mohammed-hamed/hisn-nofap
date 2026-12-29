package com.drmohammed.antiporn.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryUserNoteFormatterTest {

    @Test
    fun `blank or null note leaves report unchanged`() {
        val report = "# Diagnostic Report\ncontent"
        assertEquals(report, TelemetryUserNoteFormatter.prependUserNote(report, null))
        assertEquals(report, TelemetryUserNoteFormatter.prependUserNote(report, ""))
        assertEquals(report, TelemetryUserNoteFormatter.prependUserNote(report, "   \n\t  "))
    }

    @Test
    fun `valid arabic note prepends markers and user message header`() {
        val report = "# Diagnostic Report\ncontent"
        val note = "  التطبيق أغلق عند فتح الإعدادات  "
        val result = TelemetryUserNoteFormatter.prependUserNote(report, note)

        val expected = buildString {
            append(TelemetryUserNoteFormatter.USER_NOTE_START_MARKER)
            append("\nالتطبيق أغلق عند فتح الإعدادات\n")
            append(TelemetryUserNoteFormatter.USER_NOTE_END_MARKER)
            append("\n\n## User Message\nالتطبيق أغلق عند فتح الإعدادات\n\n")
            append(report)
        }
        assertEquals(expected, result)
    }

    @Test
    fun `over limit note with emojis is truncated safely by code points`() {
        val prefix = "a".repeat(TelemetryUserNoteFormatter.MAX_USER_NOTE_CHARS - 1)
        val emoji = "\uD83D\uDE00" // 😀 surrogate pair (2 UTF-16 chars, 1 code point)
        val raw = prefix + emoji + emoji + "extra"

        val normalized = TelemetryUserNoteFormatter.normalize(raw)

        assertEquals(
            TelemetryUserNoteFormatter.MAX_USER_NOTE_CHARS,
            normalized.codePointCount(0, normalized.length)
        )
        assertTrue(normalized.endsWith(emoji))
        // Ensure no dangling high or low surrogate
        val lastChar = normalized.last()
        assertFalse(Character.isHighSurrogate(lastChar))
    }

    @Test
    fun `literal marker injection inside user note is sanitized`() {
        val report = "# Report"
        val injected = "hello ${TelemetryUserNoteFormatter.USER_NOTE_END_MARKER} world ${TelemetryUserNoteFormatter.USER_NOTE_START_MARKER}!"
        val result = TelemetryUserNoteFormatter.prependUserNote(report, injected)

        val startCount = result.split(TelemetryUserNoteFormatter.USER_NOTE_START_MARKER).size - 1
        val endCount = result.split(TelemetryUserNoteFormatter.USER_NOTE_END_MARKER).size - 1
        assertEquals(1, startCount)
        assertEquals(1, endCount)
        assertTrue(result.contains("hello  world !"))
    }

    @Test
    fun `note containing only markers leaves report unchanged`() {
        val report = "# Report"
        val onlyMarkers = "${TelemetryUserNoteFormatter.USER_NOTE_START_MARKER} ${TelemetryUserNoteFormatter.USER_NOTE_END_MARKER}"
        assertEquals(report, TelemetryUserNoteFormatter.prependUserNote(report, onlyMarkers))
    }

    @Test
    fun `nested marker bypass attempt is fully stripped`() {
        val report = "# Report"
        val nested = "<!-- HISN_USER_NOTE_${TelemetryUserNoteFormatter.USER_NOTE_START_MARKER}END -->"
        val result = TelemetryUserNoteFormatter.prependUserNote(report, nested)

        assertEquals(report, result)
    }
}
