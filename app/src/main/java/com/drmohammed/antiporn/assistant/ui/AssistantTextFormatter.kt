package com.drmohammed.antiporn.assistant.ui

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan

/**
 * Lightweight, safe Markdown formatter for AI Assistant replies.
 * Converts headings, bullet lists, inline code, bold, and italic markers into native Android spans
 * without enabling HTML or clickable links.
 */
object AssistantTextFormatter {

    private val BOLD_REGEX = Regex("""\*\*(.+?)\*\*""", setOf(RegexOption.DOT_MATCHES_ALL))
    private val HEADING_REGEX = Regex("""^\s{0,3}#{1,3}\s+(.+)$""")
    private val BULLET_REGEX = Regex("""^\s*[-*]\s+(.+)$""")
    private val INLINE_REGEX = Regex("""`([^`\n]+)`|\*\*(.+?)\*\*|(?<!\*)\*([^*\n]+)\*(?!\*)""")
    private val NEWLINE_REGEX = Regex("""\r?\n""")

    internal data class BoldRange(val start: Int, val end: Int)

    internal enum class LineKind { NORMAL, HEADING, BULLET }

    internal enum class InlineKind { CODE, BOLD, ITALIC }

    internal data class InlineSpanRange(val start: Int, val end: Int, val kind: InlineKind)

    internal data class LineSpanRange(val start: Int, val end: Int, val kind: LineKind)

    internal data class ParsedMarkdownDocument(
        val plainText: String,
        val lineRanges: List<LineSpanRange>,
        val inlineRanges: List<InlineSpanRange>
    )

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

    internal fun parseStructuredLines(raw: String): ParsedMarkdownDocument {
        val lines = raw.split(NEWLINE_REGEX)
        val out = StringBuilder(raw.length)
        val lineRanges = mutableListOf<LineSpanRange>()
        val inlineRanges = mutableListOf<InlineSpanRange>()

        lines.forEachIndexed { index, rawLine ->
            if (index > 0) out.append('\n')
            val lineStart = out.length

            val headingMatch = HEADING_REGEX.matchEntire(rawLine)
            val bulletMatch = if (headingMatch == null) BULLET_REGEX.matchEntire(rawLine) else null

            val (kind, lineContent) = when {
                headingMatch != null -> LineKind.HEADING to headingMatch.groupValues[1]
                bulletMatch != null -> LineKind.BULLET to "• ${bulletMatch.groupValues[1]}"
                else -> LineKind.NORMAL to rawLine
            }

            appendInlineFormatted(lineContent, out, inlineRanges)
            val lineEnd = out.length
            if (kind != LineKind.NORMAL && lineEnd > lineStart) {
                lineRanges.add(LineSpanRange(lineStart, lineEnd, kind))
            }
        }

        return ParsedMarkdownDocument(
            plainText = out.toString(),
            lineRanges = lineRanges,
            inlineRanges = inlineRanges
        )
    }

    private fun appendInlineFormatted(
        text: String,
        out: StringBuilder,
        inlineRanges: MutableList<InlineSpanRange>
    ) {
        var lastIndex = 0
        for (match in INLINE_REGEX.findAll(text)) {
            if (match.range.first > lastIndex) {
                out.append(text, lastIndex, match.range.first)
            }
            val codeText = match.groupValues[1]
            val boldText = match.groupValues[2]
            val italicText = match.groupValues[3]
            val (kind, inner) = when {
                codeText.isNotEmpty() -> InlineKind.CODE to codeText
                boldText.isNotEmpty() -> InlineKind.BOLD to boldText
                else -> InlineKind.ITALIC to italicText
            }
            val start = out.length
            out.append(inner)
            val end = out.length
            if (end > start) {
                inlineRanges.add(InlineSpanRange(start, end, kind))
            }
            lastIndex = match.range.last + 1
        }
        if (lastIndex < text.length) {
            out.append(text, lastIndex, text.length)
        }
    }

    fun format(raw: String, codeBgColor: Int = 0x1F808080): CharSequence {
        val doc = parseStructuredLines(raw)
        if (doc.lineRanges.isEmpty() && doc.inlineRanges.isEmpty()) {
            return doc.plainText
        }
        val spannable = SpannableStringBuilder(doc.plainText)
        for (line in doc.lineRanges) {
            when (line.kind) {
                LineKind.HEADING -> {
                    spannable.setSpan(StyleSpan(Typeface.BOLD), line.start, line.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    spannable.setSpan(RelativeSizeSpan(1.12f), line.start, line.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                LineKind.BULLET -> {
                    spannable.setSpan(LeadingMarginSpan.Standard(18, 32), line.start, line.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                LineKind.NORMAL -> Unit
            }
        }
        for (inline in doc.inlineRanges) {
            when (inline.kind) {
                InlineKind.CODE -> {
                    spannable.setSpan(TypefaceSpan("monospace"), inline.start, inline.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    spannable.setSpan(BackgroundColorSpan(codeBgColor), inline.start, inline.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    spannable.setSpan(RelativeSizeSpan(0.92f), inline.start, inline.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                InlineKind.BOLD -> {
                    spannable.setSpan(StyleSpan(Typeface.BOLD), inline.start, inline.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                InlineKind.ITALIC -> {
                    spannable.setSpan(StyleSpan(Typeface.ITALIC), inline.start, inline.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        return spannable
    }
}
