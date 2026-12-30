package com.drmohammed.antiporn.core.network.dns

/**
 * Immutable, zero-allocation DFA Aho-Corasick multi-pattern matcher for lowercase
 * domain tokens using the compact 37-symbol DNS alphabet (`a-z`, `0-9`, `-`).
 *
 * Any character outside that alphabet (such as `' '`, `'_'`, or non-ASCII characters)
 * resets matching back to the root state, preventing false matches across delimiters
 * or masked safe-word boundaries.
 */
internal class AdultDomainAhoCorasickMatcher private constructor(
    private val transitions: IntArray,
    private val isMatch: BooleanArray
) {

    /**
     * Returns `true` if any compiled pattern occurs as a contiguous substring in
     * `text[start until end]`.
     */
    fun containsMatch(text: CharSequence, start: Int = 0, end: Int = text.length): Boolean {
        val table = transitions
        val matches = isMatch
        var state = 0
        for (i in start until end) {
            val idx = charToIndex(text[i])
            if (idx < 0) {
                state = 0
            } else {
                state = table[state * ALPHABET_SIZE + idx]
                if (matches[state]) return true
            }
        }
        return false
    }

    companion object {
        private const val ALPHABET_SIZE = 37

        private fun charToIndex(c: Char): Int = when {
            c in 'a'..'z' -> c.code - 'a'.code
            c in '0'..'9' -> 26 + (c.code - '0'.code)
            c == '-' -> 36
            else -> -1
        }

        /**
         * Compiles [patterns] into a compact DFA Aho-Corasick automaton.
         * All patterns must be non-empty lowercase strings over `[a-z0-9-]`.
         */
        fun compile(patterns: Collection<String>): AdultDomainAhoCorasickMatcher {
            val validPatterns = patterns.filter { it.isNotEmpty() }
            var maxNodes = 1
            for (pattern in validPatterns) {
                maxNodes += pattern.length
            }

            var table = IntArray(maxNodes * ALPHABET_SIZE)
            var matchFlags = BooleanArray(maxNodes)
            var nodeCount = 1

            for (pattern in validPatterns) {
                var state = 0
                for (i in 0 until pattern.length) {
                    val idx = charToIndex(pattern[i])
                    require(idx >= 0) {
                        "Unsupported character '${pattern[i]}' in pattern '$pattern'"
                    }
                    val edgeOffset = state * ALPHABET_SIZE + idx
                    var next = table[edgeOffset]
                    if (next == 0) {
                        next = nodeCount++
                        table[edgeOffset] = next
                    }
                    state = next
                }
                matchFlags[state] = true
            }

            if (nodeCount < maxNodes) {
                table = table.copyOf(nodeCount * ALPHABET_SIZE)
                matchFlags = matchFlags.copyOf(nodeCount)
            }

            val fail = IntArray(nodeCount)
            val queue = IntArray(nodeCount)
            var qHead = 0
            var qTail = 0

            for (idx in 0 until ALPHABET_SIZE) {
                val child = table[idx]
                if (child != 0) {
                    fail[child] = 0
                    queue[qTail++] = child
                }
            }

            while (qHead < qTail) {
                val current = queue[qHead++]
                val currentBase = current * ALPHABET_SIZE
                val failBase = fail[current] * ALPHABET_SIZE
                for (idx in 0 until ALPHABET_SIZE) {
                    val next = table[currentBase + idx]
                    if (next != 0) {
                        val fallback = table[failBase + idx]
                        fail[next] = fallback
                        if (matchFlags[fallback]) {
                            matchFlags[next] = true
                        }
                        queue[qTail++] = next
                    } else {
                        table[currentBase + idx] = table[failBase + idx]
                    }
                }
            }

            return AdultDomainAhoCorasickMatcher(
                transitions = table,
                isMatch = matchFlags
            )
        }
    }
}

/**
 * Zero-allocation exact matcher over a fixed set of lowercase words, bucketed by length.
 */
internal class LengthBucketedWordSet(words: Collection<String>) {
    private val maxLength: Int
    private val buckets: Array<Array<String>>

    init {
        val maxLen = words.maxOfOrNull { it.length } ?: 0
        maxLength = maxLen
        val grouped = Array(maxLen + 1) { mutableListOf<String>() }
        for (word in words) {
            if (word.isNotEmpty()) {
                grouped[word.length].add(word)
            }
        }
        buckets = Array(maxLen + 1) { len -> grouped[len].toTypedArray() }
    }

    fun containsRegion(source: CharSequence, start: Int, end: Int): Boolean {
        val length = end - start
        if (length <= 0 || length > maxLength) return false
        val candidates = buckets[length]
        for (candidate in candidates) {
            if (regionMatchesExact(source, start, candidate, length)) {
                return true
            }
        }
        return false
    }

    private fun regionMatchesExact(
        source: CharSequence,
        start: Int,
        target: String,
        length: Int
    ): Boolean {
        for (i in 0 until length) {
            if (source[start + i] != target[i]) return false
        }
        return true
    }
}
