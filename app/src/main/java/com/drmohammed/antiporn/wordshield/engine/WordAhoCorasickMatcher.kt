package com.drmohammed.antiporn.wordshield.engine

/**
 * Immutable Aho-Corasick automaton for O(n) multi-pattern blocked-word matching.
 *
 * Privacy guarantee: never logs, returns, or exposes matched words or user input text.
 * Built once on policy updates; [containsBlockedWord] runs allocation-light on the Main Thread
 * with zero regexes.
 */
class WordAhoCorasickMatcher(rawBlockedWords: List<String>) {

    private class TrieNode {
        val children = HashMap<Char, Int>(4)
        var failureLink: Int = 0
        var longestLongPatternLen: Int = 0
        var shortPatternLengths: IntArray? = null
        var arabicFlexPatternLengths: IntArray? = null
    }

    private val nodes: List<TrieNode>
    private val shortTokens: Set<String>
    private val dedupBoundaryTokens: Set<String>
    val isEmpty: Boolean

    init {
        val buildNodes = ArrayList<TrieNode>().apply { add(TrieNode()) }
        val shortSet = HashSet<String>()
        val dedupSet = HashSet<String>()
        var hasAnyPattern = false

        fun insertPattern(pattern: String, isShort: Boolean, allowTrailingDigits: Boolean = false) {
            if (pattern.isEmpty()) return
            hasAnyPattern = true
            var current = 0
            for (i in pattern.indices) {
                val ch = pattern[i]
                val existing = buildNodes[current].children[ch]
                current = if (existing != null) {
                    existing
                } else {
                    val nextIdx = buildNodes.size
                    buildNodes.add(TrieNode())
                    buildNodes[current].children[ch] = nextIdx
                    nextIdx
                }
            }
            val terminal = buildNodes[current]
            if (isShort) {
                val prev = terminal.shortPatternLengths
                if (prev == null) {
                    terminal.shortPatternLengths = intArrayOf(pattern.length)
                } else if (!prev.contains(pattern.length)) {
                    terminal.shortPatternLengths = prev + pattern.length
                }
                if (allowTrailingDigits) {
                    val prevFlex = terminal.arabicFlexPatternLengths
                    if (prevFlex == null) {
                        terminal.arabicFlexPatternLengths = intArrayOf(pattern.length)
                    } else if (!prevFlex.contains(pattern.length)) {
                        terminal.arabicFlexPatternLengths = prevFlex + pattern.length
                    }
                }
            } else if (pattern.length > terminal.longestLongPatternLen) {
                terminal.longestLongPatternLen = pattern.length
            }
        }

        for (raw in rawBlockedWords) {
            if (raw.isBlank()) continue
            val (norm, collapsed, dedupCollapsed) = WordTextNormalizer.normalizePatternWithDedup(raw)
            if (collapsed.isEmpty()) continue
            val isArabicFourPlus = collapsed.length >= ARABIC_FLEX_MIN_LENGTH && isArabicWord(collapsed)
            val isShort = collapsed.length <= SHORT_TOKEN_MAX_LENGTH
            if (isShort) {
                shortSet.add(collapsed)
                insertPattern(collapsed, isShort = true, allowTrailingDigits = isArabicFourPlus)
                if (isArabicFourPlus && !collapsed.startsWith(ARABIC_DEFINITE_PREFIX)) {
                    val definite = "$ARABIC_DEFINITE_PREFIX$collapsed"
                    shortSet.add(definite)
                    insertPattern(definite, isShort = true, allowTrailingDigits = true)
                }
            } else {
                insertPattern(norm, isShort = false)
                if (collapsed != norm) {
                    insertPattern(collapsed, isShort = false)
                }
                if (isArabicFourPlus && !collapsed.startsWith(ARABIC_DEFINITE_PREFIX)) {
                    val definite = "$ARABIC_DEFINITE_PREFIX$collapsed"
                    dedupSet.add(definite)
                }
                dedupSet.add(collapsed)
                if (dedupCollapsed.length > SHORT_TOKEN_MAX_LENGTH && dedupCollapsed != collapsed) {
                    dedupSet.add(dedupCollapsed)
                }
            }
        }

        // Build Aho-Corasick failure links via BFS
        val queue = ArrayDeque<Int>()
        for (childIdx in buildNodes[0].children.values) {
            buildNodes[childIdx].failureLink = 0
            queue.addLast(childIdx)
        }

        while (queue.isNotEmpty()) {
            val state = queue.removeFirst()
            val stateNode = buildNodes[state]
            for ((ch, nextState) in stateNode.children) {
                queue.addLast(nextState)
                var fail = stateNode.failureLink
                while (fail != 0 && !buildNodes[fail].children.containsKey(ch)) {
                    fail = buildNodes[fail].failureLink
                }
                val failTarget = buildNodes[fail].children[ch] ?: 0
                val nextNode = buildNodes[nextState]
                nextNode.failureLink = failTarget

                // Propagate dictionary outputs from failure link
                val failNode = buildNodes[failTarget]
                if (failNode.longestLongPatternLen > nextNode.longestLongPatternLen) {
                    nextNode.longestLongPatternLen = failNode.longestLongPatternLen
                }
                val failShorts = failNode.shortPatternLengths
                if (failShorts != null) {
                    var merged = nextNode.shortPatternLengths
                    for (len in failShorts) {
                        merged = if (merged == null) {
                            intArrayOf(len)
                        } else if (!merged.contains(len)) {
                            merged + len
                        } else {
                            merged
                        }
                    }
                    nextNode.shortPatternLengths = merged
                }
                val failFlex = failNode.arabicFlexPatternLengths
                if (failFlex != null) {
                    var mergedFlex = nextNode.arabicFlexPatternLengths
                    for (len in failFlex) {
                        mergedFlex = if (mergedFlex == null) {
                            intArrayOf(len)
                        } else if (!mergedFlex.contains(len)) {
                            mergedFlex + len
                        } else {
                            mergedFlex
                        }
                    }
                    nextNode.arabicFlexPatternLengths = mergedFlex
                }
            }
        }

        nodes = buildNodes
        shortTokens = shortSet
        dedupBoundaryTokens = dedupSet
        isEmpty = !hasAnyPattern
    }

