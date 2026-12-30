package com.drmohammed.antiporn.plus.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityHisnPlusBinding
import com.drmohammed.antiporn.plus.domain.PlusMeterTone
import com.drmohammed.antiporn.plus.domain.PlusMeterUiState
import com.google.android.material.color.MaterialColors

/**
 * Binds the interactive Server Transparency Meter card and collapsible comparison toggle
 * inside [HisnPlusActivity] with calm animated tone transitions.
 */
class PlusMeterCardBinder(
    private val binding: ActivityHisnPlusBinding
) {
    private var lastTone: PlusMeterTone? = null
    private var activeColorAnimator: ValueAnimator? = null
    private var isComparisonExpanded: Boolean = false

    fun isComparisonExpanded(): Boolean = isComparisonExpanded

    fun setupComparisonToggle(initialExpanded: Boolean = false) {
        isComparisonExpanded = initialExpanded
        applyComparisonExpansion(animate = false)
        binding.layoutComparisonHeader.setOnClickListener {
            isComparisonExpanded = !isComparisonExpanded
            applyComparisonExpansion(animate = true)
        }
    }

    private fun applyComparisonExpansion(animate: Boolean) {
        binding.layoutComparisonContent.isVisible = isComparisonExpanded
        ViewCompat.setStateDescription(
            binding.layoutComparisonHeader,
            binding.root.context.getString(
                if (isComparisonExpanded) R.string.waqfa_section_expanded_state else R.string.waqfa_section_collapsed_state
            )
        )
        val targetRotation = if (isComparisonExpanded) 180f else 0f
        if (animate) {
            binding.ivComparisonChevron.animate()
                .rotation(targetRotation)
                .setDuration(CHEVRON_ANIM_MS)
                .start()
        } else {
            binding.ivComparisonChevron.rotation = targetRotation
        }
    }

    fun bind(meterState: PlusMeterUiState) {
        val ctx = binding.root.context
        binding.cardTransparencyMeter.isVisible = meterState.visible
        if (!meterState.visible) {
            activeColorAnimator?.cancel()
            activeColorAnimator = null
            return
        }

        binding.tvMeterTitle.text = ctx.getString(R.string.plus_meter_title, meterState.monthLabel)
        binding.pbMeterCoverage.isVisible = meterState.showNumericProgress
        binding.tvMeterPercent.isVisible = meterState.showNumericProgress
        binding.pbMeterCoverage.setProgressCompat(meterState.displayPercent.coerceIn(0, 100), true)
        binding.tvMeterPercent.text = ctx.getString(R.string.plus_meter_percent, meterState.displayPercent)
        binding.tvMeterNote.text = meterState.note
        binding.tvMeterNote.isVisible = meterState.note.isNotBlank()

        val supportersText = when (meterState.tone) {
            PlusMeterTone.AMBER_PENDING -> if (meterState.serverSupportersCount == 0) {
                ctx.getString(R.string.plus_meter_supporters_pending_first)
            } else {
                ctx.getString(R.string.plus_meter_supporters_pending, meterState.serverSupportersCount)
            }
            PlusMeterTone.GREEN_APPROVED ->
                ctx.getString(R.string.plus_meter_supporters_approved, meterState.displaySupportersCount)
            PlusMeterTone.GOLD_DEFAULT -> if (meterState.displaySupportersCount > 0) {
                ctx.getString(R.string.plus_meter_supporters, meterState.displaySupportersCount)
            } else {
                ctx.getString(R.string.plus_meter_supporters_zero)
            }
        }
        binding.tvMeterSupporters.isVisible = meterState.showNumericProgress
        binding.tvMeterSupporters.text = supportersText

        val targetAccent = resolveAccentColor(meterState.tone)
        val targetStroke = resolveStrokeColor(meterState.tone)
        val targetPillBg = resolvePillBgColor(meterState.tone)
        val targetPillFg = resolvePillFgColor(meterState.tone)

        when (meterState.tone) {
            PlusMeterTone.GOLD_DEFAULT -> {
                binding.tvMeterStatusPill.isVisible = false
            }
            PlusMeterTone.AMBER_PENDING -> {
                binding.tvMeterStatusPill.isVisible = true
                binding.tvMeterStatusPill.setText(R.string.plus_meter_status_pending)
                applyPillColors(targetPillBg, targetStroke, targetPillFg)
            }
            PlusMeterTone.GREEN_APPROVED -> {
                binding.tvMeterStatusPill.isVisible = true
                binding.tvMeterStatusPill.setText(R.string.plus_meter_status_approved)
                applyPillColors(targetPillBg, targetStroke, targetPillFg)
            }
        }

        val previousTone = lastTone
        lastTone = meterState.tone
        if (previousTone == null || previousTone == meterState.tone) {
            applyColors(targetAccent, targetStroke)
            return
        }

        val startAccent = resolveAccentColor(previousTone)
        val startStroke = resolveStrokeColor(previousTone)
        activeColorAnimator?.cancel()
        val evaluator = ArgbEvaluator()
        activeColorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = TONE_ANIM_MS
            addUpdateListener { animator ->
                val frac = animator.animatedValue as Float
                val accent = evaluator.evaluate(frac, startAccent, targetAccent) as Int
                val stroke = evaluator.evaluate(frac, startStroke, targetStroke) as Int
                applyColors(accent, stroke)
            }
            start()
        }
    }

    fun release() {
        activeColorAnimator?.cancel()
        activeColorAnimator = null
        binding.ivComparisonChevron.animate().cancel()
    }

    private fun applyPillColors(fillColor: Int, strokeColor: Int, textColor: Int) {
        val bg = binding.tvMeterStatusPill.background?.mutate() as? GradientDrawable
        if (bg != null) {
            binding.tvMeterStatusPill.backgroundTintList = null
            bg.setColor(fillColor)
            val strokePx = (1f * binding.root.resources.displayMetrics.density).toInt().coerceAtLeast(1)
            bg.setStroke(strokePx, strokeColor)
        } else {
            binding.tvMeterStatusPill.backgroundTintList = ColorStateList.valueOf(fillColor)
        }
        binding.tvMeterStatusPill.setTextColor(textColor)
    }

    private fun applyColors(accentColor: Int, strokeColor: Int) {
        binding.pbMeterCoverage.setIndicatorColor(accentColor)
        binding.tvMeterPercent.setTextColor(accentColor)
        binding.cardTransparencyMeter.strokeColor = strokeColor
    }

    private fun resolveAccentColor(tone: PlusMeterTone): Int = when (tone) {
        PlusMeterTone.GOLD_DEFAULT -> MaterialColors.getColor(binding.root, R.attr.colorPlusGold)
        PlusMeterTone.AMBER_PENDING -> MaterialColors.getColor(binding.root, R.attr.colorCaution)
        PlusMeterTone.GREEN_APPROVED -> MaterialColors.getColor(binding.root, R.attr.colorSuccess)
    }

    private fun resolveStrokeColor(tone: PlusMeterTone): Int = when (tone) {
        PlusMeterTone.GOLD_DEFAULT ->
            MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        PlusMeterTone.AMBER_PENDING ->
            MaterialColors.getColor(binding.root, R.attr.colorCaution)
        PlusMeterTone.GREEN_APPROVED ->
            MaterialColors.getColor(binding.root, R.attr.colorSuccess)
    }

    private fun resolvePillBgColor(tone: PlusMeterTone): Int = when (tone) {
        PlusMeterTone.GOLD_DEFAULT ->
            MaterialColors.getColor(binding.root, R.attr.colorPlusGoldContainer)
        PlusMeterTone.AMBER_PENDING ->
            MaterialColors.getColor(binding.root, R.attr.colorCautionContainer)
        PlusMeterTone.GREEN_APPROVED ->
            MaterialColors.getColor(binding.root, R.attr.colorSuccessContainer)
    }

    private fun resolvePillFgColor(tone: PlusMeterTone): Int = when (tone) {
        PlusMeterTone.GOLD_DEFAULT ->
            MaterialColors.getColor(binding.root, R.attr.colorOnPlusGoldContainer)
        PlusMeterTone.AMBER_PENDING ->
            MaterialColors.getColor(binding.root, R.attr.colorOnCautionContainer)
        PlusMeterTone.GREEN_APPROVED ->
            MaterialColors.getColor(binding.root, R.attr.colorOnSuccessContainer)
    }

    companion object {
        private const val TONE_ANIM_MS = 280L
        private const val CHEVRON_ANIM_MS = 200L
    }
}
