package com.drmohammed.antiporn.ui.accountability

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import timber.log.Timber
import com.drmohammed.antiporn.ui.common.showSafely

internal data class PendingUnverifiedRevoke(val wardId: String, val wardName: String = "")

internal object AccountabilityDialogsHelper {

    const val REQ_ADD_PARTNER = "req_acc_add_partner"
    const val TAG_ADD_PARTNER = "tag_acc_add_partner"
    const val REQ_EDIT_WARD_NAME = "req_acc_edit_ward_name"
    const val TAG_EDIT_WARD_NAME = "tag_acc_edit_ward_name"
    const val REQ_EMERGENCY_BREAKOUT = "req_acc_emergency_breakout"
    const val TAG_EMERGENCY_BREAKOUT = "tag_acc_emergency_breakout"
    const val REQ_REVOKE_WARD = "req_acc_revoke_ward"
    const val TAG_REVOKE_WARD = "tag_acc_revoke_ward"
    const val REQ_REVOKE_UNVERIFIED = "req_acc_revoke_unverified"
    const val TAG_REVOKE_UNVERIFIED = "tag_acc_revoke_unverified"
    const val REQ_PROMPT_ACCOUNT_SECURITY = "req_acc_prompt_security"
    const val TAG_PROMPT_ACCOUNT_SECURITY = "tag_acc_prompt_security"
    const val REQ_PLUS_SUBSCRIBER_INFO = "req_acc_plus_subscriber_info"
    const val TAG_PLUS_SUBSCRIBER_INFO = "tag_acc_plus_subscriber_info"
    const val KEY_PARTNER_ID = "key_partner_id"
    const val KEY_ORIGINAL_NAME = "key_original_name"

