package com.drmohammed.antiporn.provisioning.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.SystemClock
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.BlockingSecondaryUser
import com.drmohammed.antiporn.provisioning.engine.BlockingUserCategory
import com.drmohammed.antiporn.provisioning.engine.UserRemovalTargetSnapshot
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Rotation-safe [DialogFragment] presenting detected blocking secondary users/profiles
 * with explicit per-row selection (initially unchecked).
 * Enforces a 5-second safety countdown only when at least one item is selected, consent is
 * checked, and the dialog is visibly started; resets countdown and clears consent on selection
 * changes, `onStop`, opening Settings, or config/process restore.
 */
class BlockingSecondaryUsersDialogFragment : DialogFragment() {

    private var usersJson: String = ""
    private var users: List<BlockingSecondaryUser> = emptyList()
    private val selectedUserIds = linkedSetOf<Int>()
    private var countdownStartElapsedMs: Long = 0L
    private var isDialogStarted: Boolean = false
    private var actionTaken: Boolean = false
    private var countdownJob: Job? = null

    private var activeChkConsent: MaterialCheckBox? = null
    private var activeBtnConfirm: MaterialButton? = null

    @SuppressLint("InflateParams")
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        usersJson = savedInstanceState?.getString(STATE_USERS_JSON)
            ?: arguments?.getString(ARG_USERS_JSON).orEmpty()
        users = BlockingSecondaryUser.listFromJson(usersJson)
        // D04: Never restore active countdown, selection, or consent across config/process restore.
        selectedUserIds.clear()
        countdownStartElapsedMs = 0L

        if (users.isEmpty()) {
            dismissAllowingStateLoss()
            return MaterialAlertDialogBuilder(ctx).create()
        }

        val inflater = layoutInflater
        val dialogView = inflater.inflate(R.layout.dialog_blocking_secondary_users, null)
        val container = dialogView.findViewById<LinearLayout>(R.id.layoutBlockingUsersContainer)
        val chkConsent = dialogView.findViewById<MaterialCheckBox>(R.id.chkBlockingConsent)
        val btnOpenSettings = dialogView.findViewById<MaterialButton>(R.id.btnOpenBlockingSettings)
        val btnConfirm = dialogView.findViewById<MaterialButton>(R.id.btnConfirmRemoveAndActivate)
        val btnCancel = dialogView.findViewById<MaterialButton>(R.id.btnCancelBlockingUsers)

        activeChkConsent = chkConsent
        activeBtnConfirm = btnConfirm

        val colorError = MaterialColors.getColor(
            ctx,
            androidx.appcompat.R.attr.colorError,
            ContextCompat.getColor(ctx, R.color.status_red)
        )
        val colorOnSurfaceVariant = MaterialColors.getColor(
            ctx,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            ContextCompat.getColor(ctx, R.color.md_theme_light_onSurfaceVariant)
        )
        val colorOnSurface = MaterialColors.getColor(
            ctx,
            com.google.android.material.R.attr.colorOnSurface,
            ContextCompat.getColor(ctx, R.color.md_theme_light_onSurface)
        )
        val colorWhite = ContextCompat.getColor(ctx, R.color.white)
        val colorRed = ContextCompat.getColor(ctx, R.color.status_red)

        users.forEach { user ->
            val itemView = inflater.inflate(R.layout.item_blocking_secondary_user, container, false)
            val chkSelect = itemView.findViewById<MaterialCheckBox>(R.id.chkSelectBlockingUser)
            val tvTitle = itemView.findViewById<TextView>(R.id.tvUserCategoryTitle)
            val tvApps = itemView.findViewById<TextView>(R.id.tvUserAffectedApps)
            val tvNote = itemView.findViewById<TextView>(R.id.tvUserCategoryNote)

            tvTitle.text = ctx.getString(categoryTitleRes(user.category), user.userId)
            tvNote.setText(categoryNoteRes(user.category))

            // D04: Initially unchecked so the user explicitly chooses each item to delete.
            chkSelect.isSaveEnabled = false
            chkSelect.isChecked = false
            chkSelect.setOnCheckedChangeListener { _, checked ->
                if (checked) {
                    selectedUserIds.add(user.userId)
                } else {
                    selectedUserIds.remove(user.userId)
                }
                resetCountdownAndConsent()
            }

            when {
                user.installedAppNames.isNotEmpty() -> {
                    val displayedApps = user.installedAppNames.take(BlockingSecondaryUser.MAX_IPC_APP_NAMES)
                    val totalApps = maxOf(user.totalInstalledAppsCount, user.installedAppNames.size)
                    val formattedApps = if (totalApps > displayedApps.size) {
                        val shown = displayedApps.joinToString(", ")
                        ctx.getString(
                            R.string.provisioning_blocking_apps_more_format,
                            shown,
                            totalApps - displayedApps.size
                        )
                    } else {
                        displayedApps.joinToString(", ")
                    }
                    tvApps.text = ctx.getString(R.string.provisioning_blocking_apps_format, formattedApps)
                    tvApps.setTextColor(colorError)
                }
                user.isAppsInspectionBlocked -> {
                    tvApps.setText(R.string.provisioning_blocking_apps_encrypted_warning)
                    tvApps.setTextColor(colorError)
                }
                else -> {
                    tvApps.setText(R.string.provisioning_blocking_apps_none_visible)
                    tvApps.setTextColor(colorOnSurfaceVariant)
                }
            }

            container.addView(itemView)
        }

