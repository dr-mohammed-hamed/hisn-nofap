package com.drmohammed.antiporn.waqfa.ui.gate

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.view.View
import android.view.animation.LinearInterpolator
import com.google.android.material.progressindicator.CircularProgressIndicator

/**
 * Drives the 4-second breathing progress ring and gentle pulse animation,
 * degrading to static progress updates when system animations are disabled.
 */
internal class WaqfaBreathingAnimatorHelper {

    private var progressAnimator: ObjectAnimator? = null
    private var pulseAnimator: ObjectAnimator? = null

    fun renderProgress(progressBar: CircularProgressIndicator, remainingSeconds: Int) {
        if (!areSystemAnimatorsEnabled(progressBar.context)) {
            cancel()
            val completedSteps = (WaqfaGateViewModel.BREATHING_DURATION_SECONDS - remainingSeconds).coerceIn(0, 4)
            progressBar.progress = completedSteps * 100
            progressBar.scaleX = 1f
            progressBar.scaleY = 1f
            return
        }

        if (progressAnimator == null) {
            val totalSec = WaqfaGateViewModel.BREATHING_DURATION_SECONDS
            val clampedRemaining = remainingSeconds.coerceIn(1, totalSec)
            val startProgress = (totalSec - clampedRemaining) * 100
            progressBar.progress = startProgress
            progressAnimator = ObjectAnimator.ofInt(progressBar, "progress", startProgress, totalSec * 100).apply {
                duration = clampedRemaining * 1000L
                interpolator = LinearInterpolator()
                start()
            }
            pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                progressBar,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1.0f, 1.08f, 1.0f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.0f, 1.08f, 1.0f)
            ).apply {
                duration = 2000L
                repeatCount = ValueAnimator.INFINITE
                start()
            }
        }
    }

    fun cancel() {
        progressAnimator?.let { anim ->
            anim.removeAllListeners()
            anim.cancel()
        }
        progressAnimator = null
        pulseAnimator?.let { anim ->
            anim.removeAllListeners()
            anim.cancel()
        }
        pulseAnimator = null
    }

    companion object {
        internal fun areSystemAnimatorsEnabled(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ValueAnimator.areAnimatorsEnabled()
            } else {
                Settings.Global.getFloat(
                    context.contentResolver,
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    1.0f
                ) != 0f
            }
    }
}
