package com.drmohammed.antiporn.data.repository

import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.drmohammed.antiporn.waqfa.model.WaqfaRapidTapAction
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardianLockedTargetSanitizerTest {

    private fun supervisedWithLocks(
        locks: Map<String, GuardianTargetLockMode>,
        customize: (DevicePolicyBundle) -> DevicePolicyBundle = { it }
    ): DevicePolicyBundle {
        val base = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian_1",
            guardianName = "Parent",
            isIncognitoBlocked = true,
            dnsHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST,
            isCurfewEnabled = true,
            curfewStartHour = 23,
            curfewEndHour = 6,
            isDateTimeLocked = true,
            lockNewInstallsUntilApproved = true,
            waqfaConfig = WaqfaConfig(isEnabled = true),
            hiddenBrowserShieldConfig = HiddenBrowserShieldConfig(isEnabled = true),
            wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("badword")),
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf("com.video.app" to 30)
            ),
            fortressesConfig = FortressesConfig(
                profiles = listOf(
                    FortressProfile(
                        id = FortressProfile.EMERGENCY_FORTRESS_ID,
                        name = "Emergency",
                        isEmergency = true,
                        durationMinutes = 60,
                        isInternetCutEnabled = true,
                        appMode = FortressAppMode.ALLOW_LIST
                    )
                )
            ),
            guardianLockedTargets = locks.mapValues { it.value.wireValue }
        )
        return customize(base)
    }

    @Test
    fun revertsEveryMajorCategoryWhenUnauthorized() {
        val appTimerTarget = LockTargetIds.appDailyTimer("com.video.app")
        val current = supervisedWithLocks(
            mapOf(
                LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.APPROVAL_REQUIRED,
                LockTargetIds.WEB_DNS to GuardianTargetLockMode.APPROVAL_REQUIRED,
                LockTargetIds.CURFEW_MASTER to GuardianTargetLockMode.APPROVAL_REQUIRED,
                LockTargetIds.OTHER_DATETIME to GuardianTargetLockMode.APPROVAL_REQUIRED,
                LockTargetIds.WAQFA_MASTER to GuardianTargetLockMode.APPROVAL_REQUIRED,
                LockTargetIds.HB_MASTER to GuardianTargetLockMode.APPROVAL_REQUIRED,
                LockTargetIds.WS_MASTER to GuardianTargetLockMode.APPROVAL_REQUIRED,
                LockTargetIds.FORTRESS_EMERGENCY to GuardianTargetLockMode.APPROVAL_REQUIRED,
                LockTargetIds.APP_NEW_INSTALLS to GuardianTargetLockMode.APPROVAL_REQUIRED,
                appTimerTarget to GuardianTargetLockMode.APPROVAL_REQUIRED
            )
        )
        val draft = current.copy(
            isIncognitoBlocked = false,
            dnsHost = "dns.google",
            isCurfewEnabled = false,
            isDateTimeLocked = false,
            waqfaConfig = current.waqfaConfig.copy(isEnabled = false),
            hiddenBrowserShieldConfig = current.hiddenBrowserShieldConfig.copy(isEnabled = false),
            wordShieldConfig = current.wordShieldConfig.copy(isEnabled = false),
            lockNewInstallsUntilApproved = false,
            appTimerConfig = current.appTimerConfig.copy(
                isEnabled = false,
                dailyLimitsMinutes = mapOf("com.video.app" to 120)
            ),
            fortressesConfig = FortressesConfig(
                profiles = listOf(
                    current.fortressesConfig.getEmergencyFortress().copy(durationMinutes = 15, isInternetCutEnabled = false)
                )
            )
        )

        val result = GuardianLockedTargetSanitizer.sanitize(draft, current) { false }

        assertTrue(result.policy.isIncognitoBlocked)
        assertEquals(DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST, result.policy.dnsHost)
        assertTrue(result.policy.isCurfewEnabled)
        assertTrue(result.policy.isDateTimeLocked)
        assertTrue(result.policy.waqfaConfig.isEnabled)
        assertTrue(result.policy.hiddenBrowserShieldConfig.isEnabled)
        assertTrue(result.policy.wordShieldConfig.isEnabled)
        assertTrue(result.policy.lockNewInstallsUntilApproved)
        assertTrue(result.policy.appTimerConfig.isEnabled)
        assertEquals(30, result.policy.appTimerConfig.dailyLimitsMinutes["com.video.app"])
        assertEquals(60, result.policy.fortressesConfig.getEmergencyFortress().durationMinutes)
        assertTrue(result.policy.fortressesConfig.getEmergencyFortress().isInternetCutEnabled)
        assertEquals(10, result.blockedTargetIds.size)
    }

    @Test
    fun pageWebFilterLockRevertsAllWebWeakening() {
        val current = supervisedWithLocks(
            mapOf(LockTargetIds.PAGE_WEB_FILTER to GuardianTargetLockMode.APPROVAL_REQUIRED)
        ) {
            it.copy(isAdBlockingEnabled = true, isTelegramWebBlocked = true)
        }
        val draft = current.copy(
            isIncognitoBlocked = false,
            isAdBlockingEnabled = false,
            isTelegramWebBlocked = false,
            dnsHost = "dns.example.org"
        )

        val result = GuardianLockedTargetSanitizer.sanitize(draft, current) { false }

        assertTrue(result.policy.isIncognitoBlocked)
        assertTrue(result.policy.isAdBlockingEnabled)
        assertTrue(result.policy.isTelegramWebBlocked)
        assertEquals(DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST, result.policy.dnsHost)
        assertEquals(setOf(LockTargetIds.PAGE_WEB_FILTER), result.blockedTargetIds)
    }

    @Test
    fun hardLockedAlwaysBlocksEvenWhenGrantExists() {
        val current = supervisedWithLocks(
            mapOf(LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.HARD_LOCKED)
        )
        val draft = current.copy(isIncognitoBlocked = false)

        val result = GuardianLockedTargetSanitizer.sanitize(draft, current) { true }

        assertTrue(result.policy.isIncognitoBlocked)
        assertEquals(setOf(LockTargetIds.WEB_INCOGNITO), result.blockedTargetIds)
    }

    @Test
    fun approvalRequiredAllowsWeakeningWithValidGrantAndBlocksWithout() {
        val current = supervisedWithLocks(
            mapOf(
                LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.APPROVAL_REQUIRED,
                LockTargetIds.WEB_DNS to GuardianTargetLockMode.APPROVAL_REQUIRED
            )
        )
        val draft = current.copy(isIncognitoBlocked = false, dnsHost = "family.adguard-dns.com")

        val result = GuardianLockedTargetSanitizer.sanitize(draft, current) { targetId ->
            targetId == LockTargetIds.WEB_INCOGNITO
        }

        assertFalse(result.policy.isIncognitoBlocked)
        assertEquals(DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST, result.policy.dnsHost)
        assertEquals(setOf(LockTargetIds.WEB_DNS), result.blockedTargetIds)
    }

    @Test
    fun strengtheningChangesAreNeverReverted() {
        val current = supervisedWithLocks(
            mapOf(
                LockTargetIds.PAGE_WEB_FILTER to GuardianTargetLockMode.HARD_LOCKED,
                LockTargetIds.WEB_BLOCK_ADS to GuardianTargetLockMode.HARD_LOCKED
            )
        ) {
            it.copy(isAdBlockingEnabled = false, customBlockedUrls = setOf("a.example"))
        }
        val draft = current.copy(
            isAdBlockingEnabled = true,
            customBlockedUrls = setOf("a.example", "b.example"),
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST
        )

        val result = GuardianLockedTargetSanitizer.sanitize(draft, current) { false }

        assertTrue(result.policy.isAdBlockingEnabled)
        assertEquals(setOf("a.example", "b.example"), result.policy.customBlockedUrls)
        assertEquals(DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST, result.policy.browserFilterMode)
        assertTrue(result.blockedTargetIds.isEmpty())
    }

    @Test
    fun unsupervisedPolicySkipsGuardianLockedTargets() {
        val current = supervisedWithLocks(
            mapOf(LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.HARD_LOCKED)
        ).copy(isSupervised = false, guardianUid = null)
        val draft = current.copy(isIncognitoBlocked = false)

        val result = GuardianLockedTargetSanitizer.sanitize(draft, current) { false }

        assertFalse(result.policy.isIncognitoBlocked)
        assertTrue(result.blockedTargetIds.isEmpty())
    }

    @Test
    fun findTargetsToConsumeAfterSaveHandlesOptionPageAndLocalGuardianTargets() {
        val previous = supervisedWithLocks(
            mapOf(
                LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.APPROVAL_REQUIRED,
                LockTargetIds.PAGE_CURFEW to GuardianTargetLockMode.APPROVAL_REQUIRED
            )
        )
        val updated = previous.copy(
            isIncognitoBlocked = false,
            isCurfewEnabled = false,
            isDateTimeLocked = false
        )
        val readyGrants = setOf(
            LockTargetIds.WEB_INCOGNITO,
            LockTargetIds.PAGE_CURFEW,
            LockTargetIds.OTHER_DATETIME
        )

        val toConsume = GuardianLockedTargetSanitizer.findTargetsToConsumeAfterSave(
            previous = previous,
            updated = updated,
            candidateTargetIds = setOf(LockTargetIds.OTHER_DATETIME),
            hasValidReadyGrant = { it in readyGrants }
        )

        assertEquals(
            setOf(
                LockTargetIds.WEB_INCOGNITO,
                LockTargetIds.PAGE_CURFEW,
                LockTargetIds.OTHER_DATETIME
            ),
            toConsume
        )
    }

    @Test
    fun findTargetsToConsumeAfterSaveReturnsEmptyForStrengtheningChanges() {
        val previous = supervisedWithLocks(
            mapOf(
                LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.APPROVAL_REQUIRED,
                LockTargetIds.PAGE_WEB_FILTER to GuardianTargetLockMode.APPROVAL_REQUIRED
            )
        ) { it.copy(isAdBlockingEnabled = false) }
        val updated = previous.copy(isAdBlockingEnabled = true)

        val toConsume = GuardianLockedTargetSanitizer.findTargetsToConsumeAfterSave(
            previous = previous,
            updated = updated,
            hasValidReadyGrant = { true }
        )

        assertTrue(toConsume.isEmpty())
    }

    @Test
    fun waqfaPauseModeLockRevertsDhikrRapidTapActionWeakening() {
        val current = supervisedWithLocks(
            mapOf(LockTargetIds.WAQFA_PAUSE_MODE to GuardianTargetLockMode.HARD_LOCKED)
        ) {
            it.copy(
                waqfaConfig = WaqfaConfig(
                    isEnabled = true,
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 33,
                    dhikrRapidTapAction = WaqfaRapidTapAction.RETREAT_HOME
                )
            )
        }
        val draft = current.copy(
            waqfaConfig = current.waqfaConfig.copy(
                dhikrRapidTapAction = WaqfaRapidTapAction.WARN_ONLY
            )
        )

        val result = GuardianLockedTargetSanitizer.sanitize(draft, current) { false }

        assertEquals(WaqfaRapidTapAction.RETREAT_HOME, result.policy.waqfaConfig.dhikrRapidTapAction)
        assertTrue(LockTargetIds.WAQFA_PAUSE_MODE in result.blockedTargetIds)
    }

    @Test
    fun policyMergeUtilsMergeMapPreservesConcurrentLocksFromAnotherScreen() {
        val base = mapOf(
            LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue
        )
        val latest = base + (LockTargetIds.CURFEW_MASTER to GuardianTargetLockMode.HARD_LOCKED.wireValue)
        val webFilterDraft = mapOf(
            LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.HARD_LOCKED.wireValue,
            LockTargetIds.WEB_DNS to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue
        )

        val merged = PolicyMergeUtils.mergeMap(latest = latest, base = base, draft = webFilterDraft)

        assertEquals(
            mapOf(
                LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.HARD_LOCKED.wireValue,
                LockTargetIds.WEB_DNS to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue,
                LockTargetIds.CURFEW_MASTER to GuardianTargetLockMode.HARD_LOCKED.wireValue
            ),
            merged
        )
    }

    @Test
    fun policyMergeUtilsMergeMapRemovesOnlyLockClearedInDraft() {
        val base = mapOf(
            LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue,
            LockTargetIds.WEB_DNS to GuardianTargetLockMode.HARD_LOCKED.wireValue
        )
        val latest = base + (LockTargetIds.CURFEW_SCHEDULE to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue)
        val draft = mapOf(
            LockTargetIds.WEB_DNS to GuardianTargetLockMode.HARD_LOCKED.wireValue
        )

        val merged = PolicyMergeUtils.mergeMap(latest = latest, base = base, draft = draft)

        assertEquals(
            mapOf(
                LockTargetIds.WEB_DNS to GuardianTargetLockMode.HARD_LOCKED.wireValue,
                LockTargetIds.CURFEW_SCHEDULE to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue
            ),
            merged
        )
    }

    @Test
    fun sanitizeAndConsumeEnforceWhenGuardianUidPresentEvenIfIsSupervisedFlagFalse() {
        val current = supervisedWithLocks(
            mapOf(LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.APPROVAL_REQUIRED)
        ) { it.copy(isSupervised = false, guardianUid = "guardian_1") }
        val draft = current.copy(isIncognitoBlocked = false)

        val blockedResult = GuardianLockedTargetSanitizer.sanitize(draft, current) { false }
        assertTrue(blockedResult.policy.isIncognitoBlocked)
        assertTrue(LockTargetIds.WEB_INCOGNITO in blockedResult.blockedTargetIds)

        val consumed = GuardianLockedTargetSanitizer.findTargetsToConsumeAfterSave(
            previous = current,
            updated = draft,
            hasValidReadyGrant = { it == LockTargetIds.WEB_INCOGNITO }
        )
        assertEquals(setOf(LockTargetIds.WEB_INCOGNITO), consumed)
    }

    @Test
    fun appNewInstallsAndPageWebFilterRevertNewInstallFreezeWeakening() {
        val initialFreeze = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
            mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM,
            freezeUnmanagedBrowsers = true
        )
        val weakenedFreeze = initialFreeze.copy(freezeUnmanagedBrowsers = false)

        val currentAppNew = supervisedWithLocks(
            mapOf(LockTargetIds.APP_NEW_INSTALLS to GuardianTargetLockMode.HARD_LOCKED)
        ) { it.copy(lockNewInstallsUntilApproved = false, newInstallFreezeConfig = initialFreeze) }
        val resultAppNew = GuardianLockedTargetSanitizer.sanitize(
            currentAppNew.copy(newInstallFreezeConfig = weakenedFreeze),
            currentAppNew
        ) { false }
        assertTrue(resultAppNew.policy.newInstallFreezeConfig.freezeUnmanagedBrowsers)
        assertTrue(LockTargetIds.APP_NEW_INSTALLS in resultAppNew.blockedTargetIds)

        val currentWebPage = supervisedWithLocks(
            mapOf(LockTargetIds.PAGE_WEB_FILTER to GuardianTargetLockMode.HARD_LOCKED)
        ) { it.copy(lockNewInstallsUntilApproved = false, newInstallFreezeConfig = initialFreeze) }
        val resultWebPage = GuardianLockedTargetSanitizer.sanitize(
            currentWebPage.copy(newInstallFreezeConfig = weakenedFreeze),
            currentWebPage
        ) { false }
        assertTrue(resultWebPage.policy.newInstallFreezeConfig.freezeUnmanagedBrowsers)
        assertTrue(LockTargetIds.PAGE_WEB_FILTER in resultWebPage.blockedTargetIds)
    }

    @Test
    fun appUnfreezeGlobalMonotonicallyPreservesFrozenAndProtectedApps() {
        val current = supervisedWithLocks(
            mapOf(LockTargetIds.APP_UNFREEZE_GLOBAL to GuardianTargetLockMode.HARD_LOCKED)
        ) {
            it.copy(
                customBlacklistPackages = setOf("com.frozen.one"),
                protectedAppPackages = setOf("com.protected.one")
            )
        }
        val draft = current.copy(
            customBlacklistPackages = setOf("com.frozen.two"),
            protectedAppPackages = emptySet()
        )
        val result = GuardianLockedTargetSanitizer.sanitize(draft, current) { false }
        assertEquals(setOf("com.frozen.one", "com.frozen.two"), result.policy.customBlacklistPackages)
        assertEquals(setOf("com.protected.one"), result.policy.protectedAppPackages)
        assertTrue(LockTargetIds.APP_UNFREEZE_GLOBAL in result.blockedTargetIds)
    }
}