        val disabledBg = ColorUtils.setAlphaComponent(colorOnSurface, 31)
        val disabledText = ColorUtils.setAlphaComponent(colorOnSurface, 97)
        btnConfirm.backgroundTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(colorRed, disabledBg)
        )
        btnConfirm.setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(colorWhite, disabledText)
            )
        )

        chkConsent.isSaveEnabled = false
        chkConsent.isChecked = false
        updateConfirmButtonState()

        chkConsent.setOnCheckedChangeListener { _, checked ->
            if (checked && selectedUserIds.isNotEmpty() && isDialogStarted) {
                startCountdown()
            } else {
                cancelCountdown()
            }
            updateConfirmButtonState()
        }

        btnOpenSettings.setOnClickListener {
            resetCountdownAndConsent()
            deliverAction(ACTION_OPEN_SETTINGS)
        }

        btnConfirm.setOnClickListener {
            if (actionTaken || selectedUserIds.isEmpty() || !chkConsent.isChecked ||
                countdownStartElapsedMs <= 0L || remainingSeconds() > 0
            ) return@setOnClickListener
            actionTaken = true
            btnConfirm.isEnabled = false
            cancelCountdown()
            val selectedUsers = users.filter { it.userId > 0 && it.userId in selectedUserIds }
            val approvedIds = selectedUsers.map { it.userId }.toIntArray()
            val snapshotsJson = UserRemovalTargetSnapshot.mapToJson(selectedUsers.map { it.toSnapshot() })
            val reqKey = arguments?.getString(ARG_REQUEST_KEY) ?: REQUEST_KEY
            parentFragmentManager.setFragmentResult(
                reqKey,
                bundleOf(
                    RESULT_ACTION to ACTION_CONFIRM,
                    RESULT_USER_IDS to approvedIds,
                    RESULT_USER_SNAPSHOTS_JSON to snapshotsJson
                )
            )
            dismissAllowingStateLoss()
        }

        btnCancel.setOnClickListener {
            deliverCancelAndDismiss()
        }

        isCancelable = true
        return MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.provisioning_blocking_dialog_title)
            .setView(dialogView)
            .setCancelable(true)
            .create()
    }

    override fun onStart() {
        super.onStart()
        isDialogStarted = true
        updateConfirmButtonState()
    }

    override fun onStop() {
        isDialogStarted = false
        resetCountdownAndConsent()
        super.onStop()
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        if (!actionTaken) {
            actionTaken = true
            deliverAction(ACTION_CANCEL)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // D04: Persist only the user list JSON; NEVER persist active countdown or consent state.
        outState.putString(STATE_USERS_JSON, usersJson)
    }

    override fun onDestroy() {
        cancelCountdown()
        activeChkConsent = null
        activeBtnConfirm = null
        super.onDestroy()
    }

    private fun startCountdown() {
        cancelCountdown()
        countdownStartElapsedMs = SystemClock.elapsedRealtime()
        countdownJob = lifecycleScope.launch {
            while (isActive && remainingSeconds() > 0) {
                delay(1000L)
                if (!isAdded) break
                updateConfirmButtonState()
            }
            if (isAdded) updateConfirmButtonState()
        }
    }

    private fun cancelCountdown() {
        countdownJob?.cancel()
        countdownJob = null
        countdownStartElapsedMs = 0L
    }

    private fun resetCountdownAndConsent() {
        cancelCountdown()
        activeChkConsent?.let { chk ->
            if (chk.isChecked) chk.isChecked = false
        }
        updateConfirmButtonState()
    }

    private fun remainingSeconds(): Int {
        if (countdownStartElapsedMs <= 0L) return SAFETY_COUNTDOWN_SECONDS
        val elapsedSec = ((SystemClock.elapsedRealtime() - countdownStartElapsedMs) / 1000L).toInt()
        return (SAFETY_COUNTDOWN_SECONDS - elapsedSec).coerceAtLeast(0)
    }

    private fun updateConfirmButtonState() {
        val btnConfirm = activeBtnConfirm ?: return
        val chkConsent = activeChkConsent ?: return
        val ctx = context ?: return
        val selectedCount = selectedUserIds.size
        val hasSelection = selectedCount > 0
        val countdownActive = hasSelection && chkConsent.isChecked && countdownStartElapsedMs > 0L
        val rem = if (countdownActive) remainingSeconds() else SAFETY_COUNTDOWN_SECONDS

        if (countdownActive && rem > 0) {
            btnConfirm.text = ctx.getString(R.string.provisioning_blocking_btn_confirm_countdown, rem)
        } else {
            btnConfirm.text = ctx.getString(R.string.provisioning_blocking_btn_confirm_selected_count, selectedCount)
        }
        val ready = hasSelection && chkConsent.isChecked && countdownStartElapsedMs > 0L && rem <= 0
        btnConfirm.isEnabled = ready
        btnConfirm.alpha = if (ready) 1f else 0.7f
    }

    private fun deliverAction(action: String) {
        val reqKey = arguments?.getString(ARG_REQUEST_KEY) ?: REQUEST_KEY
        parentFragmentManager.setFragmentResult(
            reqKey,
            bundleOf(
                RESULT_ACTION to action,
                RESULT_USERS_JSON to usersJson
            )
        )
    }

    private fun deliverCancelAndDismiss() {
        if (!actionTaken) {
            actionTaken = true
            deliverAction(ACTION_CANCEL)
        }
        dismissAllowingStateLoss()
    }

    @StringRes
    private fun categoryTitleRes(category: BlockingUserCategory): Int = when (category) {
        BlockingUserCategory.SECURE_FOLDER -> R.string.provisioning_blocking_cat_secure_folder_title
        BlockingUserCategory.DUAL_APP_CLONE -> R.string.provisioning_blocking_cat_dual_app_title
        BlockingUserCategory.PRIVATE_SPACE -> R.string.provisioning_blocking_cat_private_space_title
        BlockingUserCategory.WORK_PROFILE -> R.string.provisioning_blocking_cat_work_profile_title
        BlockingUserCategory.GUEST_USER -> R.string.provisioning_blocking_cat_guest_user_title
        BlockingUserCategory.SECONDARY_USER -> R.string.provisioning_blocking_cat_secondary_user_title
    }

    @StringRes
    private fun categoryNoteRes(category: BlockingUserCategory): Int = when (category) {
        BlockingUserCategory.SECURE_FOLDER -> R.string.provisioning_blocking_cat_secure_folder_note
        BlockingUserCategory.DUAL_APP_CLONE -> R.string.provisioning_blocking_cat_dual_app_note
        BlockingUserCategory.PRIVATE_SPACE -> R.string.provisioning_blocking_cat_private_space_note
        BlockingUserCategory.WORK_PROFILE -> R.string.provisioning_blocking_cat_work_profile_note
        BlockingUserCategory.GUEST_USER -> R.string.provisioning_blocking_cat_guest_user_note
        BlockingUserCategory.SECONDARY_USER -> R.string.provisioning_blocking_cat_secondary_user_note
    }

    companion object {
        const val TAG = "BlockingSecondaryUsersDialog"
        const val REQUEST_KEY = "blocking_secondary_users_request"
        const val RESULT_ACTION = "result_action"
        const val RESULT_USER_IDS = "result_user_ids"
        const val RESULT_USER_SNAPSHOTS_JSON = "result_user_snapshots_json"
        const val RESULT_USERS_JSON = "result_users_json"

        const val ACTION_OPEN_SETTINGS = "action_open_settings"
        const val ACTION_CONFIRM = "action_confirm"
        const val ACTION_CANCEL = "action_cancel"

        private const val ARG_REQUEST_KEY = "arg_request_key"
        private const val ARG_USERS_JSON = "arg_users_json"
        private const val STATE_USERS_JSON = "state_users_json"
        private const val SAFETY_COUNTDOWN_SECONDS = 5

        fun newInstance(
            users: List<BlockingSecondaryUser>,
            requestKey: String = REQUEST_KEY
        ): BlockingSecondaryUsersDialogFragment {
            return BlockingSecondaryUsersDialogFragment().apply {
                arguments = bundleOf(
                    ARG_REQUEST_KEY to requestKey,
                    ARG_USERS_JSON to BlockingSecondaryUser.listToIpcSummaryJson(users)
                )
            }
        }
    }
}
