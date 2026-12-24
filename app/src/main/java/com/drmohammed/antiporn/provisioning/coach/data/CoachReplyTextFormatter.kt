package com.drmohammed.antiporn.provisioning.coach.data

/**
 * Normalizes AI coach replies for plain-text Android surfaces (notifications, PiP card,
 * bottom sheets) by stripping Markdown syntax and stabilizing Arabic/English BiDi order.
 * Pure Kotlin and strictly idempotent.
 */
object CoachReplyTextFormatter {

    private const val RLM = "\u200F"
    private const val LRI = "\u2066"
    private const val PDI = "\u2069"

    private val ARABIC_CHAR_REGEX = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF]")
    private val HEADING_PREFIX_REGEX = Regex("^#{1,6}[ \\t]+")
    private val BULLET_PREFIX_REGEX = Regex("^([ \\t]*)[*-][ \\t]+")
    private val BOLD_DOUBLE_STAR_REGEX = Regex("\\*\\*(.+?)\\*\\*")
    private val BOLD_DOUBLE_UNDER_REGEX = Regex("__(.+?)__")
    private val INLINE_CODE_REGEX = Regex("`([^`]+)`")
    private val ITALIC_STAR_REGEX = Regex("(?<!\\*)\\*([^\\s*](?:.*?[^\\s*])?)\\*(?!\\*)")
    private val ITALIC_UNDER_REGEX = Regex("(?<![A-Za-z0-9_])_([^\\s_](?:.*?[^\\s_])?)_(?![A-Za-z0-9_])")
    private val STRAY_STAR_REGEX = Regex("\\*+")
    private val EXCESS_BLANK_LINES_REGEX = Regex("\\n{3,}")
    private val TRAILING_HORIZONTAL_SPACE_REGEX = Regex("[ \\t]+\\n")

    /**
     * Matches embedded Latin phrases (including optional balanced quotes and internal
     * parenthetical Latin notes like `USB debugging (Security settings)`) while leaving
     * trailing sentence punctuation outside the LTR isolate.
     */
    private val EMBEDDED_LATIN_REGEX = Regex(
        """(?:"[A-Za-z][A-Za-z0-9]*(?:[ \t\-_/:+.,'&()]*[A-Za-z0-9)])*")|(?:\u201C[A-Za-z][A-Za-z0-9]*(?:[ \t\-_/:+.,'&()]*[A-Za-z0-9)])*\u201D)|(?:[A-Za-z][A-Za-z0-9]*(?:[ \t\-_/:+.,'&()]*[A-Za-z0-9)])*)"""
    )

    fun formatForDisplay(raw: String): String {
        if (raw.isBlank()) return ""
        val normalizedNewlines = raw.replace("\r\n", "\n").replace('\r', '\n')
        val formattedLines = normalizedNewlines.split('\n').map { line ->
            formatLine(line)
        }
        return formattedLines.joinToString("\n")
            .replace(TRAILING_HORIZONTAL_SPACE_REGEX, "\n")
            .replace(EXCESS_BLANK_LINES_REGEX, "\n\n")
            .trim()
    }

    private fun formatLine(rawLine: String): String {
        // Strip previous BiDi controls so repeated calls stay strictly idempotent.
        var line = rawLine
            .replace(RLM, "")
            .replace(LRI, "")
            .replace(PDI, "")
            .trimEnd()

        if (line.isBlank()) return ""

        val trimmedStart = line.trimStart()
        val leadingIndent = line.substring(0, line.length - trimmedStart.length)
        var content = trimmedStart

        content = HEADING_PREFIX_REGEX.replace(content, "")
        content = BULLET_PREFIX_REGEX.replace(content, "$1• ")
        content = INLINE_CODE_REGEX.replace(content, "$1")
        content = BOLD_DOUBLE_STAR_REGEX.replace(content, "$1")
        content = BOLD_DOUBLE_UNDER_REGEX.replace(content, "$1")
        content = ITALIC_STAR_REGEX.replace(content, "$1")
        content = ITALIC_UNDER_REGEX.replace(content, "$1")
        content = STRAY_STAR_REGEX.replace(content, "")
        content = content.replace("  ", " ").trim()

        if (content.isEmpty()) return ""

        val combined = "$leadingIndent$content"
        return if (ARABIC_CHAR_REGEX.containsMatchIn(combined)) {
            val isolated = EMBEDDED_LATIN_REGEX.replace(combined) { match ->
                "$LRI${match.value}$PDI"
            }
            "$RLM$isolated"
        } else {
            combined
        }
    }
}
