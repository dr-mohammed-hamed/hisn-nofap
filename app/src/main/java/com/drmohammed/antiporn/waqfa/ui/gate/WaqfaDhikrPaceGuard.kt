package com.drmohammed.antiporn.waqfa.ui.gate

import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaDhikrOption

data class DhikrTapPaceResult(
    val isRapid: Boolean,
    val shouldWarn: Boolean
)

/**
 * Pure pace detector for the Waqfa dhikr counter.
 *
 * Flags unrealistically rapid consecutive taps so the gate can warn, ignore,
 * reset, or retreat depending on the user's configured [com.drmohammed.antiporn.waqfa.model.WaqfaRapidTapAction].
 */
class WaqfaDhikrPaceGuard(
    private var minNaturalIntervalMs: Long = DEFAULT_MIN_NATURAL_INTERVAL_MS,
    private val requiredRapidStreak: Int = DEFAULT_REQUIRED_RAPID_STREAK,
    private val warningCooldownMs: Long = DEFAULT_WARNING_COOLDOWN_MS
) {
    private var lastTapElapsedMs: Long? = null
    private var lastWarningElapsedMs: Long? = null
    private var rapidStreak: Int = 0

    fun updateForPhrase(phrase: String) {
        minNaturalIntervalMs = recommendedMinIntervalMs(phrase)
        reset()
    }

    /**
     * Evaluates a dhikr tap at [nowElapsedMs], returning both whether the tap was
     * unrealistically rapid ([DhikrTapPaceResult.isRapid]) and whether a warning
     * should be emitted outside cooldown ([DhikrTapPaceResult.shouldWarn]).
     */
    fun evaluateTap(nowElapsedMs: Long): DhikrTapPaceResult {
        val previousTap = lastTapElapsedMs
        if (previousTap == null) {
            lastTapElapsedMs = nowElapsedMs
            rapidStreak = 0
            return DhikrTapPaceResult(isRapid = false, shouldWarn = false)
        }

        if (nowElapsedMs < previousTap) {
            lastTapElapsedMs = nowElapsedMs
            lastWarningElapsedMs = null
            rapidStreak = 0
            return DhikrTapPaceResult(isRapid = false, shouldWarn = false)
        }

        val delta = nowElapsedMs - previousTap
        lastTapElapsedMs = nowElapsedMs
        if (delta < minNaturalIntervalMs) {
            if (rapidStreak < requiredRapidStreak) {
                rapidStreak += 1
            }
            val isRapid = rapidStreak >= requiredRapidStreak
            val lastWarning = lastWarningElapsedMs
            val shouldWarn = isRapid && (
                lastWarning == null ||
                    nowElapsedMs < lastWarning ||
                    (nowElapsedMs - lastWarning) >= warningCooldownMs
                )
            if (shouldWarn) {
                lastWarningElapsedMs = nowElapsedMs
            }
            return DhikrTapPaceResult(isRapid = isRapid, shouldWarn = shouldWarn)
        }

        rapidStreak = 0
        return DhikrTapPaceResult(isRapid = false, shouldWarn = false)
    }

    /**
     * Records a dhikr tap at [nowElapsedMs] and returns `true` when the user should be shown
     * the gentle slow-down reminder.
     */
    fun onTap(nowElapsedMs: Long): Boolean = evaluateTap(nowElapsedMs).shouldWarn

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

        fun recommendedMinIntervalMs(phrase: String): Long {
            val wordCount = phrase.trim().split(Regex("\\s+")).count { it.isNotBlank() }
            return when {
                wordCount <= 2 -> DEFAULT_MIN_NATURAL_INTERVAL_MS // 380ms ("سبحان الله", "الحمد لله")
                wordCount <= 4 -> 520L                            // "لا إله إلا الله", "اللهم صل على النبي"
                else -> 680L                                      // longer custom phrases
            }
        }

        /**
         * Canonical minimum tap interval derived from the preset's Arabic [WaqfaDhikrOption.defaultPhrase]
         * or the custom phrase, so pace strictness is locale-independent for policy weakening checks.
         */
        fun recommendedMinIntervalForConfig(config: WaqfaConfig): Long {
            val option = WaqfaDhikrOption.fromId(config.dhikrOptionId)
            val canonicalPhrase = when (option) {
                WaqfaDhikrOption.CUSTOM -> config.dhikrCustomPhrase
                WaqfaDhikrOption.RANDOM -> ""
                else -> option.defaultPhrase
            }
            return recommendedMinIntervalMs(canonicalPhrase)
        }
    }
}
