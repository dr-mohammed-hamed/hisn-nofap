package com.drmohammed.antiporn.fortress.ui

import android.app.Activity
import android.content.Context
import androidx.appcompat.app.AlertDialog
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Focused helper for Kiosk Mode confirmation dialog and live impact summary formatting
 * used by [FortressEditorViewBinder].
 */
internal object FortressEditorDialogAndSummaryHelper {

    fun showKioskWarningDialog(
        context: Context,
        willSwitchToAllowList: Boolean,
        onConfirmed: () -> Unit,
        onCancelled: () -> Unit,
        onDismissed: () -> Unit = {}
    ): AlertDialog? {
        if (context is Activity && (context.isFinishing || context.isDestroyed)) {
            return null
        }
        val message = buildString {
            append(context.getString(R.string.fortress_kiosk_warning_msg))
            if (willSwitchToAllowList) {
                append("\n\n")
                append(context.getString(R.string.fortress_kiosk_warning_switch_allowlist_note))
            }
        }
        var handled = false
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.fortress_kiosk_warning_title)
            .setMessage(message)
            .setPositiveButton(R.string.fortress_kiosk_warning_confirm) { _, _ ->
                handled = true
                onConfirmed()
            }
            .setNegativeButton(R.string.dialog_btn_cancel) { _, _ ->
                handled = true
                onCancelled()
            }
            .setOnCancelListener {
                if (!handled) {
                    handled = true
                    onCancelled()
                }
            }
            .setOnDismissListener { onDismissed() }
            .create()
        dialog.show()
        return dialog
    }

    fun buildLiveSummary(
        context: Context,
        durationMinutes: Int,
        isEmergency: Boolean,
        appMode: FortressAppMode,
        isInternetCutEnabled: Boolean,
        allowedCount: Int,
        netBypassCount: Int,
        blockedCount: Int,
        isKioskModeEnabled: Boolean,
        isStrictNoEarlyUnlock: Boolean
    ): String {
        val parts = mutableListOf<String>()
        parts.add(context.getString(R.string.fortress_duration_minutes_format, durationMinutes))
        val isBlockMode = !isEmergency && appMode == FortressAppMode.BLOCK_LIST
        if (isBlockMode) {
            parts.add(context.getString(R.string.fortress_badge_internet_on))
            parts.add(context.getString(R.string.fortress_badge_block_mode, blockedCount))
        } else {
            parts.add(
                when {
                    isEmergency || (isInternetCutEnabled && netBypassCount == 0) ->
                        context.getString(R.string.fortress_badge_internet_off)
                    isInternetCutEnabled && netBypassCount > 0 ->
                        context.getString(R.string.fortress_badge_internet_partial, netBypassCount)
                    else -> context.getString(R.string.fortress_badge_internet_on)
                }
            )
            parts.add(
                if (allowedCount == 0) {
                    context.getString(R.string.fortress_allowed_apps_summary_none)
                } else {
                    context.getString(R.string.fortress_allowed_apps_summary_run_only, allowedCount)
                }
            )
        }
        if (isKioskModeEnabled) parts.add(context.getString(R.string.fortress_badge_kiosk))
        if (isStrictNoEarlyUnlock) parts.add(context.getString(R.string.fortress_badge_strict_timer))
        return parts.joinToString(" · ")
    }
}
