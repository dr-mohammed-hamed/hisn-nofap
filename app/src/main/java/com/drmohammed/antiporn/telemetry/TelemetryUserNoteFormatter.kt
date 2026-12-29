package com.drmohammed.antiporn.telemetry

/**
 * Formats and sanitizes an optional user-supplied diagnostic note prepended to
 * manually uploaded telemetry reports.
 */
object TelemetryUserNoteFormatter {

    const val MAX_USER_NOTE_CHARS = 500
    const val USER_NOTE_START_MARKER = "<!-- HISN_USER_NOTE_START -->"
    const val USER_NOTE_END_MARKER = "<!-- HISN_USER_NOTE_END -->"

    fun normalize(rawNote: String?): String {
        if (rawNote.isNullOrBlank()) return ""
        val trimmed = rawNote.trim()
        val codePointCount = trimmed.codePointCount(0, trimmed.length)
        if (codePointCount <= MAX_USER_NOTE_CHARS) {
            return trimmed
        }
        val endIndex = trimmed.offsetByCodePoints(0, MAX_USER_NOTE_CHARS)
        return trimmed.substring(0, endIndex).trimEnd()
    }

    fun prependUserNote(report: String, rawNote: String?): String {
        val normalized = normalize(rawNote)
        if (normalized.isBlank()) return report

        var sanitizedNote = normalized
        while (
            sanitizedNote.contains(USER_NOTE_START_MARKER) ||
            sanitizedNote.contains(USER_NOTE_END_MARKER)
        ) {
            sanitizedNote = sanitizedNote
                .replace(USER_NOTE_START_MARKER, "")
                .replace(USER_NOTE_END_MARKER, "")
        }
        sanitizedNote = sanitizedNote.trim()
        if (sanitizedNote.isBlank()) return report

        return buildString {
            append(USER_NOTE_START_MARKER)
            append('\n')
            append(sanitizedNote)
            append('\n')
            append(USER_NOTE_END_MARKER)
            append("\n\n## User Message\n")
            append(sanitizedNote)
            append("\n\n")
            append(report)
        }
    }
}
