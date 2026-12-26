package com.drmohammed.antiporn.core.locale

import android.content.Context
import androidx.core.os.ConfigurationCompat
import java.util.Locale

/**
 * Deterministic locale-aware numeral formatter for consistent digit rendering
 * across Android versions and regional CLDR variants (e.g., Android 15/16 ICU changes).
 */
object HisnNumberFormatter {

    private const val ARABIC_INDIC_ZERO = '\u0660'
    private const val PERSIAN_ZERO = '\u06F0'

    fun usesArabicIndicDigits(context: Context): Boolean {
        val locale = ConfigurationCompat.getLocales(context.resources.configuration).get(0)
        return usesArabicIndicDigits(locale?.language)
    }

    fun usesArabicIndicDigits(languageCode: String?): Boolean {
        val normalized = languageCode?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return normalized == "ar" || normalized.startsWith("ar-") || normalized.startsWith("ar_")
    }

    fun formatInteger(context: Context, value: Int): String =
        formatInteger(value, usesArabicIndicDigits(context))

    fun formatInteger(context: Context, value: Long): String =
        formatInteger(value, usesArabicIndicDigits(context))

    fun formatInteger(value: Int, languageCode: String): String =
        formatInteger(value, usesArabicIndicDigits(languageCode))

    fun formatInteger(value: Long, languageCode: String): String =
        formatInteger(value, usesArabicIndicDigits(languageCode))

    fun formatInteger(value: Int, useArabicIndic: Boolean): String =
        localizeDigits(value.toString(), useArabicIndic)

    fun formatInteger(value: Long, useArabicIndic: Boolean): String =
        localizeDigits(value.toString(), useArabicIndic)

    fun formatBadgeCount(context: Context, count: Int, maxCount: Int = 99): String =
        formatBadgeCount(count, usesArabicIndicDigits(context), maxCount)

    fun formatBadgeCount(count: Int, languageCode: String, maxCount: Int = 99): String =
        formatBadgeCount(count, usesArabicIndicDigits(languageCode), maxCount)

    fun formatBadgeCount(count: Int, useArabicIndic: Boolean, maxCount: Int = 99): String {
        val safeMax = maxCount.coerceAtLeast(1)
        val safeCount = count.coerceAtLeast(0)
        return if (safeCount > safeMax) {
            "${formatInteger(safeMax, useArabicIndic)}+"
        } else {
            formatInteger(safeCount, useArabicIndic)
        }
    }

    fun localizeDigits(context: Context, text: CharSequence): String =
        localizeDigits(text, usesArabicIndicDigits(context))

    fun localizeDigits(text: CharSequence, languageCode: String): String =
        localizeDigits(text, usesArabicIndicDigits(languageCode))

    fun localizeDigits(text: CharSequence, useArabicIndic: Boolean): String {
        val length = text.length
        var builder: StringBuilder? = null
        for (i in 0 until length) {
            val ch = text[i]
            val mapped = mapDigit(ch, useArabicIndic)
            if (mapped != ch) {
                if (builder == null) {
                    builder = StringBuilder(length)
                    builder.append(text, 0, i)
                }
                builder.append(mapped)
            } else {
                builder?.append(ch)
            }
        }
        return builder?.toString() ?: text.toString()
    }

    private fun mapDigit(ch: Char, useArabicIndic: Boolean): Char {
        return if (useArabicIndic) {
            when (ch) {
                in '0'..'9' -> (ARABIC_INDIC_ZERO.code + (ch - '0')).toChar()
                in '\u06F0'..'\u06F9' -> (ARABIC_INDIC_ZERO.code + (ch - PERSIAN_ZERO)).toChar()
                else -> ch
            }
        } else {
            when (ch) {
                in '\u0660'..'\u0669' -> ('0'.code + (ch - ARABIC_INDIC_ZERO)).toChar()
                in '\u06F0'..'\u06F9' -> ('0'.code + (ch - PERSIAN_ZERO)).toChar()
                else -> ch
            }
        }
    }
}
