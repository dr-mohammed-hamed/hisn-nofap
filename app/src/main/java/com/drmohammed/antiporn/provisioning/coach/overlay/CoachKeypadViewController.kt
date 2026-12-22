package com.drmohammed.antiporn.provisioning.coach.overlay

import android.content.Context
import android.content.Intent
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.ActivationCoachSessionState
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import com.google.android.material.button.MaterialButton
import timber.log.Timber

/**
 * Binds the non-focusable 3×4 pairing code keypad inside the expanded coach overlay.
 * Uses plain [TextView] digit slots and non-focusable [MaterialButton] keys so the
 * Android "Pair with pairing code" dialog behind the overlay never loses focus.
 */
class CoachKeypadViewController(
    private val context: Context,
    root: View,
    private val stateStore: ActivationCoachStateStore?,
    private val onInteraction: () -> Unit,
    private val onOpenAiHelp: () -> Unit
) {

    private val logic = CoachKeypadLogic()
    private val tvStatus: TextView = root.findViewById(R.id.tvKeypadStatus)
    private val digitViews: List<TextView> = listOf(
        root.findViewById(R.id.tvDigit0),
        root.findViewById(R.id.tvDigit1),
        root.findViewById(R.id.tvDigit2),
        root.findViewById(R.id.tvDigit3),
        root.findViewById(R.id.tvDigit4),
        root.findViewById(R.id.tvDigit5)
    )
    private val btnSubmit: MaterialButton = root.findViewById(R.id.btnKeySubmit)
    private val btnBackspace: MaterialButton = root.findViewById(R.id.btnKeyBackspace)
    private val btnStuckAi: MaterialButton = root.findViewById(R.id.btnKeypadStuckAi)

    private var lastPairingPort: Int = 0
    private var lastWasPromoting: Boolean = false
    private val submitTimeoutRunnable = Runnable {
        if (stateStore?.state?.value?.isPromoting != true) {
            renderFromLatestState()
        }
    }

    init {
        val digitButtonIds = listOf(
            R.id.btnKey0 to '0',
            R.id.btnKey1 to '1',
            R.id.btnKey2 to '2',
            R.id.btnKey3 to '3',
            R.id.btnKey4 to '4',
            R.id.btnKey5 to '5',
            R.id.btnKey6 to '6',
            R.id.btnKey7 to '7',
            R.id.btnKey8 to '8',
            R.id.btnKey9 to '9'
        )
        digitButtonIds.forEach { (id, digit) ->
            root.findViewById<MaterialButton>(id)?.setOnClickListener { btn ->
                onInteraction()
                btn.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                if (logic.appendDigit(digit)) {
                    renderFromLatestState()
                }
            }
        }

        btnBackspace.setOnClickListener { btn ->
            onInteraction()
            btn.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            if (logic.backspace()) {
                renderFromLatestState()
            }
        }

        btnSubmit.setOnClickListener { btn ->
            onInteraction()
            btn.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            submitCode()
        }

        btnStuckAi.setOnClickListener {
            onInteraction()
            onOpenAiHelp()
        }
    }

    fun render(state: ActivationCoachSessionState) {
        if (state.isPromoting) {
            btnSubmit.removeCallbacks(submitTimeoutRunnable)
        }
        val portChanged = state.pairingPort != lastPairingPort
        val promotionFinishedWithoutPort = lastWasPromoting && !state.isPromoting && !state.hasPairingPort
        if (portChanged || promotionFinishedWithoutPort) {
            logic.clear()
        }
        lastPairingPort = state.pairingPort
        lastWasPromoting = state.isPromoting

        tvStatus.setText(
            when {
                state.isPromoting -> R.string.coach_keypad_promoting
                state.hasPairingPort -> R.string.coach_keypad_ready_port
                else -> R.string.coach_keypad_title
            }
        )

        digitViews.forEachIndexed { index, view ->
            view.text = logic.digitAt(index)
        }

        btnSubmit.isEnabled = logic.canSubmit(state.pairingPort, state.isPromoting)
        btnBackspace.isEnabled = !state.isPromoting && logic.length() > 0
    }

    fun clear() {
        btnSubmit.removeCallbacks(submitTimeoutRunnable)
        logic.clear()
        renderFromLatestState()
    }

    fun destroy() {
        btnSubmit.removeCallbacks(submitTimeoutRunnable)
    }

    private fun renderFromLatestState() {
        val state = stateStore?.state?.value ?: ActivationCoachSessionState()
        render(state)
    }

    private fun submitCode() {
        val state = stateStore?.state?.value ?: return
        if (!logic.canSubmit(state.pairingPort, state.isPromoting)) return
        val code = logic.digits()
        val appCtx = context.applicationContext ?: context
        val intent = Intent(appCtx, AdbPairingNotificationService::class.java).apply {
            action = AdbPairingNotificationService.submitActionForMode(state.flowMode)
            putExtra(PairingCodeReceiver.EXTRA_PAIRING_CODE, code)
            putExtra(AdbPairingNotificationService.EXTRA_PAIRING_PORT, state.pairingPort)
            putExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, state.connectPort)
            putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, state.flowMode.name)
            putExtra(WirelessAdbFlowMode.EXTRA_ATTEMPT_TOKEN, state.attemptToken)
        }
        btnSubmit.isEnabled = false
        btnSubmit.removeCallbacks(submitTimeoutRunnable)
        btnSubmit.postDelayed(submitTimeoutRunnable, SUBMIT_TIMEOUT_MS)
        try {
            if (AdbPairingNotificationService.isServiceActive()) {
                appCtx.startService(intent)
            } else {
                ContextCompat.startForegroundService(appCtx, intent)
            }
            Timber.tag(TAG).i("Submitted pairing code from coach keypad (pairPort=${state.pairingPort})")
        } catch (e: Exception) {
            btnSubmit.removeCallbacks(submitTimeoutRunnable)
            Timber.tag(TAG).e(e, "Failed sending pairing code from coach keypad")
            renderFromLatestState()
        }
    }

    companion object {
        private const val TAG = "Hisn_CoachKeypad"
        private const val SUBMIT_TIMEOUT_MS = 2_500L
    }
}
