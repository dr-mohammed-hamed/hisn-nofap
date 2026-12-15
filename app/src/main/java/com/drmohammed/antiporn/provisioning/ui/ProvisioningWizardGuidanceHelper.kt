package com.drmohammed.antiporn.provisioning.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.NotificationBlockReason
import com.drmohammed.antiporn.provisioning.engine.NotificationReadiness
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import timber.log.Timber

/**
 * Renders notification health, OEM-specific guidance, legacy web-installer cards,
 * and external WebADB actions for [ProvisioningWizardViewBinder].
 */
internal class ProvisioningWizardGuidanceHelper(
    private val cardNotificationHealthWarning: MaterialCardView,
    private val tvNotifHealthTitle: TextView,
    private val tvNotifHealthDesc: TextView,
    private val cardNotificationTip: View,
    private val cardXiaomiSplitHint: View,
    private val cardOemWarning: MaterialCardView,
    private val tvOemWarningTitle: TextView,
    private val tvOemWarningDesc: TextView,
    private val ivOemWarningIcon: ImageView?,
    private val cardOemPermissionWarning: MaterialCardView,
    private val tvOemPermissionWarningTitle: TextView,
    private val tvOemPermissionWarningDesc: TextView
) {

    fun updateNotificationHealth(readiness: NotificationReadiness) {
        when (readiness) {
            NotificationReadiness.Ready -> {
                cardNotificationHealthWarning.visibility = View.GONE
            }
            is NotificationReadiness.Blocked -> {
                val (titleRes, descRes) = when (readiness.reason) {
                    NotificationBlockReason.POST_PERMISSION_DENIED ->
                        R.string.provisioning_notif_health_perm_title to R.string.provisioning_notif_health_perm_desc
                    NotificationBlockReason.APP_NOTIFICATIONS_DISABLED ->
                        R.string.provisioning_notif_health_app_title to R.string.provisioning_notif_health_app_desc
                    NotificationBlockReason.CHANNEL_BLOCKED ->
                        R.string.provisioning_notif_health_channel_title to R.string.provisioning_notif_health_channel_desc
                    NotificationBlockReason.CHANNEL_GROUP_BLOCKED ->
                        R.string.provisioning_notif_health_group_title to R.string.provisioning_notif_health_group_desc
                    NotificationBlockReason.HEADS_UP_DOWNGRADED ->
                        R.string.provisioning_notif_health_headsup_title to R.string.provisioning_notif_health_headsup_desc
                }
                tvNotifHealthTitle.setText(titleRes)
                tvNotifHealthDesc.setText(descRes)
                cardNotificationHealthWarning.visibility = View.VISIBLE
            }
        }
    }

    fun setupOemGuidance(context: Context) {
        val isXiaomi = OemProvisioningHelper.isXiaomi()
        cardXiaomiSplitHint.visibility = if (isXiaomi) View.VISIBLE else View.GONE
        cardNotificationTip.visibility = if (isXiaomi) View.GONE else View.VISIBLE

        val warnings = OemProvisioningHelper.getAllOemWarnings(context)
        val primaryWarning = warnings.getOrNull(0)
        if (primaryWarning != null) {
            cardOemWarning.visibility = View.VISIBLE
            tvOemWarningTitle.setText(primaryWarning.titleRes)
            tvOemWarningDesc.setText(primaryWarning.descRes)
            val tintColor = if (primaryWarning.isCritical) {
                MaterialColors.getColor(
                    context,
                    androidx.appcompat.R.attr.colorError,
                    ContextCompat.getColor(context, R.color.status_red)
                )
            } else {
                MaterialColors.getColor(
                    context,
                    androidx.appcompat.R.attr.colorPrimary,
                    ContextCompat.getColor(context, R.color.md_theme_light_primary)
                )
            }
            cardOemWarning.strokeColor = tintColor
            tvOemWarningTitle.setTextColor(tintColor)
            ivOemWarningIcon?.setColorFilter(tintColor)
        } else {
            cardOemWarning.visibility = View.GONE
        }

        val secondaryWarning = warnings.getOrNull(1)
        if (secondaryWarning != null) {
            cardOemPermissionWarning.visibility = View.VISIBLE
            tvOemPermissionWarningTitle.setText(secondaryWarning.titleRes)
            tvOemPermissionWarningDesc.setText(secondaryWarning.descRes)
        } else {
            cardOemPermissionWarning.visibility = View.GONE
        }
    }

    fun openExternalUrl(context: Context, @StringRes urlRes: Int) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, context.getString(urlRes).toUri()).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed opening external URL for res=$urlRes")
        }
    }

    fun copyWebAdbLink(context: Context) {
        val appCtx = context.applicationContext ?: context
        val clipboard = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(
            ClipData.newPlainText(
                appCtx.getString(R.string.provisioning_webadb_title),
                appCtx.getString(R.string.provisioning_webadb_url)
            )
        )
        Toast.makeText(appCtx, R.string.provisioning_webadb_link_copied, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "AntiPorn_WizGuidance"
    }
}
