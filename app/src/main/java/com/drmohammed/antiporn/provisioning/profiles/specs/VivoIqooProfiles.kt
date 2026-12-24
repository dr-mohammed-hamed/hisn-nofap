package com.drmohammed.antiporn.provisioning.profiles.specs

import com.drmohammed.antiporn.provisioning.profiles.DevSettingNavigationSpec
import com.drmohammed.antiporn.provisioning.profiles.DeviceActivationProfile
import com.drmohammed.antiporn.provisioning.profiles.OemFamily
import com.drmohammed.antiporn.provisioning.profiles.PairingUxStrategy
import com.drmohammed.antiporn.provisioning.profiles.ProfileMatchPriority
import com.drmohammed.antiporn.provisioning.profiles.ProfileRule
import com.drmohammed.antiporn.provisioning.profiles.RomFamily

internal object VivoIqooProfiles {

    private val profile = DeviceActivationProfile(
        id = "vivo_iqoo_funtouch_origin",
        oemFamily = OemFamily.VIVO_IQOO,
        displayName = "Vivo / iQOO (Funtouch OS & OriginOS)",
        pairingUxStrategy = PairingUxStrategy.SPLIT_SCREEN_PREFERRED,
        navigation = DevSettingNavigationSpec(
            wirelessDebuggingKeys = listOf("toggle_adb_wireless"),
            supportsQsTileWirelessShortcut = true,
            supportsHighlightNavigation = true
        ),
        preFlightGates = emptyList(),
        evidenceNote = "Binary-verified on iQOO i2220 (Funtouch OS 14): pure AOSP ADB keys, no permission monitoring toggle; split-screen recommended because dismissing pairing dialog cancels code/port on OriginOS."
    )

    val rules: List<ProfileRule> = listOf(
        ProfileRule(
            id = "rule_vivo_iqoo",
            priority = ProfileMatchPriority.OEM_FAMILY,
            matches = { fp ->
                fp.romFamily == RomFamily.VIVO_FUNTOUCH_ORIGIN ||
                    fp.manufacturer.contains("vivo") || fp.brand.contains("vivo") ||
                    fp.manufacturer.contains("iqoo") || fp.brand.contains("iqoo")
            },
            buildProfile = { profile }
        )
    )
}
