package com.drmohammed.antiporn.plus.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityPlusCustomizationBinding
import com.drmohammed.antiporn.databinding.ItemPlusIconTileBinding
import com.drmohammed.antiporn.plus.model.PlusIconId
import com.google.android.material.color.MaterialColors

/**
 * Modular view binder for the Dynamic Launcher Icons (8 options) and Device Owner Branding
 * sections inside [PlusCustomizationActivity], keeping the Activity concise and maintainable.
 */
class PlusIconsAndBrandingSectionBinder(
    private val context: Context,
    private val binding: ActivityPlusCustomizationBinding,
    private val onIconSelected: (PlusIconId) -> Unit,
    private val onApplyIconClicked: () -> Unit,
    private val onSaveDoBranding: (orgName: String, lockInfo: String, hideLockInfo: Boolean) -> Unit,
    private val onResetDoBranding: () -> Unit,
    isRestoredInstance: Boolean = false
) {

    private val layoutInflater: LayoutInflater = LayoutInflater.from(context)
    private var hasHydratedDoFields = isRestoredInstance
    private var suppressHideSwitch = false
    private var lastIsPlusActive = false

    fun bindListeners() {
        binding.btnApplyIcon.setOnClickListener { onApplyIconClicked() }

        binding.chipDoPresetHisnPlus.setOnClickListener {
            binding.etDoOrgName.setText(context.getString(R.string.plus_do_preset_hisn_plus))
            binding.switchHideDoLockInfo.isChecked = false
            updateLockInfoFieldEnabled(false)
        }
        binding.chipDoPresetDeviceMgmt.setOnClickListener {
            binding.etDoOrgName.setText(context.getString(R.string.plus_do_preset_device_mgmt))
        }
        binding.chipDoPresetDhikr.setOnClickListener {
            binding.switchHideDoLockInfo.isChecked = false
            updateLockInfoFieldEnabled(false)
            binding.etDoLockInfo.setText(context.getString(R.string.plus_do_preset_dhikr_value))
        }
        binding.chipDoPresetHideLock.setOnClickListener {
            binding.switchHideDoLockInfo.isChecked = true
            updateLockInfoFieldEnabled(true)
        }

        binding.switchHideDoLockInfo.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressHideSwitch) {
                updateLockInfoFieldEnabled(isChecked)
            }
        }

        binding.btnSaveDoBranding.setOnClickListener {
            onSaveDoBranding(
                binding.etDoOrgName.text?.toString().orEmpty(),
                binding.etDoLockInfo.text?.toString().orEmpty(),
                binding.switchHideDoLockInfo.isChecked
            )
        }
        binding.btnResetDoBranding.setOnClickListener {
            if (lastIsPlusActive) {
                binding.etDoOrgName.setText("")
                binding.etDoLockInfo.setText("")
                suppressHideSwitch = true
                binding.switchHideDoLockInfo.isChecked = false
                suppressHideSwitch = false
                updateLockInfoFieldEnabled(false)
                hasHydratedDoFields = true
            }
            onResetDoBranding()
        }
    }

    fun render(state: PlusCustomizationUiState) {
        lastIsPlusActive = state.isPlusActive
        renderIconsGrid(state.selectedIconId, state.savedPrefs.iconId)
        updateActionButtons(state.isPlusActive, state.selectedIconId, state.savedPrefs.iconId)
        hydrateDoFieldsIfNeeded(state)
    }

    private fun hydrateDoFieldsIfNeeded(state: PlusCustomizationUiState) {
        if (hasHydratedDoFields) return
        hasHydratedDoFields = true
        binding.etDoOrgName.setText(state.savedPrefs.customDoOrgName.orEmpty())
        binding.etDoLockInfo.setText(state.savedPrefs.customDoLockScreenInfo.orEmpty())
        suppressHideSwitch = true
        binding.switchHideDoLockInfo.isChecked = state.savedPrefs.hideDoLockScreenInfo
        suppressHideSwitch = false
        updateLockInfoFieldEnabled(state.savedPrefs.hideDoLockScreenInfo)
    }

    private fun updateLockInfoFieldEnabled(hideLock: Boolean) {
        binding.tilDoLockInfo.isEnabled = !hideLock
        binding.etDoLockInfo.isEnabled = !hideLock
    }

    private fun updateActionButtons(
        isPlusActive: Boolean,
        selectedIcon: PlusIconId,
        activeIcon: PlusIconId
    ) {
        val goldColor = MaterialColors.getColor(binding.root, R.attr.colorPlusGold)
        val primaryColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
        val onPrimary = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnPrimary)

        if (isPlusActive) {
            binding.btnApplyIcon.setText(R.string.plus_icon_apply_cta)
            binding.btnApplyIcon.isEnabled = selectedIcon != activeIcon
            binding.btnApplyIcon.backgroundTintList = ColorStateList.valueOf(primaryColor)
            binding.btnApplyIcon.setTextColor(onPrimary)

            binding.btnSaveDoBranding.setText(R.string.plus_do_save_btn)
            binding.btnSaveDoBranding.backgroundTintList = ColorStateList.valueOf(primaryColor)
            binding.btnSaveDoBranding.setTextColor(onPrimary)
        } else {
            binding.btnApplyIcon.setText(R.string.plus_studio_upgrade_to_apply)
            binding.btnApplyIcon.isEnabled = true
            binding.btnApplyIcon.backgroundTintList = ColorStateList.valueOf(goldColor)
            binding.btnApplyIcon.setTextColor(onPrimary)

            binding.btnSaveDoBranding.setText(R.string.plus_studio_upgrade_to_apply)
            binding.btnSaveDoBranding.backgroundTintList = ColorStateList.valueOf(goldColor)
            binding.btnSaveDoBranding.setTextColor(onPrimary)
        }
    }

    private fun renderIconsGrid(selectedIcon: PlusIconId, activeIcon: PlusIconId) {
        val container = binding.containerIconsGrid
        container.removeAllViews()
        val dp = context.resources.displayMetrics.density
        val goldStroke = MaterialColors.getColor(binding.root, R.attr.colorPlusGold)
        val defaultStroke = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val subColor = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurfaceVariant)
        val primaryColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)

        val rows = PlusIconId.entries.chunked(2)
        rows.forEachIndexed { rowIndex, rowItems ->
            val rowLayout = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rowIndex > 0) topMargin = (8 * dp).toInt()
                }
            }
            rowItems.forEachIndexed { colIndex, iconId ->
                val isSelected = iconId == selectedIcon
                val isActive = iconId == activeIcon
                val tileBinding = ItemPlusIconTileBinding.inflate(layoutInflater, rowLayout, false)
                val titleRes = iconTitleRes(iconId)
                tileBinding.cardIconTile.strokeColor = if (isSelected) goldStroke else defaultStroke
                tileBinding.cardIconTile.strokeWidth = ((if (isSelected) 2 else 1) * dp).toInt()
                tileBinding.cardIconTile.setOnClickListener { onIconSelected(iconId) }
                tileBinding.ivIconPreview.setImageResource(iconDrawableRes(iconId))
                tileBinding.ivIconPreview.contentDescription = context.getString(titleRes)
                tileBinding.tvIconTitle.setText(titleRes)
                tileBinding.tvIconBadge.setText(
                    if (isActive) R.string.plus_icon_active_badge else iconBadgeRes(iconId)
                )
                tileBinding.tvIconBadge.setTextColor(if (isActive) primaryColor else subColor)

                val cardParams = tileBinding.root.layoutParams as LinearLayout.LayoutParams
                if (colIndex > 0) cardParams.marginStart = (8 * dp).toInt()
                rowLayout.addView(tileBinding.root, cardParams)
            }
            if (rowItems.size == 1) {
                rowLayout.addView(
                    View(context),
                    LinearLayout.LayoutParams(0, 0, 1f).apply { marginStart = (8 * dp).toInt() }
                )
            }
            container.addView(rowLayout)
        }
    }

    @DrawableRes
    private fun iconDrawableRes(iconId: PlusIconId): Int = when (iconId) {
        PlusIconId.DEFAULT -> R.mipmap.ic_launcher
        PlusIconId.PLUS_GOLD -> R.drawable.ic_plus_app_gold
        PlusIconId.PLUS_MIDNIGHT -> R.drawable.ic_plus_app_midnight
        PlusIconId.PLUS_EMERALD -> R.drawable.ic_plus_app_emerald
        PlusIconId.STEALTH_NOTES -> R.drawable.ic_plus_app_stealth_notes
        PlusIconId.STEALTH_CALCULATOR -> R.drawable.ic_plus_app_stealth_calc
        PlusIconId.STEALTH_UTILITY -> R.drawable.ic_plus_app_stealth_utility
        PlusIconId.STEALTH_WEATHER -> R.drawable.ic_plus_app_stealth_weather
    }

    @StringRes
    private fun iconTitleRes(iconId: PlusIconId): Int = when (iconId) {
        PlusIconId.DEFAULT -> R.string.plus_icon_default_title
        PlusIconId.PLUS_GOLD -> R.string.plus_icon_gold_title
        PlusIconId.PLUS_MIDNIGHT -> R.string.plus_icon_midnight_title
        PlusIconId.PLUS_EMERALD -> R.string.plus_icon_emerald_title
        PlusIconId.STEALTH_NOTES -> R.string.plus_icon_stealth_notes_label
        PlusIconId.STEALTH_CALCULATOR -> R.string.plus_icon_stealth_calc_label
        PlusIconId.STEALTH_UTILITY -> R.string.plus_icon_stealth_utility_label
        PlusIconId.STEALTH_WEATHER -> R.string.plus_icon_stealth_weather_label
    }

    @StringRes
    private fun iconBadgeRes(iconId: PlusIconId): Int = when (iconId) {
        PlusIconId.DEFAULT -> R.string.plus_icon_badge_default
        PlusIconId.PLUS_GOLD,
        PlusIconId.PLUS_MIDNIGHT,
        PlusIconId.PLUS_EMERALD -> R.string.plus_icon_badge_plus
        PlusIconId.STEALTH_NOTES,
        PlusIconId.STEALTH_CALCULATOR,
        PlusIconId.STEALTH_UTILITY,
        PlusIconId.STEALTH_WEATHER -> R.string.plus_icon_badge_stealth
    }
}
