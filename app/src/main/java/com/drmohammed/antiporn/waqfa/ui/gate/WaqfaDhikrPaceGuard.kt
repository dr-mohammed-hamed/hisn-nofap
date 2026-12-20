package com.drmohammed.antiporn.waqfa.ui.gate

/**
 * Pure pace detector for the Waqfa dhikr counter.
 *
 * Flags unrealistically rapid consecutive taps so the gate can show a gentle reminder
 * ("تمهل، ألا تريد حسنات؟") without blocking or rejecting the user's count.
 */
class WaqfaDhikrPaceGuard(
    private val minNaturalIntervalMs: Long = DEFAULT_MIN_NATURAL_INTERVAL_MS,
    private val requiredRapidStreak: Int = DEFAULT_REQUIRED_RAPID_STREAK,
    private val warningCooldownMs: Long = DEFAULT_WARNING_COOLDOWN_MS
) {
    private var lastTapElapsedMs: Long? = null
    private var lastWarningElapsedMs: Long? = null
    private var rapidStreak: Int = 0

    /**
     * Records a dhikr tap at [nowElapsedMs] and returns `true` when the user should be shown
     * the gentle slow-down reminder.
     */
    fun onTap(nowElapsedMs: Long): Boolean {
        val previousTap = lastTapElapsedMs
        if (previousTap == null) {
            lastTapElapsedMs = nowElapsedMs
            rapidStreak = 0
            return false
        }

        if (nowElapsedMs < previousTap) {
            lastTapElapsedMs = nowElapsedMs
            lastWarningElapsedMs = null
            rapidStreak = 0
            return false
        }

        val delta = nowElapsedMs - previousTap
        lastTapElapsedMs = nowElapsedMs
        if (delta < minNaturalIntervalMs) {
            if (rapidStreak < requiredRapidStreak) {
                rapidStreak += 1
            }
            if (rapidStreak >= requiredRapidStreak) {
                val lastWarning = lastWarningElapsedMs
                if (lastWarning == null || nowElapsedMs < lastWarning || (nowElapsedMs - lastWarning) >= warningCooldownMs) {
                    lastWarningElapsedMs = nowElapsedMs
                    return true
                }
            }
            return false
        }

        rapidStreak = 0
        return false
    }

    /** Clears all tracked tap history and warning cooldown state. */
    fun reset() {
        lastTapElapsedMs = null
        lastWarningElapsedMs = null
        rapidStreak = 0
    }

    companion object {
        const val DEFAULT_MIN_NATURAL_INTERVAL_MS: Long = 380L
        const val DEFAULT_REQUIRED_RAPID_STREAK: Int = 2
        const val DEFAULT_WARNING_COOLDOWN_MS: Long = 1500L
    }
}
