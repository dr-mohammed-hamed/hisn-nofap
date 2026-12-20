package com.drmohammed.antiporn.wordshield.engine

/**
 * Result of normalizing user input text for Word Shield matching.
 *
 * @property normalizedText Lowercased, diacritic/tatweel/zero-width stripped text with obfuscation
 * separators normalized to single spaces (preserving word boundaries).
 * @property collapsedText [normalizedText] with spaces and obfuscation separators removed so
 * obfuscated long tokens like `x.n.x.x` or `x n x x` become `xnxx`.
 * @property standaloneCollapsedTokens Short/standalone obfuscated tokens extracted from
 * whitespace-delimited chunks (e.g. `s.e.x` -> `sex`) or runs of single-character tokens
 * (e.g. `s e x` -> `sex`), used to match short tokens (`<= 4` chars) without Scunthorpe false positives.
 */
data class NormalizedWordInput(
    val normalizedText: String,
    val collapsedText: String,
    val standaloneCollapsedTokens: Set<String>,
    val deduplicatedCollapsedText: String = "",
    val deobfuscatedStandaloneTokens: Set<String> = emptySet(),
    val maxTwoDecodedCollapsedText: String = "",
    val decodedNormalizedText: String = ""
)

/**
 * Smart Arabic & Latin text normalizer for Word Shield.
 *
 * Always enabled:
 * - Strips Arabic Tashkeel/diacritics (`\u064B-\u065F`, `\u0670`, `\u06D6-\u06ED`),
 *   Tatweel (`\u0640`), and Zero-Width characters (`\u200B-\u200F`, `\uFEFF`, `\u2060`).
 * - Normalizes Arabic Alef (`أ/إ/آ/ٱ` -> `ا`), Ta Marbuta (`ة` -> `ه`), Alef Maksura (`ى` -> `ي`).
 * - Lowercases Latin characters and collapses whitespace.
 */
object WordTextNormalizer {

    internal const val MAX_INPUT_SCAN_CHARS = 4_096
    internal const val MAX_RAW_SCAN_CHARS = 32_768

    /**
     * Normalizes a single configured blocked word/phrase into its boundary-preserving form
     * and its collapsed form.
     */
    fun normalizePattern(rawPattern: String): Pair<String, String> {
        val norm = normalizeToBoundaryPreserving(rawPattern)
        if (norm.isEmpty()) return "" to ""
        val collapsed = buildString(norm.length) {
            for (i in norm.indices) {
                val c = norm[i]
                if (c != ' ') append(c)
            }
        }
        return norm to collapsed
    }

    /**
     * Normalizes a single configured blocked word/phrase into its boundary-preserving form,
     * its collapsed form, and its run-length-collapsed form.
     */
    fun normalizePatternWithDedup(rawPattern: String): Triple<String, String, String> {
        val (norm, collapsed) = normalizePattern(rawPattern)
        return Triple(norm, collapsed, collapseRepeatedChars(collapsed))
    }

    /**
     * Normalizes raw input text into [NormalizedWordInput] in a single fast pass.
     */
    fun normalizeInput(rawInput: String): NormalizedWordInput {
        if (rawInput.isBlank()) {
            return NormalizedWordInput("", "", emptySet())
        }
        val rawLimit = if (rawInput.length > MAX_RAW_SCAN_CHARS) {
            var end = MAX_RAW_SCAN_CHARS
            if (Character.isHighSurrogate(rawInput[end - 1])) end--
            end
        } else {
            rawInput.length
        }

        val initialCap = minOf(rawLimit, MAX_INPUT_SCAN_CHARS)
        val normBuilder = StringBuilder(initialCap)
        val decodedNormBuilder = StringBuilder(initialCap)
        val collapsedBuilder = StringBuilder(initialCap)
        val decodedCollapsedBuilder = StringBuilder(initialCap)
        val standaloneTokens = HashSet<String>()

        val currentChunk = StringBuilder()
        val currentSepSegment = StringBuilder()
        val singleCharRun = StringBuilder()
        var lastNormWasSpace = true

        fun flushSepSegment() {
            if (currentSepSegment.isEmpty()) return
            decodedNormBuilder.append(decodeSafeLeetToken(currentSepSegment.toString()))
            currentSepSegment.setLength(0)
        }

        fun flushChunk() {
            if (currentChunk.isEmpty()) return
            val chunkStr = currentChunk.toString()
            standaloneTokens.add(chunkStr)
            decodedCollapsedBuilder.append(decodeSafeLeetToken(chunkStr))
            if (chunkStr.length == 1) {
                singleCharRun.append(chunkStr[0])
            } else {
                if (singleCharRun.length >= 2) {
                    standaloneTokens.add(singleCharRun.toString())
                }
                singleCharRun.setLength(0)
            }
            currentChunk.setLength(0)
        }

        for (i in 0 until rawLimit) {
            if (normBuilder.length >= MAX_INPUT_SCAN_CHARS) break
            val ch = rawInput[i]
            if (isIgnorableChar(ch)) {
                continue
            }
            if (isWordWhitespace(ch)) {
                flushSepSegment()
                flushChunk()
                if (!lastNormWasSpace) {
                    normBuilder.append(' ')
                    decodedNormBuilder.append(' ')
                    lastNormWasSpace = true
                }
                continue
            }
            if (isObfuscationSeparator(ch)) {
                flushSepSegment()
                if (!lastNormWasSpace) {
                    normBuilder.append(' ')
                    decodedNormBuilder.append(' ')
                    lastNormWasSpace = true
                }
                continue
            }

            val normalizedChar = normalizeChar(ch)
            normBuilder.append(normalizedChar)
            collapsedBuilder.append(normalizedChar)
            currentChunk.append(normalizedChar)
            currentSepSegment.append(normalizedChar)
            lastNormWasSpace = false
        }

        flushSepSegment()
        flushChunk()
        if (singleCharRun.length >= 2) {
            standaloneTokens.add(singleCharRun.toString())
        }

        if (normBuilder.isNotEmpty() && normBuilder[normBuilder.length - 1] == ' ') {
            normBuilder.setLength(normBuilder.length - 1)
        }
        if (decodedNormBuilder.isNotEmpty() && decodedNormBuilder[decodedNormBuilder.length - 1] == ' ') {
            decodedNormBuilder.setLength(decodedNormBuilder.length - 1)
        }

        val deobfuscatedTokens = HashSet<String>(standaloneTokens.size * 2)
        for (token in standaloneTokens) {
            val decoded = decodeSafeLeetToken(token)
            deobfuscatedTokens.add(decoded)
            deobfuscatedTokens.add(collapseRepeatedChars(decoded))
            deobfuscatedTokens.add(collapseToMaxTwo(decoded))
        }

        val decodedCollapsed = decodedCollapsedBuilder.toString()
        return NormalizedWordInput(
            normalizedText = normBuilder.toString(),
            collapsedText = collapsedBuilder.toString(),
            standaloneCollapsedTokens = standaloneTokens,
            deduplicatedCollapsedText = collapseRepeatedChars(decodedCollapsed),
            deobfuscatedStandaloneTokens = deobfuscatedTokens,
            maxTwoDecodedCollapsedText = collapseToMaxTwo(decodedCollapsed),
            decodedNormalizedText = decodedNormBuilder.toString()
        )
    }

