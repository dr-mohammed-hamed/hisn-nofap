package com.drmohammed.antiporn.provisioning.coach.overlay

/**
 * Pure, unit-testable buffer logic for the non-focusable 6-digit pairing keypad.
 */
class CoachKeypadLogic {

    private val buffer = StringBuilder(MAX_DIGITS)

    fun appendDigit(d: Char): Boolean {
        if (d !in '0'..'9' || buffer.length >= MAX_DIGITS) return false
        buffer.append(d)
        return true
    }

    fun backspace(): Boolean {
        if (buffer.isEmpty()) return false
        buffer.deleteCharAt(buffer.length - 1)
        return true
    }

    fun clear() {
        buffer.clear()
    }

    fun digits(): String = buffer.toString()

    fun digitAt(index: Int): String =
        if (index in 0 until buffer.length) buffer[index].toString() else ""

    fun length(): Int = buffer.length

    fun canSubmit(pairingPort: Int, isPromoting: Boolean): Boolean =
        buffer.length == MAX_DIGITS && pairingPort in 1..65535 && !isPromoting

    companion object {
        const val MAX_DIGITS = 6
    }
}
