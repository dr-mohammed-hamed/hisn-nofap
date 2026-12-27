package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.Context
import android.content.res.ColorStateList
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Gravity
import android.view.LayoutInflater
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.ImageViewCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.control.gate.engine.DelayedUnlockEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.engine.TimeLockVaultEvaluator
import com.drmohammed.antiporn.ui.control.gate.model.LockBadgeState
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.google.android.material.color.MaterialColors
import java.util.concurrent.TimeUnit

/**
 * Reusable Material 3 capsule lock indicator with a 48dp accessible touch target.
 * Renders all [LockBadgeState] states using semantic theme attributes and vector icons.
 */
class HisnLockPillView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val capsule: LinearLayout
    private val iconView: ImageView
    private val labelView: TextView
    private val timeLockEvaluator = TimeLockVaultEvaluator()
    private val guardianApprovalEvaluator = GuardianApprovalEvaluator()

    private data class RenderedPillSignature(
        val state: LockBadgeState,
        val activeLocks: Set<SelfControlLockType>,
        val primaryLabel: String?,
        val isCompactIconOnly: Boolean,
        val showUnlockedLabel: Boolean,
        val hideWhenUnlocked: Boolean,
        val contentDescriptionOverride: String?
    )

    private var lastBadgeState: LockBadgeState? = null
    private var lastRenderedSignature: RenderedPillSignature? = null
    var currentBadgeState: LockBadgeState = LockBadgeState.UNLOCKED
        private set
    var boundTargetId: String? = null
        private set

    init {
        val minTouch = resources.getDimensionPixelSize(R.dimen.hisn_touch_min)
        minimumWidth = minTouch
        minimumHeight = minTouch
        isClickable = true
        isFocusable = true
        clipChildren = false
        clipToPadding = false
        foreground = ContextCompat.getDrawable(
            context,
            resolveSelectableBorderlessRes(context)
        )
        LayoutInflater.from(context).inflate(R.layout.view_hisn_lock_pill, this, true)
        capsule = findViewById(R.id.lockPillCapsule)
        iconView = findViewById(R.id.ivLockPillIcon)
        labelView = findViewById(R.id.tvLockPillLabel)
        (capsule.layoutParams as? LayoutParams)?.gravity = Gravity.CENTER
        bindState(LockBadgeState.UNLOCKED, rule = null, animate = false)
        lastBadgeState = null
        lastRenderedSignature = null
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration?) {
        super.onConfigurationChanged(newConfig)
        lastRenderedSignature = null
    }

    override fun onDetachedFromWindow() {
        capsule.animate().cancel()
        capsule.scaleX = 1f
        capsule.scaleY = 1f
        super.onDetachedFromWindow()
    }

    fun bindForTarget(
        targetId: String,
        lockStore: SelfControlLockStore,
        isGuardianLocked: Boolean = false,
        showUnlockedLabel: Boolean = false,
        isCompactIconOnly: Boolean = false,
        policy: DevicePolicyBundle? = null,
        hideWhenUnlocked: Boolean = false
    ) {
        if (boundTargetId != targetId) {
            lastBadgeState = null
            lastRenderedSignature = null
        }
        boundTargetId = targetId
        if (isGuardianLocked) {
            bindState(
                state = LockBadgeState.GUARDIAN_LOCKED,
                rule = null,
                primaryLabel = null,
                isCompactIconOnly = isCompactIconOnly,
                showUnlockedLabel = false,
                hideWhenUnlocked = hideWhenUnlocked
            )
            return
        }

        val rule = lockStore.getRuleFor(targetId)
        val effectivePolicy = policy ?: runCatching {
            PolicyRepository.getInstance(context.applicationContext ?: context).getCurrentPolicy()
        }.getOrNull()
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context.applicationContext ?: context)
        val isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L
        val nowElapsed = SystemClock.elapsedRealtime()

        val guardianStatus = guardianApprovalEvaluator.evaluate(
            guardianMode = effectivePolicy?.guardianLockModeFor(targetId),
            hasLocalGuardianApprovalLock = SelfControlLockType.GUARDIAN_APPROVAL in rule.activeLocks,
            state = lockStore.guardianApprovalGrantStore?.getState(targetId),
            isSupervised = effectivePolicy?.isEffectivelySupervised == true,
            nowTrustedMs = nowTrusted,
            isTrusted = isTrusted,
            nowElapsedMs = nowElapsed
        )
        val guardianBadgeState = when (guardianStatus) {
            GuardianApprovalEvaluator.GuardianApprovalStatus.HardLocked -> LockBadgeState.GUARDIAN_HARD_LOCKED
            is GuardianApprovalEvaluator.GuardianApprovalStatus.Pending -> LockBadgeState.GUARDIAN_APPROVAL_PENDING
            is GuardianApprovalEvaluator.GuardianApprovalStatus.Ready -> LockBadgeState.GUARDIAN_APPROVAL_READY
            GuardianApprovalEvaluator.GuardianApprovalStatus.Idle,
            is GuardianApprovalEvaluator.GuardianApprovalStatus.Rejected -> LockBadgeState.GUARDIAN_APPROVAL_IDLE
            GuardianApprovalEvaluator.GuardianApprovalStatus.Disabled -> null
        }
        if (guardianBadgeState != null) {
            bindState(
                state = guardianBadgeState,
                rule = rule,
                primaryLabel = null,
                isCompactIconOnly = isCompactIconOnly,
                showUnlockedLabel = false,
                hideWhenUnlocked = hideWhenUnlocked
            )
            return
        }

        if (!rule.isLocked) {
            bindState(
                state = LockBadgeState.UNLOCKED,
                rule = null,
                primaryLabel = null,
                isCompactIconOnly = isCompactIconOnly,
                showUnlockedLabel = showUnlockedLabel,
                hideWhenUnlocked = hideWhenUnlocked
            )
            return
        }

        val resolved = resolveStateAndLabel(
            context = context,
            targetId = targetId,
            rule = rule,
            lockStore = lockStore,
            nowTrusted = nowTrusted,
            isTrusted = isTrusted,
            nowElapsed = nowElapsed
        )
        bindState(
            state = resolved.first,
            rule = rule,
            primaryLabel = resolved.second,
            isCompactIconOnly = isCompactIconOnly,
            showUnlockedLabel = showUnlockedLabel,
            hideWhenUnlocked = hideWhenUnlocked
        )
    }

    fun bindState(
        state: LockBadgeState,
        rule: TargetLockRule?,
        primaryLabel: String? = null,
        isCompactIconOnly: Boolean = false,
        showUnlockedLabel: Boolean = false,
        animate: Boolean = true,
        contentDescriptionOverride: String? = null,
        hideWhenUnlocked: Boolean = false
    ) {
        val newSignature = RenderedPillSignature(
            state = state,
            activeLocks = rule?.activeLocks?.toSet() ?: emptySet(),
            primaryLabel = primaryLabel,
            isCompactIconOnly = isCompactIconOnly,
            showUnlockedLabel = showUnlockedLabel,
            hideWhenUnlocked = hideWhenUnlocked,
            contentDescriptionOverride = contentDescriptionOverride
        )
        if (lastRenderedSignature == newSignature && lastBadgeState == state) {
            return
        }
        val previous = lastBadgeState
        lastBadgeState = state
        lastRenderedSignature = newSignature
        currentBadgeState = state

        if (state == LockBadgeState.UNLOCKED) {
            val presentation = resolveUnlockedPresentation(
                hideWhenUnlocked = hideWhenUnlocked,
                showUnlockedLabel = showUnlockedLabel,
                isCompactIconOnly = isCompactIconOnly
            )
            isVisible = presentation.isVisible
            if (!presentation.isVisible) {
                return
            }
            iconView.setImageResource(R.drawable.ic_lock_open_rounded)
            val tint = MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant
            )
            ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(tint))
            if (presentation.showBorder) {
                capsule.setBackgroundResource(R.drawable.bg_lock_pill_unlocked)
            } else {
                capsule.background = null
                capsule.setPadding(0, 0, 0, 0)
            }
            setIconSizeDp(presentation.iconSizeDp)
            iconView.alpha = presentation.iconAlpha
            labelView.isVisible = presentation.showLabel
            if (presentation.showLabel) {
                labelView.text = primaryLabel ?: context.getString(R.string.lock_pill_unlocked_label)
                labelView.setTextColor(tint)
                labelView.alpha = 0.78f
            }
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.lock_pill_cd_unlocked)
            if (contentDescriptionOverride != null) {
                contentDescription = contentDescriptionOverride
            }
            if (animate && previous != null && previous != state) {
                animateLockStateChange()
            }
            return
        }

        isVisible = true
        setIconSizeDp(LOCKED_ICON_SIZE_DP)

        when (state) {
            LockBadgeState.UNLOCKED -> Unit

            LockBadgeState.LOCKED_STANDARD -> {
                capsule.setBackgroundResource(R.drawable.bg_app_badge_primary)
                val singleType = rule?.activeLocks?.singleOrNull()
                val iconRes = singleType?.let { LockTargetLabelResolver.resolveLockTypeIconRes(it) }
                    ?: R.drawable.ic_lock_closed_rounded
                iconView.setImageResource(iconRes)
                val tint = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)
                ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(tint))
                iconView.alpha = 1f
                val resolvedLabel = primaryLabel ?: when {
                    rule == null || rule.activeLocks.isEmpty() -> ""
                    rule.activeLocks.size == 1 -> LockTargetLabelResolver.resolveLockTypeShortLabel(context, rule.activeLocks.first())
                    else -> context.getString(R.string.lock_pill_multi_count, rule.activeLocks.size)
                }
                labelView.isVisible = !isCompactIconOnly && resolvedLabel.isNotBlank()
                labelView.text = resolvedLabel
                labelView.setTextColor(tint)
                labelView.alpha = 1f
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.lock_pill_cd_locked, resolvedLabel)
            }

            LockBadgeState.LOCKED_TIMELOCK -> {
                capsule.setBackgroundResource(R.drawable.bg_app_badge_amber)
                iconView.setImageResource(R.drawable.ic_lock_hourglass)
                val amber = ContextCompat.getColor(context, R.color.shield_amber_calm)
                ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(amber))
                iconView.alpha = 1f
                val resolvedLabel = primaryLabel
                    ?: context.getString(R.string.lock_pill_short_timelock)
                labelView.isVisible = !isCompactIconOnly && resolvedLabel.isNotBlank()
                labelView.text = resolvedLabel
                labelView.setTextColor(amber)
                labelView.alpha = 1f
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.lock_pill_cd_locked, resolvedLabel)
            }

            LockBadgeState.DELAY_IDLE -> {
                capsule.setBackgroundResource(R.drawable.bg_app_badge_primary)
                iconView.setImageResource(R.drawable.ic_lock_delay)
                val tint = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)
                ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(tint))
                iconView.alpha = 1f
                val resolvedLabel = primaryLabel
                    ?: context.getString(R.string.lock_pill_short_delay)
                labelView.isVisible = !isCompactIconOnly && resolvedLabel.isNotBlank()
                labelView.text = resolvedLabel
                labelView.setTextColor(tint)
                labelView.alpha = 1f
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.lock_pill_cd_locked, resolvedLabel)
            }

            LockBadgeState.DELAY_PENDING -> {
                capsule.setBackgroundResource(R.drawable.bg_app_badge_amber)
                iconView.setImageResource(R.drawable.ic_lock_delay)
                val amber = ContextCompat.getColor(context, R.color.shield_amber_calm)
                ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(amber))
                iconView.alpha = 1f
                val resolvedLabel = primaryLabel
                    ?: context.getString(R.string.lock_pill_short_delay)
                labelView.isVisible = !isCompactIconOnly && resolvedLabel.isNotBlank()
                labelView.text = resolvedLabel
                labelView.setTextColor(amber)
                labelView.alpha = 1f
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.lock_pill_cd_locked, resolvedLabel)
            }

            LockBadgeState.DELAY_READY -> {
                capsule.setBackgroundResource(R.drawable.bg_app_badge_green)
                iconView.setImageResource(R.drawable.ic_lock_open_rounded)
                val green = ContextCompat.getColor(context, R.color.status_green)
                ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(green))
                iconView.alpha = 1f
                val resolvedLabel = primaryLabel
                    ?: context.getString(R.string.lock_pill_delay_ready)
                labelView.isVisible = !isCompactIconOnly && resolvedLabel.isNotBlank()
                labelView.text = resolvedLabel
                labelView.setTextColor(green)
                labelView.alpha = 1f
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.lock_pill_cd_locked, resolvedLabel)
            }

            LockBadgeState.EMERGENCY_PENDING -> {
                capsule.setBackgroundResource(R.drawable.bg_badge_high_risk)
                iconView.setImageResource(R.drawable.ic_lock_delay)
                val red = ContextCompat.getColor(context, R.color.status_red)
                ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(red))
                iconView.alpha = 1f
                val resolvedLabel = primaryLabel
                    ?: context.getString(R.string.lock_pill_emergency_pending, "")
                labelView.isVisible = !isCompactIconOnly && resolvedLabel.isNotBlank()
                labelView.text = resolvedLabel
                labelView.setTextColor(red)
                labelView.alpha = 1f
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.lock_pill_cd_locked, resolvedLabel)
            }

            LockBadgeState.GUARDIAN_LOCKED -> {
                capsule.setBackgroundResource(R.drawable.bg_lock_pill_guardian)
                iconView.setImageResource(R.drawable.ic_shield_device_owner)
                val onSecondaryContainer = MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSecondaryContainer
                )
                ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(onSecondaryContainer))
                iconView.alpha = 1f
                val resolvedLabel = primaryLabel
                    ?: context.getString(R.string.lock_pill_guardian_locked)
                labelView.isVisible = !isCompactIconOnly && resolvedLabel.isNotBlank()
                labelView.text = resolvedLabel
                labelView.setTextColor(onSecondaryContainer)
                labelView.alpha = 1f
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.lock_pill_cd_guardian)
            }

            LockBadgeState.GUARDIAN_APPROVAL_IDLE -> {
                capsule.setBackgroundResource(R.drawable.bg_lock_pill_guardian)
                iconView.setImageResource(resolveGuardianIconRes(state))
                val tint = MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSecondaryContainer
                )
                ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(tint))
                iconView.alpha = 1f
                val resolvedLabel = primaryLabel
                    ?: context.getString(R.string.lock_pill_short_guardian_approval)
                labelView.isVisible = !isCompactIconOnly && resolvedLabel.isNotBlank()
                labelView.text = resolvedLabel
                labelView.setTextColor(tint)
                labelView.alpha = 1f
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.lock_pill_cd_guardian_approval_idle)
            }

            LockBadgeState.GUARDIAN_APPROVAL_PENDING -> {
                capsule.setBackgroundResource(R.drawable.bg_app_badge_amber)
                iconView.setImageResource(resolveGuardianIconRes(state))
                val tint = MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurface
                )
                ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(tint))
                iconView.alpha = 1f
                val resolvedLabel = primaryLabel
                    ?: context.getString(R.string.lock_pill_guardian_pending)
                labelView.isVisible = !isCompactIconOnly && resolvedLabel.isNotBlank()
                labelView.text = resolvedLabel
                labelView.setTextColor(tint)
                labelView.alpha = 1f
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.lock_pill_cd_guardian_approval_pending)
            }

            LockBadgeState.GUARDIAN_APPROVAL_READY -> {
                capsule.setBackgroundResource(R.drawable.bg_app_badge_green)
                iconView.setImageResource(resolveGuardianIconRes(state))
                val tint = MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurface
                )
                ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(tint))
                iconView.alpha = 1f
                val resolvedLabel = primaryLabel
                    ?: context.getString(R.string.lock_pill_guardian_ready)
                labelView.isVisible = !isCompactIconOnly && resolvedLabel.isNotBlank()
                labelView.text = resolvedLabel
                labelView.setTextColor(tint)
                labelView.alpha = 1f
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.lock_pill_cd_guardian_approval_ready)
            }

            LockBadgeState.GUARDIAN_HARD_LOCKED -> {
                capsule.setBackgroundResource(R.drawable.bg_badge_high_risk)
                iconView.setImageResource(resolveGuardianIconRes(state))
                val tint = MaterialColors.getColor(
                    this,
                    androidx.appcompat.R.attr.colorError
                )
                ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(tint))
                iconView.alpha = 1f
                val resolvedLabel = primaryLabel
                    ?: context.getString(R.string.lock_pill_guardian_hard_locked)
                labelView.isVisible = !isCompactIconOnly && resolvedLabel.isNotBlank()
                labelView.text = resolvedLabel
                labelView.setTextColor(tint)
                labelView.alpha = 1f
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.lock_pill_cd_guardian_hard)
            }
        }

        if (contentDescriptionOverride != null) {
            contentDescription = contentDescriptionOverride
        }

        if (animate && previous != null && previous != state) {
            animateLockStateChange()
        }
    }

    /**
     * Subtle Shackle Snap spring scale animation (0.92f -> 1.04f -> 1.0f) with confirmation haptic.
     */
    fun animateLockStateChange() {
        HisnHaptics.confirm(this)
        capsule.animate().cancel()
        capsule.scaleX = 0.92f
        capsule.scaleY = 0.92f
        capsule.animate()
            .scaleX(1.04f)
            .scaleY(1.04f)
            .setDuration(140L)
            .setInterpolator(OvershootInterpolator(1.6f))
            .withEndAction {
                capsule.animate()
                    .scaleX(1.0f)
                    .scaleY(1.0f)
                    .setDuration(100L)
                    .start()
            }
            .start()
    }

    private fun resolveStateAndLabel(
        context: Context,
        targetId: String,
        rule: TargetLockRule,
        lockStore: SelfControlLockStore,
        nowTrusted: Long,
        isTrusted: Boolean,
        nowElapsed: Long
    ): Pair<LockBadgeState, String> {
        // 1. Emergency recovery pending on any interactive lock used by this target takes highest visibility
        val emergencyType = rule.activeLocks.firstOrNull {
            it.supportsEmergencyDelay && lockStore.isEmergencyRecoveryRequested(it)
        }
        if (emergencyType != null) {
            val rem = lockStore.getEmergencyRecoveryRemainingMs(emergencyType)
            val compact = LockTargetLabelResolver.formatCompactCountdown(context, rem)
            return LockBadgeState.EMERGENCY_PENDING to context.getString(R.string.lock_pill_emergency_pending, compact)
        }

        // 2. Active Time-Lock Vault always takes priority over standard labels
        if (SelfControlLockType.TIME_LOCK_VAULT in rule.activeLocks) {
            val cfg = rule.timeLockConfig
            if (cfg != null && cfg.isConfigured) {
                val status = timeLockEvaluator.evaluate(cfg, nowTrusted, isTrusted, nowElapsed)
                if (status.isLocked) {
                    val compact = LockTargetLabelResolver.formatCompactCountdown(context, status.remainingMs)
                    return LockBadgeState.LOCKED_TIMELOCK to compact
                }
            }
        }

        // 3. Delayed Unlock states
        if (SelfControlLockType.DELAYED_UNLOCK in rule.activeLocks) {
            when (val status = lockStore.getDelayedUnlockStatus(targetId)) {
                is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> {
                    val compact = LockTargetLabelResolver.formatCompactCountdown(context, status.remainingMs)
                    return LockBadgeState.DELAY_PENDING to context.getString(R.string.lock_pill_delay_pending, compact)
                }
                is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready -> {
                    return LockBadgeState.DELAY_READY to context.getString(R.string.lock_pill_delay_ready)
                }
                is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle -> {
                    val compact = LockTargetLabelResolver.formatCompactCountdown(
                        context,
                        TimeUnit.HOURS.toMillis(status.delayHours.toLong())
                    )
                    return LockBadgeState.DELAY_IDLE to context.getString(R.string.lock_pill_delay_idle, compact)
                }
                DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled -> Unit
            }
        }

        // 4. Standard single or combined lock
        val label = if (rule.activeLocks.size == 1) {
            LockTargetLabelResolver.resolveLockTypeShortLabel(context, rule.activeLocks.first())
        } else {
            context.getString(R.string.lock_pill_multi_count, rule.activeLocks.size)
        }
        return LockBadgeState.LOCKED_STANDARD to label
    }

    private fun setIconSizeDp(dp: Int) {
        val px = (dp * resources.displayMetrics.density).toInt()
        val lp = iconView.layoutParams
        if (lp != null && (lp.width != px || lp.height != px)) {
            lp.width = px
            lp.height = px
            iconView.layoutParams = lp
        }
    }

    private fun resolveSelectableBorderlessRes(context: Context): Int {
        val outValue = android.util.TypedValue()
        context.theme.resolveAttribute(
            android.R.attr.selectableItemBackgroundBorderless,
            outValue,
            true
        )
        return outValue.resourceId
    }

    internal data class UnlockedPresentation(
        val isVisible: Boolean,
        val showBorder: Boolean,
        val iconSizeDp: Int,
        val iconAlpha: Float,
        val showLabel: Boolean
    )

    companion object {
        internal const val LOCKED_ICON_SIZE_DP = 14
        internal const val UNLOCKED_ICON_SIZE_DP = 18

        internal fun resolveGuardianIconRes(state: LockBadgeState): Int = when (state) {
            LockBadgeState.GUARDIAN_HARD_LOCKED -> R.drawable.ic_lock_closed_rounded
            LockBadgeState.GUARDIAN_APPROVAL_IDLE -> R.drawable.ic_shield_device_owner
            LockBadgeState.GUARDIAN_APPROVAL_PENDING -> R.drawable.ic_lock_hourglass
            LockBadgeState.GUARDIAN_APPROVAL_READY -> R.drawable.ic_lock_open_rounded
            else -> throw IllegalArgumentException("Expected guardian lock state, got $state")
        }

        internal fun resolveUnlockedPresentation(
            hideWhenUnlocked: Boolean,
            showUnlockedLabel: Boolean,
            isCompactIconOnly: Boolean
        ): UnlockedPresentation {
            if (hideWhenUnlocked) {
                return UnlockedPresentation(
                    isVisible = false,
                    showBorder = false,
                    iconSizeDp = UNLOCKED_ICON_SIZE_DP,
                    iconAlpha = 0.50f,
                    showLabel = false
                )
            }
            return if (showUnlockedLabel) {
                UnlockedPresentation(
                    isVisible = true,
                    showBorder = true,
                    iconSizeDp = LOCKED_ICON_SIZE_DP,
                    iconAlpha = 0.65f,
                    showLabel = !isCompactIconOnly
                )
            } else {
                UnlockedPresentation(
                    isVisible = true,
                    showBorder = true,
                    iconSizeDp = UNLOCKED_ICON_SIZE_DP,
                    iconAlpha = 0.78f,
                    showLabel = false
                )
            }
        }
    }
}