    private fun normalizeToBoundaryPreserving(raw: String): String {
        val sb = StringBuilder(raw.length)
        var lastWasSpace = true
        for (i in raw.indices) {
            val ch = raw[i]
            if (isIgnorableChar(ch)) continue
            if (isWordWhitespace(ch) || isObfuscationSeparator(ch)) {
                if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
                continue
            }
            sb.append(normalizeChar(ch))
            lastWasSpace = false
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
            sb.setLength(sb.length - 1)
        }
        return sb.toString()
    }

    internal fun isIgnorableChar(ch: Char): Boolean {
        val code = ch.code
        return code in 0x064B..0x065F || // Arabic Tashkeel / Harakat
            code == 0x0670 || // Arabic Superscript Alef
            code in 0x06D6..0x06ED || // Arabic Quranic annotation signs
            code == 0x0640 || // Arabic Tatweel
            code == 0x061C || // Arabic Letter Mark
            code == 0x034F || // Combining Grapheme Joiner
            code in 0x200B..0x200F || // Zero-width space, ZWNJ, ZWJ, LRM, RLM
            code in 0x202A..0x202E || // Directional embedding/override controls
            code in 0x2066..0x2069 || // Directional isolate controls
            code == 0xFEFF || // BOM / ZWNBSP
            code == 0x2060 // Word Joiner
    }

    internal fun isWordWhitespace(ch: Char): Boolean =
        ch.isWhitespace() || ch == '\u00A0' || ch == '\u2007' || ch == '\u202F'

    internal fun isObfuscationSeparator(ch: Char): Boolean {
        if (Character.isSurrogate(ch)) return true
        val type = Character.getType(ch)
        if (type == Character.OTHER_SYMBOL.toInt() || type == Character.MODIFIER_SYMBOL.toInt()) return true
        return when (ch) {
            '.', '-', '_', '*', '/', ',', ':', ';', '!', '?', '(', ')', '[', ']', '"', '\'', '،', '؛', '؟', '~', '#', '+', '=', '&' -> true
            else -> false
        }
    }

    internal fun normalizeChar(ch: Char): Char {
        return when (ch) {
            '\u0623', '\u0625', '\u0622', '\u0671' -> '\u0627' // أ إ آ ٱ -> ا
            '\u0629', '\u06C0', '\u06C1', '\u06D5' -> '\u0647' // ة ۀ ہ ە -> ه
            '\u0649', '\u06CC', '\u06D0', '\u06D2' -> '\u064A' // ى ی ې ے -> ي
            '\u06A9', '\u06AA', '\u06AF' -> '\u0643' // ک ڪ گ -> ك
            else -> ch.lowercaseChar()
        }
    }

    internal fun decodeSafeLeetToken(token: String): String {
        if (token.isEmpty() || !token.any { it.isLetter() }) return token
        return buildString(token.length) {
            for (i in token.indices) {
                append(
                    when (val ch = token[i]) {
                        '0' -> 'o'
                        '3' -> 'e'
                        '4', '@' -> 'a'
                        '5', '$' -> 's'
                        '7' -> 't'
                        '1' -> 'i'
                        else -> ch
                    }
                )
            }
        }
    }

    internal fun collapseRepeatedChars(text: String): String {
        if (text.length <= 1) return text
        return buildString(text.length) {
            var prev = '\u0000'
            for (i in text.indices) {
                val ch = text[i]
                if (i == 0 || ch != prev) {
                    append(ch)
                    prev = ch
                }
            }
        }
    }

    internal fun collapseToMaxTwo(text: String): String {
        if (text.length <= 2) return text
        return buildString(text.length) {
            var prev = '\u0000'
            var runLen = 0
            for (i in text.indices) {
                val ch = text[i]
                if (i > 0 && ch == prev) {
                    runLen++
                } else {
                    prev = ch
                    runLen = 1
                }
                if (runLen <= 2) append(ch)
            }
        }
    }
}
