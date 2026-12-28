package com.drmohammed.antiporn.provisioning.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.NotificationBlockReason
import com.drmohammed.antiporn.provisioning.engine.NotificationReadiness
import com.drmohammed.antiporn.provisioning.engine.OemPermissionMonitorHelper
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightInspection
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightStatus
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.provisioning.profiles.ActivationProfileRegistry
import com.drmohammed.antiporn.provisioning.profiles.OemFamily
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Renders notification health, OEM-specific guidance, legacy web-installer cards,
 * and external WebADB actions for [ProvisioningWizardViewBinder].
 */
internal class ProvisioningWizardGuidanceHelper(
    private val cardNotificationHealthWarning: MaterialCardView,
    private val tvNotifHealthTitle: TextView,
    private val tvNotifHealthDesc: TextView,
    private val btnFixNotificationSettings: MaterialButton? = null,
    private val cardNotificationTip: View,
    private val cardXiaomiSplitHint: View,
    private val cardOemWarning: MaterialCardView,
    private val tvOemWarningTitle: TextView,
    private val tvOemWarningDesc: TextView,
    private val ivOemWarningIcon: ImageView?,
    private val btnOemWarningJump: MaterialButton?,
    private val cardOemPermissionWarning: MaterialCardView,
    private val tvOemPermissionWarningTitle: TextView,
    private val tvOemPermissionWarningDesc: TextView,
    private val ivOemPermissionWarningIcon: ImageView?,
    private val btnOemPermissionJump: MaterialButton?,
    private val onBeforeOpenPermissionMonitor: () -> Unit = {},
    private val onGuidanceApplied: () -> Unit = {}
) {

    private var primaryWarning: OemProvisioningHelper.OemWarning? = null
    private var secondaryWarning: OemProvisioningHelper.OemWarning? = null
    private var hasLoadedWarnings: Boolean = false
    private var oemGuidanceJob: Job? = null
    private var preFlightJob: Job? = null
    var hasAdvisoryHints: Boolean = false
        private set

    fun updateNotificationHealth(
        context: Context,
        readiness: NotificationReadiness,
        isMobileDataAlwaysOn: Boolean = false,
        oemFamily: OemFamily = ActivationProfileRegistry.currentProfile().oemFamily
    ) {
        val extraHints = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            buildList {
                if (isMobileDataAlwaysOn) {
                    add(context.getString(R.string.provisioning_hint_mobile_data_always_on))
                }
                when (oemFamily) {
                    OemFamily.SAMSUNG -> add(context.getString(R.string.provisioning_hint_samsung_detailed_popup))
                    OemFamily.XIAOMI -> add(context.getString(R.string.provisioning_hint_xiaomi_floating_notif))
                    else -> Unit
                }
            }
        } else {
            emptyList()
        }
        when (readiness) {
            NotificationReadiness.Ready -> {
                btnFixNotificationSettings?.visibility = View.GONE
                hasAdvisoryHints = extraHints.isNotEmpty()
                if (extraHints.isEmpty()) {
                    cardNotificationHealthWarning.visibility = View.GONE
                } else {
                    tvNotifHealthTitle.setText(R.string.provisioning_notif_tips_title)
                    tvNotifHealthDesc.text = extraHints.joinToString("\n\n")
                    cardNotificationHealthWarning.visibility = View.VISIBLE
                }
            }
            is NotificationReadiness.Blocked -> {
                hasAdvisoryHints = false
                btnFixNotificationSettings?.visibility = View.VISIBLE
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
                    NotificationBlockReason.DND_ACTIVE ->
                        R.string.provisioning_notif_health_dnd_title to R.string.provisioning_notif_health_dnd_desc
                }
                tvNotifHealthTitle.setText(titleRes)
                tvNotifHealthDesc.text = if (extraHints.isEmpty()) {
                    context.getString(descRes)
                } else {
                    buildString {
                        append(context.getString(descRes))
                        extraHints.forEach { hint ->
                            append("\n\n")
                            append(hint)
                        }
                    }
                }
                cardNotificationHealthWarning.visibility = View.VISIBLE
            }
        }
    }

    fun setupOemGuidance(
        context: Context,
        scope: CoroutineScope? = (context as? AppCompatActivity)?.lifecycleScope
    ) {
        val isXiaomi = OemProvisioningHelper.isXiaomi()
        cardXiaomiSplitHint.visibility = if (isXiaomi) View.VISIBLE else View.GONE
        cardNotificationTip.visibility = if (isXiaomi) View.GONE else View.VISIBLE

        oemGuidanceJob?.cancel()
        if (scope != null) {
            val appCtx = context.applicationContext ?: context
            val activity = context as? AppCompatActivity
            oemGuidanceJob = scope.launch {
                try {
                    val warnings = OemProvisioningHelper.getAllOemWarningsAsync(appCtx)
                    if (activity != null && (activity.isFinishing || activity.isDestroyed)) return@launch
                    applyOemWarnings(context, warnings)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed loading OEM guidance warnings asynchronously")
                }
            }
        } else {
            applyOemWarnings(context, OemProvisioningHelper.getAllOemWarnings(context))
        }
    }

    fun applyOemWarnings(context: Context, warnings: List<OemProvisioningHelper.OemWarning>) {
        val primary = warnings.firstOrNull { !isPermissionMonitorWarning(it) }
        primaryWarning = primary
        hasLoadedWarnings = true
        if (primary != null) {
            cardOemWarning.visibility = View.VISIBLE
            tvOemWarningTitle.setText(primary.titleRes)
            tvOemWarningDesc.setText(primary.descRes)
            val tintColor = resolvePrimaryWarningColor(context, primary.isCritical)
            cardOemWarning.strokeColor = tintColor
            tvOemWarningTitle.setTextColor(tintColor)
            ivOemWarningIcon?.setImageResource(R.drawable.ic_warning_amber)
            ivOemWarningIcon?.setColorFilter(tintColor)
        } else {
            cardOemWarning.visibility = View.GONE
        }
        btnOemWarningJump?.visibility = View.GONE
        val secondary = warnings.firstOrNull(::isPermissionMonitorWarning)
        secondaryWarning = secondary
        if (secondary != null) {
            cardOemPermissionWarning.visibility = View.VISIBLE
            tvOemPermissionWarningTitle.setText(secondary.titleRes)
            tvOemPermissionWarningDesc.setText(secondary.descRes)
            val orange = ContextCompat.getColor(context, R.color.status_orange)
            cardOemPermissionWarning.strokeColor = orange
            tvOemPermissionWarningTitle.setTextColor(orange)
            ivOemPermissionWarningIcon?.setImageResource(R.drawable.ic_warning_amber)
            ivOemPermissionWarningIcon?.setColorFilter(orange)
        } else {
            cardOemPermissionWarning.visibility = View.GONE
        }
        btnOemPermissionJump?.visibility = View.GONE
        applyPreFlightStatus(context, context as? AppCompatActivity)
    }

    fun refreshOemPreFlightStatus(activity: AppCompatActivity) {
        if (oemGuidanceJob?.isActive == true) return
        if (!hasLoadedWarnings) {
            setupOemGuidance(activity)
            return
        }
        val appCtx = activity.applicationContext ?: activity
        preFlightJob?.cancel()
        preFlightJob = activity.lifecycleScope.launch {
            val (inspection, devEnabled) = try {
                withContext(Dispatchers.IO) {
                    OemPermissionMonitorHelper.inspect(appCtx) to
                        ProvisioningDangerDialogHelper.isDevOptionsEnabled(appCtx)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed refreshing OEM pre-flight state")
                return@launch
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            renderPreFlightStatus(activity, activity, inspection, devEnabled)
        }
    }

    private fun applyPreFlightStatus(context: Context, activity: AppCompatActivity?) {
        val inspection = OemPermissionMonitorHelper.inspect(context)
        val devEnabled = ProvisioningDangerDialogHelper.isDevOptionsEnabled(context)
        renderPreFlightStatus(context, activity, inspection, devEnabled)
    }

    private fun renderPreFlightStatus(
        context: Context,
        activity: AppCompatActivity?,
        inspection: OemPreFlightInspection,
        devEnabled: Boolean
    ) {
        try {
            if (inspection.oemType == OemPermissionType.SAMSUNG_AUTO_BLOCKER) {
                if (inspection.status == OemPreFlightStatus.NEEDS_ACTION) {
                    val tintColor = resolvePrimaryWarningColor(context, isCritical = true)
                    cardOemPermissionWarning.visibility = View.VISIBLE
                    tvOemPermissionWarningTitle.setText(R.string.provisioning_oem_samsung_autoblocker_title)
                    tvOemPermissionWarningDesc.setText(R.string.provisioning_oem_samsung_autoblocker_desc)
                    cardOemPermissionWarning.strokeColor = tintColor
                    tvOemPermissionWarningTitle.setTextColor(tintColor)
                    ivOemPermissionWarningIcon?.setImageResource(R.drawable.ic_warning_amber)
                    ivOemPermissionWarningIcon?.setColorFilter(tintColor)
                    if (activity != null) {
                        btnOemPermissionJump?.setText(R.string.provisioning_oem_btn_jump_samsung_autoblocker)
                        btnOemPermissionJump?.visibility = View.VISIBLE
                        btnOemPermissionJump?.setOnClickListener {
                            if (!activity.isFinishing && !activity.isDestroyed) {
                                onBeforeOpenPermissionMonitor()
                                OemDeveloperSettingNavigator.openSamsungAutoBlockerOrSecuritySettings(activity)
                            }
                        }
                    } else {
                        btnOemPermissionJump?.visibility = View.GONE
                    }
                } else {
                    cardOemPermissionWarning.visibility = View.GONE
                    btnOemPermissionJump?.visibility = View.GONE
                }
                return
            }

            primaryWarning?.takeIf(::isPermissionMonitorWarning)?.let { primary ->
                applyPermissionCardState(
                    context = context,
                    activity = activity,
                    warning = primary,
                    card = cardOemWarning,
                    titleView = tvOemWarningTitle,
                    descView = tvOemWarningDesc,
                    iconView = ivOemWarningIcon,
                    jumpButton = btnOemWarningJump,
                    defaultColor = resolvePrimaryWarningColor(context, primary.isCritical),
                    inspection = inspection,
                    devEnabled = devEnabled
                )
            }

            secondaryWarning?.takeIf(::isPermissionMonitorWarning)?.let { secondary ->
                applyPermissionCardState(
                    context = context,
                    activity = activity,
                    warning = secondary,
                    card = cardOemPermissionWarning,
                    titleView = tvOemPermissionWarningTitle,
                    descView = tvOemPermissionWarningDesc,
                    iconView = ivOemPermissionWarningIcon,
                    jumpButton = btnOemPermissionJump,
                    defaultColor = ContextCompat.getColor(context, R.color.status_orange),
                    inspection = inspection,
                    devEnabled = devEnabled
                )
            }
        } finally {
            onGuidanceApplied()
        }
    }

    private fun applyPermissionCardState(
        context: Context,
        activity: AppCompatActivity?,
        warning: OemProvisioningHelper.OemWarning,
        card: MaterialCardView,
        titleView: TextView,
        descView: TextView,
        iconView: ImageView?,
        jumpButton: MaterialButton?,
        defaultColor: Int,
        inspection: OemPreFlightInspection,
        devEnabled: Boolean
    ) {
        when (inspection.status) {
            OemPreFlightStatus.READY -> {
                val green = ContextCompat.getColor(context, R.color.status_green)
                val readyTitleRes = if (inspection.oemType == OemPermissionType.XIAOMI_SECURITY_SETTINGS) {
                    R.string.provisioning_oem_preflight_ready_xiaomi_title
                } else {
                    R.string.provisioning_oem_preflight_ready_title
                }
                titleView.setText(readyTitleRes)
                descView.setText(R.string.provisioning_oem_preflight_ready_desc)
                titleView.setTextColor(green)
                card.strokeColor = green
                iconView?.setImageResource(R.drawable.ic_check_small)
                iconView?.setColorFilter(green)
                jumpButton?.visibility = View.GONE
            }
            OemPreFlightStatus.UNKNOWN -> {
                val isXiaomi = inspection.oemType == OemPermissionType.XIAOMI_SECURITY_SETTINGS
                titleView.setText(
                    if (isXiaomi) R.string.silent_upgrade_prestep_xiaomi_unknown_title
                    else R.string.silent_upgrade_prestep_realme_unknown_title
                )
                descView.setText(
                    if (isXiaomi) R.string.silent_upgrade_prestep_xiaomi_unknown_desc
                    else R.string.silent_upgrade_prestep_realme_unknown_desc
                )
                titleView.setTextColor(defaultColor)
                card.strokeColor = defaultColor
                iconView?.setImageResource(R.drawable.ic_warning_amber)
                iconView?.setColorFilter(defaultColor)
                if (devEnabled && activity != null) {
                    val btnTextRes = if (isXiaomi) {
                        R.string.provisioning_oem_btn_jump_xiaomi
                    } else {
                        R.string.provisioning_oem_btn_jump_realme
                    }
                    jumpButton?.setText(btnTextRes)
                    jumpButton?.visibility = View.VISIBLE
                    jumpButton?.setOnClickListener {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            onBeforeOpenPermissionMonitor()
                            OemDeveloperSettingNavigator.openPermissionMonitorSetting(activity, inspection.oemType)
                        }
                    }
                } else {
                    jumpButton?.visibility = View.GONE
                }
            }
            OemPreFlightStatus.NEEDS_ACTION -> {
                titleView.setText(warning.titleRes)
                descView.setText(warning.descRes)
                titleView.setTextColor(defaultColor)
                card.strokeColor = defaultColor
                iconView?.setImageResource(R.drawable.ic_warning_amber)
                iconView?.setColorFilter(defaultColor)
                if (devEnabled && activity != null) {
                    val btnTextRes = if (inspection.oemType == OemPermissionType.XIAOMI_SECURITY_SETTINGS) {
                        R.string.provisioning_oem_btn_jump_xiaomi
                    } else {
                        R.string.provisioning_oem_btn_jump_realme
                    }
                    jumpButton?.setText(btnTextRes)
                    jumpButton?.visibility = View.VISIBLE
                    jumpButton?.setOnClickListener {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            onBeforeOpenPermissionMonitor()
                            OemDeveloperSettingNavigator.openPermissionMonitorSetting(activity, inspection.oemType)
                        }
                    }
                } else {
                    jumpButton?.visibility = View.GONE
                }
            }
            OemPreFlightStatus.NOT_APPLICABLE -> {
                jumpButton?.visibility = View.GONE
            }
        }
    }

    private fun isPermissionMonitorWarning(warning: OemProvisioningHelper.OemWarning?): Boolean =
        warning?.titleRes == R.string.oem_realme_oppo_title || warning?.titleRes == R.string.oem_xiaomi_title

    private fun resolvePrimaryWarningColor(context: Context, isCritical: Boolean): Int {
        val attr = if (isCritical) androidx.appcompat.R.attr.colorError else androidx.appcompat.R.attr.colorPrimary
        val fallback = if (isCritical) R.color.status_red else R.color.md_theme_light_primary
        return MaterialColors.getColor(context, attr, ContextCompat.getColor(context, fallback))
    }

    fun openExternalUrl(context: Context, @StringRes urlRes: Int) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, context.getString(urlRes).toUri()).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed opening external URL for res=$urlRes")
            Toast.makeText(context, R.string.toast_open_link_failed, Toast.LENGTH_SHORT).show()
        }
    }

    fun copyWebAdbLink(context: Context) {
        val appCtx = context.applicationContext ?: context
        val clipboard = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            Toast.makeText(appCtx, R.string.toast_copy_failed, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            clipboard.setPrimaryClip(
                ClipData.newPlainText(
                    appCtx.getString(R.string.provisioning_webadb_title),
                    appCtx.getString(R.string.provisioning_webadb_url)
                )
            )
            Toast.makeText(appCtx, R.string.provisioning_webadb_link_copied, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed copying WebADB URL to clipboard")
            Toast.makeText(appCtx, R.string.toast_copy_failed, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val TAG = "AntiPorn_WizGuidance"
    }
}
