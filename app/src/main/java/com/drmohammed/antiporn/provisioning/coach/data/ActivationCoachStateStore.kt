package com.drmohammed.antiporn.provisioning.coach.data

import android.content.Context
import android.content.SharedPreferences
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.provisioning.coach.model.ActivationCoachSessionState
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import com.drmohammed.antiporn.provisioning.coach.model.CoachErrorCode
import com.drmohammed.antiporn.provisioning.coach.model.CoachPanelMode
import com.drmohammed.antiporn.provisioning.coach.model.CoachWizardStep
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * In-memory reactive state store for the Floating Activation Coach.
 * Registered as a Koin `single` (no rigid static `getInstance()` singleton).
 * Keeps at most 2 conversation turns (4 messages) purely in RAM for session continuity.
 */
class ActivationCoachStateStore(
    context: Context? = null
) {

    private val prefs: SharedPreferences? =
        context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(loadInitialState(prefs))
    val state: StateFlow<ActivationCoachSessionState> = _state.asStateFlow()

    private val historyLock = Any()
    private val miniHistory = ArrayDeque<AssistantMessageEntity>(MAX_HISTORY_MESSAGES)

    fun updateWizardProgress(
        step: CoachWizardStep? = null,
        isWifiConnected: Boolean? = null,
        isDevOptionsEnabled: Boolean? = null,
        isWirelessAdbEnabled: Boolean? = null,
        notifReadinessTag: String? = null,
        hasConflictingProfile: Boolean? = null
    ) {
        var stepChanged = false
        var latestStep = CoachWizardStep.OEM_PREFLIGHT
        var latestRetry = 0
        _state.update { current ->
            val nextStep = step ?: current.wizardStep
            stepChanged = nextStep != current.wizardStep
            val nextRetry = if (stepChanged) 0 else current.retryCountOnStep
            latestStep = nextStep
            latestRetry = nextRetry
            current.copy(
                wizardStep = nextStep,
                isWifiConnected = isWifiConnected ?: current.isWifiConnected,
                isDevOptionsEnabled = isDevOptionsEnabled ?: current.isDevOptionsEnabled,
                isWirelessAdbEnabled = isWirelessAdbEnabled ?: current.isWirelessAdbEnabled,
                notifReadinessTag = notifReadinessTag ?: current.notifReadinessTag,
                hasConflictingProfile = hasConflictingProfile ?: current.hasConflictingProfile,
                retryCountOnStep = nextRetry
            )
        }
        if (stepChanged) {
            clearMiniHistory()
            persistStepAndRetry(latestStep, latestRetry)
        }
    }

    fun updateAdbPorts(
        pairingPort: Int,
        connectPort: Int,
        attemptToken: String,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
    ) {
        var stepChanged = false
        var latestStep = CoachWizardStep.OEM_PREFLIGHT
        var latestRetry = 0
        val safePairingPort = if (pairingPort in 1..65535) pairingPort else 0
        val safeConnectPort = if (connectPort in 1..65535) connectPort else 0
        _state.update { current ->
            val hasValidPairing = safePairingPort > 0
            val nextStep = when {
                current.isPromoting -> CoachWizardStep.PROMOTING
                hasValidPairing -> CoachWizardStep.READY_FOR_PAIRING_CODE
                safeConnectPort > 0 && current.wizardStep == CoachWizardStep.CONNECT_RECOVERY -> {
                    CoachWizardStep.CONNECT_RECOVERY
                }
                else -> current.wizardStep
            }
            val nextPanel = if (hasValidPairing && !current.hasPairingPort) {
                CoachPanelMode.PAIRING_KEYPAD
            } else {
                current.panelMode
            }
            stepChanged = nextStep != current.wizardStep
            val nextRetry = if (stepChanged) 0 else current.retryCountOnStep
            latestStep = nextStep
            latestRetry = nextRetry
            current.copy(
                pairingPort = safePairingPort,
                connectPort = safeConnectPort,
                attemptToken = attemptToken,
                flowMode = flowMode,
                wizardStep = nextStep,
                panelMode = nextPanel,
                retryCountOnStep = nextRetry
            )
        }
        if (stepChanged) {
            clearMiniHistory()
            persistStepAndRetry(latestStep, latestRetry)
        }
    }

    fun updateWirelessAdbEnabled(enabled: Boolean) {
        _state.update { current ->
            val nextStep = when {
                enabled && current.wizardStep == CoachWizardStep.WIRELESS_ADB_OFF -> {
                    CoachWizardStep.WAITING_PAIRING_PORT
                }
                !enabled && current.wizardStep == CoachWizardStep.WAITING_PAIRING_PORT -> {
                    CoachWizardStep.WIRELESS_ADB_OFF
                }
                else -> current.wizardStep
            }
            current.copy(
                isWirelessAdbEnabled = enabled,
                wizardStep = nextStep
            )
        }
    }

    fun updatePromotionState(isPromoting: Boolean) {
        _state.update { current ->
            val nextStep = when {
                isPromoting -> CoachWizardStep.PROMOTING
                current.wizardStep == CoachWizardStep.PROMOTING && current.hasPairingPort -> {
                    CoachWizardStep.READY_FOR_PAIRING_CODE
                }
                else -> current.wizardStep
            }
            current.copy(
                isPromoting = isPromoting,
                wizardStep = nextStep
            )
        }
    }

    fun recordError(errorCode: CoachErrorCode) {
        var stepChanged = false
        var latestStep = CoachWizardStep.OEM_PREFLIGHT
        var latestRetry = 0
        val mappedStep = when (errorCode) {
            CoachErrorCode.NONE -> null
            CoachErrorCode.ACCOUNTS_BLOCKING -> CoachWizardStep.ERROR_ACCOUNTS
            CoachErrorCode.SECONDARY_USERS -> CoachWizardStep.ERROR_SECONDARY_USERS
            CoachErrorCode.XIAOMI_SECURITY_SETTINGS,
            CoachErrorCode.OPPO_PERMISSION_MONITOR -> CoachWizardStep.ERROR_OEM_PERMISSION
            CoachErrorCode.PAIRING_FAILED,
            CoachErrorCode.CONNECT_TIMEOUT,
            CoachErrorCode.ALREADY_OWNER,
            CoachErrorCode.ALREADY_PROVISIONED -> CoachWizardStep.ERROR_GENERIC
        }
        _state.update { current ->
            val nextStep = mappedStep ?: current.wizardStep
            stepChanged = nextStep != current.wizardStep
            val nextRetry = if (stepChanged) 0 else current.retryCountOnStep
            latestStep = nextStep
            latestRetry = nextRetry
            current.copy(
                lastErrorCode = errorCode,
                wizardStep = nextStep,
                retryCountOnStep = nextRetry
            )
        }
        if (stepChanged) {
            clearMiniHistory()
            persistStepAndRetry(latestStep, latestRetry)
        }
    }

    fun setBubbleRunning(running: Boolean) {
        _state.update { it.copy(isBubbleRunning = running) }
    }

    fun setUserDismissedBubble(dismissed: Boolean) {
        _state.update { it.copy(isUserDismissedBubble = dismissed) }
        prefs?.edit()?.putBoolean(KEY_USER_DISMISSED, dismissed)?.apply()
    }

    fun setPipActive(active: Boolean) {
        _state.update { it.copy(isPipActive = active) }
    }

    fun setPipGuideEnabled(enabled: Boolean) {
        _state.update { it.copy(isPipGuideEnabled = enabled) }
        prefs?.edit()?.putBoolean(KEY_PIP_GUIDE_ENABLED, enabled)?.apply()
    }

    fun setMediaProjectionActive(active: Boolean) {
        _state.update { it.copy(isMediaProjectionActive = active) }
    }

    fun markCaptureReassuranceShown() {
        _state.update { it.copy(hasShownCaptureReassurance = true) }
        prefs?.edit()?.putBoolean(KEY_REASSURANCE_SHOWN, true)?.apply()
    }

    fun setPanelMode(mode: CoachPanelMode) {
        _state.update { it.copy(panelMode = mode) }
    }

    fun setAiState(aiState: CoachAiState) {
        _state.update { it.copy(aiState = aiState) }
    }

    fun resetAiStateIfCapturing() {
        _state.update { current ->
            if (current.aiState is CoachAiState.Capturing) {
                current.copy(aiState = CoachAiState.Idle)
            } else {
                current
            }
        }
    }

    fun incrementRetryCountOnStep() {
        var latestStep = CoachWizardStep.OEM_PREFLIGHT
        var latestRetry = 0
        _state.update { current ->
            val nextRetry = (current.retryCountOnStep + 1).coerceAtMost(MAX_RETRY_COUNT)
            latestStep = current.wizardStep
            latestRetry = nextRetry
            current.copy(retryCountOnStep = nextRetry)
        }
        persistStepAndRetry(latestStep, latestRetry)
    }

    fun resetOnActivationSuccess() {
        synchronized(historyLock) {
            _state.value = ActivationCoachSessionState()
            miniHistory.clear()
        }
        prefs?.edit()
            ?.remove(KEY_USER_DISMISSED)
            ?.remove(KEY_PIP_GUIDE_ENABLED)
            ?.remove(KEY_REASSURANCE_SHOWN)
            ?.remove(KEY_LAST_STEP)
            ?.remove(KEY_RETRY_COUNT)
            ?.apply()
    }

    private fun persistStepAndRetry(step: CoachWizardStep, retryCount: Int) {
        prefs?.edit()
            ?.putString(KEY_LAST_STEP, step.name)
            ?.putInt(KEY_RETRY_COUNT, retryCount)
            ?.apply()
    }

    fun getMiniHistory(): List<AssistantMessageEntity> = synchronized(historyLock) {
        miniHistory.toList()
    }

    fun appendTurn(userText: String, assistantText: String) {
        val now = System.currentTimeMillis()
        synchronized(historyLock) {
            miniHistory.addLast(
                AssistantMessageEntity(
                    sessionId = COACH_SESSION_ID,
                    role = AssistantMessageEntity.ROLE_USER,
                    content = userText.take(MAX_HISTORY_ENTRY_CHARS),
                    createdAtMs = now
                )
            )
            miniHistory.addLast(
                AssistantMessageEntity(
                    sessionId = COACH_SESSION_ID,
                    role = AssistantMessageEntity.ROLE_ASSISTANT,
                    content = assistantText.take(MAX_HISTORY_ENTRY_CHARS),
                    createdAtMs = now
                )
            )
            while (miniHistory.size > MAX_HISTORY_MESSAGES) {
                miniHistory.removeFirst()
            }
        }
    }

    fun clearMiniHistory() = synchronized(historyLock) {
        miniHistory.clear()
    }

    companion object {
        const val COACH_SESSION_ID = "coach-session"
        private const val MAX_HISTORY_MESSAGES = 4
        private const val MAX_HISTORY_ENTRY_CHARS = 500
        private const val MAX_RETRY_COUNT = 10
        const val PREFS_NAME = "activation_coach_state"
        private const val KEY_USER_DISMISSED = "user_dismissed_bubble"
        private const val KEY_PIP_GUIDE_ENABLED = "pip_guide_enabled"
        private const val KEY_REASSURANCE_SHOWN = "capture_reassurance_shown"
        private const val KEY_LAST_STEP = "last_wizard_step"
        private const val KEY_RETRY_COUNT = "retry_count_on_step"

        private fun loadInitialState(prefs: SharedPreferences?): ActivationCoachSessionState {
            if (prefs == null) return ActivationCoachSessionState()
            val dismissed = prefs.getBoolean(KEY_USER_DISMISSED, false)
            val pipGuideEnabled = prefs.getBoolean(KEY_PIP_GUIDE_ENABLED, true)
            val reassurance = prefs.getBoolean(KEY_REASSURANCE_SHOWN, false)
            val stepName = prefs.getString(KEY_LAST_STEP, null)
            val step = CoachWizardStep.entries.firstOrNull { it.name == stepName }
                ?: CoachWizardStep.OEM_PREFLIGHT
            val retry = prefs.getInt(KEY_RETRY_COUNT, 0).coerceIn(0, MAX_RETRY_COUNT)
            return ActivationCoachSessionState(
                wizardStep = step,
                retryCountOnStep = retry,
                isUserDismissedBubble = dismissed,
                isPipGuideEnabled = pipGuideEnabled,
                hasShownCaptureReassurance = reassurance
            )
        }
    }
}