    /**
     * Returns `true` if [rawInputText] matches any blocked word/phrase under smart Arabic/Latin
     * normalization and Scunthorpe-safe short-token boundary rules.
     */
    fun containsBlockedWord(rawInputText: String): Boolean {
        if (isEmpty || rawInputText.isBlank()) return false

        val input = WordTextNormalizer.normalizeInput(rawInputText)
        if (input.collapsedText.isEmpty()) return false

        // 1. Check boundary-preserving normalized text (supports both long patterns and boundary-checked short tokens)
        if (scanText(input.normalizedText, allowShortBoundaryMatches = true)) {
            return true
        }

        // 1b. Check Leet-decoded boundary-preserving text (catches "p0rn.com", "s3x-video", "hello\u00A0s3x\u00A0world")
        if (input.decodedNormalizedText.isNotEmpty() &&
            input.decodedNormalizedText != input.normalizedText &&
            scanText(input.decodedNormalizedText, allowShortBoundaryMatches = true)
        ) {
            return true
        }

        // 2. Check standalone obfuscated chunks/single-char runs for short tokens (e.g., "s.e.x", "s e x")
        if (shortTokens.isNotEmpty()) {
            for (token in input.standaloneCollapsedTokens) {
                if (token in shortTokens) {
                    return true
                }
            }
        }

        // 3. Check collapsed text for longer obfuscated tokens/phrases (length >= 5)
        if (input.collapsedText != input.normalizedText &&
            scanText(input.collapsedText, allowShortBoundaryMatches = false)
        ) {
            return true
        }

        // 4. Check deobfuscated standalone tokens for short tokens and run-length-collapsed long tokens
        if (shortTokens.isNotEmpty() || dedupBoundaryTokens.isNotEmpty()) {
            for (token in input.deobfuscatedStandaloneTokens) {
                if (token in shortTokens || token in dedupBoundaryTokens) {
                    return true
                }
            }
        }

        // 5. Check max-2 run-length-collapsed Leet-decoded text for long patterns without collapsing internal double letters
        if (input.maxTwoDecodedCollapsedText.isNotEmpty() &&
            input.maxTwoDecodedCollapsedText != input.collapsedText &&
            scanText(input.maxTwoDecodedCollapsedText, allowShortBoundaryMatches = false)
        ) {
            return true
        }

        return false
    }

    private fun scanText(text: String, allowShortBoundaryMatches: Boolean): Boolean {
        if (text.isEmpty()) return false
        var state = 0
        for (i in text.indices) {
            val ch = text[i]
            while (state != 0 && !nodes[state].children.containsKey(ch)) {
                state = nodes[state].failureLink
            }
            state = nodes[state].children[ch] ?: 0
            val node = nodes[state]
            if (node.longestLongPatternLen > 0) {
                return true
            }
            if (allowShortBoundaryMatches) {
                val endIdx = i + 1
                val atStrictEnd = endIdx == text.length || text[endIdx] == ' '
                val atDigitEnd = endIdx < text.length && isAnyDigit(text[endIdx])
                val shorts = node.shortPatternLengths
                if (shorts != null && atStrictEnd) {
                    for (len in shorts) {
                        val startIdx = endIdx - len
                        if (startIdx == 0 || text[startIdx - 1] == ' ') {
                            return true
                        }
                    }
                }
                val flexShorts = node.arabicFlexPatternLengths
                if (flexShorts != null && atDigitEnd) {
                    for (len in flexShorts) {
                        val startIdx = endIdx - len
                        if (startIdx == 0 || text[startIdx - 1] == ' ') {
                            return true
                        }
                    }
                }
            }
        }
        return false
    }

    companion object {
        internal const val SHORT_TOKEN_MAX_LENGTH = 4
        internal const val ARABIC_FLEX_MIN_LENGTH = 4
        private const val ARABIC_DEFINITE_PREFIX = "ال"
        val EMPTY = WordAhoCorasickMatcher(emptyList())

        /**
         * Expects already-normalized text from [WordTextNormalizer].
         * Presentation forms (0xFB50..0xFDFF / 0xFE70..0xFEFC) and unnormalized combining marks
         * are outside the 0x0600..0x06FF letter range.
         */
        internal fun isArabicWord(text: String): Boolean {
            if (text.isEmpty()) return false
            for (i in text.indices) {
                val ch = text[i]
                if (ch.code !in 0x0600..0x06FF || !ch.isLetter()) return false
            }
            return true
        }

        private fun isAnyDigit(ch: Char): Boolean =
            ch in '0'..'9' || ch in '\u0660'..'\u0669' || ch in '\u06F0'..'\u06F9'
    }
}
