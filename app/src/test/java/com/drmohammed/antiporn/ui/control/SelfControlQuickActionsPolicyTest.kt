package com.drmohammed.antiporn.ui.control

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfControlQuickActionsPolicyTest {

    @Test
    fun evaluateWebsiteWeakening_clearingLastBlockedUrl_keepsWebSiteModeLockedEvenWhenRulesAuthorized() {
        val current = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            isFullSystemFilteringEnabled = false,
            customBlockedUrls = setOf("example.com"),
            customAllowedUrls = emptySet()
        )
        val weakened = SelfControlQuickActionsBinder.evaluateWebsiteWeakening(
            current = current,
            baseBlocked = setOf("example.com"),
            baseAllowed = emptySet(),
            draftBlocked = emptySet(),
            draftAllowed = emptySet(),
            webRulesAlreadyAuthorized = true
        )
        assertTrue(LockTargetIds.WEB_SITE_MODE in weakened)
        assertFalse(LockTargetIds.WEB_SITE_RULES in weakened)
    }

    @Test
    fun evaluateWebsiteWeakening_withoutRulesAuthorization_emitsBothRulesAndMode() {
        val current = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            isFullSystemFilteringEnabled = false,
            customBlockedUrls = setOf("example.com"),
            customAllowedUrls = emptySet()
        )
        val weakened = SelfControlQuickActionsBinder.evaluateWebsiteWeakening(
            current = current,
            baseBlocked = setOf("example.com"),
            baseAllowed = emptySet(),
            draftBlocked = emptySet(),
            draftAllowed = emptySet(),
            webRulesAlreadyAuthorized = false
        )
        assertTrue(LockTargetIds.WEB_SITE_RULES in weakened)
        assertTrue(LockTargetIds.WEB_SITE_MODE in weakened)
    }

    @Test
    fun resolveNextBrowserFilterMode_preservesWhitelistAndFullSystemFiltering() {
        val whitelist = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY
        )
        assertEquals(
            DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            SelfControlQuickActionsBinder.resolveNextBrowserFilterMode(whitelist, emptySet(), emptySet())
        )

        val fullSystem = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            isFullSystemFilteringEnabled = true
        )
        assertEquals(
            DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            SelfControlQuickActionsBinder.resolveNextBrowserFilterMode(fullSystem, emptySet(), emptySet())
        )

        val merged = PolicyMergeUtils.mergeSet(
            latest = setOf("a.com", "concurrent.com"),
            base = setOf("a.com"),
            draft = setOf("a.com", "new.com")
        )
        assertEquals(setOf("a.com", "concurrent.com", "new.com"), merged)
    }

    @Test
    fun resolveLockWallBannerState_returnsExpectedStateAcrossAllCases() {
        assertEquals(
            SelfControlQuickActionsBinder.LockWallBannerState.SETUP_KEY,
            SelfControlQuickActionsBinder.resolveLockWallBannerState(
                hasKey = false,
                hasAnyActiveLock = false,
                isCoreWallProtected = false
            )
        )
        assertEquals(
            SelfControlQuickActionsBinder.LockWallBannerState.KEY_READY,
            SelfControlQuickActionsBinder.resolveLockWallBannerState(
                hasKey = true,
                hasAnyActiveLock = false,
                isCoreWallProtected = false
            )
        )
        assertEquals(
            SelfControlQuickActionsBinder.LockWallBannerState.HIDDEN,
            SelfControlQuickActionsBinder.resolveLockWallBannerState(
                hasKey = true,
                hasAnyActiveLock = true,
                isCoreWallProtected = false
            )
        )
        assertEquals(
            SelfControlQuickActionsBinder.LockWallBannerState.HIDDEN,
            SelfControlQuickActionsBinder.resolveLockWallBannerState(
                hasKey = false,
                hasAnyActiveLock = false,
                isCoreWallProtected = true
            )
        )
        assertEquals(
            SelfControlQuickActionsBinder.LockWallBannerState.HIDDEN,
            SelfControlQuickActionsBinder.resolveLockWallBannerState(
                hasKey = true,
                hasAnyActiveLock = true,
                isCoreWallProtected = true
            )
        )
    }
}
