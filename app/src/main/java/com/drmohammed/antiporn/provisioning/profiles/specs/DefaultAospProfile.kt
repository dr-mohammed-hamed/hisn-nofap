package com.drmohammed.antiporn.provisioning.profiles.specs

import com.drmohammed.antiporn.provisioning.profiles.DeviceActivationProfile
import com.drmohammed.antiporn.provisioning.profiles.OemFamily
import com.drmohammed.antiporn.provisioning.profiles.ProfileMatchPriority
import com.drmohammed.antiporn.provisioning.profiles.ProfileRule

internal object DefaultAospProfile {
    val profile = DeviceActivationProfile(
        id = "aosp_default",
        oemFamily = OemFamily.AOSP_GENERIC,
        displayName = "Android (AOSP Standard)",
        evidenceNote = "Default fallback profile for Pixel, Motorola, Nokia, and unrecognized AOSP ROMs."
    )

    val rule = ProfileRule(
        id = "rule_aosp_default",
        priority = ProfileMatchPriority.AOSP_FALLBACK,
        matches = { true },
        buildProfile = { profile }
    )
}
