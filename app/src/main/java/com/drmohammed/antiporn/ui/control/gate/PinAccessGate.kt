package com.drmohammed.antiporn.ui.control.gate

import android.app.Activity
import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.widget.LinearLayout
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockChooserHelper.showLifecycleSafe
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Medium-friction Self-Control gate requiring a 4–6 digit PIN verified via salted SHA-256.
 */
class PinAccessGate(
    private val lockPrefs: SelfControlLockPrefs
) : SelfControlAccessGate {

    override val gateId: String = GATE_ID
    override val displayNameResId: Int = R.string.gate_pin_title

    override fun canAccess(context: Context): Boolean {
        if (!SelfControlAccessGateRegistry.isSelfControlPermitted(context)) return false
        if (lockPrefs.getLockMode() != SelfControlLockMode.PIN) return true
        return lockPrefs.isSessionUnlocked()
    }

    override fun requestAccess(activity: Activity, onGranted: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!SelfControlAccessGateRegistry.isSelfControlPermitted(activity)) {
            OpenAccessGate.requestAccess(activity, onGranted)
            return
        }
        if (lockPrefs.getLockMode() != SelfControlLockMode.PIN || lockPrefs.isSessionUnlocked()) {
            onGranted()
            return
        }
        if (!lockPrefs.hasPinConfigured()) {
            lockPrefs.completePinRecovery()
            onGranted()
            return
        }
        val cooldownSec = lockPrefs.getRemainingCooldownSeconds()
        if (cooldownSec > 0) {
            Toast.makeText(
                activity,
                activity.getString(R.string.gate_pin_cooldown, cooldownSec),
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val d = activity.resources.displayMetrics.density
        val padH = (16 * d).toInt()
        val padTop = (8 * d).toInt()
        val padBottom = (4 * d).toInt()
        val inputLayout = TextInputLayout(activity).apply {
            hint = activity.getString(R.string.gate_pin_hint)
            setPadding(padH, padTop, padH, padBottom)
        }
        val editText = TextInputEditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(SelfControlLockPrefs.MAX_PIN_LENGTH))
            isSingleLine = true
        }
        inputLayout.addView(editText)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(inputLayout)
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.gate_pin_title)
            .setMessage(R.string.gate_pin_prompt)
            .setView(container)
            .setNeutralButton(R.string.gate_pin_forgot_btn, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .create()

        dialog.setOnShowListener {
            val forgotBtn = dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)
            forgotBtn.setOnClickListener {
                if (activity.isFinishing || activity.isDestroyed) return@setOnClickListener
                handleForgotPin(activity, dialog, onGranted)
            }
            val okBtn = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            okBtn.setOnClickListener {
                val entered = editText.text?.toString().orEmpty().trim()
                if (!SelfControlLockPrefs.isValidPinFormat(entered)) {
                    inputLayout.error = activity.getString(R.string.gate_pin_invalid_length)
                    return@setOnClickListener
                }
                val owner = activity as? LifecycleOwner
                if (owner == null) {
                    dialog.dismiss()
                    return@setOnClickListener
                }
                okBtn.isEnabled = false
                forgotBtn.isEnabled = false
                owner.lifecycleScope.launch {
                    val ok = try {
                        lockPrefs.verifyPin(entered)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "PIN verification failed unexpectedly")
                        false
                    } finally {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            okBtn.isEnabled = true
                            forgotBtn.isEnabled = true
                        }
                    }
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    if (ok) {
                        lockPrefs.unlockSession()
                        dialog.dismiss()
                        onGranted()
                    } else {
                        val rem = lockPrefs.getRemainingCooldownSeconds()
                        if (rem > 0) {
                            Toast.makeText(activity, activity.getString(R.string.gate_pin_cooldown, rem), Toast.LENGTH_SHORT).show()
                            dialog.dismiss()
                        } else {
                            inputLayout.error = activity.getString(R.string.gate_pin_wrong)
                            editText.setText("")
                        }
                    }
                }
            }
        }
        dialog.showLifecycleSafe(activity)
    }

    private fun handleForgotPin(
        activity: Activity,
        pinDialog: androidx.appcompat.app.AlertDialog,
        onGranted: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (lockPrefs.isPinRecoveryElapsed()) {
            lockPrefs.completePinRecovery()
            Toast.makeText(activity, R.string.gate_pin_recovery_completed_toast, Toast.LENGTH_SHORT).show()
            if (pinDialog.isShowing) pinDialog.dismiss()
            onGranted()
            return
        }
        val remMs = lockPrefs.getPinRecoveryRemainingMs()
        if (remMs > 0L) {
            val hours = (remMs / 3_600_000L).toInt()
            val mins = ((remMs % 3_600_000L) / 60_000L).toInt().coerceAtLeast(if (hours == 0) 1 else 0)
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.gate_pin_recovery_confirm_title)
                .setMessage(activity.getString(R.string.gate_pin_recovery_remaining_toast, hours, mins))
                .setPositiveButton(android.R.string.ok, null)
                .create()
                .showLifecycleSafe(activity)
            return
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.gate_pin_recovery_confirm_title)
            .setMessage(R.string.gate_pin_recovery_confirm_msg)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.gate_pin_forgot_btn) { _, _ ->
                if (activity.isFinishing || activity.isDestroyed) return@setPositiveButton
                lockPrefs.requestPinRecovery()
                Toast.makeText(activity, activity.getString(R.string.gate_pin_recovery_started_toast, 24), Toast.LENGTH_LONG).show()
                if (pinDialog.isShowing) pinDialog.dismiss()
            }
            .create()
            .showLifecycleSafe(activity)
    }

    companion object {
        const val GATE_ID = "pin"
    }
}
