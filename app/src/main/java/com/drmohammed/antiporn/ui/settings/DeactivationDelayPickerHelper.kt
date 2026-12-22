package com.drmohammed.antiporn.ui.settings

import android.content.Context
import android.widget.Toast
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.DeactivationDelayTier
import com.drmohammed.antiporn.core.engine.TierChangeDecision
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * UI formatting and dialog helpers for the Device Owner deactivation safety delay ratchet.
 */
internal object DeactivationDelayPickerHelper {

    fun tierLabel(ctx: Context, tier: DeactivationDelayTier): String = when (tier) {
        DeactivationDelayTier.STANDARD_48H -> ctx.getString(R.string.deactivation_delay_48h)
        DeactivationDelayTier.EXTENDED_7D -> ctx.getString(R.string.deactivation_delay_7d)
        DeactivationDelayTier.EXTENDED_14D -> ctx.getString(R.string.deactivation_delay_14d)
    }

    fun formatDuration(ctx: Context, ms: Long): String {
        val totalMinutes = ms.coerceAtLeast(0L) / (60L * 1000L)
        val days = totalMinutes / (24L * 60L)
        val hours = (totalMinutes % (24L * 60L)) / 60L
        val minutes = totalMinutes % 60L
        return when {
            days > 0L -> ctx.getString(R.string.time_format_days_hours, days, hours)
            hours > 0L -> ctx.getString(R.string.time_format_hours_minutes, hours, minutes)
            else -> ctx.getString(R.string.time_format_minutes, minutes)
        }
    }

    fun showTierPickerDialog(
        ctx: Context,
        state: SettingsUiState,
        viewModel: SettingsViewModel,
        isUiActive: () -> Boolean
    ) {
        val appCtx = ctx.applicationContext ?: ctx
        val tiers = DeactivationDelayTier.entries.toTypedArray()
        val labels = tiers.map { tierLabel(ctx, it) }.toTypedArray()
        var selectedIndex = tiers.indexOf(state.deactivationDelayTier).coerceAtLeast(0)

        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.dialog_adjust_delay_title)
            .setSingleChoiceItems(labels, selectedIndex) { _, which -> selectedIndex = which }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.btn_apply) { _, _ ->
                val selectedTier = tiers[selectedIndex]
                viewModel.changeDeactivationDelayTier(selectedTier) { result ->
                    if (!isUiActive()) return@changeDeactivationDelayTier
                    result.onSuccess { decision ->
                        when (decision) {
                            is TierChangeDecision.AppliedImmediately -> Toast.makeText(
                                appCtx,
                                appCtx.getString(R.string.toast_delay_extended, tierLabel(appCtx, decision.newTier)),
                                Toast.LENGTH_LONG
                            ).show()
                            is TierChangeDecision.ScheduledReduction -> Toast.makeText(
                                appCtx,
                                appCtx.getString(
                                    R.string.toast_delay_reduction_scheduled,
                                    tierLabel(appCtx, decision.targetTier)
                                ),
                                Toast.LENGTH_LONG
                            ).show()
                            is TierChangeDecision.Unchanged -> Unit
                        }
                    }.onFailure { err ->
                        Toast.makeText(
                            appCtx,
                            appCtx.getString(R.string.error_prefix, err.message ?: ""),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        if (state.pendingDelayReductionTier != null) {
            builder.setNeutralButton(R.string.btn_cancel_pending_reduction) { _, _ ->
                viewModel.cancelPendingDelayReduction { result ->
                    if (!isUiActive()) return@cancelPendingDelayReduction
                    if (result.isSuccess) {
                        Toast.makeText(appCtx, R.string.toast_delay_reduction_cancelled, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        builder.show()
    }
}
