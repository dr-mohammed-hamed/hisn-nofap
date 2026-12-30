package com.drmohammed.antiporn.plus.ui.backdrop

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.device.LowRamDeviceProfile
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import com.google.android.material.color.MaterialColors
import kotlin.math.abs

/**
 * Lightweight decorative host view for [HisnGeometricBackdropDrawable].
 *
 * Resolves all colors dynamically from semantic theme attribute tokens via [MaterialColors] so it
 * adapts cleanly to every theme overlay and Day/Night mode with zero hardcoded hex values.
 */
class HisnThemeBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val backdropDrawable = HisnGeometricBackdropDrawable().apply {
        callback = this@HisnThemeBackdropView
    }

    private var veilAnimator: ValueAnimator? = null
    private var targetVeilMultiplier: Float = 1f

    private var currentThemeId: PlusThemeId = PlusThemeId.DEFAULT_EMERALD
    private var currentStyleId: PlusBackdropStyleId = PlusBackdropStyleId.SOFT_BLUR
    private var currentIsWaqfaMode: Boolean = false
    private var currentIsNight: Boolean = false
    private var currentPrimaryColor: Int = Color.TRANSPARENT
    private var currentPrimaryContainerColor: Int = Color.TRANSPARENT
    private var currentSecondaryColor: Int = Color.TRANSPARENT
    private var currentSurfaceColor: Int = Color.TRANSPARENT
    private var currentOutlineColor: Int = Color.TRANSPARENT
    private var currentGoldColor: Int = Color.TRANSPARENT
    private var isConfigured: Boolean = false

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * Configures the geometric backdrop theme, style, and semantic color tokens.
     *
     * Pass [contextForTokens] (e.g., a `ContextThemeWrapper`) when previewing a theme
     * different from the host Activity's current theme.
     */
    fun configure(
        themeId: PlusThemeId,
        styleId: PlusBackdropStyleId,
        isWaqfaMode: Boolean = false,
        contextForTokens: Context? = null,
        forceNight: Boolean? = null
    ) {
        val tokenContext = contextForTokens ?: context
        val surfaceColor = MaterialColors.getColor(
            tokenContext,
            com.google.android.material.R.attr.colorSurface,
            Color.TRANSPARENT
        )
        val primaryColor = MaterialColors.getColor(
            tokenContext,
            androidx.appcompat.R.attr.colorPrimary,
            surfaceColor
        )
        val primaryContainerColor = MaterialColors.getColor(
            tokenContext,
            com.google.android.material.R.attr.colorPrimaryContainer,
            primaryColor
        )
        val secondaryColor = MaterialColors.getColor(
            tokenContext,
            com.google.android.material.R.attr.colorSecondary,
            primaryColor
        )
        val outlineColor = MaterialColors.getColor(
            tokenContext,
            com.google.android.material.R.attr.colorOutlineVariant,
            primaryColor
        )
        val goldColor = MaterialColors.getColor(
            tokenContext,
            R.attr.colorPlusGold,
            primaryColor
        )
        val isNight = forceNight ?: ((tokenContext.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)

        currentThemeId = themeId
        currentStyleId = styleId
        currentIsWaqfaMode = isWaqfaMode
        currentIsNight = isNight
        currentPrimaryColor = primaryColor
        currentPrimaryContainerColor = primaryContainerColor
        currentSecondaryColor = secondaryColor
        currentSurfaceColor = surfaceColor
        currentOutlineColor = outlineColor
        currentGoldColor = goldColor
        isConfigured = true

        pushConfigToDrawable()
    }

    /**
     * Adjusts the effective backdrop intensity multiplier in `[0f, 1f]`.
     * Used for the Assistant reading veil (e.g. `0.20f` active chat, `0.60f` empty state, `1.0f` default).
     */
    fun setVeilMultiplier(multiplier: Float, animate: Boolean = true) {
        if (!multiplier.isFinite()) return
        val target = multiplier.coerceIn(0f, 1f)
        targetVeilMultiplier = target
        val current = backdropDrawable.getVeilMultiplier()

        veilAnimator?.cancel()
        veilAnimator = null

        if (!animate || !isAttachedToWindow || visibility != VISIBLE || abs(target - current) < 0.002f) {
            backdropDrawable.setVeilMultiplier(target)
            return
        }

        veilAnimator = ValueAnimator.ofFloat(current, target).apply {
            duration = VEIL_ANIMATION_DURATION_MS
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener { animator ->
                val value = animator.animatedValue as? Float ?: return@addUpdateListener
                backdropDrawable.setVeilMultiplier(value)
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        backdropDrawable.setBounds(0, 0, w, h)
    }

    override fun onRtlPropertiesChanged(layoutDirection: Int) {
        super.onRtlPropertiesChanged(layoutDirection)
        if (isConfigured) {
            pushConfigToDrawable()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (!isConfigured) return
        backdropDrawable.draw(canvas)
    }

    override fun verifyDrawable(who: Drawable): Boolean =
        who === backdropDrawable || super.verifyDrawable(who)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (width > 0 && height > 0) {
            backdropDrawable.setBounds(0, 0, width, height)
        }
        if (isConfigured) {
            pushConfigToDrawable()
        }
    }

    /**
     * Cancels active veil animations and releases the offscreen ambient bitmap while keeping
     * the view configured so the next draw rebuilds it automatically.
     */
    fun releaseTransientResources() {
        stopVeilAnimatorAndSnap(invalidate = false)
        backdropDrawable.release()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            stopVeilAnimatorAndSnap(invalidate = true)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) {
            stopVeilAnimatorAndSnap(invalidate = true)
        }
    }

    override fun onDetachedFromWindow() {
        releaseTransientResources()
        super.onDetachedFromWindow()
    }

    private fun stopVeilAnimatorAndSnap(invalidate: Boolean) {
        veilAnimator?.cancel()
        veilAnimator = null
        backdropDrawable.setVeilMultiplier(targetVeilMultiplier, invalidate = invalidate)
    }

    private fun pushConfigToDrawable() {
        val isRtl = layoutDirection == LAYOUT_DIRECTION_RTL
        backdropDrawable.updateConfig(
            themeId = currentThemeId,
            styleId = currentStyleId,
            isNight = currentIsNight,
            isRtl = isRtl,
            isWaqfaMode = currentIsWaqfaMode,
            primaryColor = currentPrimaryColor,
            primaryContainerColor = currentPrimaryContainerColor,
            secondaryColor = currentSecondaryColor,
            surfaceColor = currentSurfaceColor,
            outlineColor = currentOutlineColor,
            goldColor = currentGoldColor,
            density = resources.displayMetrics.density,
            disableAmbientLayer = LowRamDeviceProfile.isLowRamTier(context)
        )
    }

    companion object {
        private const val VEIL_ANIMATION_DURATION_MS = 220L
    }
}
