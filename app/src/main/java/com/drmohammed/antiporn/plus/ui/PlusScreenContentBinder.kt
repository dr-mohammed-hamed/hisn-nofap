package com.drmohammed.antiporn.plus.ui

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityHisnPlusBinding
import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import com.drmohammed.antiporn.plus.model.PlusPaymentChannel
import com.drmohammed.antiporn.plus.model.PlusPaymentChannelRegion
import com.drmohammed.antiporn.plus.model.PlusPaymentRegion
import com.drmohammed.antiporn.plus.model.PlusPendingRequestSummary
import com.drmohammed.antiporn.plus.model.PlusPlan
import com.google.android.material.color.MaterialColors

/**
 * Renders status cards, side-by-side plan selector, collapsible partner card, and payment channels
 * for [HisnPlusActivity] so the Activity stays concise and under the 400-line Constitution limit.
 */
class PlusScreenContentBinder(
    private val binding: ActivityHisnPlusBinding,
    private val channelsAdapter: PlusChannelsAdapter,
    private val onSelectPlan: (String) -> Unit,
    private val onRefreshClicked: () -> Unit,
    private val onCopyGiftCode: (String) -> Unit,
    private val onShareGiftCode: (String) -> Unit,
    private val onRetryRequest: (PlusPendingRequestSummary) -> Unit,
    private val onWelcomeCandidate: () -> Unit,
    private val onRegionToggleSynced: (Boolean) -> Unit,
    private val onPartnerChipsUpdating: (Boolean) -> Unit
) {
    private var isPartnerExpanded = false

    fun setupPartnerToggle(initialExpanded: Boolean) {
        isPartnerExpanded = initialExpanded
        applyPartnerExpansion(animate = false)
        binding.layoutPartnerHeader.setOnClickListener {
            isPartnerExpanded = !isPartnerExpanded
            applyPartnerExpansion(animate = true)
        }
    }

    fun isPartnerExpanded(): Boolean = isPartnerExpanded

    private fun applyPartnerExpansion(animate: Boolean) {
        binding.layoutPartnerContent.isVisible = isPartnerExpanded
        val stateText = binding.root.context.getString(
            if (isPartnerExpanded) R.string.waqfa_section_expanded_state else R.string.waqfa_section_collapsed_state
        )
        ViewCompat.setStateDescription(binding.layoutPartnerHeader, stateText)
        val rotation = if (isPartnerExpanded) 180f else 0f
        if (animate) {
            binding.ivPartnerChevron.animate().rotation(rotation).setDuration(180L).start()
        } else {
            binding.ivPartnerChevron.rotation = rotation
        }
    }

    fun renderActiveStatus(entitlement: PlusEntitlementState) {
        val ctx = binding.root.context
        binding.cardPlusActiveStatus.isVisible = entitlement is PlusEntitlementState.Active
        if (entitlement !is PlusEntitlementState.Active) return

        val isPartner = entitlement.payload.planId.startsWith(PlusPlan.PARTNER_PLAN_PREFIX)
        binding.tvActivePartnerBadge.isVisible = isPartner && !entitlement.inGracePeriod

        when {
            entitlement.inGracePeriod -> {
                binding.tvActiveStatusTitle.setText(R.string.plus_status_grace_title)
                binding.tvActiveStatusDesc.setText(R.string.plus_status_grace_desc)
            }
            entitlement.isTrial -> {
                binding.tvActiveStatusTitle.setText(R.string.plus_status_trial_title)
                binding.tvActiveStatusDesc.text = ctx.resources.getQuantityString(
                    R.plurals.plus_status_hours_remaining,
                    entitlement.hoursRemaining,
                    entitlement.hoursRemaining
                )
            }
            entitlement.isProvisionalPending -> {
                binding.tvActiveStatusTitle.setText(R.string.plus_status_provisional_title)
                binding.tvActiveStatusDesc.text = ctx.resources.getQuantityString(
                    R.plurals.plus_status_hours_remaining,
                    entitlement.hoursRemaining,
                    entitlement.hoursRemaining
                )
            }
            else -> {
                binding.tvActiveStatusTitle.setText(R.string.plus_status_active_title)
                binding.tvActiveStatusDesc.text = ctx.getString(
                    R.string.plus_status_active_days,
                    entitlement.daysRemaining
                )
                onWelcomeCandidate()
            }
        }
    }

    fun renderRequestStatus(request: PlusPendingRequestSummary?) {
        val ctx = binding.root.context
        if (request == null) {
            binding.cardRequestStatus.isVisible = false
            return
        }
        when (request.status.uppercase()) {
            "PENDING" -> {
                binding.cardRequestStatus.isVisible = true
                applyRequestCardTone(R.attr.colorCautionContainer, R.attr.colorCaution, R.attr.colorOnCautionContainer)
                binding.tvRequestStatusTitle.setText(R.string.plus_req_pending_title)
                binding.tvRequestStatusDesc.setText(R.string.plus_req_pending_desc)
                binding.tvRequestGiftCode.isVisible = false
                binding.layoutRequestGiftActions.isVisible = false
                binding.btnRequestAction.isVisible = true
                binding.btnRequestAction.setText(R.string.plus_req_refresh)
                binding.btnRequestAction.setOnClickListener { onRefreshClicked() }
            }
            "APPROVED" -> {
                val code = request.giftCode?.takeIf { it.isNotBlank() }
                if (code == null) {
                    binding.cardRequestStatus.isVisible = false
                    return
                }
                binding.cardRequestStatus.isVisible = true
                applyRequestCardTone(R.attr.colorSuccessContainer, R.attr.colorSuccess, R.attr.colorOnSuccessContainer)
                binding.tvRequestStatusTitle.setText(R.string.plus_req_approved_gift_title)
                binding.tvRequestStatusDesc.setText(R.string.plus_req_approved_gift_desc)
                binding.tvRequestGiftCode.isVisible = true
                binding.tvRequestGiftCode.text = code
                binding.layoutRequestGiftActions.isVisible = true
                binding.btnRequestAction.isVisible = false
                binding.btnCopyGiftCode.setOnClickListener { onCopyGiftCode(code) }
                binding.btnShareGiftCode.setOnClickListener { onShareGiftCode(code) }
            }
            "REJECTED" -> {
                binding.cardRequestStatus.isVisible = true
                applyRequestCardTone(R.attr.colorDangerContainer, R.attr.colorDanger, R.attr.colorOnDangerContainer)
                binding.tvRequestStatusTitle.setText(R.string.plus_req_rejected_title)
                binding.tvRequestStatusDesc.text = request.rejectionReason?.takeIf { it.isNotBlank() }
                    ?: ctx.getString(R.string.plus_req_rejected_default)
                binding.tvRequestGiftCode.isVisible = false
                binding.layoutRequestGiftActions.isVisible = false
                binding.btnRequestAction.isVisible = true
                binding.btnRequestAction.setText(R.string.plus_req_try_again)
                binding.btnRequestAction.setOnClickListener { onRetryRequest(request) }
            }
            else -> binding.cardRequestStatus.isVisible = false
        }
    }

    private fun applyRequestCardTone(bgAttr: Int, strokeAttr: Int, titleAttr: Int) {
        binding.cardRequestStatus.setCardBackgroundColor(MaterialColors.getColor(binding.root, bgAttr))
        binding.cardRequestStatus.strokeColor = MaterialColors.getColor(binding.root, strokeAttr)
        binding.tvRequestStatusTitle.setTextColor(MaterialColors.getColor(binding.root, titleAttr))
    }

    fun renderPlans(state: HisnPlusUiState, isArabic: Boolean) {
        val ctx = binding.root.context
        val enabled = state.configSnapshot.config.enabledPlans()
        val standardPlans = enabled.filterNot { it.isPartnerPlan }
        val primaryPlan = standardPlans.firstOrNull { it.isDefault } ?: standardPlans.firstOrNull()
        val secondaryPlan = standardPlans.firstOrNull { it.id != primaryPlan?.id }

        val goldStroke = MaterialColors.getColor(binding.root, R.attr.colorPlusGold)
        val goldBg = MaterialColors.getColor(binding.root, R.attr.colorPlusGoldContainer)
        val outlineStroke = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val surfaceBg = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurfaceContainer)
        val dp = ctx.resources.displayMetrics.density

        val showStandard = !state.account.isPaidPlusActive && standardPlans.isNotEmpty()
        binding.layoutStandardPlans.isVisible = showStandard
        val selected = state.selectedPlan

        if (showStandard && primaryPlan != null) {
            val isSelected = selected?.id == primaryPlan.id
            binding.cardPrimaryPlan.isVisible = true
            val serverPrimaryTitle = (if (isArabic) primaryPlan.titleAr else primaryPlan.titleEn).trim()
            binding.tvPrimaryPlanTitle.text = serverPrimaryTitle.ifEmpty {
                if (isArabic && primaryPlan.durationDays == 90) ctx.getString(R.string.plus_plan_short_quarterly) else primaryPlan.id
            }
            binding.tvPrimaryPlanPrice.text = ctx.getString(R.string.plus_plan_price_egp, primaryPlan.priceEgp)
            binding.tvPrimaryPlanSubtitle.text = if (isArabic) primaryPlan.subtitleAr else primaryPlan.subtitleEn
            val serverBadge = (if (isArabic) primaryPlan.badgeAr else primaryPlan.badgeEn)?.trim().orEmpty()
            binding.tvPrimaryPlanBadge.isVisible = true
            binding.tvPrimaryPlanBadge.text = serverBadge.ifEmpty { ctx.getString(R.string.plus_plan_badge_best_value) }
            binding.cardPrimaryPlan.setCardBackgroundColor(if (isSelected) goldBg else surfaceBg)
            binding.cardPrimaryPlan.strokeColor = if (isSelected) goldStroke else outlineStroke
            binding.cardPrimaryPlan.strokeWidth = ((if (isSelected) 2 else 1) * dp).toInt()
            binding.cardPrimaryPlan.setOnClickListener { onSelectPlan(primaryPlan.id) }
        } else {
            binding.cardPrimaryPlan.isVisible = false
        }

        if (showStandard && secondaryPlan != null) {
            val isSelected = selected?.id == secondaryPlan.id
            binding.cardSecondaryPlan.isVisible = true
            val serverSecondaryTitle = (if (isArabic) secondaryPlan.titleAr else secondaryPlan.titleEn).trim()
            binding.tvSecondaryPlanLabel.text = serverSecondaryTitle.ifEmpty {
                if (isArabic && secondaryPlan.durationDays == 30) ctx.getString(R.string.plus_plan_short_monthly) else secondaryPlan.id
            }
            binding.tvSecondaryPlanPrice.text = ctx.getString(R.string.plus_plan_price_egp, secondaryPlan.priceEgp)
            binding.cardSecondaryPlan.setCardBackgroundColor(if (isSelected) goldBg else surfaceBg)
            binding.cardSecondaryPlan.strokeColor = if (isSelected) goldStroke else outlineStroke
            binding.cardSecondaryPlan.strokeWidth = ((if (isSelected) 2 else 1) * dp).toInt()
            binding.cardSecondaryPlan.setOnClickListener { onSelectPlan(secondaryPlan.id) }
        } else {
            binding.cardSecondaryPlan.isVisible = false
        }

        val hasPartner500 = enabled.any { it.id == PlusPlan.PARTNER_500_ID }
        val hasPartner1000 = enabled.any { it.id == PlusPlan.PARTNER_1000_ID }
        val hasPartnerCustom = enabled.any { it.id == PlusPlan.PARTNER_CUSTOM_ID }
        val hasAnyPartner = hasPartner500 || hasPartner1000 || hasPartnerCustom
        binding.cardPartnerPlan.isVisible = hasAnyPartner
        if (hasAnyPartner) {
            binding.chipPartner500.isVisible = hasPartner500
            binding.chipPartner1000.isVisible = hasPartner1000
            binding.chipPartnerCustom.isVisible = hasPartnerCustom
            val isPartnerSelected = selected?.isPartnerPlan == true
            binding.cardPartnerPlan.setCardBackgroundColor(if (isPartnerSelected) goldBg else surfaceBg)
            binding.cardPartnerPlan.strokeColor = if (isPartnerSelected) goldStroke else outlineStroke
            binding.cardPartnerPlan.strokeWidth = ((if (isPartnerSelected) 2 else 1) * dp).toInt()

            val targetChipId = when (selected?.id) {
                PlusPlan.PARTNER_500_ID -> R.id.chipPartner500
                PlusPlan.PARTNER_1000_ID -> R.id.chipPartner1000
                PlusPlan.PARTNER_CUSTOM_ID -> R.id.chipPartnerCustom
                else -> View.NO_ID
            }
            onPartnerChipsUpdating(true)
            try {
                if (targetChipId == View.NO_ID) {
                    binding.chipGroupPartnerAmounts.clearCheck()
                } else if (binding.chipGroupPartnerAmounts.checkedChipId != targetChipId) {
                    binding.chipGroupPartnerAmounts.check(targetChipId)
                }
            } finally {
                onPartnerChipsUpdating(false)
            }
            val showCustomInput = selected?.id == PlusPlan.PARTNER_CUSTOM_ID
            binding.tilPartnerCustomAmount.isVisible = showCustomInput
            if (!showCustomInput) binding.tilPartnerCustomAmount.error = null
        }
    }

    fun renderPaymentChannels(
        channels: List<PlusPaymentChannel>,
        selectedRegion: PlusPaymentRegion
    ) {
        binding.tvMethodsTitle.isVisible = channels.isNotEmpty()
        if (channels.isEmpty()) {
            binding.toggleGroupPaymentRegion.isVisible = false
            channelsAdapter.submitList(emptyList())
            return
        }
        val (egyptChannels, intlChannels) = PlusPaymentChannelRegion.partitionByRegion(channels)
        val hasBoth = egyptChannels.isNotEmpty() && intlChannels.isNotEmpty()
        binding.toggleGroupPaymentRegion.isVisible = hasBoth
        val activeRegion = PlusPaymentChannelRegion.resolveActiveRegion(channels, selectedRegion)
        if (hasBoth) {
            val targetId = if (activeRegion == PlusPaymentRegion.INTERNATIONAL) {
                R.id.btnRegionIntl
            } else {
                R.id.btnRegionEgypt
            }
            onRegionToggleSynced(true)
            try {
                if (binding.toggleGroupPaymentRegion.checkedButtonId != targetId) {
                    binding.toggleGroupPaymentRegion.check(targetId)
                }
            } finally {
                onRegionToggleSynced(false)
            }
        }
        channelsAdapter.submitList(
            if (hasBoth) {
                if (activeRegion == PlusPaymentRegion.INTERNATIONAL) intlChannels else egyptChannels
            } else {
                channels
            }
        )
    }

    fun release() {
        binding.ivPartnerChevron.animate().cancel()
    }

    fun restorePartnerChip(planId: String?) {
        val restoreId = when (planId) {
            PlusPlan.PARTNER_500_ID -> R.id.chipPartner500
            PlusPlan.PARTNER_1000_ID -> R.id.chipPartner1000
            PlusPlan.PARTNER_CUSTOM_ID -> R.id.chipPartnerCustom
            else -> View.NO_ID
        }
        if (restoreId == View.NO_ID) return
        onPartnerChipsUpdating(true)
        try {
            binding.chipGroupPartnerAmounts.check(restoreId)
        } finally {
            onPartnerChipsUpdating(false)
        }
    }
}
