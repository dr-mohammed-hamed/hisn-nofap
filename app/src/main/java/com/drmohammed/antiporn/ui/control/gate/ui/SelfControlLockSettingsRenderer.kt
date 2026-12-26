package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.Context
import android.content.res.Resources
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivitySelfControlLockSettingsBinding
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import com.google.android.material.color.MaterialColors
import java.util.Locale

internal object SelfControlLockSettingsRenderer {

    fun render(
        context: Context,
        binding: ActivitySelfControlLockSettingsBinding,
        resources: Resources,
        state: LockSettingsUiState,
        lockStore: SelfControlLockStore,
        chipIdsByHours: Map<Int, Int>,
        onActiveTargetClicked: (targetId: String, title: String) -> Unit
    ) {
        val totalTargets = state.lockedPagesCount + state.lockedOptionsCount
        binding.tvSummaryTitle.text = if (totalTargets == 0) {
            resources.getString(R.string.lock_vault_subtitle_empty)
        } else {
            formatCountsSummary(resources, state.lockedPagesCount, state.lockedOptionsCount)
        }

        // Dynamic tab counters
        val isQrReady = state.qrSetupState == SelfControlQrManager.QrSetupState.READY
        val configuredKeysCount =
            (if (isQrReady) 1 else 0) +
                (if (binding.cardNfcLock.isVisible && state.hasNfcTag) 1 else 0) +
                (if (state.hasSecretCode) 1 else 0) +
                1 // Default Willpower Window is always configured
        binding.btnVaultTabActive.text = resources.getString(R.string.vault_tab_active, state.lockedTargetIds.size)
        binding.btnVaultTabKeys.text = resources.getString(R.string.vault_tab_keys, configuredKeysCount)
        binding.btnVaultTabEmergency.setText(R.string.vault_tab_emergency)

        // Active locks list
        val hasLockedTargets = state.lockedTargetIds.isNotEmpty()
        binding.tvActiveLocksEmpty.isVisible = !hasLockedTargets
        binding.layoutActiveLocksList.isVisible = hasLockedTargets
        binding.layoutActiveLocksList.removeAllViews()
        if (hasLockedTargets) {
            val dp = resources.displayMetrics.density
            state.lockedTargetIds.forEachIndexed { idx, targetId ->
                val title = LockTargetLabelResolver.resolveTargetLabel(context, targetId)
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = (48 * dp).toInt()
                    val hPad = (6 * dp).toInt()
                    val vPad = (4 * dp).toInt()
                    setPadding(hPad, vPad, hPad, vPad)
                    val ta = context.obtainStyledAttributes(
                        intArrayOf(android.R.attr.selectableItemBackground)
                    )
                    background = try {
                        ta.getDrawable(0)
                    } finally {
                        ta.recycle()
                    }
                    setOnClickListener { onActiveTargetClicked(targetId, title) }
                }

                val tvTitle = TextView(context).apply {
                    text = title
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = (8 * dp).toInt()
                    }
                    TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_BodyMedium)
                    setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
                    textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                    maxLines = 2
                }

                val pill = HisnLockPillView(context).apply {
                    bindForTarget(targetId, lockStore)
                    setOnClickListener { onActiveTargetClicked(targetId, title) }
                }

                row.addView(tvTitle)
                row.addView(pill)
                binding.layoutActiveLocksList.addView(row)

