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
    val standaloneCollapsedTokens: Set<String>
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
     * Normalizes raw input text into [NormalizedWordInput] in a single fast pass.
     */
    fun normalizeInput(rawInput: String): NormalizedWordInput {
        if (rawInput.isBlank()) {
            return NormalizedWordInput("", "", emptySet())
        }

        val normBuilder = StringBuilder(rawInput.length)
        val collapsedBuilder = StringBuilder(rawInput.length)
        val standaloneTokens = HashSet<String>()

        val currentChunk = StringBuilder()
        val singleCharRun = StringBuilder()
        var lastNormWasSpace = true

        fun flushChunk() {
            if (currentChunk.isEmpty()) return
            val chunkStr = currentChunk.toString()
            standaloneTokens.add(chunkStr)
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

        for (i in rawInput.indices) {
            val ch = rawInput[i]
            if (isIgnorableChar(ch)) {
                continue
            }
            if (ch.isWhitespace()) {
                flushChunk()
                if (!lastNormWasSpace) {
                    normBuilder.append(' ')
                    lastNormWasSpace = true
                }
                continue
            }
            if (isObfuscationSeparator(ch)) {
                if (!lastNormWasSpace) {
                    normBuilder.append(' ')
                    lastNormWasSpace = true
                }
                continue
            }

            val normalizedChar = normalizeChar(ch)
            normBuilder.append(normalizedChar)
            collapsedBuilder.append(normalizedChar)
            currentChunk.append(normalizedChar)
            lastNormWasSpace = false
        }

        flushChunk()
        if (singleCharRun.length >= 2) {
            standaloneTokens.add(singleCharRun.toString())
        }

        if (normBuilder.isNotEmpty() && normBuilder[normBuilder.length - 1] == ' ') {
            normBuilder.setLength(normBuilder.length - 1)
        }

        return NormalizedWordInput(
            normalizedText = normBuilder.toString(),
            collapsedText = collapsedBuilder.toString(),
            standaloneCollapsedTokens = standaloneTokens
        )
    }

    private fun normalizeToBoundaryPreserving(raw: String): String {
        val sb = StringBuilder(raw.length)
        var lastWasSpace = true
        for (i in raw.indices) {
            val ch = raw[i]
            if (isIgnorableChar(ch)) continue
            if (ch.isWhitespace() || isObfuscationSeparator(ch)) {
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
            code in 0x200B..0x200F || // Zero-width space, ZWNJ, ZWJ, LRM, RLM
            code == 0xFEFF || // BOM / ZWNBSP
            code == 0x2060 // Word Joiner
    }

    internal fun isObfuscationSeparator(ch: Char): Boolean {
        return when (ch) {
            '.', '-', '_', '*', '/', ',', ':', ';', '!', '?', '(', ')', '[', ']', '"', '\'', '،', '؛', '؟' -> true
            else -> false
        }
    }

    internal fun normalizeChar(ch: Char): Char {
        return when (ch) {
            '\u0623', '\u0625', '\u0622', '\u0671' -> '\u0627' // أ إ آ ٱ -> ا
            '\u0629' -> '\u0647' // ة -> ه
            '\u0649' -> '\u064A' // ى -> ي
            else -> ch.lowercaseChar()
        }
    }
}
