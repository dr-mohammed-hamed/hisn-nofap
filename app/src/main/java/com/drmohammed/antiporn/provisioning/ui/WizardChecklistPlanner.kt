package com.drmohammed.antiporn.provisioning.ui

import android.os.Build
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightInspection
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightStatus
import com.drmohammed.antiporn.provisioning.profiles.DeviceActivationProfile
import com.drmohammed.antiporn.provisioning.profiles.GateDetectability
import com.drmohammed.antiporn.provisioning.profiles.PairingUxStrategy

internal data class WizardChecklistInput(
    val profile: DeviceActivationProfile,
    val isWifiConnected: Boolean,
    val isDevOptionsEnabled: Boolean,
    val isWirelessDebuggingEnabled: Boolean,
    val isPairingPortFound: Boolean,
    val isNotificationReady: Boolean,
    val oemPreFlight: OemPreFlightInspection,
    val isOemUnknownAcknowledged: Boolean,
    val isAlternativeMethodsExpanded: Boolean,
    val isConnectRecovery: Boolean,
    val isFastPathReady: Boolean,
    val isPreFlightLoaded: Boolean = true,
    val sdkInt: Int = Build.VERSION.SDK_INT,
    val isDiscoveryDeniedOrUnavailable: Boolean = false,
    val isManualPortsExpanded: Boolean = false
)

internal data class WizardChecklistPlan(
    val showWifiCard: Boolean,
    val showNotificationHealthCard: Boolean,
    val showLegacyAccountsCard: Boolean,
    val showOemPreFlightCard: Boolean,
    val showOemManualAckButton: Boolean,
    val isPreFlightLoaded: Boolean,
    val showDevOptionsCard: Boolean,
    val showWirelessPairingCard: Boolean,
    val showProactiveSplitScreenHint: Boolean,
    val isSplitScreenPreferred: Boolean,
    val showAlternativeMethodsSection: Boolean,
    val autoExpandAlternativesForUsbOnly: Boolean,
    val completedStepCount: Int,
    val totalCoreStepCount: Int,
    val showCompletedSummaryChip: Boolean,
    val isAllCoreStepsComplete: Boolean,
    val isStep1Complete: Boolean = false,
    val showManualPairingInputsByDefault: Boolean = false,
    val emphasizeSplitScreenAsPrimary: Boolean = false
)

/**
 * Pure planner for the single-page auto-collapsing activation wizard.
 * Confirmed-complete steps collapse cleanly; UNKNOWN OEM gates never deadlock the user.
 */
internal object WizardChecklistPlanner {