                if (idx < state.lockedTargetIds.lastIndex) {
                    val divider = View(context).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            (1 * dp).toInt().coerceAtLeast(1)
                        )
                        setBackgroundColor(
                            MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
                        )
                        alpha = 0.5f
                    }
                    binding.layoutActiveLocksList.addView(divider)
                }
            }
        }

        // Reusable Keys
        binding.tvQrSummary.setText(
            when (state.qrSetupState) {
                SelfControlQrManager.QrSetupState.READY -> R.string.lock_vault_qr_ready
                SelfControlQrManager.QrSetupState.PENDING_VERIFICATION -> R.string.lock_vault_qr_pending_verification
                SelfControlQrManager.QrSetupState.NOT_CONFIGURED -> R.string.lock_vault_qr_not_configured
            }
        )
        binding.btnViewQr.isVisible = isQrReady
        binding.btnConfigureQr.setText(
            when (state.qrSetupState) {
                SelfControlQrManager.QrSetupState.READY -> R.string.lock_vault_action_regenerate
                SelfControlQrManager.QrSetupState.PENDING_VERIFICATION -> R.string.lock_vault_action_continue_setup
                SelfControlQrManager.QrSetupState.NOT_CONFIGURED -> R.string.lock_vault_action_setup
            }
        )
        bindUsageText(binding.tvQrUsage, resources, state.lockTypeUsageCounts[SelfControlLockType.QR_CODE] ?: 0)

        binding.tvNfcSummary.text = if (state.hasNfcTag) {
            resources.getString(R.string.lock_nfc_configured, state.nfcTagLabel.orEmpty())
        } else {
            resources.getString(R.string.lock_nfc_not_configured)
        }
        binding.btnConfigureNfc.setText(
            if (state.hasNfcTag) R.string.lock_vault_action_change else R.string.lock_vault_action_setup
        )
        bindUsageText(binding.tvNfcUsage, resources, state.lockTypeUsageCounts[SelfControlLockType.NFC_TAG] ?: 0)

        binding.tvSecretCodeSummary.setText(
            when {
                state.isLegacyPin -> R.string.lock_secret_legacy_pin_active
                state.hasSecretCode -> R.string.lock_secret_configured
                else -> R.string.lock_secret_not_configured
            }
        )
        binding.btnConfigureSecretCode.setText(
            if (state.hasSecretCode) R.string.lock_vault_action_change else R.string.lock_vault_action_setup
        )
        bindUsageText(
            binding.tvSecretCodeUsage,
            resources,
            state.lockTypeUsageCounts[SelfControlLockType.RANDOM_SECRET_CODE] ?: 0
        )

        val startStr = formatMinutes(state.willpowerConfig.startMinuteOfDay)
        val endStr = formatMinutes(state.willpowerConfig.endMinuteOfDay)
        val daysCount = state.willpowerConfig.allowedDays.size
        val daysLabel = resources.getQuantityString(R.plurals.lock_willpower_days_fmt, daysCount, daysCount)
        binding.tvWillpowerSummary.text = resources.getString(
            R.string.lock_vault_willpower_summary_fmt,
            daysLabel,
            startStr,
            endStr
        )
        bindUsageText(
            binding.tvWillpowerUsage,
            resources,
            state.lockTypeUsageCounts[SelfControlLockType.WILLPOWER_WINDOW] ?: 0
        )

        // Built-in Conditions usage counts
        val tlCount = state.lockTypeUsageCounts[SelfControlLockType.TIME_LOCK_VAULT] ?: 0
        binding.tvTimeLockUsage.text = if (tlCount > 0) {
            resources.getString(R.string.lock_vault_used_by_count, tlCount)
        } else {
            resources.getString(R.string.lock_vault_timelock_vault_desc)
        }
        val dlCount = state.lockTypeUsageCounts[SelfControlLockType.DELAYED_UNLOCK] ?: 0
        binding.tvDelayedUnlockUsage.text = if (dlCount > 0) {
            resources.getString(R.string.lock_vault_used_by_count, dlCount)
        } else {
            resources.getString(R.string.lock_vault_delay_vault_desc)
        }
        val chargerCount = state.lockTypeUsageCounts[SelfControlLockType.CHARGER] ?: 0
        val chargerState = resources.getString(
            if (state.isChargingNow) R.string.lock_charger_plugged else R.string.lock_charger_unplugged
        )
        binding.tvChargerSummary.text = if (chargerCount > 0) {
            resources.getString(
                R.string.lock_vault_charger_summary_with_usage_fmt,
                chargerState,
                resources.getString(R.string.lock_vault_used_by_count, chargerCount)
            )
        } else {
            chargerState
        }
        val paraCount = state.lockTypeUsageCounts[SelfControlLockType.MOTIVATIONAL_PARAGRAPH] ?: 0
        binding.tvParagraphUsage.text = if (paraCount > 0) {
            resources.getString(R.string.lock_vault_used_by_count, paraCount)
        } else {
            resources.getString(R.string.lock_vault_paragraph_vault_desc)
        }

        // Emergency Delay Presets
        binding.tvEmergencyDelayCurrent.text = resources.getString(
            R.string.lock_emergency_delay_current,
            formatHoursLabel(resources, state.emergencyDelayHours)
        )
        val matchingChipId = chipIdsByHours[state.emergencyDelayHours]
        if (matchingChipId != null) {
            binding.chipGroupEmergencyPresets.check(matchingChipId)
        } else {
            binding.chipGroupEmergencyPresets.clearCheck()
        }
    }

    private fun bindUsageText(tv: TextView, resources: Resources, count: Int) {
        if (count > 0) {
            tv.isVisible = true
            tv.text = resources.getString(R.string.lock_vault_used_by_count, count)
        } else {
            tv.isVisible = false
        }
    }

    fun formatCountsSummary(resources: Resources, pagesCount: Int, optionsCount: Int): String {
        val parts = mutableListOf<String>()
        if (pagesCount > 0) {
            parts.add(
                if (pagesCount == 1) resources.getString(R.string.lock_vault_page_single)
                else resources.getString(R.string.lock_vault_pages_count, pagesCount)
            )
        }
        if (optionsCount > 0) {
            parts.add(
                if (optionsCount == 1) resources.getString(R.string.lock_vault_option_single)
                else resources.getString(R.string.lock_vault_options_count, optionsCount)
            )
        }
        return when (parts.size) {
            0 -> resources.getString(R.string.lock_vault_subtitle_empty)
            1 -> parts[0]
            else -> resources.getString(R.string.lock_vault_subtitle_counts, parts[0], parts[1])
        }
    }

    fun formatHoursLabel(resources: Resources, hours: Int): String = when {
        hours % 24 == 0 && hours >= 24 -> resources.getString(R.string.lock_preset_days_fmt, hours / 24)
        else -> resources.getString(R.string.lock_preset_hours_fmt, hours)
    }

    private fun formatMinutes(minutes: Int): String =
        String.format(Locale.US, "%02d:%02d", minutes / 60, minutes % 60)
}
