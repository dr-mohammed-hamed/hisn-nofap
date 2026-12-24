package com.drmohammed.antiporn.provisioning.profiles.specs

import android.os.Build
import com.drmohammed.antiporn.provisioning.profiles.DevSettingNavigationSpec
import com.drmohammed.antiporn.provisioning.profiles.DeviceActivationProfile
import com.drmohammed.antiporn.provisioning.profiles.GateDetectability
import com.drmohammed.antiporn.provisioning.profiles.OemFamily
import com.drmohammed.antiporn.provisioning.profiles.PairingUxStrategy
import com.drmohammed.antiporn.provisioning.profiles.PreFlightGateId
import com.drmohammed.antiporn.provisioning.profiles.PreFlightGateSpec
import com.drmohammed.antiporn.provisioning.profiles.ProfileMatchPriority
import com.drmohammed.antiporn.provisioning.profiles.ProfileRule
import com.drmohammed.antiporn.provisioning.profiles.RomFamily

internal object HonorHuaweiProfiles {

    /** Verified typo in Honor MagicOS 14 SettingsOversea.apk (missing trailing 'g'). */
    const val KEY_HONOR_WIRELESS_DEBUGGING = "adb_wireless_debuggin"
    const val KEY_ALLOW_CHARGING_ADB = "allow_charging_adb"
    const val KEY_ADB_INSTALL_NEED_CONFIRM = "adb_install_need_confirm"

    private val chargingAdbGate = PreFlightGateSpec(
        id = PreFlightGateId.HUAWEI_HONOR_CHARGING_ADB,
        oemPermissionType = null,
        detectability = GateDetectability.BEST_EFFORT_UNKNOWN,
        highlightKey = KEY_ALLOW_CHARGING_ADB,
        supportsSettingsHighlight = true
    )

    private val honorMagicOsProfile = DeviceActivationProfile(
        id = "honor_magicos",
        oemFamily = OemFamily.HONOR,
        displayName = "Honor MagicOS",
        supportsWirelessAdb = true,
        navigation = DevSettingNavigationSpec(
            wirelessDebuggingKeys = listOf(KEY_HONOR_WIRELESS_DEBUGGING, "toggle_adb_wireless"),
            supportsQsTileWirelessShortcut = false,
            supportsHighlightNavigation = true
        ),
        preFlightGates = listOf(chargingAdbGate),
        evidenceNote = "Binary-verified on Honor MagicOS 14 (rea / SettingsOversea.apk): wireless key is 'adb_wireless_debuggin' and DevelopmentTiles\$WirelessDebugging is absent."
    )

    private val huaweiEmuiProfile = DeviceActivationProfile(
        id = "huawei_emui_harmony",
        oemFamily = OemFamily.HUAWEI,
        displayName = "Huawei EMUI / HarmonyOS",
        supportsWirelessAdb = false,
        pairingUxStrategy = PairingUxStrategy.USB_OR_PC_ONLY,
        navigation = DevSettingNavigationSpec(
            wirelessDebuggingKeys = listOf("toggle_adb_wireless"),
            supportsQsTileWirelessShortcut = false,
            supportsHighlightNavigation = true
        ),
        preFlightGates = listOf(chargingAdbGate),
        evidenceNote = "Binary-verified on Huawei ohosqssi (EMUI 12 / targetSdk 29): no Wireless Debugging preference; use USB/PC with allow_charging_adb."
    )

    val rules: List<ProfileRule> = listOf(
        ProfileRule(
            id = "rule_honor_magicos",
            priority = ProfileMatchPriority.ROM_FAMILY,
            matches = { fp ->
                fp.romFamily == RomFamily.HONOR_MAGICOS ||
                    (fp.romFamily != RomFamily.HUAWEI_EMUI_HARMONY &&
                        (fp.manufacturer.contains("honor") || fp.brand.contains("honor")))
            },
            buildProfile = { honorMagicOsProfile }
        ),
        ProfileRule(
            id = "rule_huawei_emui_harmony",
            priority = ProfileMatchPriority.ROM_FAMILY,
            matches = { fp ->
                fp.romFamily == RomFamily.HUAWEI_EMUI_HARMONY ||
                    (fp.romFamily != RomFamily.HONOR_MAGICOS &&
                        (fp.manufacturer.contains("huawei") || fp.brand.contains("huawei")))
            },
            buildProfile = { fp ->
                if (fp.sdkInt >= Build.VERSION_CODES.R) {
                    huaweiEmuiProfile.copy(supportsWirelessAdb = true, pairingUxStrategy = PairingUxStrategy.NOTIFICATION_DIRECT_REPLY)
                } else {
                    huaweiEmuiProfile
                }
            }
        )
    )
}
