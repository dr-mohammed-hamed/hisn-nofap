package com.drmohammed.antiporn.assistant.ui

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan

/**
 * Lightweight, safe inline formatter for AI Assistant replies.
 * Converts Markdown `**bold**` markers into native Android [StyleSpan] bold text
 * without enabling HTML or clickable links.
 */
object AssistantTextFormatter {

    private val BOLD_REGEX = Regex("""\*\*(.+?)\*\*""", setOf(RegexOption.DOT_MATCHES_ALL))

    internal data class BoldRange(val start: Int, val end: Int)

    internal fun parseBoldSegments(raw: String): Pair<String, List<BoldRange>> {
        if (!raw.contains("**")) {
            return raw to emptyList()
        }
        val out = StringBuilder(raw.length)
        val ranges = mutableListOf<BoldRange>()
        var lastIndex = 0

        for (match in BOLD_REGEX.findAll(raw)) {
            if (match.range.first > lastIndex) {
                out.append(raw, lastIndex, match.range.first)
            }
            val inner = match.groupValues[1]
            val start = out.length
            out.append(inner)
            val end = out.length
            if (end > start) {
                ranges.add(BoldRange(start, end))
            }
            lastIndex = match.range.last + 1
        }

        if (lastIndex < raw.length) {
            out.append(raw, lastIndex, raw.length)
        }

        return out.toString() to ranges
    }

    fun format(raw: String): CharSequence {
        val (plainText, ranges) = parseBoldSegments(raw)
        if (ranges.isEmpty()) {
            return plainText
        }
        val spannable = SpannableStringBuilder(plainText)
        for (range in ranges) {
            spannable.setSpan(
                StyleSpan(Typeface.BOLD),
                range.start,
                range.end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return spannable
    }
}
