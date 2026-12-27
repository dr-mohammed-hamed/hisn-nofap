package com.drmohammed.antiporn.ui.control.gate.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.animation.LinearInterpolator
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ViewHoldToConfirmButtonBinding
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

/**
 * Pure state machine backing [HoldToConfirmButton] for unit-testable hold/cancel semantics.
 */
class HoldToConfirmController(
    val holdDurationMs: Long = DEFAULT_HOLD_DURATION_MS,
    private val onConfirm: () -> Unit = {}
) {
    enum class State {
        IDLE,
        HOLDING,
        CONFIRMED,
        DISABLED
    }

    var state: State = State.IDLE
        private set

    var progress: Float = 0f
        private set

    fun setEnabled(enabled: Boolean) {
        if (!enabled) {
            state = State.DISABLED
            progress = 0f
        } else if (state == State.DISABLED) {
            state = State.IDLE
            progress = 0f
        }
    }

    fun onPressStart(): Boolean {
        if (state != State.IDLE) return false
        state = State.HOLDING
        progress = 0f
        return true
    }

    fun onTick(fraction: Float) {
        if (state != State.HOLDING) return
        progress = fraction.coerceIn(0f, 1f)
    }

    fun onCancelBeforeComplete(): Boolean {
        if (state != State.HOLDING) return false
        state = State.IDLE
        progress = 0f
        return true
    }

    fun onComplete(): Boolean {
        if (state != State.HOLDING) return false
        state = State.CONFIRMED
        progress = 1f
        onConfirm()
        return true
    }

    fun resetAfterConfirm() {
        if (state == State.CONFIRMED) {
            state = State.IDLE
            progress = 0f
        }
    }

    companion object {
        const val DEFAULT_HOLD_DURATION_MS = 1_200L
    }
}

/**
 * Reusable Material 3 press-and-hold confirmation button preventing accidental lock activations.
 * Includes RTL-aware progress fill, subtle haptics, and a TalkBack `performClick()` fallback.
 */
class HoldToConfirmButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = com.google.android.material.R.attr.materialCardViewStyle
) : MaterialCardView(context, attrs, defStyleAttr) {

    private val binding: ViewHoldToConfirmButtonBinding =
        ViewHoldToConfirmButtonBinding.inflate(LayoutInflater.from(context), this)

    private val controller = HoldToConfirmController(
        holdDurationMs = HoldToConfirmController.DEFAULT_HOLD_DURATION_MS,
        onConfirm = { onConfirmed?.invoke() }
    )

    private var idleLabel: CharSequence = context.getString(R.string.lock_hold_cta_activate)
    private var disabledLabel: CharSequence? = null
    private var holdAnimator: ValueAnimator? = null
    private var rewindAnimator: ValueAnimator? = null

    var holdDurationMs: Long = HoldToConfirmController.DEFAULT_HOLD_DURATION_MS
    var onConfirmed: (() -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
        strokeWidth = 0
        cardElevation = 0f
        radius = resources.getDimension(R.dimen.hisn_radius_sm)
        minimumHeight = resources.getDimensionPixelSize(R.dimen.hisn_touch_min)
        applyColors(enabled = isEnabled)
        binding.tvHoldLabel.text = idleLabel
        updateAccessibilityDescription()
    }

    fun setIdleLabel(text: CharSequence) {
        idleLabel = text
        if (controller.state == HoldToConfirmController.State.IDLE ||
            (controller.state == HoldToConfirmController.State.DISABLED && disabledLabel == null)
        ) {
            binding.tvHoldLabel.text = text
        }
        updateAccessibilityDescription()
    }

    fun setHoldEnabled(enabled: Boolean, disabledLabel: CharSequence? = null) {
        if (disabledLabel != null) {
            this.disabledLabel = disabledLabel
        } else if (enabled) {
            this.disabledLabel = null
        }
        val wasEnabled = isEnabled
        isEnabled = enabled
        controller.setEnabled(enabled)
        if (!enabled) {
            cancelActiveHold()
            binding.tvHoldLabel.text = this.disabledLabel ?: idleLabel
        } else if (controller.state != HoldToConfirmController.State.HOLDING) {
            binding.tvHoldLabel.text = idleLabel
        }
        if (wasEnabled != enabled) {
            applyColors(enabled)
        }
        updateAccessibilityDescription()
    }

    override fun setEnabled(enabled: Boolean) {
        if (!enabled) {
            cancelActiveHold()
        }
        super.setEnabled(enabled)
        controller.setEnabled(enabled)
        if (!enabled) {
            binding.tvHoldLabel.text = disabledLabel ?: idleLabel
        } else if (controller.state != HoldToConfirmController.State.HOLDING) {
            binding.tvHoldLabel.text = idleLabel
        }
        applyColors(enabled)
        updateAccessibilityDescription()
    }

    fun cancelActiveHold() {
        holdAnimator?.cancel()
        holdAnimator = null
        val wasHolding = controller.onCancelBeforeComplete()
        if (wasHolding) {
            binding.tvHoldLabel.text = idleLabel
            animateRewind()
        } else {
            binding.viewHoldProgressFill.scaleX = 0f
        }
        parent?.requestDisallowInterceptTouchEvent(false)
        updateAccessibilityDescription()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        updateProgressPivot()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        if (isTouchExplorationEnabled()) {
            return super.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startHold()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (controller.state == HoldToConfirmController.State.HOLDING) {
                    val outside = event.x < 0f || event.x > width.toFloat() ||
                        event.y < 0f || event.y > height.toFloat()
                    if (outside) {
                        cancelActiveHold()
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val stillHolding = controller.state == HoldToConfirmController.State.HOLDING
                if (stillHolding) {
                    cancelActiveHold()
                }
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelActiveHold()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (!isEnabled) return false
        if (controller.state == HoldToConfirmController.State.HOLDING) {
            cancelActiveHold()
        }
        HisnHaptics.confirm(this)
        onConfirmed?.invoke()
        return true
    }

    override fun getAccessibilityClassName(): CharSequence = android.widget.Button::class.java.name

    override fun onDetachedFromWindow() {
        holdAnimator?.cancel()
        holdAnimator = null
        rewindAnimator?.cancel()
        rewindAnimator = null
        if (controller.onCancelBeforeComplete()) {
            binding.tvHoldLabel.text = if (isEnabled) idleLabel else (disabledLabel ?: idleLabel)
        }
        binding.viewHoldProgressFill.scaleX = 0f
        parent?.requestDisallowInterceptTouchEvent(false)
        super.onDetachedFromWindow()
    }

    private fun startHold() {
        rewindAnimator?.cancel()
        rewindAnimator = null
        if (!controller.onPressStart()) return

        parent?.requestDisallowInterceptTouchEvent(true)
        updateProgressPivot()
        binding.tvHoldLabel.setText(R.string.lock_hold_cta_holding)
        updateAccessibilityDescription()
        HisnHaptics.toggle(this)

        val durationMs = holdDurationMs.coerceAtLeast(300L)
        if (!isAnimatorDurationEnabled()) {
            val startUptime = android.os.SystemClock.uptimeMillis()
            val runnable = object : Runnable {
                override fun run() {
                    if (controller.state != HoldToConfirmController.State.HOLDING) return
                    val fraction = ((android.os.SystemClock.uptimeMillis() - startUptime).toFloat() / durationMs.toFloat())
                        .coerceIn(0f, 1f)
                    controller.onTick(fraction)
                    binding.viewHoldProgressFill.scaleX = fraction
                    if (fraction >= 1f) {
                        finishHoldSuccess()
                    } else {
                        postOnAnimation(this)
                    }
                }
            }
            postOnAnimation(runnable)
            return
        }

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val value = (anim.animatedValue as? Float) ?: return@addUpdateListener
                controller.onTick(value)
                binding.viewHoldProgressFill.scaleX = value
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    holdAnimator = null
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (!cancelled) {
                        finishHoldSuccess()
                    }
                }
            })
        }
        holdAnimator = animator
        animator.start()
    }

    private fun finishHoldSuccess() {
        parent?.requestDisallowInterceptTouchEvent(false)
        if (controller.onComplete()) {
            HisnHaptics.confirm(this)
            controller.resetAfterConfirm()
        }
        if (controller.state != HoldToConfirmController.State.DISABLED) {
            binding.tvHoldLabel.text = idleLabel
        }
        binding.viewHoldProgressFill.scaleX = 0f
        updateAccessibilityDescription()
    }

    private fun animateRewind() {
        rewindAnimator?.cancel()
        val startScale = binding.viewHoldProgressFill.scaleX
        if (startScale <= 0f) return
        rewindAnimator = ValueAnimator.ofFloat(startScale, 0f).apply {
            duration = REWIND_DURATION_MS
            addUpdateListener { anim ->
                binding.viewHoldProgressFill.scaleX = (anim.animatedValue as? Float) ?: return@addUpdateListener
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    rewindAnimator = null
                }
            })
            start()
        }
    }

    private fun updateProgressPivot() {
        binding.viewHoldProgressFill.pivotX =
            if (layoutDirection == View.LAYOUT_DIRECTION_RTL) width.toFloat() else 0f
    }

    private fun applyColors(enabled: Boolean) {
        val bgAttr = if (enabled) {
            androidx.appcompat.R.attr.colorPrimary
        } else {
            com.google.android.material.R.attr.colorSurfaceContainerHigh
        }
        val fgAttr = if (enabled) {
            com.google.android.material.R.attr.colorOnPrimary
        } else {
            com.google.android.material.R.attr.colorOnSurfaceVariant
        }
        setCardBackgroundColor(MaterialColors.getColor(this, bgAttr))
        binding.tvHoldLabel.setTextColor(MaterialColors.getColor(this, fgAttr))
        alpha = if (enabled) 1f else 0.72f
    }

    private fun updateAccessibilityDescription() {
        val hint = context.getString(R.string.lock_hold_cta_a11y_hint)
        val label = binding.tvHoldLabel.text ?: idleLabel
        contentDescription = if (isEnabled) "$label. $hint" else label
    }

    private fun isAnimatorDurationEnabled(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return ValueAnimator.areAnimatorsEnabled()
        }
        val scale = runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        return scale > 0f
    }

    private fun isTouchExplorationEnabled(): Boolean {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        return am?.isTouchExplorationEnabled == true
    }

    companion object {
        private const val REWIND_DURATION_MS = 120L
    }
}
