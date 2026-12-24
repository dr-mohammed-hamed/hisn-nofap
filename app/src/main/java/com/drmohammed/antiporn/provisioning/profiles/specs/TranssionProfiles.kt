package com.drmohammed.antiporn.provisioning.profiles.specs

import com.drmohammed.antiporn.provisioning.profiles.DevSettingNavigationSpec
import com.drmohammed.antiporn.provisioning.profiles.DeviceActivationProfile
import com.drmohammed.antiporn.provisioning.profiles.OemFamily
import com.drmohammed.antiporn.provisioning.profiles.ProfileMatchPriority
import com.drmohammed.antiporn.provisioning.profiles.ProfileRule
import com.drmohammed.antiporn.provisioning.profiles.RomFamily

internal object TranssionProfiles {

    private val profile = DeviceActivationProfile(
        id = "transsion_hios_xos",
        oemFamily = OemFamily.TRANSSION,
        displayName = "Tecno / Infinix / itel (HiOS & XOS)",
        navigation = DevSettingNavigationSpec(
            wirelessDebuggingKeys = listOf("toggle_adb_wireless"),
            supportsQsTileWirelessShortcut = true,
            supportsHighlightNavigation = true
        ),
        preFlightGates = emptyList(),
        evidenceNote = "Binary-verified on Tecno LH8n (HiOS 14 / TranSettingsApk.apk): standard AOSP keys, no permission monitoring toggle."
    )

    val rules: List<ProfileRule> = listOf(
        ProfileRule(
            id = "rule_transsion",
            priority = ProfileMatchPriority.OEM_FAMILY,
            matches = { fp ->
                fp.romFamily == RomFamily.TRANSSION_HIOS_XOS ||
                    fp.manufacturer.contains("tecno") || fp.brand.contains("tecno") ||
                    fp.manufacturer.contains("infinix") || fp.brand.contains("infinix") ||
                    fp.manufacturer.contains("itel") || fp.brand.contains("itel")
            },
            buildProfile = { profile }
        )
    )
}
