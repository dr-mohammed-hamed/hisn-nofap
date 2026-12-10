package com.drmohammed.antiporn.ui.control.gate

import android.app.Activity
import android.content.DialogInterface
import android.text.InputFilter
import android.text.InputType
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Handles the multi-level Self-Control lock mode chooser dialog,
 * PIN/Text-Challenge setup prompts, and unlock routing while keeping [SelfControlFragment] concise.
 */
internal object SelfControlLockChooserHelper {

    fun showModeChooser(
        activity: FragmentActivity,
        lockPrefs: SelfControlLockPrefs,
        onStartQrSetup: () -> Unit,
        onModeChanged: (SelfControlLockMode) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val modes = listOf(
            SelfControlLockMode.NONE,
            SelfControlLockMode.TEXT_CHALLENGE,
            SelfControlLockMode.PIN,
            SelfControlLockMode.QR
        )
        val labels = arrayOf(
            activity.getString(R.string.gate_mode_none),
            activity.getString(R.string.gate_mode_text_challenge_desc),
            activity.getString(R.string.gate_mode_pin_desc),
            activity.getString(R.string.gate_mode_qr_desc)
        )
        val currentIdx = modes.indexOf(lockPrefs.getLockMode()).coerceAtLeast(0)
        var selectedIdx = currentIdx

        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.gate_mode_chooser_title)
            .setSingleChoiceItems(labels, currentIdx) { _, which ->
                selectedIdx = which
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                onModeChanged(lockPrefs.getLockMode())
            }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val chosen = modes[selectedIdx]
                when (chosen) {
                    SelfControlLockMode.NONE -> {
                        lockPrefs.setLockMode(SelfControlLockMode.NONE)
                        SelfControlAccessGateRegistry.setActiveGate(OpenAccessGate)
                        Toast.makeText(activity, R.string.gate_mode_disabled_toast, Toast.LENGTH_SHORT).show()
                        onModeChanged(SelfControlLockMode.NONE)
                    }
                    SelfControlLockMode.TEXT_CHALLENGE -> showTextChallengeSetupDialog(activity, lockPrefs, onModeChanged)
                    SelfControlLockMode.PIN -> showPinSetupDialog(activity, lockPrefs, onModeChanged)
                    SelfControlLockMode.QR -> onStartQrSetup()
                }
            }
            .setOnCancelListener {
                onModeChanged(lockPrefs.getLockMode())
            }
            .create()
            .showLifecycleSafe(activity)
    }

    fun requestUnlockForMode(
        activity: FragmentActivity,
        lockPrefs: SelfControlLockPrefs,
        onQrRequired: () -> Unit,
        onGranted: () -> Unit,
        forceChallenge: Boolean = false
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (forceChallenge) {
            lockPrefs.lockSession()
        }
        when (lockPrefs.getLockMode()) {
            SelfControlLockMode.NONE -> onGranted()
            SelfControlLockMode.QR -> onQrRequired()
            SelfControlLockMode.PIN -> PinAccessGate(lockPrefs).requestAccess(activity, onGranted)
            SelfControlLockMode.TEXT_CHALLENGE -> TextChallengeAccessGate(lockPrefs).requestAccess(activity, onGranted)
        }
    }

    internal fun AlertDialog.showLifecycleSafe(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val owner = activity as? LifecycleOwner
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (isShowing) {
                    runCatching { dismiss() }
                }
            }
        }
        owner?.lifecycle?.addObserver(observer)
        setOnDismissListener {
            owner?.lifecycle?.removeObserver(observer)
        }
        show()
    }

    private fun showTextChallengeSetupDialog(
        activity: FragmentActivity,
        lockPrefs: SelfControlLockPrefs,
        onModeChanged: (SelfControlLockMode) -> Unit
    ) {
        val d = activity.resources.displayMetrics.density
        val padH = (16 * d).toInt()
        val padTop = (8 * d).toInt()
        val padBottom = (4 * d).toInt()
        val inputLayout = TextInputLayout(activity).apply {
            hint = activity.getString(R.string.gate_text_challenge_hint)
            setPadding(padH, padTop, padH, padBottom)
        }
        val editText = TextInputEditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText(lockPrefs.getChallengePhrase())
        }
        inputLayout.addView(editText)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(inputLayout)
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.gate_text_challenge_setup_title)
            .setView(container)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                onModeChanged(lockPrefs.getLockMode())
            }
            .setPositiveButton(android.R.string.ok, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val phrase = editText.text?.toString().orEmpty().trim()
                if (!lockPrefs.saveChallengePhrase(phrase)) {
                    inputLayout.error = activity.getString(R.string.gate_text_challenge_too_short)
                    return@setOnClickListener
                }
                lockPrefs.lockSession()
                lockPrefs.setLockMode(SelfControlLockMode.TEXT_CHALLENGE)
                SelfControlAccessGateRegistry.setActiveGate(TextChallengeAccessGate(lockPrefs))
                Toast.makeText(activity, R.string.gate_mode_enabled_toast, Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                onModeChanged(SelfControlLockMode.TEXT_CHALLENGE)
            }
        }
        dialog.showLifecycleSafe(activity)
    }

    private fun showPinSetupDialog(
        activity: FragmentActivity,
        lockPrefs: SelfControlLockPrefs,
        onModeChanged: (SelfControlLockMode) -> Unit
    ) {
        val d = activity.resources.displayMetrics.density
        val padH = (16 * d).toInt()
        val padTop = (8 * d).toInt()
        val padBottom = (4 * d).toInt()
        val pinLayout = TextInputLayout(activity).apply {
            hint = activity.getString(R.string.gate_pin_hint)
            setPadding(padH, padTop, padH, padBottom)
        }
        val pinInput = TextInputEditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(SelfControlLockPrefs.MAX_PIN_LENGTH))
            isSingleLine = true
        }
        pinLayout.addView(pinInput)

        val confirmLayout = TextInputLayout(activity).apply {
            hint = activity.getString(R.string.gate_pin_setup_confirm_title)
            setPadding(padH, padBottom, padH, padBottom)
        }
        val confirmInput = TextInputEditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(SelfControlLockPrefs.MAX_PIN_LENGTH))
            isSingleLine = true
        }
        confirmLayout.addView(confirmInput)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(pinLayout)
            addView(confirmLayout)
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.gate_pin_setup_title)
            .setView(container)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                onModeChanged(lockPrefs.getLockMode())
            }
            .setPositiveButton(android.R.string.ok, null)
            .create()

        dialog.setOnShowListener {
            val okBtn = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            okBtn.setOnClickListener {
                val p1 = pinInput.text?.toString().orEmpty().trim()
                val p2 = confirmInput.text?.toString().orEmpty().trim()
                pinLayout.error = null
                confirmLayout.error = null
                if (!SelfControlLockPrefs.isValidPinFormat(p1)) {
                    pinLayout.error = activity.getString(R.string.gate_pin_invalid_length)
                    return@setOnClickListener
                }
                if (p1 != p2) {
                    confirmLayout.error = activity.getString(R.string.gate_pin_setup_mismatch)
                    return@setOnClickListener
                }
                okBtn.isEnabled = false
                activity.lifecycleScope.launch {
                    val saved = try {
                        lockPrefs.savePin(p1)
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "Failed saving PIN")
                        false
                    } finally {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            okBtn.isEnabled = true
                        }
                    }
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    if (!saved) {
                        pinLayout.error = activity.getString(R.string.gate_pin_wrong)
                        return@launch
                    }
                    lockPrefs.lockSession()
                    lockPrefs.setLockMode(SelfControlLockMode.PIN)
                    SelfControlAccessGateRegistry.setActiveGate(PinAccessGate(lockPrefs))
                    Toast.makeText(activity, R.string.gate_mode_enabled_toast, Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                    onModeChanged(SelfControlLockMode.PIN)
                }
            }
        }
        dialog.showLifecycleSafe(activity)
    }
}
