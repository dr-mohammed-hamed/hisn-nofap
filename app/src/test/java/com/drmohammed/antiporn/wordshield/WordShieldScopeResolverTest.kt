package com.drmohammed.antiporn.wordshield

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WordShieldScopeResolverTest {

    private companion object {
        const val HISN = "com.drmohammed.antiporn"
        const val BANKING = "com.egyptianbanks.instapay"
        const val CHROME = "com.android.chrome"
        const val YOUTUBE = "com.google.android.youtube"
        const val TELEGRAM = "org.telegram.messenger"
        const val CUSTOM_APP = "com.example.customapp"
        const val CALCULATOR = "com.android.calculator2"
    }

    private val context: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = HISN
    }

    @Before
    fun setUp() {
        InstalledBrowsersCache.setInstalledBrowsersForTesting(setOf(CHROME))
    }

    @After
    fun tearDown() {
        InstalledBrowsersCache.setInstalledBrowsersForTesting(null)
    }

    @Test
    fun smartAuto_targetsBrowsersYoutubeTelegramAndCustomPackages_exemptsBankingAndCalculator() {
        val config = WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("badword"),
            scopeMode = WordShieldScopeMode.SMART_AUTO,
            targetPackages = listOf(CUSTOM_APP)
        )

        assertTrue(WordShieldScopeResolver.isPackageTargeted(context, config, CHROME))
        assertTrue(WordShieldScopeResolver.isPackageTargeted(context, config, YOUTUBE))
        assertTrue(WordShieldScopeResolver.isPackageTargeted(context, config, TELEGRAM))
        assertTrue(WordShieldScopeResolver.isPackageTargeted(context, config, CUSTOM_APP))

        assertFalse(WordShieldScopeResolver.isPackageTargeted(context, config, BANKING))
        assertFalse(WordShieldScopeResolver.isPackageTargeted(context, config, HISN))
        assertFalse(WordShieldScopeResolver.isPackageTargeted(context, config, CALCULATOR))
    }

    @Test
    fun allApps_targetsNormalApps_exemptsHisnAndBanking() {
        val config = WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("badword"),
            scopeMode = WordShieldScopeMode.ALL_APPS
        )

        assertTrue(WordShieldScopeResolver.isPackageTargeted(context, config, CALCULATOR))
        assertTrue(WordShieldScopeResolver.isPackageTargeted(context, config, CHROME))
        assertFalse(WordShieldScopeResolver.isPackageTargeted(context, config, HISN))
        assertFalse(WordShieldScopeResolver.isPackageTargeted(context, config, BANKING))
        assertFalse(WordShieldScopeResolver.isPackageTargeted(context, config, "com.android.systemui"))
    }

    @Test
    fun allApps_excludedPackages_exemptsExcludedApps() {
        val config = WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("badword"),
            scopeMode = WordShieldScopeMode.ALL_APPS,
            excludedPackages = listOf(CALCULATOR, TELEGRAM)
        )

        assertFalse(WordShieldScopeResolver.isPackageTargeted(context, config, CALCULATOR))
        assertFalse(WordShieldScopeResolver.isPackageTargeted(context, config, TELEGRAM))
        assertTrue(WordShieldScopeResolver.isPackageTargeted(context, config, CHROME))
        assertTrue(WordShieldScopeResolver.isPackageTargeted(context, config, YOUTUBE))
    }

    @Test
    fun legacyConfigWithoutScopeMode_defaultsToSmartAutoAndEmptyTargetPackages() {
        val legacyJson = JSONObject().apply {
            put("isEnabled", true)
            put("blockedWords", org.json.JSONArray(listOf("badword")))
            put("reaction", "EXIT_AND_FREEZE")
            put("freezeDurationMinutes", 5)
        }
        val fromJson = WordShieldConfig.fromJson(legacyJson)
        assertEquals(WordShieldScopeMode.SMART_AUTO, fromJson.scopeMode)
        assertTrue(fromJson.targetPackages.isEmpty())

        val legacyMap = mapOf(
            "isEnabled" to true,
            "blockedWords" to listOf("badword"),
            "reaction" to "EXIT_AND_FREEZE",
            "freezeDurationMinutes" to 5
        )
        val fromMap = WordShieldConfig.fromMap(legacyMap)
        assertEquals(WordShieldScopeMode.SMART_AUTO, fromMap.scopeMode)
        assertTrue(fromMap.targetPackages.isEmpty())
        assertTrue(fromMap.excludedPackages.isEmpty())
    }

    @Test
    fun smartAuto_excludedPackages_excludesDefaultOrBrowserApp() {
        val config = WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("badword"),
            scopeMode = WordShieldScopeMode.SMART_AUTO,
            excludedPackages = listOf(TELEGRAM, CHROME)
        )

        assertFalse(WordShieldScopeResolver.isPackageTargeted(context, config, TELEGRAM))
        assertFalse(WordShieldScopeResolver.isPackageTargeted(context, config, CHROME))
        assertTrue(WordShieldScopeResolver.isPackageTargeted(context, config, YOUTUBE))
    }

    @Test
    fun getEffectiveSelectedPackages_includesDefaultsAndBrowsers_appliesTargetsAndExclusions() {
        val config = WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("badword"),
            scopeMode = WordShieldScopeMode.SMART_AUTO,
            targetPackages = listOf(CUSTOM_APP),
            excludedPackages = listOf(TELEGRAM)
        )

        val effective = WordShieldScopeResolver.getEffectiveSelectedPackages(context, config)
        assertTrue(CHROME in effective)
        assertTrue(YOUTUBE in effective)
        assertTrue(CUSTOM_APP in effective)
        assertFalse(TELEGRAM in effective)
        assertEquals(
            WordShieldScopeResolver.DEFAULT_SMART_SCOPE_PACKAGES.size + 1, // +CHROME +CUSTOM_APP -TELEGRAM
            effective.size
        )
    }

    @Test
    fun configSerialization_roundTripsExcludedPackagesInJsonAndMap() {
        val original = WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("badword"),
            scopeMode = WordShieldScopeMode.SMART_AUTO,
            targetPackages = listOf(CUSTOM_APP),
            excludedPackages = listOf(TELEGRAM)
        )

        val fromJson = WordShieldConfig.fromJson(original.toJson())
        assertEquals(listOf(CUSTOM_APP), fromJson.targetPackages)
        assertEquals(listOf(TELEGRAM), fromJson.excludedPackages)

        val fromMap = WordShieldConfig.fromMap(original.toMap())
        assertEquals(listOf(CUSTOM_APP), fromMap.targetPackages)
        assertEquals(listOf(TELEGRAM), fromMap.excludedPackages)
    }

    @Test
    fun detectBrowsersFromInventory_detectsFlaggedAndKnownBrowsers() {
        val inventory = listOf(
            InstalledAppDto(packageName = "com.custom.browser", appName = "Custom", isBrowser = true),
            InstalledAppDto(packageName = "com.brave.browser", appName = "Brave", isBrowser = false),
            InstalledAppDto(packageName = YOUTUBE, appName = "YouTube", isBrowser = false),
            InstalledAppDto(packageName = CALCULATOR, appName = "Calculator", isBrowser = false)
        )

        val detected = WordShieldScopeResolver.detectBrowsersFromInventory(inventory)
        assertEquals(setOf("com.custom.browser", "com.brave.browser"), detected)
    }

    @Test
    fun getRemoteDefaultSmartPackages_andEffectiveSelected_combineDefaultsAndRemoteBrowsers() {
        val remoteBrowsers = setOf("com.brave.browser", "com.custom.browser")
        val defaults = WordShieldScopeResolver.getRemoteDefaultSmartPackages(remoteBrowsers)
        assertTrue("com.brave.browser" in defaults)
        assertTrue("com.custom.browser" in defaults)
        assertTrue(YOUTUBE in defaults)

        val config = WordShieldConfig(
            targetPackages = listOf(CUSTOM_APP),
            excludedPackages = listOf(TELEGRAM)
        )
        val effective = WordShieldScopeResolver.getEffectiveSelectedPackagesForRemote(config, remoteBrowsers)
        assertTrue("com.brave.browser" in effective)
        assertTrue("com.custom.browser" in effective)
        assertTrue(CUSTOM_APP in effective)
        assertFalse(TELEGRAM in effective)
    }

    @Test
    fun computeUpdatedScopeConfig_preservesUninstalledDefaultsAndNonVisibleEntries() {
        val remoteBrowsers = setOf(CHROME)
        val resolvedDefaults = WordShieldScopeResolver.getRemoteDefaultSmartPackages(remoteBrowsers)
        // Notice: com.reddit.frontpage is in DEFAULT_SMART_SCOPE_PACKAGES but NOT in visiblePool (uninstalled on ward)
        val visiblePool = setOf(CHROME, YOUTUBE, TELEGRAM, CUSTOM_APP, CALCULATOR)
        val current = WordShieldConfig(
            targetPackages = listOf("com.uninstalled.legacy.target"),
            excludedPackages = listOf(TELEGRAM, "com.uninstalled.legacy.excluded")
        )

        // User unchecks YOUTUBE, re-checks TELEGRAM, and checks CUSTOM_APP
        val selectedVisible = setOf(CHROME, TELEGRAM, CUSTOM_APP)
        val updated = WordShieldScopeResolver.computeUpdatedScopeConfig(
            current = current,
            selectedVisible = selectedVisible,
            visiblePool = visiblePool,
            resolvedDefaults = resolvedDefaults
        )

        assertEquals(listOf(CUSTOM_APP, "com.uninstalled.legacy.target"), updated.targetPackages)
        assertEquals(listOf(YOUTUBE, "com.uninstalled.legacy.excluded"), updated.excludedPackages)
        assertFalse("com.reddit.frontpage" in updated.excludedPackages)
    }

    @Test
    fun knownBrowserPackages_includesHeyTapColorOsAndOppoBrowsers() {
        val expected = listOf("com.heytap.browser", "com.coloros.browser", "com.oppo.browser")
        expected.forEach { pkg ->
            assertTrue("Expected $pkg in KNOWN_BROWSER_PACKAGES", pkg in WordShieldScopeResolver.KNOWN_BROWSER_PACKAGES)
        }
        val detected = WordShieldScopeResolver.detectBrowsersFromInventory(
            expected.map { InstalledAppDto(packageName = it, appName = it, isBrowser = false) }
        )
        assertEquals(expected.toSet(), detected)
    }
}
