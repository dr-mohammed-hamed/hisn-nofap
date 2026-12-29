package com.drmohammed.antiporn.hiddenbrowser.registry

import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig

/**
 * Single declarative policy spec for future curated Hidden Browser Shield rollouts.
 * Currently [AUTO_ENABLE_ON_FRESH_INSTALL] is intentionally false so safe apps
 * are never disrupted until explicitly curated and enabled.
 */
object HiddenBrowserCuratedPolicySpec {

    const val AUTO_ENABLE_ON_FRESH_INSTALL: Boolean = false

    /** Curated high-risk host apps slated for future opt-in or staged enablement. */
    val CURATED_HIGH_RISK_TARGETS: Set<String> = setOf(
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "com.twitter.android",
        "com.reddit.frontpage",
        "com.instagram.android",
        "com.facebook.katana"
    )

    /** Safe everyday apps explicitly excluded from curated auto-targeting. */
    val SAFE_EXEMPT_DEFAULTS: Set<String> = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "com.google.android.gm"
    )

    fun resolveEffectiveCuratedTargets(installedPackages: Set<String>): Set<String> {
        val normalizedInstalled = installedPackages.map { it.trim().lowercase() }.toSet()
        return (CURATED_HIGH_RISK_TARGETS - SAFE_EXEMPT_DEFAULTS)
            .filter { it in normalizedInstalled }
            .toSet()
    }

    fun buildDefaultFreshInstallConfig(): HiddenBrowserShieldConfig =
        HiddenBrowserShieldConfig(isEnabled = AUTO_ENABLE_ON_FRESH_INSTALL)
}
