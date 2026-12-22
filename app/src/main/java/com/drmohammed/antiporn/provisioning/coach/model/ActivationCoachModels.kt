package com.drmohammed.antiporn.provisioning.coach.model

import androidx.annotation.StringRes
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode

/**
 * Coarse provisioning wizard step reported to the Activation Coach AI.
 * Safe non-PII enum values matching the Cloudflare Worker allowlist verbatim.
 */
enum class CoachWizardStep {
    WIFI_REQUIRED,
    DEV_OPTIONS_OFF,
    OEM_PREFLIGHT,
    WIRELESS_ADB_OFF,
    WAITING_PAIRING_PORT,
    READY_FOR_PAIRING_CODE,
    PROMOTING,
    CONNECT_RECOVERY,
    ERROR_ACCOUNTS,
    ERROR_SECONDARY_USERS,
    ERROR_OEM_PERMISSION,
    ERROR_GENERIC;

    @StringRes
    fun labelRes(): Int = when (this) {
        WIFI_REQUIRED -> R.string.coach_step_wifi
        DEV_OPTIONS_OFF -> R.string.coach_step_dev_options
        OEM_PREFLIGHT -> R.string.coach_step_preflight
        WIRELESS_ADB_OFF -> R.string.coach_step_wireless
        WAITING_PAIRING_PORT -> R.string.coach_step_waiting_port
        READY_FOR_PAIRING_CODE -> R.string.coach_step_ready_code
        PROMOTING -> R.string.coach_step_promoting
        CONNECT_RECOVERY -> R.string.coach_step_recovery
        ERROR_ACCOUNTS,
        ERROR_SECONDARY_USERS,
        ERROR_OEM_PERMISSION,
        ERROR_GENERIC -> R.string.coach_step_error
    }
}

/**
 * Normalized provisioning error taxonomy sent instead of raw exception messages (Zero-PII).
 */
enum class CoachErrorCode {
    NONE,
    ACCOUNTS_BLOCKING,
    SECONDARY_USERS,
    XIAOMI_SECURITY_SETTINGS,
    OPPO_PERMISSION_MONITOR,
    PAIRING_FAILED,
    CONNECT_TIMEOUT,
    ALREADY_OWNER,
    ALREADY_PROVISIONED
}

enum class CoachPanelMode {
    AI_HELP,
    PAIRING_KEYPAD
}

/**
 * Zero-agency safe navigation actions that the Activation Coach AI may suggest.
 * None of these invoke DevicePolicyManager or mutate protection policies.
 */
enum class CoachAction(
    val tagName: String,
    @param:StringRes val labelRes: Int
) {
    OPEN_DEV_OPTIONS(
        tagName = "COACH_OPEN_DEV_OPTIONS",
        labelRes = R.string.coach_action_open_dev_options
    ),
    OPEN_WIRELESS_DEBUGGING(
        tagName = "COACH_OPEN_WIRELESS_DEBUGGING",
        labelRes = R.string.coach_action_open_wireless
    ),
    OPEN_PERMISSION_MONITOR(
        tagName = "COACH_OPEN_PERMISSION_MONITOR",
        labelRes = R.string.coach_action_open_permission_monitor
    ),
    OPEN_ACCOUNTS(
        tagName = "COACH_OPEN_ACCOUNTS",
        labelRes = R.string.coach_action_open_accounts
    ),
    OPEN_APP_INFO(
        tagName = "COACH_OPEN_APP_INFO",
        labelRes = R.string.coach_action_open_app_info
    ),
    OPEN_LANGUAGE_SETTINGS(
        tagName = "COACH_OPEN_LANGUAGE_SETTINGS",
        labelRes = R.string.coach_action_open_language
    ),
    OPEN_SPLIT_SCREEN_GUIDE(
        tagName = "COACH_OPEN_SPLIT_SCREEN_GUIDE",
        labelRes = R.string.coach_action_open_split_guide
    ),
    OPEN_PAIRING_KEYPAD(
        tagName = "COACH_OPEN_PAIRING_KEYPAD",
        labelRes = R.string.coach_action_open_pairing_keypad
    );

    companion object {
        fun fromTagName(raw: String): CoachAction? {
            val normalized = raw.trim()
            return entries.firstOrNull { it.tagName == normalized }
        }
    }
}

data class CoachReply(
    val cleanText: String,
    val action: CoachAction?,
    val usedWebSearch: Boolean = false,
    val remainingToday: Int? = null
)

sealed interface CoachAiState {
    data object Idle : CoachAiState
    data object Capturing : CoachAiState
    data object Analyzing : CoachAiState
    data class Ready(val reply: CoachReply) : CoachAiState
    data class Error(
        @param:StringRes val messageRes: Int,
        val canRetry: Boolean = true,
        val fallbackToPicker: Boolean = false
    ) : CoachAiState
}

/**
 * Volatile in-memory state shared between ProvisioningWizardActivity,
 * AdbPairingNotificationService, and CoachPipController.
 */
data class ActivationCoachSessionState(
    val wizardStep: CoachWizardStep = CoachWizardStep.OEM_PREFLIGHT,
    val isWifiConnected: Boolean = false,
    val isDevOptionsEnabled: Boolean = false,
    val isWirelessAdbEnabled: Boolean = false,
    val pairingPort: Int = 0,
    val connectPort: Int = 0,
    val attemptToken: String = "",
    val flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
    val isPromoting: Boolean = false,
    val notifReadinessTag: String = "READY",
    val hasConflictingProfile: Boolean = false,
    val lastErrorCode: CoachErrorCode = CoachErrorCode.NONE,
    val retryCountOnStep: Int = 0,
    val isBubbleRunning: Boolean = false,
    val isUserDismissedBubble: Boolean = false,
    val isPipActive: Boolean = false,
    val isPipGuideEnabled: Boolean = true,
    val isMediaProjectionActive: Boolean = false,
    val hasShownCaptureReassurance: Boolean = false,
    val panelMode: CoachPanelMode = CoachPanelMode.AI_HELP,
    val aiState: CoachAiState = CoachAiState.Idle
) {
    val hasPairingPort: Boolean
        get() = pairingPort in 1..65535
}
