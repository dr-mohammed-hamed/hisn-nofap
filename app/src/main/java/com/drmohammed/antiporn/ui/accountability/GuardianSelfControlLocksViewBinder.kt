package com.drmohammed.antiporn.ui.accountability

import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.databinding.ActivityGuardianSelfControlSettingsBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.google.android.material.button.MaterialButton
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Renders read-only ward self-control lock telemetry and presents rotation-safe
 * single-lock or reset-all confirmation dialogs for [GuardianSelfControlSettingsActivity].
 */
internal class GuardianSelfControlLocksViewBinder(
    private val activity: AppCompatActivity,
    private val binding: ActivityGuardianSelfControlSettingsBinding,
    private val onRequestSingleReset: (lockKey: String, lockLabel: String) -> Unit
) {

    fun bind(policy: DevicePolicyBundle, controlsEnabled: Boolean) {
        val activeTypes = policy.wardActiveLockTypes
            .mapNotNull { SelfControlLockType.fromKey(it) }
            .distinct()

        if (activeTypes.isEmpty()) {
            binding.tvWardLockStatusSummary.text =
                activity.getString(R.string.guardian_ward_locks_none_active)
            binding.containerWardActiveLocks.isVisible = false
            binding.containerWardActiveLocks.removeAllViews()
        } else {
            val summaryRes = if (policy.wardLockCombinationMode == "or") {
                R.string.guardian_ward_locks_summary_or
            } else {
                R.string.guardian_ward_locks_summary_and
            }
            binding.tvWardLockStatusSummary.text = activity.getString(summaryRes, activeTypes.size)
            renderActiveLockRows(policy, activeTypes, controlsEnabled)
        }

        renderLockedOptionIds(policy.wardLockedOptionIds)

        val emergencyCount = policy.wardEmergencyRecoveryLocks.size
        if (emergencyCount > 0) {
            binding.tvWardLockEmergencyBanner.isVisible = true
            binding.tvWardLockEmergencyBanner.text =
                activity.getString(R.string.guardian_ward_lock_emergency_banner, emergencyCount)
        } else {
            binding.tvWardLockEmergencyBanner.isVisible = false
        }

        binding.btnResetWardQrLock.isEnabled = controlsEnabled
    }

    private fun renderLockedOptionIds(lockedOptionIds: List<String>) {
        val labels = lockedOptionIds
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .map { LockTargetLabelResolver.resolveTargetLabel(activity, it) }
        if (labels.isEmpty()) {
            binding.tvWardLockedOptionsSummary.isVisible = false
            return
        }
        val visible = labels.take(MAX_VISIBLE_TARGET_LABELS)
        val joined = visible.joinToString(separator = activity.getString(R.string.list_separator))
        val overflow = labels.size - visible.size
        val summaryBody = if (overflow > 0) {
            activity.getString(R.string.guardian_ward_locked_options_overflow, joined, overflow)
        } else {
            joined
        }
        binding.tvWardLockedOptionsSummary.text =
            activity.getString(R.string.guardian_ward_locked_options_header, summaryBody)
        binding.tvWardLockedOptionsSummary.isVisible = true
    }

    private fun renderActiveLockRows(
        policy: DevicePolicyBundle,
        activeTypes: List<SelfControlLockType>,
        controlsEnabled: Boolean
    ) {
        val container = binding.containerWardActiveLocks
        container.removeAllViews()
        container.isVisible = true
        val emergencySet = policy.wardEmergencyRecoveryLocks.toSet()
        val density = activity.resources.displayMetrics.density
        val rowPaddingV = (6 * density).toInt()
        val btnMarginStart = (8 * density).toInt()

        for (type in activeTypes) {
            val label = resolveLockDisplayName(type)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, rowPaddingV, 0, rowPaddingV)
            }

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val titleView = TextView(activity).apply {
                text = label
                setTextAppearance(R.style.TextAppearance_Hisn_BodyMedium)
            }
            textCol.addView(titleView)

            val subtitle = buildLockSubtitle(type, policy, emergencySet)
            if (subtitle != null) {
                val subView = TextView(activity).apply {
                    text = subtitle
                    setTextAppearance(R.style.TextAppearance_Hisn_Caption)
                    val colorRes = if (emergencySet.contains(type.storageKey)) {
                        R.color.status_red
                    } else {
                        R.color.status_orange
                    }
                    setTextColor(ContextCompat.getColor(activity, colorRes))
                }
                textCol.addView(subView)
            }

            val unlockBtn = MaterialButton(
                activity,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = activity.getString(R.string.guardian_ward_lock_unlock_single_btn)
                isEnabled = controlsEnabled
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = btnMarginStart }
                setOnClickListener { onRequestSingleReset(type.storageKey, label) }
            }

            row.addView(textCol)
            row.addView(unlockBtn)
            container.addView(row)
        }
    }

    private fun buildLockSubtitle(
        type: SelfControlLockType,
        policy: DevicePolicyBundle,
        emergencySet: Set<String>
    ): String? {
        if (type == SelfControlLockType.TIME_LOCK_VAULT && policy.wardTimeLockUnlockAtMs > 0L) {
            val formatted = DateFormat.getDateTimeInstance(
                DateFormat.SHORT,
                DateFormat.SHORT,
                Locale.getDefault()
            ).format(Date(policy.wardTimeLockUnlockAtMs))
            return activity.getString(R.string.guardian_ward_lock_timelock_until, formatted)
        }
        if (emergencySet.contains(type.storageKey)) {
            return activity.getString(R.string.guardian_ward_lock_emergency_row_subtitle)
        }
        return null
    }

    fun showResetConfirmationDialog(
        requestKey: String,
        dialogTag: String,
        targetKey: String,
        targetLabel: String? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val isAll = targetKey == DevicePolicyBundle.REMOTE_LOCK_RESET_ALL || targetLabel.isNullOrBlank()
        val payload = Bundle().apply { putString(EXTRA_RESET_TARGET, targetKey) }
        activity.supportFragmentManager.showSafely(dialogTag) {
            if (isAll) {
                ConfirmActionDialogFragment.newInstance(
                    requestKey = requestKey,
                    titleRes = R.string.dialog_reset_ward_qr_title,
                    messageRes = R.string.dialog_reset_ward_qr_msg,
                    positiveRes = R.string.btn_reset_ward_qr_lock,
                    negativeRes = R.string.dialog_btn_cancel,
                    positiveDanger = true,
                    payload = payload
                )
            } else {
                ConfirmActionDialogFragment.newInstance(
                    requestKey = requestKey,
                    titleText = activity.getString(R.string.dialog_reset_ward_single_lock_title, targetLabel),
                    messageText = activity.getString(R.string.dialog_reset_ward_single_lock_msg, targetLabel),
                    positiveRes = R.string.guardian_ward_lock_unlock_single_btn,
                    negativeRes = R.string.dialog_btn_cancel,
                    positiveDanger = true,
                    payload = payload
                )
            }
        }
    }

    private fun resolveLockDisplayName(type: SelfControlLockType): String = when (type) {
        SelfControlLockType.TIME_LOCK_VAULT -> activity.getString(R.string.lock_name_timelock)
        SelfControlLockType.DELAYED_UNLOCK -> activity.getString(R.string.lock_name_delayed_unlock)
        SelfControlLockType.WILLPOWER_WINDOW -> activity.getString(R.string.lock_name_willpower)
        SelfControlLockType.CHARGER -> activity.getString(R.string.lock_name_charger)
        SelfControlLockType.MOTIVATIONAL_PARAGRAPH -> activity.getString(R.string.lock_name_paragraph)
        SelfControlLockType.RANDOM_SECRET_CODE -> activity.getString(R.string.lock_name_secret_code)
        SelfControlLockType.NFC_TAG -> activity.getString(R.string.lock_name_nfc)
        SelfControlLockType.QR_CODE -> activity.getString(R.string.lock_name_qr)
        SelfControlLockType.GUARDIAN_APPROVAL -> activity.getString(R.string.lock_name_guardian_approval)
    }

    companion object {
        const val EXTRA_RESET_TARGET = "extra_reset_target"
        private const val MAX_VISIBLE_TARGET_LABELS = 6
    }
}
