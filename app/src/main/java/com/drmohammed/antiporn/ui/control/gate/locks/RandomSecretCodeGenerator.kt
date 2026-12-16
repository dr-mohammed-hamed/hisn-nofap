package com.drmohammed.antiporn.ui.control.gate.locks

import java.security.SecureRandom

object RandomSecretCodeGenerator {
    const val CODE_LENGTH = 15
    const val DIGITS = "23456789"
    const val UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ"
    const val LOWER = "abcdefghijkmnopqrstuvwxyz"
    const val SYMBOLS = "@#%&*+=?!"
    private const val COMBINED = DIGITS + UPPER + LOWER + SYMBOLS

    private val random = SecureRandom()

    fun generate(): String {
        val chars = ArrayList<Char>(CODE_LENGTH)
        repeat(3) { chars.add(DIGITS[random.nextInt(DIGITS.length)]) }
        repeat(3) { chars.add(UPPER[random.nextInt(UPPER.length)]) }
        repeat(3) { chars.add(LOWER[random.nextInt(LOWER.length)]) }
        repeat(3) { chars.add(SYMBOLS[random.nextInt(SYMBOLS.length)]) }
        while (chars.size < CODE_LENGTH) {
            chars.add(COMBINED[random.nextInt(COMBINED.length)])
        }
        // Fisher-Yates shuffle with SecureRandom
        for (i in chars.lastIndex downTo 1) {
            val j = random.nextInt(i + 1)
            val tmp = chars[i]
            chars[i] = chars[j]
            chars[j] = tmp
        }
        return String(chars.toCharArray())
    }

    fun formatForDisplay(raw: String): String {
        val clean = normalizeInput(raw)
        return clean.chunked(5).joinToString(" - ")
    }

    fun normalizeInput(raw: String): String {
        return raw.filterNot { it.isWhitespace() || it == '-' }
    }
}
