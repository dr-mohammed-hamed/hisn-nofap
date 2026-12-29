package com.drmohammed.antiporn.hiddenbrowser.registry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HiddenBrowserCuratedPolicySpecTest {

    @Test
    fun freshInstallConfig_isDisabledByDefault() {
        val cfg = HiddenBrowserCuratedPolicySpec.buildDefaultFreshInstallConfig()
        assertFalse(HiddenBrowserCuratedPolicySpec.AUTO_ENABLE_ON_FRESH_INSTALL)
        assertFalse(cfg.isEnabled)
    }

    @Test
    fun resolveEffectiveCuratedTargets_excludesSafeExemptAppsAndUninstalledApps() {
        val installed = setOf(
            "org.telegram.messenger",
            "com.twitter.android",
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.google.android.gm",
            "com.example.unlisted"
        )
        val result = HiddenBrowserCuratedPolicySpec.resolveEffectiveCuratedTargets(installed)
        assertEquals(
            setOf("org.telegram.messenger", "com.twitter.android"),
            result
        )
    }
}
