package com.drmohammed.antiporn.wordshield

import android.content.Context
import android.content.ContextWrapper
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
    }
}
