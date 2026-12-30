package com.drmohammed.antiporn.ui.accountability

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus

internal object GuardianApprovalsHubNavigator {

    const val REQ_CONFIRM_REJECT_OR_REVOKE = "req_confirm_reject_or_revoke"
    const val REQ_CONFIRM_REMOVE_LOCK = "req_confirm_remove_lock"
    const val REQ_CONFIRM_REJECT_LOCK = "req_confirm_reject_lock"
    const val EXTRA_CONFIRM_WARD_ID = "extra_confirm_ward_id"
    const val EXTRA_CONFIRM_PACKAGE = "extra_confirm_package"
    const val EXTRA_CONFIRM_LOCK_ID = "extra_confirm_lock_id"
    const val EXTRA_CONFIRM_EXPECTED_STATUS = "extra_confirm_expected_status"
    const val TAG_WARD_PICKER = "guardian_approvals_ward_picker"
    private const val TAG_CONFIRM_REJECT_OR_REVOKE = "confirm_reject_or_revoke"
    private const val MAX_PACKAGE_NAME_LENGTH = 255
    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$")

    fun openRemoteAppManagement(activity: AppCompatActivity, item: WardApprovalModel) {
        if (item.wardId.isBlank() || activity.isFinishing || activity.isDestroyed) return
        val intent = Intent(activity, RemoteAppManagerActivity::class.java).apply {
            putExtra(RemoteAppManagerActivity.EXTRA_IS_REMOTE, true)
            putExtra(RemoteAppManagerActivity.EXTRA_WARD_ID, item.wardId)
            putExtra(RemoteAppManagerActivity.EXTRA_WARD_NAME, item.wardName)
            putExtra(RemoteAppManagerActivity.EXTRA_FOCUS_PACKAGE, item.packageName)
        }
        activity.startActivity(intent)
    }

    fun openAppInPlayStore(activity: AppCompatActivity, anchor: android.view.View, packageName: String) {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_PACKAGE_NAME_LENGTH || !PACKAGE_NAME_REGEX.matches(trimmed) ||
            activity.isFinishing || activity.isDestroyed
        ) return
        val encoded = Uri.encode(trimmed)
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$encoded"))
        val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$encoded"))
        try {
            activity.startActivity(marketIntent)
        } catch (e: RuntimeException) {
            if (e !is ActivityNotFoundException && e !is SecurityException && e !is IllegalArgumentException) throw e
            try {
                activity.startActivity(webIntent)
            } catch (e2: RuntimeException) {
                if (e2 !is ActivityNotFoundException && e2 !is SecurityException && e2 !is IllegalArgumentException) throw e2
                HisnFeedback.show(anchor, R.string.error_no_browser_or_store, HisnFeedback.Severity.WARNING)
            }
        }
    }

    fun showWardPicker(activity: AppCompatActivity, state: GuardianApprovalsHubUiState) {
        if (state.availableWards.size <= 1 || activity.isFinishing || activity.isDestroyed) return
        activity.supportFragmentManager.showSafely(TAG_WARD_PICKER) {
            GuardianApprovalsWardPickerSheet.newInstance(
                wards = state.availableWards,
                selectedWardId = state.selectedWardFilterId,
                pendingCountForWard = { wardId -> state.pendingCountForWard(wardId) }
            )
        }
    }

    fun showRejectOrRevokeConfirmation(
        activity: AppCompatActivity,
        item: WardApprovalModel,
        isRevoke: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val payload = Bundle().apply {
            putString(EXTRA_CONFIRM_WARD_ID, item.wardId)
            putString(EXTRA_CONFIRM_PACKAGE, item.packageName)
            putString(EXTRA_CONFIRM_EXPECTED_STATUS, item.status)
        }
        activity.supportFragmentManager.showSafely(TAG_CONFIRM_REJECT_OR_REVOKE) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CONFIRM_REJECT_OR_REVOKE,
                titleRes = if (isRevoke) R.string.dialog_confirm_revoke_app_title else R.string.dialog_confirm_reject_app_title,
                messageText = activity.getString(
                    if (isRevoke) R.string.dialog_confirm_revoke_app_msg else R.string.dialog_confirm_reject_app_msg,
                    item.appName,
                    item.wardName
                ),
                positiveRes = if (isRevoke) R.string.btn_revoke_approval else R.string.btn_reject_app,
                negativeRes = R.string.dialog_btn_cancel,
                positiveDanger = true,
                payload = payload
            )
        }
    }

    fun showLockConfirmation(
        activity: AppCompatActivity,
        item: GuardianApprovalHubItem.LockUnlockItem,
        removeLock: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val locales = activity.resources.configuration.locales
        val isEnglish = (if (locales.size() > 0) locales[0].language else "ar").startsWith("en", ignoreCase = true)
        val req = item.request
        val label = req.localizedTargetLabel(isArabic = !isEnglish)
        val payload = Bundle().apply {
            putString(EXTRA_CONFIRM_WARD_ID, item.wardId)
            putString(EXTRA_CONFIRM_LOCK_ID, req.targetId)
        }
        val reqKey = if (removeLock) REQ_CONFIRM_REMOVE_LOCK else REQ_CONFIRM_REJECT_LOCK
        activity.supportFragmentManager.showSafely(reqKey) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = reqKey,
                titleRes = if (removeLock) R.string.dialog_confirm_remove_lock_title else R.string.dialog_confirm_reject_lock_title,
                messageText = activity.getString(
                    if (removeLock) R.string.dialog_confirm_remove_lock_msg else R.string.dialog_confirm_reject_lock_msg,
                    label,
                    item.wardName
                ),
                positiveRes = if (removeLock) R.string.approvals_lock_btn_remove_lock else R.string.btn_reject_app,
                negativeRes = R.string.dialog_btn_cancel,
                positiveDanger = true,
                payload = payload
            )
        }
    }

    fun resolvePendingLockFromResult(
        result: Bundle,
        allLocks: List<GuardianApprovalHubItem.LockUnlockItem>
    ): GuardianApprovalHubItem.LockUnlockItem? {
        val payload = result.getBundle(ConfirmActionDialogFragment.RESULT_PAYLOAD) ?: return null
        val wardId = payload.getString(EXTRA_CONFIRM_WARD_ID) ?: return null
        val targetLockId = payload.getString(EXTRA_CONFIRM_LOCK_ID) ?: return null
        val item = allLocks.firstOrNull { it.wardId == wardId && it.request.targetId == targetLockId } ?: return null
        return item.takeIf { it.request.status == UnlockRequestStatus.PENDING }
    }
}
