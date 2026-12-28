package com.drmohammed.antiporn.waqfa

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaDhikrOption
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.drmohammed.antiporn.waqfa.model.WaqfaRapidTapAction
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReaction
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReactionType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaqfaConfigTest {

    @Test
    fun `test default WaqfaConfig values`() {
        val config = WaqfaConfig()
        assertFalse(config.isEnabled)
        assertTrue(config.targetPackages.isEmpty())
        assertEquals(listOf(5, 10, 15), config.quickDurationsMinutes)
        assertFalse(config.isReasonRequired)
        assertEquals(WaqfaTimeoutReactionType.EXIT_AND_FREEZE, config.timeoutReactionType)
        assertEquals(3, config.cooldownMinutes)
        assertFalse(config.allowOpenSession)
        assertTrue(config.allowCustomDuration)
        assertTrue(config.isProgressiveDelayEnabled)
        assertEquals(WaqfaPauseMode.DHIKR_COUNTER, config.pauseMode)
        assertEquals(10, config.dhikrTargetCount)
        assertEquals(WaqfaConfig.DEFAULT_DHIKR_TARGET_COUNT, config.dhikrTargetCount)
        assertEquals(WaqfaDhikrOption.RANDOM.id, config.dhikrOptionId)
        assertEquals("", config.dhikrCustomPhrase)
        assertTrue(config.dhikrHapticEnabled)
        assertEquals(WaqfaRapidTapAction.IGNORE_RAPID_TAP, config.dhikrRapidTapAction)
        assertEquals("", config.dhikrRapidTapMessage)
        assertFalse(config.showGateStatsDuringPause)
    }

    @Test
    fun `test WaqfaConfig toMap and fromMap serialization roundtrip`() {
        val original = WaqfaConfig(
            isEnabled = true,
            targetPackages = setOf("com.google.android.youtube", "org.telegram.messenger"),
            quickDurationsMinutes = listOf(5, 15, 45),
            isReasonRequired = true,
            timeoutReactionType = WaqfaTimeoutReactionType.EXIT_AND_FREEZE,
            cooldownMinutes = 5,
            allowOpenSession = true,
            allowCustomDuration = false,
            isProgressiveDelayEnabled = false,
            pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
            dhikrTargetCount = 50,
            dhikrOptionId = WaqfaDhikrOption.CUSTOM.id,
            dhikrCustomPhrase = "أستغفر الله العظيم"
        )

        val map = original.toMap()
        val restored = WaqfaConfig.fromMap(map)

        assertEquals(original.isEnabled, restored.isEnabled)
        assertEquals(original.targetPackages, restored.targetPackages)
        assertEquals(original.quickDurationsMinutes, restored.quickDurationsMinutes)
        assertEquals(original.isReasonRequired, restored.isReasonRequired)
        assertEquals(original.timeoutReactionType, restored.timeoutReactionType)
        assertEquals(original.cooldownMinutes, restored.cooldownMinutes)
        assertEquals(original.allowOpenSession, restored.allowOpenSession)
        assertEquals(original.allowCustomDuration, restored.allowCustomDuration)
        assertEquals(original.isProgressiveDelayEnabled, restored.isProgressiveDelayEnabled)
        assertEquals(original.pauseMode, restored.pauseMode)
        assertEquals(original.dhikrTargetCount, restored.dhikrTargetCount)
        assertEquals(original.dhikrOptionId, restored.dhikrOptionId)
        assertEquals(original.dhikrCustomPhrase, restored.dhikrCustomPhrase)
    }

    @Test
    fun `test WaqfaConfig toJson and fromJson serialization roundtrip`() {
        val original = WaqfaConfig(
            isEnabled = true,
            targetPackages = setOf("com.instagram.android"),
            quickDurationsMinutes = listOf(10, 20),
            isReasonRequired = true,
            timeoutReactionType = WaqfaTimeoutReactionType.NOTIFY_ONLY,
            cooldownMinutes = 2,
            allowOpenSession = true,
            allowCustomDuration = true,
            isProgressiveDelayEnabled = false,
            pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
            dhikrTargetCount = 100,
            dhikrOptionId = WaqfaDhikrOption.SALAWAT.id,
            dhikrCustomPhrase = "سبحان الله وبحمده"
        )

        val json = original.toJson()
        val restored = WaqfaConfig.fromJson(json)

        assertEquals(original.isEnabled, restored.isEnabled)
        assertEquals(original.targetPackages, restored.targetPackages)
        assertEquals(original.quickDurationsMinutes, restored.quickDurationsMinutes)
        assertEquals(original.isReasonRequired, restored.isReasonRequired)
        assertEquals(original.timeoutReactionType, restored.timeoutReactionType)
        assertEquals(original.cooldownMinutes, restored.cooldownMinutes)
        assertEquals(original.allowOpenSession, restored.allowOpenSession)
        assertEquals(original.allowCustomDuration, restored.allowCustomDuration)
        assertEquals(original.isProgressiveDelayEnabled, restored.isProgressiveDelayEnabled)
        assertEquals(original.pauseMode, restored.pauseMode)
        assertEquals(original.dhikrTargetCount, restored.dhikrTargetCount)
        assertEquals(original.dhikrOptionId, restored.dhikrOptionId)
        assertEquals(original.dhikrCustomPhrase, restored.dhikrCustomPhrase)
    }

    @Test
    fun `test WaqfaConfig backward compatibility with null or empty inputs`() {
        val fromNullMap = WaqfaConfig.fromMap(null)
        assertFalse(fromNullMap.isEnabled)
        assertEquals(WaqfaTimeoutReactionType.EXIT_AND_FREEZE, fromNullMap.timeoutReactionType)
        assertEquals(WaqfaPauseMode.DHIKR_COUNTER, fromNullMap.pauseMode)
        assertEquals(10, fromNullMap.dhikrTargetCount)
        assertEquals(WaqfaDhikrOption.RANDOM.id, fromNullMap.dhikrOptionId)
        assertEquals(WaqfaRapidTapAction.IGNORE_RAPID_TAP, fromNullMap.dhikrRapidTapAction)
        assertEquals("", fromNullMap.dhikrCustomPhrase)

        val fromNullJson = WaqfaConfig.fromJson(null)
        assertFalse(fromNullJson.isEnabled)

        val fromEmptyJson = WaqfaConfig.fromJson(JSONObject())
        assertFalse(fromEmptyJson.isEnabled)
        assertEquals(WaqfaTimeoutReactionType.EXIT_AND_FREEZE, fromEmptyJson.timeoutReactionType)
        assertTrue(fromEmptyJson.isProgressiveDelayEnabled)
        assertEquals(WaqfaPauseMode.DHIKR_COUNTER, fromEmptyJson.pauseMode)
        assertEquals(10, fromEmptyJson.dhikrTargetCount)
        assertEquals(WaqfaDhikrOption.RANDOM.id, fromEmptyJson.dhikrOptionId)
        assertEquals(WaqfaRapidTapAction.IGNORE_RAPID_TAP, fromEmptyJson.dhikrRapidTapAction)
        assertEquals("", fromEmptyJson.dhikrCustomPhrase)

        val explicitLegacyMap = mapOf(
            "pauseMode" to "TIMED_BREATHING",
            "timeoutReactionType" to "EXIT_ONLY",
            "dhikrOptionId" to "subhanallah",
            "dhikrRapidTapAction" to "WARN_ONLY"
        )
        val restoredLegacyMap = WaqfaConfig.fromMap(explicitLegacyMap)
        assertEquals(WaqfaPauseMode.TIMED_BREATHING, restoredLegacyMap.pauseMode)
        assertEquals(WaqfaTimeoutReactionType.EXIT_ONLY, restoredLegacyMap.timeoutReactionType)
        assertEquals(WaqfaDhikrOption.SUBHANALLAH.id, restoredLegacyMap.dhikrOptionId)
        assertEquals(WaqfaRapidTapAction.WARN_ONLY, restoredLegacyMap.dhikrRapidTapAction)

        val explicitLegacyJson = JSONObject().apply {
            put("pauseMode", "TIMED_BREATHING")
            put("timeoutReactionType", "EXIT_ONLY")
            put("dhikrOptionId", "subhanallah")
            put("dhikrRapidTapAction", "WARN_ONLY")
        }
        val restoredLegacyJson = WaqfaConfig.fromJson(explicitLegacyJson)
        assertEquals(WaqfaPauseMode.TIMED_BREATHING, restoredLegacyJson.pauseMode)
        assertEquals(WaqfaTimeoutReactionType.EXIT_ONLY, restoredLegacyJson.timeoutReactionType)
        assertEquals(WaqfaDhikrOption.SUBHANALLAH.id, restoredLegacyJson.dhikrOptionId)
        assertEquals(WaqfaRapidTapAction.WARN_ONLY, restoredLegacyJson.dhikrRapidTapAction)
    }

    @Test
    fun `test WaqfaConfig clamps dhikr fields and handles invalid values`() {
        val longCustom = "  " + "ذ".repeat(85) + "  "
        val mapLow = mapOf(
            "pauseMode" to "UNKNOWN_MODE",
            "dhikrTargetCount" to 5,
            "dhikrOptionId" to "invalid_id",
            "dhikrCustomPhrase" to longCustom
        )
        val restoredLow = WaqfaConfig.fromMap(mapLow)
        assertEquals(WaqfaPauseMode.DHIKR_COUNTER, restoredLow.pauseMode)
        assertEquals(WaqfaConfig.MIN_DHIKR_TARGET_COUNT, restoredLow.dhikrTargetCount)
        assertEquals(WaqfaDhikrOption.SUBHANALLAH.id, restoredLow.dhikrOptionId)
        assertEquals(WaqfaConfig.MAX_DHIKR_CUSTOM_LENGTH, restoredLow.dhikrCustomPhrase.length)

        val jsonHigh = JSONObject().apply {
            put("pauseMode", "BAD")
            put("dhikrTargetCount", 500)
            put("dhikrOptionId", "non_existent")
            put("dhikrCustomPhrase", longCustom)
        }
        val restoredHigh = WaqfaConfig.fromJson(jsonHigh)
        assertEquals(WaqfaPauseMode.DHIKR_COUNTER, restoredHigh.pauseMode)
        assertEquals(WaqfaConfig.MAX_DHIKR_TARGET_COUNT, restoredHigh.dhikrTargetCount)
        assertEquals(WaqfaDhikrOption.SUBHANALLAH.id, restoredHigh.dhikrOptionId)
        assertEquals(WaqfaConfig.MAX_DHIKR_CUSTOM_LENGTH, restoredHigh.dhikrCustomPhrase.length)

        val jsonNullFields = JSONObject().apply {
            put("pauseMode", JSONObject.NULL)
            put("dhikrOptionId", JSONObject.NULL)
            put("dhikrCustomPhrase", JSONObject.NULL)
        }
        val restoredNullFields = WaqfaConfig.fromJson(jsonNullFields)
        assertEquals(WaqfaPauseMode.DHIKR_COUNTER, restoredNullFields.pauseMode)
        assertEquals(WaqfaDhikrOption.RANDOM.id, restoredNullFields.dhikrOptionId)
        assertEquals("", restoredNullFields.dhikrCustomPhrase)
    }

    @Test
    fun `test WaqfaDhikrOption resolvePhrase handles presets custom and random`() {
        assertEquals(5, WaqfaDhikrOption.builtInPresets.size)
        assertEquals(WaqfaDhikrOption.SUBHANALLAH, WaqfaDhikrOption.fromId("unknown"))
        assertEquals(
            "الحمد لله",
            WaqfaDhikrOption.resolvePhrase(WaqfaDhikrOption.ALHAMDULILLAH.id, null)
        )
        assertEquals(
            "لا حول ولا قوة إلا بالله",
            WaqfaDhikrOption.resolvePhrase(WaqfaDhikrOption.CUSTOM.id, "  لا حول ولا قوة إلا بالله  ")
        )
        assertEquals(
            WaqfaDhikrOption.SUBHANALLAH.defaultPhrase,
            WaqfaDhikrOption.resolvePhrase(WaqfaDhikrOption.CUSTOM.id, "   ")
        )
        assertEquals(
            WaqfaDhikrOption.builtInPresets[2].defaultPhrase,
            WaqfaDhikrOption.resolvePhrase(WaqfaDhikrOption.RANDOM.id, null, randomIndex = 2)
        )
        assertEquals(
            WaqfaDhikrOption.builtInPresets[4].defaultPhrase,
            WaqfaDhikrOption.resolvePhrase(WaqfaDhikrOption.RANDOM.id, null, randomIndex = -1)
        )
        assertEquals(
            "LOC:salawat",
            WaqfaDhikrOption.resolvePhrase(WaqfaDhikrOption.SALAWAT.id, null) { "LOC:${it.id}" }
        )
        assertEquals(
            "سبحان الله",
            WaqfaConfig.sanitizeCustomPhrase("  \u202Eسبحان\n\tالله\u0007  ")
        )
        val longWithEmoji = "a".repeat(WaqfaConfig.MAX_DHIKR_CUSTOM_LENGTH - 1) + "\uD83D\uDE00"
        val sanitized = WaqfaConfig.sanitizeCustomPhrase(longWithEmoji)
        assertEquals(WaqfaConfig.MAX_DHIKR_CUSTOM_LENGTH - 1, sanitized.length)
    }

    @Test
    fun `test DevicePolicyBundle roundtrip with WaqfaConfig`() {
        val waqfa = WaqfaConfig(
            isEnabled = true,
            targetPackages = setOf("com.example.test"),
            timeoutReactionType = WaqfaTimeoutReactionType.EXIT_AND_FREEZE,
            cooldownMinutes = 4
        )
        val bundle = DevicePolicyBundle.defaultPolicy().copy(waqfaConfig = waqfa)

        val jsonStr = bundle.toJson()
        val restored = DevicePolicyBundle.fromJson(jsonStr)

        assertEquals(waqfa.isEnabled, restored.waqfaConfig.isEnabled)
        assertEquals(waqfa.targetPackages, restored.waqfaConfig.targetPackages)
        assertEquals(waqfa.timeoutReactionType, restored.waqfaConfig.timeoutReactionType)
        assertEquals(waqfa.cooldownMinutes, restored.waqfaConfig.cooldownMinutes)
    }

    @Test
    fun `test WaqfaTimeoutReaction strategy factory`() {
        val r1 = WaqfaTimeoutReaction.fromType(WaqfaTimeoutReactionType.EXIT_ONLY)
        assertTrue(r1 is WaqfaTimeoutReaction.ExitOnly)

        val r2 = WaqfaTimeoutReaction.fromType(WaqfaTimeoutReactionType.EXIT_AND_FREEZE, 7)
        assertTrue(r2 is WaqfaTimeoutReaction.ExitAndFreeze)
        assertEquals(7, (r2 as WaqfaTimeoutReaction.ExitAndFreeze).cooldownMinutes)

        val r3 = WaqfaTimeoutReaction.fromType(WaqfaTimeoutReactionType.NOTIFY_ONLY)
        assertTrue(r3 is WaqfaTimeoutReaction.NotifyOnly)
    }

    @Test
    fun `test new dhikr customization fields roundtrip map and json`() {
        val original = WaqfaConfig(
            pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
            dhikrHapticEnabled = false,
            dhikrRapidTapAction = WaqfaRapidTapAction.RETREAT_HOME,
            dhikrRapidTapMessage = "اذكر الله بتأنٍ",
            showGateStatsDuringPause = true
        )

        val fromMap = WaqfaConfig.fromMap(original.toMap())
        assertFalse(fromMap.dhikrHapticEnabled)
        assertEquals(WaqfaRapidTapAction.RETREAT_HOME, fromMap.dhikrRapidTapAction)
        assertEquals("اذكر الله بتأنٍ", fromMap.dhikrRapidTapMessage)
        assertTrue(fromMap.showGateStatsDuringPause)

        val fromJson = WaqfaConfig.fromJson(original.toJson())
        assertFalse(fromJson.dhikrHapticEnabled)
        assertEquals(WaqfaRapidTapAction.RETREAT_HOME, fromJson.dhikrRapidTapAction)
        assertEquals("اذكر الله بتأنٍ", fromJson.dhikrRapidTapMessage)
        assertTrue(fromJson.showGateStatsDuringPause)
    }

    @Test
    fun `test legacy payload without new dhikr fields uses safe defaults`() {
        val legacyMap = mapOf(
            "isEnabled" to true,
            "pauseMode" to WaqfaPauseMode.DHIKR_COUNTER.name,
            "dhikrTargetCount" to 33
        )
        val fromMap = WaqfaConfig.fromMap(legacyMap)
        assertTrue(fromMap.dhikrHapticEnabled)
        assertEquals(WaqfaRapidTapAction.IGNORE_RAPID_TAP, fromMap.dhikrRapidTapAction)
        assertEquals("", fromMap.dhikrRapidTapMessage)
        assertFalse(fromMap.showGateStatsDuringPause)

        val legacyJson = JSONObject().apply {
            put("isEnabled", true)
            put("pauseMode", WaqfaPauseMode.DHIKR_COUNTER.name)
            put("dhikrTargetCount", 33)
        }
        val fromJson = WaqfaConfig.fromJson(legacyJson)
        assertTrue(fromJson.dhikrHapticEnabled)
        assertEquals(WaqfaRapidTapAction.IGNORE_RAPID_TAP, fromJson.dhikrRapidTapAction)
        assertEquals("", fromJson.dhikrRapidTapMessage)
        assertFalse(fromJson.showGateStatsDuringPause)

        val nullJson = JSONObject().apply {
            put("dhikrHapticEnabled", JSONObject.NULL)
            put("dhikrRapidTapAction", JSONObject.NULL)
            put("dhikrRapidTapMessage", JSONObject.NULL)
            put("showGateStatsDuringPause", JSONObject.NULL)
        }
        val fromNullJson = WaqfaConfig.fromJson(nullJson)
        assertTrue(fromNullJson.dhikrHapticEnabled)
        assertEquals(WaqfaRapidTapAction.IGNORE_RAPID_TAP, fromNullJson.dhikrRapidTapAction)
        assertEquals("", fromNullJson.dhikrRapidTapMessage)
        assertFalse(fromNullJson.showGateStatsDuringPause)
    }

    @Test
    fun `test sanitizeWarningMessage strips control chars and caps at 80 chars`() {
        assertEquals(
            "تمهل واذكر الله",
            WaqfaConfig.sanitizeWarningMessage("  \u202Eتمهل\n\tواذكر الله\u0007  ")
        )
        val overLimit = "أ".repeat(120)
        assertEquals(
            WaqfaConfig.MAX_DHIKR_WARNING_LENGTH,
            WaqfaConfig.sanitizeWarningMessage(overLimit).length
        )
        val withEmojiAtBoundary = "a".repeat(WaqfaConfig.MAX_DHIKR_WARNING_LENGTH - 1) + "\uD83D\uDE00"
        assertEquals(
            WaqfaConfig.MAX_DHIKR_WARNING_LENGTH - 1,
            WaqfaConfig.sanitizeWarningMessage(withEmojiAtBoundary).length
        )
    }

    @Test
    fun `test WaqfaRapidTapAction fromNameOrDefault is locale independent`() {
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale("tr", "TR"))
            assertEquals(
                WaqfaRapidTapAction.IGNORE_RAPID_TAP,
                WaqfaRapidTapAction.fromNameOrDefault("ignore_rapid_tap")
            )
            assertEquals(
                WaqfaRapidTapAction.RETREAT_HOME,
                WaqfaRapidTapAction.fromNameOrDefault("retreat_home")
            )
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }
}
