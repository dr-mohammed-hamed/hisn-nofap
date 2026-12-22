package com.drmohammed.antiporn.provisioning.coach.ui

import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.coach.capture.CoachCaptureRouter
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import com.drmohammed.antiporn.provisioning.coach.model.CoachPanelMode
import com.drmohammed.antiporn.provisioning.coach.overlay.ActivationCoachOverlayService
import com.drmohammed.antiporn.provisioning.coach.overlay.CoachActionExecutor
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Compact in-wizard reply bottom sheet shown when the user taps "Ask AI"
 * from an error dialog or snackbar (works even when the floating bubble is off).
 */
internal class CoachReplySheetController(
    private val activity: AppCompatActivity,
    private val stateStore: ActivationCoachStateStore,
    private val onNeedOverlayOptIn: () -> Unit = {}
) {
    private var dialog: BottomSheetDialog? = null
    private var observerJob: Job? = null

    fun show() {
        if (activity.isFinishing || activity.isDestroyed) return
        dismiss()

        val v = LayoutInflater.from(activity).inflate(R.layout.sheet_coach_reply, null)
        val progress = v.findViewById<View>(R.id.layoutSheetCoachProgress)
        val statusTv = v.findViewById<TextView>(R.id.tvSheetCoachStatus)
        val scrollReply = v.findViewById<View>(R.id.scrollSheetCoachReply)
        val replyTv = v.findViewById<TextView>(R.id.tvSheetCoachReply)
        val webBadge = v.findViewById<View>(R.id.tvSheetCoachWebBadge)
        val btnAction = v.findViewById<MaterialButton>(R.id.btnSheetCoachAction)

        val sheet = BottomSheetDialog(activity).apply { setContentView(v) }
        sheet.setOnDismissListener {
            observerJob?.cancel()
            observerJob = null
            if (dialog === sheet) dialog = null
        }
        v.findViewById<MaterialButton>(R.id.btnSheetCoachClose)?.setOnClickListener { sheet.dismiss() }
        v.findViewById<MaterialButton>(R.id.btnSheetCoachPickImage)?.setOnClickListener {
            if (!CoachCaptureRouter.launchPhotoPicker(activity)) {
                Toast.makeText(activity, R.string.coach_error_capture_failed, Toast.LENGTH_SHORT).show()
            }
        }
        dialog = sheet
        sheet.show()

        observerJob = activity.lifecycleScope.launch {
            stateStore.state.collectLatest { session ->
                render(sheet, session.aiState, progress, statusTv, scrollReply, replyTv, webBadge, btnAction)
            }
        }
    }

    fun dismiss() {
        observerJob?.cancel()
        observerJob = null
        dialog?.let {
            if (it.isShowing) {
                runCatching { it.dismiss() }
                    .onFailure { err -> Timber.tag("Hisn_CoachReplySheet").w(err, "Failed dismissing coach reply sheet") }
            }
        }
        dialog = null
    }

    private fun render(
        sheet: BottomSheetDialog,
        ai: CoachAiState,
        progress: View?,
        statusTv: TextView?,
        scrollReply: View?,
        replyTv: TextView?,
        webBadge: View?,
        btnAction: MaterialButton?
    ) {
        when (ai) {
            is CoachAiState.Idle, is CoachAiState.Capturing, is CoachAiState.Analyzing -> {
                progress?.visibility = View.VISIBLE
                statusTv?.setText(
                    if (ai is CoachAiState.Capturing) R.string.coach_status_capturing
                    else R.string.coach_status_analyzing
                )
                scrollReply?.visibility = View.GONE
                webBadge?.visibility = View.GONE
                btnAction?.visibility = View.GONE
                btnAction?.setOnClickListener(null)
            }
            is CoachAiState.Ready -> {
                progress?.visibility = View.GONE
                scrollReply?.visibility = View.VISIBLE
                replyTv?.text = ai.reply.cleanText
                webBadge?.visibility = if (ai.reply.usedWebSearch) View.VISIBLE else View.GONE
                val action = ai.reply.action
                btnAction?.visibility = if (action != null) View.VISIBLE else View.GONE
                if (action != null && btnAction != null) {
                    btnAction.setText(action.labelRes)
                    btnAction.setOnClickListener {
                        sheet.dismiss()
                        CoachActionExecutor.execute(activity, action) {
                            stateStore.setPanelMode(CoachPanelMode.PAIRING_KEYPAD)
                            if (Settings.canDrawOverlays(activity)) {
                                stateStore.setUserDismissedBubble(false)
                                ActivationCoachOverlayService.start(activity)
                            } else {
                                onNeedOverlayOptIn()
                            }
                        }
                    }
                } else {
                    btnAction?.setOnClickListener(null)
                }
            }
            is CoachAiState.Error -> {
                progress?.visibility = View.GONE
                scrollReply?.visibility = View.VISIBLE
                replyTv?.setText(ai.messageRes)
                webBadge?.visibility = View.GONE
                btnAction?.visibility = View.GONE
                btnAction?.setOnClickListener(null)
            }
        }
    }
}