    fun plan(input: WizardChecklistInput): WizardChecklistPlan {
        val profile = input.profile
        val supportsWireless = profile.supportsWirelessAdb && input.sdkInt >= Build.VERSION_CODES.R

        // 1. Wi-Fi gate (auto-hides once connected; irrelevant on USB-only / API < 30 devices)
        val showWifi = supportsWireless && !input.isWifiConnected

        // 2. Notification health gate (only when direct-reply notification UX is primary)
        val showNotifHealth = supportsWireless &&
            !input.isNotificationReady &&
            profile.pairingUxStrategy == PairingUxStrategy.NOTIFICATION_DIRECT_REPLY

        // 3. Legacy accounts card is always hidden on the modern zero-account pipeline
        val showLegacyAccounts = false

        // 4. OEM Pre-Flight gate (Samsung Auto Blocker, Xiaomi Security Settings, Oplus Permission Monitor)
        val preFlight = input.oemPreFlight
        val isSamsungAutoBlocker = preFlight.oemType == OemPermissionType.SAMSUNG_AUTO_BLOCKER
        val primaryGate = profile.primaryPermissionGate
        val isUnknownGate = preFlight.status == OemPreFlightStatus.UNKNOWN &&
            (!isSamsungAutoBlocker || primaryGate?.detectability == GateDetectability.BEST_EFFORT_UNKNOWN)

        val showOemPreFlight = input.isPreFlightLoaded && when (preFlight.status) {
            OemPreFlightStatus.NOT_APPLICABLE -> false
            OemPreFlightStatus.READY -> false
            OemPreFlightStatus.NEEDS_ACTION -> isSamsungAutoBlocker || input.isDevOptionsEnabled
            OemPreFlightStatus.UNKNOWN -> input.isDevOptionsEnabled &&
                !input.isOemUnknownAcknowledged &&
                isUnknownGate
        }
        val showOemManualAck = showOemPreFlight && isUnknownGate

        // 5. Developer Options + Wireless Debugging open card:
        // Auto-collapses only when Dev Options is ON AND Wireless Debugging (or discovered pairing port) is active.
        val wirelessStepDone = input.isDevOptionsEnabled &&
            (input.isWirelessDebuggingEnabled || input.isPairingPortFound)
        val showDevOptions = supportsWireless && !wirelessStepDone

        // 6. Pairing / Activation card stays visible whenever wireless ADB is supported
        val showWirelessPairing = supportsWireless

        // 7. Proactive split-screen hint for Vivo/iQOO (OriginOS dismisses pairing dialog on focus loss)
        val isSplitPreferred = supportsWireless &&
            profile.pairingUxStrategy == PairingUxStrategy.SPLIT_SCREEN_PREFERRED
        val showProactiveSplit = isSplitPreferred && !input.isConnectRecovery

        // 8. Alternative methods (OTG / WebADB / Legacy PureSite):
        // Collapsed by default; auto-expanded on USB-only / API < 30 devices or user toggle.
        val usbOnly = !supportsWireless || profile.pairingUxStrategy == PairingUxStrategy.USB_OR_PC_ONLY
        val showAlternatives = usbOnly || input.isAlternativeMethodsExpanded

        // 9. Progress summary counts (Wi-Fi + Dev/Wireless + optional observable/acknowledgeable OEM gate)
        var totalCore = if (supportsWireless) 2 else 1
        var completed = 0
        if (supportsWireless && input.isWifiConnected) completed++
        if (supportsWireless && wirelessStepDone) completed++
        val countsOemGate = supportsWireless &&
            input.isPreFlightLoaded &&
            preFlight.status != OemPreFlightStatus.NOT_APPLICABLE &&
            !(isSamsungAutoBlocker && preFlight.status == OemPreFlightStatus.UNKNOWN)
        if (countsOemGate) {
            totalCore++
            if (preFlight.status == OemPreFlightStatus.READY ||
                (preFlight.status == OemPreFlightStatus.UNKNOWN && input.isOemUnknownAcknowledged)
            ) {
                completed++
            }
        }

        val allCoreComplete = supportsWireless && completed >= totalCore
        val isXiaomiFamily = profile.oemFamily == com.drmohammed.antiporn.provisioning.profiles.OemFamily.XIAOMI
        val showManualByDefault = input.isPairingPortFound ||
            input.isConnectRecovery ||
            input.isDiscoveryDeniedOrUnavailable ||
            input.isManualPortsExpanded

        return WizardChecklistPlan(
            showWifiCard = showWifi,
            showNotificationHealthCard = showNotifHealth,
            showLegacyAccountsCard = showLegacyAccounts,
            showOemPreFlightCard = showOemPreFlight,
            showOemManualAckButton = showOemManualAck,
            isPreFlightLoaded = input.isPreFlightLoaded,
            showDevOptionsCard = showDevOptions,
            showWirelessPairingCard = showWirelessPairing,
            showProactiveSplitScreenHint = showProactiveSplit,
            isSplitScreenPreferred = isSplitPreferred,
            showAlternativeMethodsSection = showAlternatives,
            autoExpandAlternativesForUsbOnly = usbOnly,
            completedStepCount = completed,
            totalCoreStepCount = totalCore,
            // Hide the duplicate summary banner once all core steps are done because Stepper shows checkmark 1 -> 2.
            showCompletedSummaryChip = supportsWireless && completed > 0 && !allCoreComplete,
            isAllCoreStepsComplete = allCoreComplete,
            isStep1Complete = supportsWireless && wirelessStepDone,
            showManualPairingInputsByDefault = showManualByDefault,
            emphasizeSplitScreenAsPrimary = supportsWireless && (isSplitPreferred || isXiaomiFamily)
        )
    }
}
