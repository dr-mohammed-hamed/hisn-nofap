package com.drmohammed.antiporn.telegramlink

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramLinkPolicyEvaluatorTest {

    @Test
    fun returnsTrueWhenIsTelegramWebBlockedIsTrue() {
        val policy = DevicePolicyBundle(isTelegramWebBlocked = true)
        assertTrue(TelegramLinkPolicyEvaluator.isTelegramLinkRedirectActive(policy))
    }

    @Test
    fun returnsTrueWhenTmeInCustomBlockedUrls() {
        val policy = DevicePolicyBundle(
            isTelegramWebBlocked = false,
            customBlockedUrls = setOf("https://t.me/")
        )
        assertTrue(TelegramLinkPolicyEvaluator.isTelegramLinkRedirectActive(policy))
    }

    @Test
    fun returnsFalseWhenTmeInCustomAllowedUrls() {
        val policy = DevicePolicyBundle(
            isTelegramWebBlocked = false,
            customBlockedUrls = setOf("t.me"),
            customAllowedUrls = setOf("www.t.me")
        )
        assertFalse(TelegramLinkPolicyEvaluator.isTelegramLinkRedirectActive(policy))
    }

    @Test
    fun returnsTrueInWhitelistOnlyModeWhenTmeNotAllowlisted() {
        val policy = DevicePolicyBundle(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            customAllowedUrls = setOf("hisn.uk")
        )
        assertTrue(TelegramLinkPolicyEvaluator.isTelegramLinkRedirectActive(policy))
    }

    @Test
    fun returnsFalseWhenTelegramNotBlocked() {
        val policy = DevicePolicyBundle(
            isTelegramWebBlocked = false,
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_OFF
        )
        assertFalse(TelegramLinkPolicyEvaluator.isTelegramLinkRedirectActive(policy))
    }

    @Test
    fun respectsPartialCustomAllowedUrlsHostExemption() {
        val policy = DevicePolicyBundle(
            isTelegramWebBlocked = true,
            customAllowedUrls = setOf("https://t.me/")
        )
        assertTrue(TelegramLinkPolicyEvaluator.isTelegramLinkRedirectActive(policy))
        assertTrue(TelegramLinkPolicyEvaluator.isHostExplicitlyAllowed("https://t.me/hisn_org", policy))
        assertFalse(TelegramLinkPolicyEvaluator.isHostExplicitlyAllowed("https://telegram.me/hisn_org", policy))
    }
}
