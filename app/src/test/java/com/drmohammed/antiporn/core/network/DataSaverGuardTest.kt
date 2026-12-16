package com.drmohammed.antiporn.core.network

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.model.ActiveFortressSession
import com.drmohammed.antiporn.fortress.model.EffectiveRestrictionProfile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DataSaverGuardTest {

    @After
    fun tearDown() {
        DataSaverGuard.resetForTesting()
    }

    private fun inactiveProfile() = EffectiveRestrictionProfile(
        isBlockActive = false,
        shouldCutInternet = false,
        effectiveAllowedUserApps = emptySet(),
        effectiveVpnBypassPackages = emptySet(),
        isNightCurfewActive = false,
        activeFortress = null,
        signature = "none"
    )

    @Test
    fun allowAutoFallbackWhenOnlyGeneralFilteringActive() {
        val policy = DevicePolicyBundle(
            customBlockedUrls = emptySet(),
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_OFF
        )
        val decision = DataSaverGuard.evaluateAutoFallbackPermission(policy, inactiveProfile())
        assertEquals(DataSaverGuard.AutoFallbackDecision.ALLOW_STANDALONE_PRIVATE_DNS, decision)
    }

    @Test
    fun forbidAutoFallbackWhenNightCurfewActive() {
        val policy = DevicePolicyBundle(
            customBlockedUrls = emptySet(),
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_OFF
        )
        val profile = inactiveProfile().copy(
            isBlockActive = true,
            isNightCurfewActive = true
        )
        val decision = DataSaverGuard.evaluateAutoFallbackPermission(policy, profile)
        assertEquals(DataSaverGuard.AutoFallbackDecision.FORBIDDEN_STRICT_CURFEW_OR_FORTRESS, decision)
    }

    @Test
    fun forbidAutoFallbackWhenFortressActive() {
        val policy = DevicePolicyBundle(
            customBlockedUrls = emptySet(),
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_OFF
        )
        val fortress = ActiveFortressSession(
            fortressId = "custom_1",
            fortressName = "Focus",
            isEmergency = false,
            durationMinutes = 60,
            startElapsedMs = 0L,
            endElapsedMs = 3_600_000L,
            endWallMs = 3_600_000L,
            remainingMs = 3_600_000L
        )
        val profile = inactiveProfile().copy(
            isBlockActive = true,
            activeFortress = fortress
        )
        val decision = DataSaverGuard.evaluateAutoFallbackPermission(policy, profile)
        assertEquals(DataSaverGuard.AutoFallbackDecision.FORBIDDEN_STRICT_CURFEW_OR_FORTRESS, decision)
    }

    @Test
    fun forbidAutoFallbackWhenCustomBlockedUrlsPresent() {
        val policy = DevicePolicyBundle(
            customBlockedUrls = setOf("example.com"),
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_OFF
        )
        val decision = DataSaverGuard.evaluateAutoFallbackPermission(policy, inactiveProfile())
        assertEquals(DataSaverGuard.AutoFallbackDecision.FORBIDDEN_CUSTOM_WEBSITE_RULES, decision)
    }

    @Test
    fun forbidAutoFallbackWhenWebsiteWhitelistModeActive() {
        val policy = DevicePolicyBundle(
            customBlockedUrls = emptySet(),
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY
        )
        val decision = DataSaverGuard.evaluateAutoFallbackPermission(policy, inactiveProfile())
        assertEquals(DataSaverGuard.AutoFallbackDecision.FORBIDDEN_CUSTOM_WEBSITE_RULES, decision)
    }

    @Test
    fun forbidAutoFallbackWhenLocalVpnOnlyFilteringRulesActive() {
        val fullSystemPolicy = DevicePolicyBundle(isFullSystemFilteringEnabled = true)
        assertEquals(
            DataSaverGuard.AutoFallbackDecision.FORBIDDEN_CUSTOM_WEBSITE_RULES,
            DataSaverGuard.evaluateAutoFallbackPermission(fullSystemPolicy, inactiveProfile())
        )

        val telegramPolicy = DevicePolicyBundle(isTelegramWebBlocked = true)
        assertEquals(
            DataSaverGuard.AutoFallbackDecision.FORBIDDEN_CUSTOM_WEBSITE_RULES,
            DataSaverGuard.evaluateAutoFallbackPermission(telegramPolicy, inactiveProfile())
        )

        val youtubePolicy = DevicePolicyBundle(isYouTubeRestrictedModeEnabled = true)
        assertEquals(
            DataSaverGuard.AutoFallbackDecision.FORBIDDEN_CUSTOM_WEBSITE_RULES,
            DataSaverGuard.evaluateAutoFallbackPermission(youtubePolicy, inactiveProfile())
        )

        val adBlockPolicy = DevicePolicyBundle(
            isFullSystemFilteringEnabled = true,
            isAdBlockingEnabled = true,
            dnsHost = "family.cloudflare-dns.com"
        )
        assertEquals(
            DataSaverGuard.AutoFallbackDecision.FORBIDDEN_CUSTOM_WEBSITE_RULES,
            DataSaverGuard.evaluateAutoFallbackPermission(adBlockPolicy, inactiveProfile())
        )

        val adBlockWithoutFullSystem = DevicePolicyBundle(
            isFullSystemFilteringEnabled = false,
            isAdBlockingEnabled = true,
            dnsHost = "family.cloudflare-dns.com"
        )
        assertEquals(
            DataSaverGuard.AutoFallbackDecision.ALLOW_STANDALONE_PRIVATE_DNS,
            DataSaverGuard.evaluateAutoFallbackPermission(adBlockWithoutFullSystem, inactiveProfile())
        )
    }

    @Test
    fun detectsEaccesAndPermissionDeniedOnly() {
        assertTrue(DataSaverGuard.isSocketEaccesError("SocketException: Binding socket to network 100 failed: EACCES"))
        assertTrue(DataSaverGuard.isSocketEaccesError("java.net.SocketException: Permission denied"))
        assertFalse(DataSaverGuard.isSocketEaccesError("Binding socket to network 105 failed: ENONET"))
        assertFalse(DataSaverGuard.isSocketEaccesError("Binding socket to network 105 failed"))
        assertFalse(DataSaverGuard.isSocketEaccesError("SocketTimeoutException: connect timed out"))
        assertFalse(DataSaverGuard.isSocketEaccesError(null))
        assertFalse(DataSaverGuard.isSocketEaccesError("   "))
    }
}
