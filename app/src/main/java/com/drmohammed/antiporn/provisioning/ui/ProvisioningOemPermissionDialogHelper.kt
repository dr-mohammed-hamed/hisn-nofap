package com.drmohammed.antiporn.provisioning.ui

import android.view.Gravity
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.coach.model.CoachErrorCode
import com.drmohammed.antiporn.provisioning.engine.OemPermissionMonitorHelper
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Interactive Material 3 guidance dialog shown when OEM-specific Developer Options toggles
 * (Xiaomi Security Settings or Realme/Oppo Permission Monitoring) block Device Owner promotion.
 */
internal class ProvisioningOemPermissionDialogHelper {

    private var activeDialog: AlertDialog? = null
    private var activeOemType: OemPermissionType? = null

    fun isShowing(): Boolean = activeDialog?.isShowing == true

    fun currentOemType(): OemPermissionType? = if (isShowing()) activeOemType else null

    fun show(
        activity: AppCompatActivity,
        oemType: OemPermissionType,
        onRetryNow: () -> Unit,
        onDismissed: () -> Unit = {},
        onAskAiForError: ((CoachErrorCode) -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (activeDialog?.isShowing == true && activeOemType == oemType) {
            return
        }

        dismiss()
        activeOemType = oemType

        val messageRes = when (oemType) {
            OemPermissionType.XIAOMI_SECURITY_SETTINGS -> R.string.provisioning_oem_dialog_xiaomi_desc
            OemPermissionType.REALME_OPPO_PERMISSION_MONITORING ->
                if (OemPermissionMonitorHelper.isPermissionMonitoringAlreadyDisabled(activity)) {
                    R.string.provisioning_oem_dialog_realme_reboot_hint
                } else {
                    R.string.provisioning_oem_dialog_realme_desc
                }
            OemPermissionType.SAMSUNG_AUTO_BLOCKER -> R.string.provisioning_oem_dialog_samsung_autoblocker_desc
        }
        val errorCode = when (oemType) {
            OemPermissionType.XIAOMI_SECURITY_SETTINGS -> CoachErrorCode.XIAOMI_SECURITY_SETTINGS
            OemPermissionType.REALME_OPPO_PERMISSION_MONITORING -> CoachErrorCode.OPPO_PERMISSION_MONITOR
            OemPermissionType.SAMSUNG_AUTO_BLOCKER -> CoachErrorCode.NONE
        }

        val isSamsungAutoBlocker = oemType == OemPermissionType.SAMSUNG_AUTO_BLOCKER
        val titleRes = if (isSamsungAutoBlocker) {
            R.string.provisioning_oem_samsung_autoblocker_title
        } else {
            R.string.provisioning_oem_dialog_title
        }
        val neutralBtnRes = if (isSamsungAutoBlocker) {
            R.string.provisioning_oem_btn_jump_samsung_autoblocker
        } else {
            R.string.provisioning_oem_btn_open_dev_options
        }

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(titleRes)
            .setMessage(messageRes)
            .setPositiveButton(R.string.provisioning_oem_btn_retry_now) { _, _ ->
                if (!activity.isFinishing && !activity.isDestroyed) {
                    onRetryNow()
                }
            }
            .setNeutralButton(neutralBtnRes, null)
            .setNegativeButton(R.string.btn_back, null)
            .setCancelable(true)

        val dialog = builder.create()
        if (onAskAiForError != null && errorCode != CoachErrorCode.NONE) {
            dialog.setView(
                buildCoachAskAiFooter(activity) {
                    onAskAiForError(errorCode)
                }
            )
        }

        dialog.setOnDismissListener {
            if (activeDialog === dialog) {
                activeDialog = null
                activeOemType = null
                onDismissed()
            }
        }

        activeDialog = dialog
        dialog.show()

        // Override neutral button after show() so jumping to Developer Options keeps the dialog open
        // and leaves "Retry Now" immediately ready when the user presses Back.
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            if (!activity.isFinishing && !activity.isDestroyed) {
                OemDeveloperSettingNavigator.openPermissionMonitorSetting(activity, oemType)
            }
        }
    }

    fun dismiss() {
        activeDialog?.let { dialog ->
            activeDialog = null
            activeOemType = null
            if (dialog.isShowing) {
                runCatching { dialog.dismiss() }
            }
        }
    }
}

internal fun buildCoachAskAiFooter(
    activity: AppCompatActivity,
    onClick: () -> Unit
): LinearLayout {
    val density = activity.resources.displayMetrics.density
    val padH = (20 * density).toInt()
    val padTop = (4 * density).toInt()
    return LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(padH, padTop, padH, 0)
        val button = MaterialButton(
            activity,
            null,
            androidx.appcompat.R.attr.borderlessButtonStyle
        ).apply {
            setText(R.string.coach_btn_ask_ai_error)
            icon = ContextCompat.getDrawable(activity, R.drawable.ic_ai_shield)
            iconSize = (16 * density).toInt()
            iconPadding = (6 * density).toInt()
            textSize = 13f
            minHeight = (48 * density).toInt()
            setOnClickListener {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    onClick()
                }
            }
        }
        addView(button)
    }
}
