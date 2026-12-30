package com.drmohammed.antiporn.core.policy

import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.model.NewInstallFreezeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NewInstallFreezeEvaluatorTest {

    @Test
    fun isPackageTargeted_returnsFalseForOffAndTrueForAll() {
        val off = NewInstallFreezeConfig(mode = NewInstallFreezeMode.OFF)
        val all = NewInstallFreezeConfig(mode = NewInstallFreezeMode.ALL)

        assertFalse(NewInstallFreezeEvaluator.isPackageTargeted(null, "com.example.app", off))
        assertTrue(NewInstallFreezeEvaluator.isPackageTargeted(null, "com.example.app", all))
    }

    @Test
    fun isPackageTargeted_customMatchesPackagesCategoriesAndDetectors() {
        val cfg = NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf(NewInstallFreezeCatalog.CAT_PROXY_BROWSERS),
            freezeUnmanagedBrowsers = true,
            freezeVpnApps = true,
            customPackages = setOf("com.instagram.android")
        )

        assertTrue(NewInstallFreezeEvaluator.isPackageTargeted(null, "com.instagram.android", cfg))
        assertTrue(NewInstallFreezeEvaluator.isPackageTargeted(null, "org.mozilla.firefox", cfg))
        assertTrue(
            NewInstallFreezeEvaluator.isPackageTargeted(
                context = null,
                packageName = "com.unknown.browser",
                config = cfg,
                isUnmanagedBrowserOverride = { it == "com.unknown.browser" },
                isVpnAppOverride = { false }
            )
        )
        assertTrue(
            NewInstallFreezeEvaluator.isPackageTargeted(
                context = null,
                packageName = "com.unknown.vpn",
                config = cfg,
                isUnmanagedBrowserOverride = { false },
                isVpnAppOverride = { it == "com.unknown.vpn" }
            )
        )
    }

    @Test
    fun isPackageTargeted_customReturnsFalseForUnrelatedApp() {
        val cfg = NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf(NewInstallFreezeCatalog.CAT_ADULT_DATING),
            customPackages = setOf("com.discord")
        )
        assertFalse(
            NewInstallFreezeEvaluator.isPackageTargeted(
                context = null,
                packageName = "com.google.android.calculator",
                config = cfg,
                isUnmanagedBrowserOverride = { false },
                isVpnAppOverride = { false }
            )
        )
    }

    @Test
    fun isWeakening_flagsLooseningTransitionsAndRuleRemovals() {
        val all = NewInstallFreezeConfig(mode = NewInstallFreezeMode.ALL)
        val off = NewInstallFreezeConfig(mode = NewInstallFreezeMode.OFF)
        val customBase = NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf(NewInstallFreezeCatalog.CAT_VPN, NewInstallFreezeCatalog.CAT_TELEGRAM),
            freezeUnmanagedBrowsers = true,
            freezeVpnApps = true,
            customPackages = setOf("com.discord")
        )

        assertTrue(NewInstallFreezeEvaluator.isWeakening(all, customBase))
        assertTrue(NewInstallFreezeEvaluator.isWeakening(all, off))
        assertTrue(NewInstallFreezeEvaluator.isWeakening(customBase, off))
        assertTrue(
            NewInstallFreezeEvaluator.isWeakening(
                customBase,
                customBase.copy(frozenCategories = setOf(NewInstallFreezeCatalog.CAT_VPN))
            )
        )
        assertTrue(
            NewInstallFreezeEvaluator.isWeakening(
                customBase,
                customBase.copy(freezeUnmanagedBrowsers = false)
            )
        )
        assertTrue(
            NewInstallFreezeEvaluator.isWeakening(
                customBase,
                customBase.copy(freezeVpnApps = false)
            )
        )
        assertTrue(
            NewInstallFreezeEvaluator.isWeakening(
                customBase,
                customBase.copy(customPackages = emptySet())
            )
        )
    }

    @Test
    fun isWeakening_returnsFalseWhenTighteningOrAddingRules() {
        val off = NewInstallFreezeConfig(mode = NewInstallFreezeMode.OFF)
        val all = NewInstallFreezeConfig(mode = NewInstallFreezeMode.ALL)
        val custom = NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf(NewInstallFreezeCatalog.CAT_VPN)
        )
        val tighterCustom = custom.copy(
            frozenCategories = setOf(NewInstallFreezeCatalog.CAT_VPN, NewInstallFreezeCatalog.CAT_PROXY_BROWSERS),
            freezeUnmanagedBrowsers = true,
            customPackages = setOf("com.instagram.android")
        )

        assertFalse(NewInstallFreezeEvaluator.isWeakening(off, custom))
        assertFalse(NewInstallFreezeEvaluator.isWeakening(off, all))
        assertFalse(NewInstallFreezeEvaluator.isWeakening(custom, all))
        assertFalse(NewInstallFreezeEvaluator.isWeakening(custom, tighterCustom))
    }

    @Test
    fun tightenMerge_preservesCurrentRulesAndMergesAdditionsWithoutLoosening() {
        val current = NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf(NewInstallFreezeCatalog.CAT_VPN),
            freezeUnmanagedBrowsers = true,
            customPackages = setOf("com.discord")
        )
        val proposedLooser = NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf(NewInstallFreezeCatalog.CAT_PROXY_BROWSERS),
            freezeVpnApps = true,
            customPackages = setOf("com.instagram.android")
        )

        val merged = NewInstallFreezeEvaluator.tightenMerge(current, proposedLooser)
        assertEquals(NewInstallFreezeMode.CUSTOM, merged.mode)
        assertEquals(
            setOf(NewInstallFreezeCatalog.CAT_VPN, NewInstallFreezeCatalog.CAT_PROXY_BROWSERS),
            merged.frozenCategories
        )
        assertTrue(merged.freezeUnmanagedBrowsers)
        assertTrue(merged.freezeVpnApps)
        assertEquals(setOf("com.discord", "com.instagram.android"), merged.customPackages)

        val mergedWithAll = NewInstallFreezeEvaluator.tightenMerge(
            current,
            NewInstallFreezeConfig(mode = NewInstallFreezeMode.ALL)
        )
        assertEquals(NewInstallFreezeMode.ALL, mergedWithAll.mode)

        val mergedFromAll = NewInstallFreezeEvaluator.tightenMerge(
            NewInstallFreezeConfig(mode = NewInstallFreezeMode.ALL),
            NewInstallFreezeConfig(mode = NewInstallFreezeMode.OFF)
        )
        assertEquals(NewInstallFreezeMode.ALL, mergedFromAll.mode)
    }

    @Test
    fun isPackageTargeted_neverTargetsHostPackageEvenUnderAllOrVpnCustomFreeze() {
        val all = NewInstallFreezeConfig(mode = NewInstallFreezeMode.ALL)
        val customVpn = NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.CUSTOM,
            freezeVpnApps = true,
            freezeUnmanagedBrowsers = true,
            customPackages = setOf("com.drmohammed.antiporn")
        )
        val fakeCtx = object : android.content.ContextWrapper(null) {
            override fun getPackageName(): String = "com.custom.hisn.flavor"
        }

        assertFalse(NewInstallFreezeEvaluator.isPackageTargeted(null, "com.drmohammed.antiporn", all))
        assertFalse(
            NewInstallFreezeEvaluator.isPackageTargeted(
                context = null,
                packageName = "com.drmohammed.antiporn",
                config = customVpn,
                isUnmanagedBrowserOverride = { true },
                isVpnAppOverride = { true }
            )
        )
        assertFalse(NewInstallFreezeEvaluator.isPackageTargeted(fakeCtx, "com.custom.hisn.flavor", all))
        assertFalse(
            NewInstallFreezeEvaluator.isPackageTargeted(
                context = fakeCtx,
                packageName = "com.custom.hisn.flavor",
                config = customVpn.copy(customPackages = setOf("com.custom.hisn.flavor")),
                isVpnAppOverride = { true }
            )
        )
    }

    @Test
    fun newInstallDefaultPolicy_enablesSmartFreezeAndLocalVpnFallback_keepsClockAndCurfewAndHiddenBrowserOff() {
        val policy = com.drmohammed.antiporn.core.model.DevicePolicyBundle.newInstallDefaultPolicy()
        assertTrue(policy.isLocalVpnFallbackEnabled)
        assertTrue(policy.isIncognitoBlocked)
        assertTrue(policy.isForceGoogleSearchEnabled)
        assertTrue(policy.isBlockExternalVpnEnabled)
        assertEquals(
            com.drmohammed.antiporn.core.model.DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST,
            policy.dnsHost
        )
        assertEquals(NewInstallFreezeMode.CUSTOM, policy.newInstallFreezeConfig.mode)
        assertTrue(policy.newInstallFreezeConfig.freezeUnmanagedBrowsers)
        assertTrue(policy.newInstallFreezeConfig.freezeVpnApps)
        assertTrue(policy.newInstallFreezeConfig.customPackages.isEmpty())
        assertEquals(
            setOf(
                NewInstallFreezeCatalog.CAT_PROXY_BROWSERS,
                NewInstallFreezeCatalog.CAT_VPN,
                NewInstallFreezeCatalog.CAT_ADULT_DATING,
                NewInstallFreezeCatalog.CAT_RANDOM_CHAT,
                NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS
            ),
            policy.newInstallFreezeConfig.frozenCategories
        )
        assertFalse(NewInstallFreezeCatalog.CAT_LOCAL_ADB in policy.newInstallFreezeConfig.frozenCategories)
        assertFalse(policy.isDateTimeLocked)
        assertFalse(policy.isCurfewEnabled)
        assertFalse(policy.hiddenBrowserShieldConfig.isEnabled)
    }

    @Test
    fun isPackageTargeted_customHonorsExcludedPackagesOverCategoriesAndSmartDetectors() {
        val cfg = NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf(NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS),
            freezeVpnApps = true,
            excludedPackages = setOf("com.dubox.drive", "com.custom.vpn")
        )

        assertFalse(NewInstallFreezeEvaluator.isPackageTargeted(null, "com.dubox.drive", cfg))
        assertTrue(NewInstallFreezeEvaluator.isPackageTargeted(null, "com.terabox.android", cfg))
        assertFalse(
            NewInstallFreezeEvaluator.isPackageTargeted(
                context = null,
                packageName = "com.custom.vpn",
                config = cfg,
                isVpnAppOverride = { true }
            )
        )
    }

    @Test
    fun isPackageTargeted_allModeIgnoresExcludedPackages() {
        val cfg = NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.ALL,
            excludedPackages = setOf("com.dubox.drive")
        )
        assertTrue(NewInstallFreezeEvaluator.isPackageTargeted(null, "com.dubox.drive", cfg))
    }

    @Test
    fun isWeakening_returnsTrueWhenAddingExcludedPackageAndFalseWhenRemovingOne() {
        val base = NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf(NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS),
            excludedPackages = setOf("com.dubox.drive")
        )
        val withNewExclusion = base.copy(excludedPackages = setOf("com.dubox.drive", "com.terabox.android"))
        val withRemovedExclusion = base.copy(excludedPackages = emptySet())

        assertTrue(NewInstallFreezeEvaluator.isWeakening(base, withNewExclusion))
        assertFalse(NewInstallFreezeEvaluator.isWeakening(base, withRemovedExclusion))
    }

    @Test
    fun tightenMerge_intersectsExcludedPackagesSoWardCannotAddExclusions() {
        val current = NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf(NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS),
            excludedPackages = setOf("com.dubox.drive", "com.allowed.old")
        )
        val proposed = NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf(NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS),
            excludedPackages = setOf("com.dubox.drive", "com.new.bypass")
        )

        val merged = NewInstallFreezeEvaluator.tightenMerge(current, proposed)
        assertEquals(setOf("com.dubox.drive"), merged.excludedPackages)
    }
}
