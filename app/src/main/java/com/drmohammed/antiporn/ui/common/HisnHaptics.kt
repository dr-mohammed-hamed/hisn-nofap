package com.drmohammed.antiporn.ui.common

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Centralized haptic feedback helper that respects system touch-feedback settings
 * and degrades gracefully on API 24–29 devices.
 */
object HisnHaptics {

    /** Subtle tactile tick for tab switches, chip selections, and toggles. */
    fun toggle(view: View?) {
        view?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /** Positive confirmation feedback for fortress start/extend, save, or retreat. */
    fun confirm(view: View?) {
        if (view == null) return
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.KEYBOARD_TAP
        }
        view.performHapticFeedback(constant)
    }

    /** Distinct rejection feedback when tapping a locked/blocked control or invalid action. */
    fun reject(view: View?) {
        if (view == null) return
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        view.performHapticFeedback(constant)
    }
}
