package com.drmohammed.antiporn.ui.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeactivationChallengePhraseTest {

    @Test
    fun matchesRequiredPhrase_acceptsExactArabicPhraseWithExtraSpaces() {
        val required = "أوافق على إزالة الحماية"
        assertTrue(DeactivationChallengeDialogFragment.matchesRequiredPhrase(required, required))
        assertTrue(
            DeactivationChallengeDialogFragment.matchesRequiredPhrase(
                "   أوافق   على   إزالة   الحماية  ",
                required
            )
        )
        assertFalse(
            DeactivationChallengeDialogFragment.matchesRequiredPhrase(
                "أوافق على إزالة",
                required
            )
        )
    }

    @Test
    fun matchesRequiredPhrase_acceptsEnglishCaseAndWhitespaceVariants() {
        val required = "I confirm removing protection"
        assertTrue(
            DeactivationChallengeDialogFragment.matchesRequiredPhrase(
                "  i   CONFIRM removing   Protection ",
                required
            )
        )
        assertFalse(
            DeactivationChallengeDialogFragment.matchesRequiredPhrase(
                "I confirm",
                required
            )
        )
    }
}
