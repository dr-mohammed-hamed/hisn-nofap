package com.drmohammed.antiporn.provisioning.profiles.specs

import android.os.Build
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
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

internal object OplusProfiles {

    const val KEY_OPLUS_PROHIBIT_MONITOR = "safecenter_prohibit_monitor"
    const val KEY_LEGACY_GLOBAL_DISABLE_PERMISSION_MONITOR = "disable_permission_monitor"
    const val EXTRA_OPLUS_CATEGORY_HIGHLIGHTED = "oplus:preference_category_highlighted"
    const val KEY_ONEPLUS_LEGACY_WIRELESS = "op_wireless_adb_debugging"

    private val oplusPermissionGate = PreFlightGateSpec(
        id = PreFlightGateId.OPLUS_PERMISSION_MONITORING,
        oemPermissionType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING,
        detectability = GateDetectability.BEST_EFFORT_UNKNOWN,
        highlightKey = KEY_OPLUS_PROHIBIT_MONITOR,
        extraBooleanFlags = mapOf(EXTRA_OPLUS_CATEGORY_HIGHLIGHTED to true),
        supportsSettingsHighlight = true,
        observableGlobalKeys = listOf(KEY_LEGACY_GLOBAL_DISABLE_PERMISSION_MONITOR)
    )

    private val oplusModernProfile = DeviceActivationProfile(
        id = "oplus_coloros_7_to_16",
        oemFamily = OemFamily.OPLUS,
        displayName = "OPPO / Realme / OnePlus (Oplus ColorOS 7–16)",
        navigation = DevSettingNavigationSpec(
            wirelessDebuggingKeys = listOf("toggle_adb_wireless"),
            supportsQsTileWirelessShortcut = true,
            supportsHighlightNavigation = true,
            extraHighlightBooleans = mapOf(EXTRA_OPLUS_CATEGORY_HIGHLIGHTED to true)
        ),
        preFlightGates = listOf(oplusPermissionGate),
        evidenceNote = "Binary-verified across 9 dumps: ColorOS 7/11/12/13/14/15/16, Realme UI 4 (RMX3478), OxygenOS 15 (CPH2451)."
    )

    private val colorOs6Profile = oplusModernProfile.copy(
        id = "oplus_coloros_6",
        displayName = "OPPO ColorOS 6 (Android 9)",
        supportsWirelessAdb = false,
        pairingUxStrategy = PairingUxStrategy.USB_OR_PC_ONLY,
        navigation = oplusModernProfile.navigation.copy(
            supportsQsTileWirelessShortcut = false,
            supportsHighlightNavigation = false,
            extraHighlightBooleans = emptyMap()
        ),
        preFlightGates = listOf(
            oplusPermissionGate.copy(
                supportsSettingsHighlight = false,
                extraBooleanFlags = emptyMap()
            )
        ),
        evidenceNote = "Binary-verified on CPH1819 (ColorOS 6 / Settings 2.2.10): highlightPreferenceIfNeeded() is stubbed return-void."
    )

    private val realmeUnisocAospProfile = DefaultAospProfile.profile.copy(
        id = "realme_unisoc_aosp",
        oemFamily = OemFamily.AOSP_GENERIC,
        displayName = "Realme UI T/S/R/U (Unisoc AOSP)",
        evidenceNote = "Binary-verified on RMX3760 (re58c2 / ums9230): pure AOSP Settings without safecenter_prohibit_monitor."
    )

    private val onePlusPreMergeOos11Profile = DefaultAospProfile.profile.copy(
        id = "oneplus_premerge_oos11",
        oemFamily = OemFamily.AOSP_GENERIC,
        displayName = "OnePlus OxygenOS 11 (Pre-Merge)",
        navigation = DevSettingNavigationSpec(
            wirelessDebuggingKeys = listOf("toggle_adb_wireless", KEY_ONEPLUS_LEGACY_WIRELESS),
            supportsQsTileWirelessShortcut = false,
            supportsHighlightNavigation = true
        ),
        evidenceNote = "Binary-verified on OnePlus 7 EEA (OOS 11 / API 30): no permission-monitoring toggle and no QS_TILE_PREFERENCES filter."
    )

    val rules: List<ProfileRule> = listOf(
        ProfileRule(
            id = "rule_realme_unisoc_aosp",
            priority = ProfileMatchPriority.MODEL_OR_SOC_OVERRIDE,
            matches = { fp ->
                (fp.manufacturer.contains("realme") || fp.brand.contains("realme")) &&
                    !fp.hasOplusRomProp &&
                    fp.isUnisocSoc
            },
            buildProfile = { realmeUnisocAospProfile }
        ),
        ProfileRule(
            id = "rule_oneplus_premerge_oos11",
            priority = ProfileMatchPriority.ROM_VERSION,
            matches = { fp ->
                fp.romFamily == RomFamily.ONEPLUS_LEGACY_OXYGENOS ||
                    ((fp.manufacturer.contains("oneplus") || fp.brand.contains("oneplus")) &&
                        !fp.hasOplusRomProp &&
                        fp.sdkInt <= Build.VERSION_CODES.R)
            },
            buildProfile = { onePlusPreMergeOos11Profile }
        ),
        ProfileRule(
            id = "rule_oplus_coloros_6",
            priority = ProfileMatchPriority.ROM_VERSION,
            matches = { fp ->
                val isOplus = fp.romFamily in setOf(
                    RomFamily.OPLUS_COLOROS,
                    RomFamily.OPLUS_REALME_UI,
                    RomFamily.OPLUS_OXYGENOS
                )
                isOplus && (fp.sdkInt == Build.VERSION_CODES.P || fp.settingsVersionName.startsWith("2."))
            },
            buildProfile = { colorOs6Profile }
        ),
        ProfileRule(
            id = "rule_oplus_modern",
            priority = ProfileMatchPriority.ROM_FAMILY,
            matches = { fp ->
                fp.romFamily in setOf(
                    RomFamily.OPLUS_COLOROS,
                    RomFamily.OPLUS_REALME_UI,
                    RomFamily.OPLUS_OXYGENOS
                )
            },
            buildProfile = { oplusModernProfile }
        )
    )
}
