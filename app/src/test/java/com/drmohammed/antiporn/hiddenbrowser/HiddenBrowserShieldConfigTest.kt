package com.drmohammed.antiporn.hiddenbrowser

import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserReaction
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenBrowserShieldConfigTest {

    @Test
    fun toMapAndFromMap_roundTripsAllModesAndReactions() {
        val reactions = listOf(
            HiddenBrowserReaction.CLOSE_ONLY,
            HiddenBrowserReaction.EXIT_AND_FREEZE,
            HiddenBrowserReaction.APPLY_FORTRESS
        )
        for (reaction in reactions) {
            val original = HiddenBrowserShieldConfig(
                isEnabled = true,
                appRules = linkedMapOf(
                    "com.whatsapp" to HiddenBrowserBlockMode.BOTH,
                    "org.telegram.messenger" to HiddenBrowserBlockMode.WEBVIEW_ONLY,
                    "com.instagram.android" to HiddenBrowserBlockMode.CUSTOM_TABS_ONLY
                ),
                reaction = reaction,
                freezeDurationMinutes = 25,
                targetFortressId = "fortress_custom_1"
            )
            val restored = HiddenBrowserShieldConfig.fromMap(original.toMap())
            assertEquals(original, restored)
        }
    }

    @Test
    fun toJsonAndFromJson_roundTripsAllModesAndReactions() {
        val reactions = listOf(
            HiddenBrowserReaction.CLOSE_ONLY,
            HiddenBrowserReaction.EXIT_AND_FREEZE,
            HiddenBrowserReaction.APPLY_FORTRESS
        )
        for (reaction in reactions) {
            val original = HiddenBrowserShieldConfig(
                isEnabled = true,
                appRules = linkedMapOf(
                    "com.whatsapp" to HiddenBrowserBlockMode.BOTH,
                    "org.telegram.messenger" to HiddenBrowserBlockMode.WEBVIEW_ONLY,
                    "com.instagram.android" to HiddenBrowserBlockMode.CUSTOM_TABS_ONLY
                ),
                reaction = reaction,
                freezeDurationMinutes = 60,
                targetFortressId = if (reaction == HiddenBrowserReaction.APPLY_FORTRESS) "fortress_42" else null
            )
            val restored = HiddenBrowserShieldConfig.fromJson(original.toJson())
            assertEquals(original, restored)
        }
    }

    @Test
    fun normalized_trimsKeysDropsBlanksClampsFreezeMinutesAndBlanksFortressId() {
        val raw = HiddenBrowserShieldConfig(
            isEnabled = true,
            appRules = linkedMapOf(
                "  com.whatsapp  " to HiddenBrowserBlockMode.BOTH,
                "   " to HiddenBrowserBlockMode.WEBVIEW_ONLY,
                "" to HiddenBrowserBlockMode.CUSTOM_TABS_ONLY
            ),
            reaction = HiddenBrowserReaction.EXIT_AND_FREEZE,
            freezeDurationMinutes = 0,
            targetFortressId = "   "
        )
        val normLow = raw.normalized()
        assertEquals(mapOf("com.whatsapp" to HiddenBrowserBlockMode.BOTH), normLow.appRules)
        assertEquals(HiddenBrowserShieldConfig.MIN_FREEZE_MINUTES, normLow.freezeDurationMinutes)
        assertNull(normLow.targetFortressId)

        val normHigh = raw.copy(freezeDurationMinutes = 9_999, targetFortressId = "  my_fortress  ").normalized()
        assertEquals(HiddenBrowserShieldConfig.MAX_FREEZE_MINUTES, normHigh.freezeDurationMinutes)
        assertEquals("my_fortress", normHigh.targetFortressId)
    }

    @Test
    fun targetingHelpers_respectEnabledFlagAndPerAppModes() {
        val rules = mapOf(
            "com.both.app" to HiddenBrowserBlockMode.BOTH,
            "com.webview.app" to HiddenBrowserBlockMode.WEBVIEW_ONLY,
            "com.ct.app" to HiddenBrowserBlockMode.CUSTOM_TABS_ONLY
        )

        val disabled = HiddenBrowserShieldConfig(isEnabled = false, appRules = rules)
        assertFalse(disabled.isEffectivelyActive())
        assertFalse(disabled.isWebViewTargeted("com.both.app"))
        assertFalse(disabled.isCustomTabsTargeted("com.both.app"))
        assertFalse(disabled.hasAnyCustomTabsTarget())

        val enabled = HiddenBrowserShieldConfig(isEnabled = true, appRules = rules)
        assertTrue(enabled.isEffectivelyActive())

        assertTrue(enabled.isWebViewTargeted("com.both.app"))
        assertTrue(enabled.isWebViewTargeted("com.webview.app"))
        assertFalse(enabled.isWebViewTargeted("com.ct.app"))
        assertFalse(enabled.isWebViewTargeted("com.other.app"))

        assertTrue(enabled.isCustomTabsTargeted("com.both.app"))
        assertFalse(enabled.isCustomTabsTargeted("com.webview.app"))
        assertTrue(enabled.isCustomTabsTargeted("com.ct.app"))
        assertFalse(enabled.isCustomTabsTargeted("com.other.app"))

        assertTrue(enabled.hasAnyCustomTabsTarget())

        val webViewOnlyConfig = HiddenBrowserShieldConfig(
            isEnabled = true,
            appRules = mapOf("com.webview.app" to HiddenBrowserBlockMode.WEBVIEW_ONLY)
        )
        assertFalse(webViewOnlyConfig.hasAnyCustomTabsTarget())
    }
}