    fun showPlusSubscriberDialog(fragmentManager: FragmentManager, context: Context, displayName: String) {
        fragmentManager.showSafely(TAG_PLUS_SUBSCRIBER_INFO) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_PLUS_SUBSCRIBER_INFO,
                titleRes = R.string.dialog_plus_subscriber_title,
                messageText = context.getString(R.string.dialog_plus_subscriber_msg, displayName),
                positiveRes = android.R.string.ok,
                negativeRes = 0
            )
        }
    }

    fun showEmergencyBreakoutDialog(fragmentManager: FragmentManager) {
        fragmentManager.showSafely(TAG_EMERGENCY_BREAKOUT) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_EMERGENCY_BREAKOUT,
                titleRes = R.string.dialog_breakout_title,
                messageRes = R.string.dialog_breakout_msg,
                positiveRes = R.string.dialog_breakout_confirm,
                negativeRes = R.string.dialog_btn_cancel
            )
        }
    }

    fun showRevokeWardDialog(fragmentManager: FragmentManager, context: Context, partner: PartnerEntity) {
        val identity = WardIdentityFormatter.formatWardIdentity(
            name = partner.displayName,
            wardId = partner.id,
            pairingCode = partner.pairingCode,
            fallbackName = context.getString(R.string.status_ward_badge)
        )
        val payload = Bundle().apply { putString(KEY_PARTNER_ID, partner.id) }
        fragmentManager.showSafely(TAG_REVOKE_WARD) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_REVOKE_WARD,
                titleRes = R.string.dialog_revoke_ward_title,
                messageText = context.getString(R.string.dialog_revoke_ward_msg, identity),
                positiveRes = R.string.btn_end_supervision,
                negativeRes = R.string.dialog_btn_cancel,
                positiveDanger = true,
                payload = payload
            )
        }
    }

    fun resolveWardIdentity(context: Context, partner: PartnerEntity?): String =
        partner?.let {
            WardIdentityFormatter.formatWardIdentity(
                name = it.displayName,
                wardId = it.id,
                pairingCode = it.pairingCode,
                fallbackName = context.getString(R.string.status_ward_badge)
            )
        } ?: context.getString(R.string.status_ward_badge)

    fun showRevokeUnverifiedDialog(
        fragmentManager: FragmentManager,
        context: Context,
        wardId: String,
        wardDisplayName: String
    ): Boolean {
        val resolvedName = wardDisplayName.trim().ifBlank {
            context.getString(R.string.status_ward_badge)
        }
        val payload = Bundle().apply { putString(KEY_PARTNER_ID, wardId) }
        return fragmentManager.showSafely(TAG_REVOKE_UNVERIFIED) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_REVOKE_UNVERIFIED,
                titleRes = R.string.dialog_revoke_unverified_title,
                messageText = context.getString(R.string.dialog_revoke_unverified_msg, resolvedName),
                positiveRes = R.string.btn_remove_from_my_list_only,
                negativeRes = R.string.btn_retry,
                neutralRes = R.string.dialog_btn_cancel,
                positiveDanger = true,
                payload = payload
            )
        }
    }

    fun registerRevokeResultListeners(
        fragmentManager: FragmentManager,
        lifecycleOwner: LifecycleOwner,
        onConfirmRevoke: (String) -> Unit,
        onConfirmRemoveListOnly: (String) -> Unit
    ) {
        fragmentManager.setFragmentResultListener(REQ_REVOKE_WARD, lifecycleOwner) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                bundle.getBundle(ConfirmActionDialogFragment.RESULT_PAYLOAD)?.getString(KEY_PARTNER_ID)
                    ?.takeIf { it.isNotBlank() }?.let(onConfirmRevoke)
            }
        }
        fragmentManager.setFragmentResultListener(REQ_REVOKE_UNVERIFIED, lifecycleOwner) { _, bundle ->
            val partnerId = bundle.getBundle(ConfirmActionDialogFragment.RESULT_PAYLOAD)
                ?.getString(KEY_PARTNER_ID).orEmpty()
            if (partnerId.isBlank()) return@setFragmentResultListener
            when (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON)) {
                ConfirmActionDialogFragment.BUTTON_POSITIVE -> onConfirmRemoveListOnly(partnerId)
                ConfirmActionDialogFragment.BUTTON_NEGATIVE -> onConfirmRevoke(partnerId)
            }
        }
    }

    fun showAccountSecurityPrompt(fragmentManager: FragmentManager) {
        fragmentManager.showSafely(TAG_PROMPT_ACCOUNT_SECURITY) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_PROMPT_ACCOUNT_SECURITY,
                titleRes = R.string.title_account_security,
                messageRes = R.string.account_unsecured_warning,
                positiveRes = R.string.btn_secure_with_google,
                negativeRes = R.string.dialog_btn_cancel
            )
        }
    }

    fun showAddPartnerDialog(
        fragmentManager: FragmentManager,
        initialCode: String? = null,
        initialError: String? = null
    ): Boolean = fragmentManager.showSafely(TAG_ADD_PARTNER) {
        TextInputDialogFragment.newInstance(
            requestKey = REQ_ADD_PARTNER,
            titleRes = R.string.dialog_add_partner_title,
            initialText = initialCode,
            initialErrorText = initialError,
            positiveRes = R.string.dialog_btn_connect,
            negativeRes = R.string.dialog_btn_cancel,
            customLayoutMode = TextInputDialogFragment.CUSTOM_LAYOUT_PARTNER_CODE,
            validationMode = TextInputDialogFragment.VALIDATION_PARTNER_CODE_6
        )
    }

    fun showEditWardNameDialog(fragmentManager: FragmentManager, partner: PartnerEntity) {
        val payload = Bundle().apply {
            putString(KEY_PARTNER_ID, partner.id)
            putString(KEY_ORIGINAL_NAME, partner.displayName)
        }
        fragmentManager.showSafely(TAG_EDIT_WARD_NAME) {
            TextInputDialogFragment.newInstance(
                requestKey = REQ_EDIT_WARD_NAME,
                titleRes = R.string.dialog_edit_ward_name_title,
                hintRes = R.string.dialog_edit_ward_name_hint,
                initialText = partner.displayName,
                positiveRes = R.string.btn_save,
                negativeRes = R.string.dialog_btn_cancel,
                maxLength = 28,
                singleLine = true,
                payload = payload
            )
        }
    }

    fun copyPairingCode(context: Context, code: String, placeholder: String): Boolean {
        if (code.isBlank() || code == placeholder || code == AccountabilityRepository.CODE_LOCKED) return false
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val clip = ClipData.newPlainText(context.getString(R.string.label_pairing_code_clip), code).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
            }
        }
        clipboard.setPrimaryClip(clip)
        return true
    }

    fun sharePairingCode(context: Context, code: String, placeholder: String, logTag: String): Boolean {
        if (code.isBlank() || code == placeholder || code == AccountabilityRepository.CODE_LOCKED) return false
        return try {
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, context.getString(R.string.share_pairing_code_message, code))
            }, context.getString(R.string.btn_share_code)))
            true
        } catch (e: ActivityNotFoundException) {
            Timber.tag(logTag).w(e, "No activity available to share pairing code")
            false
        }
    }
}
