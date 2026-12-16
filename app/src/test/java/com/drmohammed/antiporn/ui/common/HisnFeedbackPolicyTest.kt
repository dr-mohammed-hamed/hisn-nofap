package com.drmohammed.antiporn.ui.common

import com.drmohammed.antiporn.R
import com.google.android.material.snackbar.Snackbar
import org.junit.Assert.assertEquals
import org.junit.Test

class HisnFeedbackPolicyTest {

    @Test
    fun resolveSpec_successWithoutAction_usesShortDurationAndConfirmHaptic() {
        val spec = HisnFeedback.resolveSpec(
            severity = HisnFeedback.Severity.SUCCESS,
            hasAction = false
        )

        assertEquals(Snackbar.LENGTH_SHORT, spec.duration)
        assertEquals(R.attr.colorFeedbackSurface, spec.backgroundAttr)
        assertEquals(R.attr.colorFeedbackOnSurface, spec.textAttr)
        assertEquals(R.attr.colorFeedbackActionSuccess, spec.actionAttr)
        assertEquals(HisnFeedback.HapticKind.CONFIRM, spec.haptic)
    }

    @Test
    fun resolveSpec_errorWithoutAction_usesLongDurationAndDangerBackgroundAndRejectHaptic() {
        val spec = HisnFeedback.resolveSpec(
            severity = HisnFeedback.Severity.ERROR,
            hasAction = false
        )

        assertEquals(Snackbar.LENGTH_LONG, spec.duration)
        assertEquals(R.attr.colorDanger, spec.backgroundAttr)
        assertEquals(R.attr.colorOnDanger, spec.textAttr)
        assertEquals(R.attr.colorOnDanger, spec.actionAttr)
        assertEquals(HisnFeedback.HapticKind.REJECT, spec.haptic)
    }

    @Test
    fun resolveSpec_infoWithAction_elevatesDurationToLong() {
        val spec = HisnFeedback.resolveSpec(
            severity = HisnFeedback.Severity.INFO,
            hasAction = true
        )

        assertEquals(Snackbar.LENGTH_LONG, spec.duration)
        assertEquals(R.attr.colorFeedbackSurface, spec.backgroundAttr)
        assertEquals(R.attr.colorFeedbackOnSurface, spec.textAttr)
        assertEquals(R.attr.colorFeedbackActionPrimary, spec.actionAttr)
        assertEquals(HisnFeedback.HapticKind.TOGGLE, spec.haptic)
    }

    @Test
    fun resolveSpec_warning_usesLongDurationAndCautionActionAndRejectHaptic() {
        val spec = HisnFeedback.resolveSpec(
            severity = HisnFeedback.Severity.WARNING,
            hasAction = false
        )

        assertEquals(Snackbar.LENGTH_LONG, spec.duration)
        assertEquals(R.attr.colorFeedbackSurface, spec.backgroundAttr)
        assertEquals(R.attr.colorFeedbackOnSurface, spec.textAttr)
        assertEquals(R.attr.colorFeedbackActionCaution, spec.actionAttr)
        assertEquals(HisnFeedback.HapticKind.REJECT, spec.haptic)
    }
}
