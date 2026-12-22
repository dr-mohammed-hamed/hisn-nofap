package com.drmohammed.antiporn.ui.common

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import timber.log.Timber

/**
 * Centralized haptic feedback helper that respects system touch-feedback settings
 * and degrades gracefully on API 24–29 devices.
 */
object HisnHaptics {

    private const val TAG = "HisnHaptics"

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

    /** Crisp, subtle Tasbih-bead tactile tick for each Dhikr tap. */
    fun dhikrTick(view: View?) {
        if (view == null) return
        if (!vibrateTick(view.context, fallbackMs = 16L, fallbackAmp = 75)) {
            view.performHapticFeedback(
                HapticFeedbackConstants.KEYBOARD_TAP,
                HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
            )
        }
    }

    /** Soft celebratory double-pulse when the Dhikr target count is reached. */
    fun dhikrComplete(view: View?) {
        if (view == null) return
        val vibrated = vibratePattern(
            context = view.context,
            timings = longArrayOf(0L, 18L, 65L, 28L),
            amplitudes = intArrayOf(0, 90, 0, 140)
        )
        if (!vibrated) {
            confirm(view)
        }
    }

    /** Distinct gentle pulse when rapid-tap pace guard triggers. */
    fun dhikrPaceWarning(view: View?) {
        if (view == null) return
        val vibrated = vibratePattern(
            context = view.context,
            timings = longArrayOf(0L, 35L, 45L, 35L),
            amplitudes = intArrayOf(0, 120, 0, 120)
        )
        if (!vibrated) {
            reject(view)
        }
    }

    private fun getVibrator(context: Context): Vibrator? = runCatching {
        val appContext = context.applicationContext ?: context
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            manager?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator != null && vibrator.hasVibrator()) vibrator else null
    }.onFailure { error ->
        Timber.tag(TAG).w(error, "Unable to access Vibrator service")
    }.getOrNull()

    private fun vibrateTick(
        context: Context,
        fallbackMs: Long,
        fallbackAmp: Int
    ): Boolean = runCatching {
        val vibrator = getVibrator(context) ?: return false
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                vibrator.vibrate(VibrationEffect.createOneShot(fallbackMs, fallbackAmp))
            }
            else -> {
                @Suppress("DEPRECATION")
                vibrator.vibrate(fallbackMs)
            }
        }
        true
    }.onFailure { error ->
        Timber.tag(TAG).w(error, "Unable to trigger tick vibration")
    }.getOrDefault(false)

    private fun vibratePattern(
        context: Context,
        timings: LongArray,
        amplitudes: IntArray
    ): Boolean = runCatching {
        val vibrator = getVibrator(context) ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(timings, -1)
        }
        true
    }.onFailure { error ->
        Timber.tag(TAG).w(error, "Unable to trigger waveform vibration")
    }.getOrDefault(false)
}
