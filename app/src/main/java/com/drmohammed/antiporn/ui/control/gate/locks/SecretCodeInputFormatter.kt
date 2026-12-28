package com.drmohammed.antiporn.ui.control.gate.locks

import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.BaseInputConnection
import android.widget.EditText
import java.util.Locale

internal object SecretCodeInputFormatter {

    data class FormatResult(
        val formattedText: String,
        val cleanLength: Int,
        val cursorPosition: Int
    )

    private fun isAllowedAscii(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'A'..'Z' || ch in 'a'..'z'

    /**
     * Filters to ASCII alphanumeric characters, uppercases via Locale.ROOT, caps to [maxLength]
     * characters, inserts single hyphens every [groupSize] characters (e.g. XXXX-XXXX-XXXX),
     * and computes the adjusted cursor position.
     */
    fun formatForInput(
        raw: String,
        rawCursorPosition: Int,
        maxLength: Int = RandomSecretCodeGenerator.CODE_LENGTH,
        groupSize: Int = RandomSecretCodeGenerator.GROUP_SIZE
    ): FormatResult {
        require(maxLength >= 0) { "maxLength must be >= 0" }
        require(groupSize > 0) { "groupSize must be > 0" }

        val safeCursor = rawCursorPosition.coerceIn(0, raw.length)
        val cleanBeforeCursor = raw.substring(0, safeCursor)
            .count(::isAllowedAscii)
            .coerceAtMost(maxLength)

        val clean = raw
            .filter(::isAllowedAscii)
            .uppercase(Locale.ROOT)
            .take(maxLength)

        val formatted = clean.chunked(groupSize).joinToString("-")

        var adjustedCursor = 0
        var seenClean = 0
        while (adjustedCursor < formatted.length && seenClean < cleanBeforeCursor) {
            if (formatted[adjustedCursor] != '-') {
                seenClean++
            }
            adjustedCursor++
        }

        return FormatResult(
            formattedText = formatted,
            cleanLength = clean.length,
            cursorPosition = adjustedCursor.coerceIn(0, formatted.length)
        )
    }

    /**
     * Attaches a re-entrant-safe TextWatcher to [editText] that auto-formats 12-char codes
     * as XXXX-XXXX-XXXX and notifies [onCleanLengthChanged] on every edit.
     */
    fun attach(
        editText: EditText,
        onCleanLengthChanged: (cleanLength: Int) -> Unit
    ): TextWatcher {
        var isFormatting = false
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                if (isFormatting || s == null) return
                val currentText = s.toString()
                val rawCursor = editText.selectionStart.takeIf { it >= 0 } ?: currentText.length
                val result = formatForInput(currentText, rawCursor)
                onCleanLengthChanged(result.cleanLength)
                if (result.formattedText != currentText) {
                    isFormatting = true
                    try {
                        BaseInputConnection.removeComposingSpans(s)
                        s.replace(0, s.length, result.formattedText)
                        editText.setSelection(result.cursorPosition.coerceIn(0, s.length))
                    } finally {
                        isFormatting = false
                    }
                }
            }
        }
        editText.addTextChangedListener(watcher)
        onCleanLengthChanged(
            editText.text?.toString().orEmpty()
                .count(::isAllowedAscii)
                .coerceAtMost(RandomSecretCodeGenerator.CODE_LENGTH)
        )
        return watcher
    }
}
