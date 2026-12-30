package com.drmohammed.antiporn.ui.splash

import android.app.Activity
import android.graphics.drawable.Animatable2
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.view.ContextThemeWrapper
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ViewSplashOverlayBinding
import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Orchestrates a lightweight, RenderThread-driven geometric AVD splash screen
 * for Hisn (حِصْن).
 *
 * Automatically skips (0ms overhead) on warm starts, low-RAM devices
 * ([com.drmohammed.antiporn.core.device.LowRamDeviceProfile]), and Hisn Plus
 * stealth launcher icons. Adapts surface and stroke colors to the active Plus
 * theme or icon accent.
 */
class SplashAnimationController(private val activity: Activity) {

    companion object {
        @Volatile
        private var hasShownColdSplash = false

        private const val TITLE_REVEAL_DELAY_MS = 200L
        private const val TITLE_REVEAL_DURATION_MS = 220L
        private const val EXIT_HOLD_AFTER_AVD_MS = 60L
        private const val EXIT_FADE_DURATION_MS = 180L
        private const val TAP_DISMISS_DURATION_MS = 140L
        private const val SAFETY_FALLBACK_TIMEOUT_MS = 700L

        fun resetColdBootFlag() {
            hasShownColdSplash = false
        }
    }

    private var splashBinding: ViewSplashOverlayBinding? = null
    private var activeAvd: AnimatedVectorDrawable? = null
    private var activeAvdCallback: Animatable2.AnimationCallback? = null
    private var fallbackExitRunnable: Runnable? = null
    private var holdExitRunnable: Runnable? = null

    @Volatile
    private var isDismissing = false
    private val hasCompleted = AtomicBoolean(false)

    fun shouldShowSplash(): Boolean = !hasShownColdSplash

    fun showIfColdBoot(
        isLowRam: Boolean = false,
        isPlusActive: Boolean = false,
        activeIconId: PlusIconId = PlusIconId.DEFAULT,
        activeThemeId: PlusThemeId = PlusThemeId.DEFAULT_EMERALD,
        isRestoredState: Boolean = false,
        isLauncherLaunch: Boolean = true,
        isAppLockPending: Boolean = false,
        onComplete: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) {
            onComplete?.invoke()
            return
        }

        val decision = SplashPresentationPolicy.resolve(
            hasShownColdSplash = hasShownColdSplash,
            isLowRam = isLowRam,
            isPlusActive = isPlusActive,
            activeIconId = activeIconId,
            activeThemeId = activeThemeId,
            isRestoredState = isRestoredState,
            isLauncherLaunch = isLauncherLaunch,
            isAppLockPending = isAppLockPending
        )

        if (decision.mode == SplashMode.SKIP) {
            if (isRestoredState) {
                hasShownColdSplash = true
            }
            onComplete?.invoke()
            return
        }

        hasShownColdSplash = true
        isDismissing = false
        hasCompleted.set(false)

        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: run {
            onComplete?.invoke()
            return
        }

        val binding = ViewSplashOverlayBinding.inflate(LayoutInflater.from(activity), root, false)
        val overlay = binding.root
        splashBinding = binding
        root.addView(overlay)

        val ivShield = binding.ivSplashShield
        val tvTitle = binding.tvSplashTitle
        val tvSubtitle = binding.tvSplashSubtitle

        overlay.setOnClickListener {
            beginExit(root, TAP_DISMISS_DURATION_MS, onComplete)
        }

        val accentContext = when (decision.accent) {
            SplashAccentVariant.EMERALD -> ContextThemeWrapper(activity, R.style.ThemeOverlay_Hisn_SplashAccent_Emerald)
            SplashAccentVariant.GOLD -> ContextThemeWrapper(activity, R.style.ThemeOverlay_Hisn_SplashAccent_Gold)
            SplashAccentVariant.MIDNIGHT -> ContextThemeWrapper(activity, R.style.ThemeOverlay_Hisn_SplashAccent_Midnight)
            SplashAccentVariant.THEME_PRIMARY -> activity
        }

