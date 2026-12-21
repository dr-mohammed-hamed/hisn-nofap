package com.drmohammed.antiporn.ui.common

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.LifecycleOwner
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import timber.log.Timber

/**
 * Central UI gate for Preview Mode when Device Owner is not yet active.
 * Allows users to explore Self-Control screens freely while blocking local saves,
 * lock activations, and Fortress starts with a single-tap path to [ProvisioningWizardActivity].
 */
object DeviceOwnerSaveGate {

    private const val TAG = "Hisn_DoSaveGate"
    private const val DIALOG_TAG = "dialog_device_owner_save_gate"

    @VisibleForTesting
    @Volatile
    internal var isDeviceOwnerOverride: ((Context) -> Boolean)? = null

    fun isDeviceOwner(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return isDeviceOwnerOverride?.invoke(appCtx) ?: ProtectionEngine.isDeviceOwner(appCtx)
    }

    /**
     * Returns `true` if Device Owner is active and the caller may proceed.
     * Returns `false` and shows the unified Self-Activation prompt if Device Owner is inactive.
     */
    fun requireDeviceOwnerOrPrompt(
        activity: FragmentActivity,
        @StringRes messageRes: Int = R.string.do_save_gate_dialog_msg,
        @Suppress("UNUSED_PARAMETER") lifecycleOwner: LifecycleOwner = activity
    ): Boolean {
        if (isDeviceOwner(activity)) return true
        if (activity.isFinishing || activity.isDestroyed) return false

        activity.supportFragmentManager.showSafely(DIALOG_TAG) {
            DeviceOwnerGateDialogFragment.newInstance(messageRes)
        }
        return false
    }

    fun launchProvisioningWizard(context: Context): Boolean {
        if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) {
            return false
        }
        val intent = Intent(context, ProvisioningWizardActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (context !is android.app.Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.onFailure { error ->
            Timber.tag(TAG).e(error, "Failed to launch ProvisioningWizardActivity")
        }.getOrDefault(false)
    }

    /**
     * Self-contained rotation-safe dialog that launches [ProvisioningWizardActivity] directly
     * without relying on shared FragmentResult keys or caller-scoped listeners.
     */
    class DeviceOwnerGateDialogFragment : DialogFragment() {

        override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
            val messageRes = arguments?.getInt(ARG_MESSAGE_RES, R.string.do_save_gate_dialog_msg)
                ?: R.string.do_save_gate_dialog_msg
            isCancelable = true
            return MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.do_save_gate_dialog_title)
                .setMessage(messageRes)
                .setPositiveButton(R.string.do_preview_banner_cta) { _, _ ->
                    val host = activity ?: return@setPositiveButton
                    if (!host.isFinishing && !host.isDestroyed) {
                        launchProvisioningWizard(host)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
        }

        companion object {
            private const val ARG_MESSAGE_RES = "arg_message_res"

            fun newInstance(@StringRes messageRes: Int): DeviceOwnerGateDialogFragment =
                DeviceOwnerGateDialogFragment().apply {
                    arguments = bundleOf(ARG_MESSAGE_RES to messageRes)
                }
        }
    }
}
