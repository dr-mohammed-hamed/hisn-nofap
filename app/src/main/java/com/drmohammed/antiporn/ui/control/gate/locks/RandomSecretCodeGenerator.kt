package com.drmohammed.antiporn.ui.control.gate.locks

import java.security.SecureRandom
import java.util.Locale

object RandomSecretCodeGenerator {
    const val CODE_LENGTH = 12
    const val GROUP_SIZE = 4
    const val DIGITS = "23456789"
    const val UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ"
    private const val COMBINED = DIGITS + UPPER
    private const val MIN_DIGITS = 4
    private const val MIN_UPPER = 4

    private val random = SecureRandom()

    fun generate(): String {
        val chars = CharArray(CODE_LENGTH)
        while (true) {
            var digitCount = 0
            var upperCount = 0
            for (i in 0 until CODE_LENGTH) {
                val ch = COMBINED[random.nextInt(COMBINED.length)]
                chars[i] = ch
                if (ch in DIGITS) digitCount++ else upperCount++
            }
            if (digitCount >= MIN_DIGITS && upperCount >= MIN_UPPER) {
                return String(chars)
            }
        }
    }

    fun formatForDisplay(raw: String): String {
        val clean = normalizeInput(raw)
        return clean.chunked(GROUP_SIZE).joinToString(" - ")
    }

    /**
     * Normalizes modern (v2) alphanumeric codes: strips whitespace and hyphens,
     * and converts to uppercase using Locale.ROOT for case-insensitive matching.
     */
    fun normalizeInput(raw: String): String {
        return raw.filterNot { it.isWhitespace() || it == '-' }.uppercase(Locale.ROOT)
    }

    /**
     * Preserves exact letter casing for legacy (v1) 15-character codes that were
     * stored before case-insensitive normalization was introduced.
     */
    fun normalizeLegacyCaseSensitiveInput(raw: String): String {
        return raw.filterNot { it.isWhitespace() || it == '-' }
    }
}
