package com.drmohammed.antiporn.provisioning.profiles.specs

import android.os.Build
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.profiles.DevSettingNavigationSpec
import com.drmohammed.antiporn.provisioning.profiles.DeviceActivationProfile
import com.drmohammed.antiporn.provisioning.profiles.GateDetectability
import com.drmohammed.antiporn.provisioning.profiles.OemFamily
import com.drmohammed.antiporn.provisioning.profiles.PreFlightGateId
import com.drmohammed.antiporn.provisioning.profiles.PreFlightGateSpec
import com.drmohammed.antiporn.provisioning.profiles.ProfileMatchPriority
import com.drmohammed.antiporn.provisioning.profiles.ProfileRule
import com.drmohammed.antiporn.provisioning.profiles.PromotionTuningSpec
import com.drmohammed.antiporn.provisioning.profiles.RomFamily

internal object SamsungProfiles {

    const val SECURE_KEY_RAMPART_MAIN_SWITCH = "rampart_main_switch_enabled"
    const val SECURE_KEY_RAMPART_BLOCKED_ADB_CMD = "rampart_blocked_adb_cmd"

    private val autoBlockerGate = PreFlightGateSpec(
        id = PreFlightGateId.SAMSUNG_AUTO_BLOCKER,
        oemPermissionType = OemPermissionType.SAMSUNG_AUTO_BLOCKER,
        detectability = GateDetectability.CONFIRMED_OBSERVABLE,
        highlightKey = null,
        supportsSettingsHighlight = false,
        observableSecureKeys = listOf(
            SECURE_KEY_RAMPART_BLOCKED_ADB_CMD,
            SECURE_KEY_RAMPART_MAIN_SWITCH
        )
    )

    private val samsungBaseProfile = DeviceActivationProfile(
        id = "samsung_oneui_legacy",
        oemFamily = OemFamily.SAMSUNG,
        displayName = "Samsung One UI",
        navigation = DevSettingNavigationSpec(
            wirelessDebuggingKeys = listOf("toggle_adb_wireless"),
            supportsQsTileWirelessShortcut = true,
            supportsHighlightNavigation = true
        ),
        tuning = PromotionTuningSpec(
            requiresPreActivationDangerAckByDefault = true
        ),
        evidenceNote = "Samsung One UI base profile (Secure Folder / Knox danger acknowledgement)."
    )

    val rules: List<ProfileRule> = listOf(
        ProfileRule(
            id = "rule_samsung_oneui_6_plus",
            priority = ProfileMatchPriority.ROM_VERSION,
            matches = { fp ->
                val isSamsung = fp.romFamily == RomFamily.SAMSUNG_ONE_UI || fp.manufacturer.contains("samsung")
                val isOneUi6Plus = (fp.romMajorVersion ?: 0) >= 6 || fp.sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                isSamsung && isOneUi6Plus
            },
            buildProfile = { fp ->
                samsungBaseProfile.copy(
                    id = "samsung_oneui_${fp.romMajorVersion ?: "6plus"}",
                    displayName = "Samsung One UI ${fp.romMajorVersion ?: "6+"}",
                    preFlightGates = listOf(autoBlockerGate),
                    evidenceNote = "Binary-verified on Galaxy A15 One UI 7 (SecSettings.apk): Settings.Secure rampart_blocked_adb_cmd & rampart_main_switch_enabled lock Wireless Debugging."
                )
            }
        ),
        ProfileRule(
            id = "rule_samsung_base",
            priority = ProfileMatchPriority.OEM_FAMILY,
            matches = { fp -> fp.romFamily == RomFamily.SAMSUNG_ONE_UI || fp.manufacturer.contains("samsung") },
            buildProfile = { samsungBaseProfile }
        )
    )
}
