package com.drmohammed.antiporn.ui.control.gate

import android.app.Activity
import android.content.Context
import android.text.InputType
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.widget.LinearLayout
import android.widget.TextView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockChooserHelper.showLifecycleSafe
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * Light-friction Self-Control gate requiring the user to type a mindful phrase
 * (with copy/paste disabled on the input field).
 */
class TextChallengeAccessGate(
    private val lockPrefs: SelfControlLockPrefs
) : SelfControlAccessGate {

    override val gateId: String = GATE_ID
    override val displayNameResId: Int = R.string.gate_text_challenge_title

    override fun canAccess(context: Context): Boolean {
        if (!SelfControlAccessGateRegistry.isSelfControlPermitted(context)) return false
        if (lockPrefs.getLockMode() != SelfControlLockMode.TEXT_CHALLENGE) return true
        return lockPrefs.isSessionUnlocked()
    }

    override fun requestAccess(activity: Activity, onGranted: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!SelfControlAccessGateRegistry.isSelfControlPermitted(activity)) {
            OpenAccessGate.requestAccess(activity, onGranted)
            return
        }
        if (lockPrefs.getLockMode() != SelfControlLockMode.TEXT_CHALLENGE || lockPrefs.isSessionUnlocked()) {
            onGranted()
            return
        }

        val d = activity.resources.displayMetrics.density
        val padH = (16 * d).toInt()
        val padTop = (6 * d).toInt()
        val padBottom = (4 * d).toInt()
        val targetPhrase = lockPrefs.getChallengePhrase()
        val phraseView = TextView(activity).apply {
            text = targetPhrase
            textSize = 14f
            setPadding(padH, padTop, padH, padBottom)
            setTextIsSelectable(false)
        }
        val inputLayout = TextInputLayout(activity).apply {
            hint = activity.getString(R.string.gate_text_challenge_hint)
            setPadding(padH, padBottom, padH, padBottom)
        }
        val noActionMode = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
            override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
            override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?): Boolean = false
            override fun onDestroyActionMode(mode: ActionMode?) {}
        }
        val editText = TextInputEditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            isLongClickable = false
            setTextIsSelectable(false)
            customSelectionActionModeCallback = noActionMode
            customInsertionActionModeCallback = noActionMode
        }
        inputLayout.addView(editText)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(phraseView)
            addView(inputLayout)
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.gate_text_challenge_title)
            .setMessage(R.string.gate_text_challenge_prompt)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val input = editText.text?.toString().orEmpty()
                if (lockPrefs.verifyChallengePhrase(input)) {
                    lockPrefs.unlockSession()
                    dialog.dismiss()
                    onGranted()
                } else {
                    inputLayout.error = activity.getString(R.string.gate_text_challenge_wrong)
                }
            }
        }
        dialog.showLifecycleSafe(activity)
    }

    companion object {
        const val GATE_ID = "text_challenge"
    }
}
