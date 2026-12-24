package com.drmohammed.antiporn.provisioning.profiles.specs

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

internal object XiaomiProfiles {

    const val KEY_XIAOMI_ADB_INPUT = "adb_input"
    const val KEY_XIAOMI_ADB_INSTALL = "adb_install"

    private val xiaomiSecurityGate = PreFlightGateSpec(
        id = PreFlightGateId.XIAOMI_SECURITY_SETTINGS,
        oemPermissionType = OemPermissionType.XIAOMI_SECURITY_SETTINGS,
        detectability = GateDetectability.BEST_EFFORT_UNKNOWN,
        highlightKey = KEY_XIAOMI_ADB_INPUT,
        supportsSettingsHighlight = true
    )

    private val baseXiaomiProfile = DeviceActivationProfile(
        id = "xiaomi_miui_hyperos",
        oemFamily = OemFamily.XIAOMI,
        displayName = "Xiaomi / Redmi / POCO (MIUI & HyperOS)",
        navigation = DevSettingNavigationSpec(
            wirelessDebuggingKeys = listOf("toggle_adb_wireless"),
            supportsQsTileWirelessShortcut = true,
            supportsHighlightNavigation = true
        ),
        preFlightGates = listOf(xiaomiSecurityGate),
        tuning = PromotionTuningSpec(
            requiresXiaomiPostDoAppOps = true,
            requiresPreActivationDangerAckByDefault = true
        ),
        evidenceNote = "Binary-verified on MIUI 14 (marble), HyperOS 2 (aristotle), HyperOS 3 (byron): key is adb_input backed by persist.security.adbinput."
    )

    val rules: List<ProfileRule> = listOf(
        ProfileRule(
            id = "rule_xiaomi_hyperos",
            priority = ProfileMatchPriority.ROM_FAMILY,
            matches = { fp -> fp.romFamily == RomFamily.XIAOMI_HYPEROS },
            buildProfile = { fp ->
                baseXiaomiProfile.copy(
                    id = "xiaomi_hyperos_${fp.romMajorVersion ?: "x"}",
                    displayName = "Xiaomi HyperOS ${fp.romMajorVersion ?: ""}".trim()
                )
            }
        ),
        ProfileRule(
            id = "rule_xiaomi_miui",
            priority = ProfileMatchPriority.OEM_FAMILY,
            matches = { fp -> fp.romFamily == RomFamily.XIAOMI_MIUI || fp.hasMiuiOrHyperOsProp },
            buildProfile = { baseXiaomiProfile }
        )
    )
}