        val drawable = AppCompatResources.getDrawable(accentContext, R.drawable.avd_hisn_shield_draw)
        ivShield.setImageDrawable(drawable)

        val offsetPx = 10f * root.resources.displayMetrics.density
        tvTitle.alpha = 0f
        tvTitle.translationY = offsetPx
        tvSubtitle.alpha = 0f
        tvSubtitle.translationY = offsetPx

        tvTitle.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(TITLE_REVEAL_DELAY_MS)
            .setDuration(TITLE_REVEAL_DURATION_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()

        tvSubtitle.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(TITLE_REVEAL_DELAY_MS + 60L)
            .setDuration(TITLE_REVEAL_DURATION_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()

        val fallback = Runnable {
            beginExit(root, EXIT_FADE_DURATION_MS, onComplete)
        }
        fallbackExitRunnable = fallback
        overlay.postDelayed(fallback, SAFETY_FALLBACK_TIMEOUT_MS)

        val avd = drawable as? AnimatedVectorDrawable
        if (avd != null) {
            val callback = object : Animatable2.AnimationCallback() {
                override fun onAnimationEnd(d: Drawable?) {
                    if (isDismissing) return
                    val holdRunnable = Runnable {
                        beginExit(root, EXIT_FADE_DURATION_MS, onComplete)
                    }
                    holdExitRunnable = holdRunnable
                    overlay.postDelayed(holdRunnable, EXIT_HOLD_AFTER_AVD_MS)
                }
            }
            activeAvd = avd
            activeAvdCallback = callback
            avd.registerAnimationCallback(callback)
            avd.start()
        } else {
            beginExit(root, EXIT_FADE_DURATION_MS, onComplete)
        }
    }

    private fun beginExit(root: ViewGroup, durationMs: Long, onComplete: (() -> Unit)?) {
        if (isDismissing) return
        isDismissing = true

        val overlay = splashBinding?.root ?: run {
            completeOnce(onComplete)
            return
        }

        clearPendingCallbacks(overlay)
        overlay.isClickable = false
        overlay.setOnClickListener(null)

        overlay.animate().cancel()
        overlay.animate()
            .alpha(0f)
            .setDuration(durationMs)
            .setInterpolator(AccelerateInterpolator())
            .withLayer()
            .withEndAction {
                cleanup(root, onComplete)
            }
            .start()
    }

    fun cancel() {
        isDismissing = true
        hasCompleted.set(true)
        splashBinding?.let { binding ->
            clearPendingCallbacks(binding.root)
            binding.root.animate().cancel()
            binding.ivSplashShield.setImageDrawable(null)
            val parent = binding.root.parent as? ViewGroup
            parent?.removeView(binding.root)
        }
        splashBinding = null
    }

    private fun clearPendingCallbacks(overlay: View) {
        fallbackExitRunnable?.let { overlay.removeCallbacks(it) }
        fallbackExitRunnable = null
        holdExitRunnable?.let { overlay.removeCallbacks(it) }
        holdExitRunnable = null
        splashBinding?.let { binding ->
            binding.tvSplashTitle.animate().cancel()
            binding.tvSplashSubtitle.animate().cancel()
        }
        val avd = activeAvd
        val cb = activeAvdCallback
        if (avd != null && cb != null) {
            avd.unregisterAnimationCallback(cb)
        }
        avd?.stop()
        activeAvd = null
        activeAvdCallback = null
    }

    private fun cleanup(root: ViewGroup, onComplete: (() -> Unit)?) {
        splashBinding?.let { binding ->
            clearPendingCallbacks(binding.root)
            binding.root.animate().cancel()
            binding.ivSplashShield.setImageDrawable(null)
            root.removeView(binding.root)
        }
        splashBinding = null
        completeOnce(onComplete)
    }

    private fun completeOnce(onComplete: (() -> Unit)?) {
        if (hasCompleted.compareAndSet(false, true) && !activity.isFinishing && !activity.isDestroyed) {
            onComplete?.invoke()
        }
    }
}
