package com.drmohammed.antiporn.data

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DevicePolicyBundleTest {

    @Test
    fun testDefaultPolicy_hasExpectedSecurityDefaults() {
        val policy = DevicePolicyBundle.defaultPolicy()
        assertEquals(20, policy.curfewStartHour)
        assertEquals(0, policy.curfewStartMinute)
        assertEquals(7, policy.curfewEndHour)
        assertEquals(0, policy.curfewEndMinute)
        assertFalse(policy.isCurfewEnabled)
        assertFalse(policy.isWeekendCurfewEnabled)
        assertEquals(20, policy.weekendCurfewStartHour)
        assertEquals(0, policy.weekendCurfewStartMinute)
        assertEquals(7, policy.weekendCurfewEndHour)
        assertEquals(0, policy.weekendCurfewEndMinute)
        assertEquals(com.drmohammed.antiporn.curfew.CurfewConfig.DEFAULT_VPN_BLACKHOLE_ENABLED, policy.isVpnBlackholeEnabled)
        assertTrue(policy.isVpnBlackholeEnabled)
        assertTrue(policy.isIncognitoBlocked)
        assertFalse(policy.lockNewInstallsUntilApproved)
        assertFalse(policy.isScreenAiEnabledGlobally)
        assertEquals(DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION, policy.screenAiSchemaVersion)
        assertTrue(policy.customBlacklistPackages.isEmpty())
        assertEquals(com.drmohammed.antiporn.curfew.CurfewConfig.STATIC_WHITELIST, policy.customCurfewWhitelistPackages)
        assertTrue(policy.curfewVpnBypassPackages.isEmpty())
        assertTrue(policy.protectedAppPackages.isEmpty())
        assertEquals(DevicePolicyBundle.BROWSER_FILTER_OFF, policy.browserFilterMode)
        assertFalse(policy.isFullSystemFilteringEnabled)
        assertFalse(policy.isAdBlockingEnabled)
        assertFalse(policy.isLocalVpnFallbackEnabled)
        assertTrue(policy.customBlockedUrls.isEmpty())
        assertTrue(policy.customAllowedUrls.isEmpty())
        assertTrue(policy.isSelfControlAllowed)
        assertFalse(policy.isDateTimeLocked)
        assertTrue(policy.isClearAppDataAllowed)
        assertTrue(policy.isDualAppsAllowed)
        assertEquals(DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST, policy.dnsHost)
        assertTrue(policy.isBlockExternalVpnEnabled)
        assertEquals(com.drmohammed.antiporn.curfew.CurfewConfig.getDefaultFallbackTimeZone(), policy.timeZoneId)
        assertEquals(1L, policy.version)
        assertNull(policy.remoteTeardownRequestedAt)
    }

    @Test
    fun testBrowserFilterMode_coercesOutOfBoundsValues() {
        val jsonTooHigh = """{"browserFilterMode": 99}"""
        assertEquals(DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY, DevicePolicyBundle.fromJson(jsonTooHigh).browserFilterMode)

        val jsonNegative = """{"browserFilterMode": -5}"""
        assertEquals(DevicePolicyBundle.BROWSER_FILTER_OFF, DevicePolicyBundle.fromJson(jsonNegative).browserFilterMode)

        val mapTooHigh = mapOf("browserFilterMode" to 50)
        assertEquals(DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY, DevicePolicyBundle.fromMap(mapTooHigh).browserFilterMode)

        val mapNegative = mapOf("browserFilterMode" to -10)
        assertEquals(DevicePolicyBundle.BROWSER_FILTER_OFF, DevicePolicyBundle.fromMap(mapNegative).browserFilterMode)

        val mapString = mapOf("browserFilterMode" to "1")
        assertEquals(DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST, DevicePolicyBundle.fromMap(mapString).browserFilterMode)
    }

    @Test
    fun testBrowserFilterUrls_handlesNullAndMalformedEntriesSafely() {
        val jsonWithNullEntries = """
            {
                "browserFilterMode": 1,
                "customBlockedUrls": ["site1.com", null, "", "   ", "site2.com"],
                "customAllowedUrls": [null, "allowed.com"]
            }
        """.trimIndent()
        val parsed = DevicePolicyBundle.fromJson(jsonWithNullEntries)
        assertEquals(DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST, parsed.browserFilterMode)
        assertEquals(setOf("site1.com", "site2.com"), parsed.customBlockedUrls)
        assertEquals(setOf("allowed.com"), parsed.customAllowedUrls)
    }

    @Test
    fun testSelfControlAllowed_deserializationEdgeCases() {
        val jsonExplicitFalse = """{"isSelfControlAllowed": false}"""
        assertFalse(DevicePolicyBundle.fromJson(jsonExplicitFalse).isSelfControlAllowed)

        val jsonExplicitTrue = """{"isSelfControlAllowed": true}"""
        assertTrue(DevicePolicyBundle.fromJson(jsonExplicitTrue).isSelfControlAllowed)

        val mapExplicitFalse = mapOf("isSelfControlAllowed" to false)
        assertFalse(DevicePolicyBundle.fromMap(mapExplicitFalse).isSelfControlAllowed)

        val mapExplicitTrue = mapOf("isSelfControlAllowed" to true)
        assertTrue(DevicePolicyBundle.fromMap(mapExplicitTrue).isSelfControlAllowed)
    }

    @Test
    fun testGranularSelfControlPermissions_defaultsAndSerializationEdgeCases() {
        val defaultBundle = DevicePolicyBundle()
        assertTrue(defaultBundle.isSelfControlAllowed)
        assertTrue(defaultBundle.selfControlCurfewAllowed)
        assertTrue(defaultBundle.selfControlWebAllowed)
        assertTrue(defaultBundle.selfControlAppsAllowed)
        assertTrue(defaultBundle.selfControlWaqfaAllowed)
        assertTrue(defaultBundle.selfControlPageShieldAllowed)
        assertTrue(defaultBundle.selfControlWordShieldAllowed)
        assertTrue(defaultBundle.selfControlNewAppsAllowed)
        assertTrue(defaultBundle.selfControlFortressesAllowed)
        assertTrue(defaultBundle.selfControlFortressUnlockAllowed)
        assertTrue(defaultBundle.selfControlOtherSettingsAllowed)

        val emptyJsonBundle = DevicePolicyBundle.fromJson("{}")
        assertTrue(emptyJsonBundle.isSelfControlAllowed)
        assertTrue(emptyJsonBundle.selfControlCurfewAllowed)
        assertTrue(emptyJsonBundle.selfControlWebAllowed)
        assertTrue(emptyJsonBundle.selfControlAppsAllowed)
        assertTrue(emptyJsonBundle.selfControlWaqfaAllowed)
        assertTrue(emptyJsonBundle.selfControlPageShieldAllowed)
        assertTrue(emptyJsonBundle.selfControlWordShieldAllowed)
        assertTrue(emptyJsonBundle.selfControlNewAppsAllowed)
        assertTrue(emptyJsonBundle.selfControlFortressesAllowed)
        assertTrue(emptyJsonBundle.selfControlFortressUnlockAllowed)
        assertTrue(emptyJsonBundle.selfControlOtherSettingsAllowed)

        val emptyMapBundle = DevicePolicyBundle.fromMap(emptyMap())
        assertTrue(emptyMapBundle.isSelfControlAllowed)
        assertTrue(emptyMapBundle.selfControlCurfewAllowed)
        assertTrue(emptyMapBundle.selfControlWebAllowed)
        assertTrue(emptyMapBundle.selfControlAppsAllowed)
        assertTrue(emptyMapBundle.selfControlWaqfaAllowed)
        assertTrue(emptyMapBundle.selfControlPageShieldAllowed)
        assertTrue(emptyMapBundle.selfControlWordShieldAllowed)
        assertTrue(emptyMapBundle.selfControlNewAppsAllowed)
        assertTrue(emptyMapBundle.selfControlFortressesAllowed)
        assertTrue(emptyMapBundle.selfControlFortressUnlockAllowed)
        assertTrue(emptyMapBundle.selfControlOtherSettingsAllowed)

        val jsonExplicit = """
            {
                "selfControlCurfewAllowed": false,
                "selfControlWebAllowed": false,
                "selfControlAppsAllowed": false,
                "selfControlWaqfaAllowed": false,
                "selfControlPageShieldAllowed": false,
                "selfControlWordShieldAllowed": false,
                "selfControlNewAppsAllowed": false,
                "selfControlFortressesAllowed": false,
                "selfControlFortressUnlockAllowed": false,
                "selfControlOtherSettingsAllowed": false
            }
        """.trimIndent()
        val parsedJson = DevicePolicyBundle.fromJson(jsonExplicit)
        assertFalse(parsedJson.selfControlCurfewAllowed)
        assertFalse(parsedJson.selfControlWebAllowed)
        assertFalse(parsedJson.selfControlAppsAllowed)
        assertFalse(parsedJson.selfControlWaqfaAllowed)
        assertFalse(parsedJson.selfControlPageShieldAllowed)
        assertFalse(parsedJson.selfControlWordShieldAllowed)
        assertFalse(parsedJson.selfControlNewAppsAllowed)
        assertFalse(parsedJson.selfControlFortressesAllowed)
        assertFalse(parsedJson.selfControlFortressUnlockAllowed)
        assertFalse(parsedJson.selfControlOtherSettingsAllowed)

        val roundtrip = DevicePolicyBundle.fromJson(parsedJson.toJson())
        assertEquals(parsedJson.selfControlCurfewAllowed, roundtrip.selfControlCurfewAllowed)
        assertEquals(parsedJson.selfControlWebAllowed, roundtrip.selfControlWebAllowed)
        assertEquals(parsedJson.selfControlAppsAllowed, roundtrip.selfControlAppsAllowed)
        assertEquals(parsedJson.selfControlWaqfaAllowed, roundtrip.selfControlWaqfaAllowed)
        assertEquals(parsedJson.selfControlPageShieldAllowed, roundtrip.selfControlPageShieldAllowed)
        assertEquals(parsedJson.selfControlWordShieldAllowed, roundtrip.selfControlWordShieldAllowed)
        assertEquals(parsedJson.selfControlNewAppsAllowed, roundtrip.selfControlNewAppsAllowed)
        assertEquals(parsedJson.selfControlFortressesAllowed, roundtrip.selfControlFortressesAllowed)
        assertEquals(parsedJson.selfControlFortressUnlockAllowed, roundtrip.selfControlFortressUnlockAllowed)
        assertEquals(parsedJson.selfControlOtherSettingsAllowed, roundtrip.selfControlOtherSettingsAllowed)

        val map = parsedJson.toMap()
        val fromMap = DevicePolicyBundle.fromMap(map)
        assertEquals(parsedJson.selfControlCurfewAllowed, fromMap.selfControlCurfewAllowed)
        assertEquals(parsedJson.selfControlWebAllowed, fromMap.selfControlWebAllowed)
        assertEquals(parsedJson.selfControlAppsAllowed, fromMap.selfControlAppsAllowed)
        assertEquals(parsedJson.selfControlWaqfaAllowed, fromMap.selfControlWaqfaAllowed)
        assertEquals(parsedJson.selfControlPageShieldAllowed, fromMap.selfControlPageShieldAllowed)
        assertEquals(parsedJson.selfControlWordShieldAllowed, fromMap.selfControlWordShieldAllowed)
        assertEquals(parsedJson.selfControlNewAppsAllowed, fromMap.selfControlNewAppsAllowed)
        assertEquals(parsedJson.selfControlFortressesAllowed, fromMap.selfControlFortressesAllowed)
        assertEquals(parsedJson.selfControlFortressUnlockAllowed, fromMap.selfControlFortressUnlockAllowed)
        assertEquals(parsedJson.selfControlOtherSettingsAllowed, fromMap.selfControlOtherSettingsAllowed)
    }

    @Test
    fun testGuardianPolicyConstruction_ensuresSupervisionInvariants() {
        val baseDefault = DevicePolicyBundle.defaultPolicy()
        assertFalse(baseDefault.isSupervised)
        org.junit.Assert.assertNull(baseDefault.guardianUid)

        val myUid = "guardian_uid_123"
        val myName = "Guardian Device"
        val configuredPolicy = baseDefault.copy(
            guardianUid = baseDefault.guardianUid?.takeIf { it.isNotBlank() } ?: myUid,
            guardianName = baseDefault.guardianName?.takeIf { it.isNotBlank() } ?: myName,
            isSupervised = true
        )

        assertTrue(configuredPolicy.isSupervised)
        assertEquals("guardian_uid_123", configuredPolicy.guardianUid)
        assertEquals("Guardian Device", configuredPolicy.guardianName)

        val serializedMap = configuredPolicy.toMap()
        assertEquals(true, serializedMap["isSupervised"])
        assertEquals("guardian_uid_123", serializedMap["guardianUid"])
        assertEquals("Guardian Device", serializedMap["guardianName"])
    }

    @Test
    fun testWardCapabilityFields_excludedFromToMap_butRoundTrippedInFromMapAndJson() {
        val populated = DevicePolicyBundle(
            wardHasAccessibilityService = true,
            wardHasUsageStats = false,
            wardCanWriteSecureSettings = true,
            wardCapabilitiesUpdatedAt = 1791234567890L,
            wardA11yTamperAt = 1791234500000L,
            wardSdkInt = 35
        )

        // toMap() MUST NEVER output any of the 6 ward* telemetry keys so Guardian pushes never clobber them
        val map = populated.toMap()
        assertFalse(map.containsKey("wardHasAccessibilityService"))
        assertFalse(map.containsKey("wardHasUsageStats"))
        assertFalse(map.containsKey("wardCanWriteSecureSettings"))
        assertFalse(map.containsKey("wardCapabilitiesUpdatedAt"))
        assertFalse(map.containsKey("wardA11yTamperAt"))
        assertFalse(map.containsKey("wardSdkInt"))

        // fromMap() reads all 6 keys cleanly when present in Firestore document snapshots
        val firestoreDoc = map.toMutableMap().apply {
            put("wardHasAccessibilityService", true)
            put("wardHasUsageStats", false)
            put("wardCanWriteSecureSettings", true)
            put("wardCapabilitiesUpdatedAt", 1791234567890L)
            put("wardA11yTamperAt", 1791234500000L)
            put("wardSdkInt", 35)
        }
        val fromMapRestored = DevicePolicyBundle.fromMap(firestoreDoc)
        assertEquals(true, fromMapRestored.wardHasAccessibilityService)
        assertEquals(false, fromMapRestored.wardHasUsageStats)
        assertEquals(true, fromMapRestored.wardCanWriteSecureSettings)
        assertEquals(1791234567890L, fromMapRestored.wardCapabilitiesUpdatedAt)
        assertEquals(1791234500000L, fromMapRestored.wardA11yTamperAt)
        assertEquals(35, fromMapRestored.wardSdkInt)

        // toJson() + fromJson() round-trip all 6 keys cleanly for local cache and activity Intent extras
        val jsonStr = populated.toJson()
        val fromJsonRestored = DevicePolicyBundle.fromJson(jsonStr)
        assertEquals(true, fromJsonRestored.wardHasAccessibilityService)
        assertEquals(false, fromJsonRestored.wardHasUsageStats)
        assertEquals(true, fromJsonRestored.wardCanWriteSecureSettings)
        assertEquals(1791234567890L, fromJsonRestored.wardCapabilitiesUpdatedAt)
        assertEquals(1791234500000L, fromJsonRestored.wardA11yTamperAt)
        assertEquals(35, fromJsonRestored.wardSdkInt)

        // Default null/0 values round-trip cleanly too
        val defaultJsonRestored = DevicePolicyBundle.fromJson(DevicePolicyBundle.defaultPolicy().toJson())
        assertNull(defaultJsonRestored.wardHasAccessibilityService)
        assertNull(defaultJsonRestored.wardHasUsageStats)
        assertNull(defaultJsonRestored.wardCanWriteSecureSettings)
        assertEquals(0L, defaultJsonRestored.wardCapabilitiesUpdatedAt)
        assertEquals(0L, defaultJsonRestored.wardA11yTamperAt)
        assertNull(defaultJsonRestored.wardSdkInt)
    }

    @Test
    fun testWaqfaUseInstantAccessibilityMode_defaultFalseAndRoundTripsTrueInMapAndJson() {
        val defaultWaqfa = com.drmohammed.antiporn.waqfa.model.WaqfaConfig()
        assertFalse(defaultWaqfa.useInstantAccessibilityMode)

        // Legacy payload missing useInstantAccessibilityMode defaults to false
        assertFalse(
            com.drmohammed.antiporn.waqfa.model.WaqfaConfig.fromMap(mapOf("isEnabled" to true)).useInstantAccessibilityMode
        )
        assertFalse(
            com.drmohammed.antiporn.waqfa.model.WaqfaConfig.fromJson(org.json.JSONObject("""{"isEnabled": true}""")).useInstantAccessibilityMode
        )

        // Round-trip true in Map & JSON via DevicePolicyBundle
        val instantBundle = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = com.drmohammed.antiporn.waqfa.model.WaqfaConfig(
                isEnabled = true,
                targetPackages = setOf("com.instagram.android"),
                useInstantAccessibilityMode = true
            )
        )

        val restoredFromMap = DevicePolicyBundle.fromMap(instantBundle.toMap())
        assertTrue(restoredFromMap.waqfaConfig.useInstantAccessibilityMode)
        assertEquals(setOf("com.instagram.android"), restoredFromMap.waqfaConfig.targetPackages)

        val restoredFromJson = DevicePolicyBundle.fromJson(instantBundle.toJson())
        assertTrue(restoredFromJson.waqfaConfig.useInstantAccessibilityMode)
        assertEquals(setOf("com.instagram.android"), restoredFromJson.waqfaConfig.targetPackages)
    }

    @Test
    fun testBlockExternalVpn_defaultsToTrue_whenMissingInMapOrJson() {
        val map = mapOf<String, Any?>("version" to 1L)
        val bundleFromMap = DevicePolicyBundle.fromMap(map)
        assertTrue(bundleFromMap.isBlockExternalVpnEnabled)

        val json = "{}"
        val bundleFromJson = DevicePolicyBundle.fromJson(json)
        assertTrue(bundleFromJson.isBlockExternalVpnEnabled)
    }

    @Test
    fun testHasAllSelfControlPermissionsEnabled_trueByDefaultAndFalseIfAnyFlagDisabled() {
        assertTrue(DevicePolicyBundle().hasAllSelfControlPermissionsEnabled())
        assertTrue(DevicePolicyBundle.defaultPolicy().hasAllSelfControlPermissionsEnabled())
        assertTrue(DevicePolicyBundle.fromMap(emptyMap()).hasAllSelfControlPermissionsEnabled())
        assertTrue(DevicePolicyBundle.fromJson("{}").hasAllSelfControlPermissionsEnabled())

        val singleFlagDisabledVariants = listOf(
            DevicePolicyBundle().copy(isSelfControlAllowed = false),
            DevicePolicyBundle().copy(selfControlCurfewAllowed = false),
            DevicePolicyBundle().copy(selfControlWebAllowed = false),
            DevicePolicyBundle().copy(selfControlAppsAllowed = false),
            DevicePolicyBundle().copy(selfControlWaqfaAllowed = false),
            DevicePolicyBundle().copy(selfControlNewAppsAllowed = false),
            DevicePolicyBundle().copy(selfControlPageShieldAllowed = false),
            DevicePolicyBundle().copy(selfControlWordShieldAllowed = false),
            DevicePolicyBundle().copy(selfControlFortressesAllowed = false),
            DevicePolicyBundle().copy(selfControlFortressUnlockAllowed = false),
            DevicePolicyBundle().copy(selfControlOtherSettingsAllowed = false)
        )
        for (variant in singleFlagDisabledVariants) {
            assertFalse(variant.hasAllSelfControlPermissionsEnabled())
        }
    }

    @Test
    fun testWithAllSelfControlPermissionsEnabled_flipsAllTenFlagsToTrue() {
        val allFalse = DevicePolicyBundle(
            isSupervised = true,
            guardianUid = "guardian_uid_1",
            isSelfControlAllowed = false,
            selfControlCurfewAllowed = false,
            selfControlWebAllowed = false,
            selfControlAppsAllowed = false,
            selfControlWaqfaAllowed = false,
            selfControlNewAppsAllowed = false,
            selfControlPageShieldAllowed = false,
            selfControlWordShieldAllowed = false,
            selfControlFortressesAllowed = false,
            selfControlFortressUnlockAllowed = false,
            selfControlOtherSettingsAllowed = false
        )
        assertFalse(allFalse.hasAllSelfControlPermissionsEnabled())

        val normalized = allFalse.withAllSelfControlPermissionsEnabled()
        assertTrue(normalized.isSelfControlAllowed)
        assertTrue(normalized.selfControlCurfewAllowed)
        assertTrue(normalized.selfControlWebAllowed)
        assertTrue(normalized.selfControlAppsAllowed)
        assertTrue(normalized.selfControlWaqfaAllowed)
        assertTrue(normalized.selfControlNewAppsAllowed)
        assertTrue(normalized.selfControlPageShieldAllowed)
        assertTrue(normalized.selfControlWordShieldAllowed)
        assertTrue(normalized.selfControlFortressesAllowed)
        assertTrue(normalized.selfControlFortressUnlockAllowed)
        assertTrue(normalized.selfControlOtherSettingsAllowed)
        assertTrue(normalized.hasAllSelfControlPermissionsEnabled())
        // Non-permission fields remain preserved
        assertTrue(normalized.isSupervised)
        assertEquals("guardian_uid_1", normalized.guardianUid)
    }

    @Test
    fun testSelfControlOtherSettingsAllowed_roundtripTrueAndFalseViaJsonAndMap() {
        val allowedBundle = DevicePolicyBundle.defaultPolicy().copy(selfControlOtherSettingsAllowed = true)
        assertTrue(DevicePolicyBundle.fromJson(allowedBundle.toJson()).selfControlOtherSettingsAllowed)
        assertTrue(DevicePolicyBundle.fromMap(allowedBundle.toMap()).selfControlOtherSettingsAllowed)

        val deniedBundle = DevicePolicyBundle.defaultPolicy().copy(selfControlOtherSettingsAllowed = false)
        assertFalse(DevicePolicyBundle.fromJson(deniedBundle.toJson()).selfControlOtherSettingsAllowed)
        assertFalse(DevicePolicyBundle.fromMap(deniedBundle.toMap()).selfControlOtherSettingsAllowed)
    }

    @Test
    fun testLocalVpnFallbackEnabled_roundtripAndDefaultsFalseWhenAbsent() {
        assertFalse(DevicePolicyBundle.defaultPolicy().isLocalVpnFallbackEnabled)
        assertFalse(DevicePolicyBundle.fromMap(emptyMap()).isLocalVpnFallbackEnabled)
        assertFalse(DevicePolicyBundle.fromJsonOrNull("{}")!!.isLocalVpnFallbackEnabled)

        val enabledBundle = DevicePolicyBundle.defaultPolicy().copy(isLocalVpnFallbackEnabled = true)
        assertTrue(DevicePolicyBundle.fromMap(enabledBundle.toMap()).isLocalVpnFallbackEnabled)
        assertTrue(DevicePolicyBundle.fromJsonOrNull(enabledBundle.toJson())!!.isLocalVpnFallbackEnabled)
    }

    @Test
    fun testWordShieldConfig_roundtripAndNormalizationViaJsonAndMap() {
        val rawWordShield = com.drmohammed.antiporn.wordshield.model.WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("  BadWord ", "badword", "", "   ", "AnotherWord"),
            reaction = com.drmohammed.antiporn.wordshield.model.WordShieldReaction.APPLY_FORTRESS,
            freezeDurationMinutes = 9999,
            targetFortressId = "  custom_fortress_1  "
        )
        val bundle = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = rawWordShield,
            selfControlWordShieldAllowed = false
        )

        val fromJson = DevicePolicyBundle.fromJson(bundle.toJson())
        assertTrue(fromJson.wordShieldConfig.isEnabled)
        assertEquals(listOf("BadWord", "AnotherWord"), fromJson.wordShieldConfig.blockedWords)
        assertEquals(
            com.drmohammed.antiporn.wordshield.model.WordShieldReaction.APPLY_FORTRESS,
            fromJson.wordShieldConfig.reaction
        )
        assertEquals(1440, fromJson.wordShieldConfig.freezeDurationMinutes)
        assertEquals("custom_fortress_1", fromJson.wordShieldConfig.targetFortressId)
        assertFalse(fromJson.selfControlWordShieldAllowed)

        val fromMap = DevicePolicyBundle.fromMap(bundle.toMap())
        assertEquals(fromJson.wordShieldConfig, fromMap.wordShieldConfig)
        assertFalse(fromMap.selfControlWordShieldAllowed)
    }

    @Test
    fun testDualAppsAllowed_defaultAndSerializationRoundtrip() {
        assertTrue(DevicePolicyBundle.defaultPolicy().isDualAppsAllowed)
        assertTrue(DevicePolicyBundle.fromJsonOrNull("{}")!!.isDualAppsAllowed)
        assertTrue(DevicePolicyBundle.fromMap(emptyMap()).isDualAppsAllowed)

        val disabled = DevicePolicyBundle(isDualAppsAllowed = false)
        assertFalse(DevicePolicyBundle.fromJsonOrNull(disabled.toJson())!!.isDualAppsAllowed)
        assertFalse(DevicePolicyBundle.fromMap(disabled.toMap()).isDualAppsAllowed)
    }

    @Test
    fun testGalaxyStoreVisibleAndWardTelemetry_roundtripAndToMapExclusion() {
        assertFalse(DevicePolicyBundle.defaultPolicy().isGalaxyStoreVisible)
        assertFalse(DevicePolicyBundle.defaultPolicy().wardNeedsGalaxyStoreKsp)
        assertFalse(DevicePolicyBundle.defaultPolicy().wardHasKnoxServicePlugin)
        assertFalse(DevicePolicyBundle.fromJsonOrNull("{}")!!.isGalaxyStoreVisible)
        assertFalse(DevicePolicyBundle.fromMap(emptyMap()).isGalaxyStoreVisible)

        val bundle = DevicePolicyBundle(
            isGalaxyStoreVisible = true,
            wardNeedsGalaxyStoreKsp = true,
            wardHasKnoxServicePlugin = true
        )
        val map = bundle.toMap()
        assertEquals(true, map["isGalaxyStoreVisible"])
        assertFalse(map.containsKey("wardNeedsGalaxyStoreKsp"))
        assertFalse(map.containsKey("wardHasKnoxServicePlugin"))
        assertTrue(DevicePolicyBundle.fromMap(map).isGalaxyStoreVisible)

        val fromJson = DevicePolicyBundle.fromJsonOrNull(bundle.toJson())!!
        assertTrue(fromJson.isGalaxyStoreVisible)
        assertTrue(fromJson.wardNeedsGalaxyStoreKsp)
        assertTrue(fromJson.wardHasKnoxServicePlugin)

        val fromRawMap = DevicePolicyBundle.fromMap(
            mapOf(
                "isGalaxyStoreVisible" to true,
                "wardNeedsGalaxyStoreKsp" to true,
                "wardHasKnoxServicePlugin" to true
            )
        )
        assertTrue(fromRawMap.isGalaxyStoreVisible)
        assertTrue(fromRawMap.wardNeedsGalaxyStoreKsp)
        assertTrue(fromRawMap.wardHasKnoxServicePlugin)
    }

    @Test
    fun testWardSupportsDualApps_roundtripAndToMapExclusion() {
        assertEquals(null, DevicePolicyBundle.defaultPolicy().wardSupportsDualApps)
        assertEquals(null, DevicePolicyBundle.fromMap(emptyMap()).wardSupportsDualApps)
        assertEquals(null, DevicePolicyBundle.fromJsonOrNull("{}")?.wardSupportsDualApps)

        val supported = DevicePolicyBundle(wardSupportsDualApps = true)
        assertFalse(supported.toMap().containsKey("wardSupportsDualApps"))
        assertEquals(true, DevicePolicyBundle.fromJsonOrNull(supported.toJson())?.wardSupportsDualApps)
        assertEquals(true, DevicePolicyBundle.fromMap(mapOf("wardSupportsDualApps" to true)).wardSupportsDualApps)

        val unsupported = DevicePolicyBundle(wardSupportsDualApps = false)
        assertFalse(unsupported.toMap().containsKey("wardSupportsDualApps"))
        assertEquals(false, DevicePolicyBundle.fromJsonOrNull(unsupported.toJson())?.wardSupportsDualApps)
        assertEquals(false, DevicePolicyBundle.fromMap(mapOf("wardSupportsDualApps" to false)).wardSupportsDualApps)
    }

    @Test
    fun testBackgroundKeepAlive_roundtripAndDefaults() {
        assertFalse(DevicePolicyBundle.defaultPolicy().isBackgroundKeepAliveEnabled)
        assertFalse(requireNotNull(DevicePolicyBundle.fromJsonOrNull("{}")).isBackgroundKeepAliveEnabled)
        assertFalse(DevicePolicyBundle.fromMap(emptyMap()).isBackgroundKeepAliveEnabled)

        val bundle = DevicePolicyBundle(isBackgroundKeepAliveEnabled = true)
        val map = bundle.toMap()
        assertEquals(true, map["isBackgroundKeepAliveEnabled"])
        assertTrue(DevicePolicyBundle.fromMap(map).isBackgroundKeepAliveEnabled)

        val fromJson = requireNotNull(DevicePolicyBundle.fromJsonOrNull(bundle.toJson()))
        assertTrue(fromJson.isBackgroundKeepAliveEnabled)
    }

    @Test
    fun testTetheringBlocked_roundtripAndDefaults() {
        assertFalse(DevicePolicyBundle.defaultPolicy().isTetheringBlocked)
        assertFalse(requireNotNull(DevicePolicyBundle.fromJsonOrNull("{}")).isTetheringBlocked)
        assertFalse(DevicePolicyBundle.fromMap(emptyMap()).isTetheringBlocked)

        val bundle = DevicePolicyBundle(isTetheringBlocked = true)
        val map = bundle.toMap()
        assertEquals(true, map["isTetheringBlocked"])
        assertTrue(DevicePolicyBundle.fromMap(map).isTetheringBlocked)

        val fromJson = requireNotNull(DevicePolicyBundle.fromJsonOrNull(bundle.toJson()))
        assertTrue(fromJson.isTetheringBlocked)
    }

    @Test
    fun recentsLockGuardEnabled_defaultsFalseAndRoundTripsThroughMapAndJson() {
        assertFalse(DevicePolicyBundle.defaultPolicy().isRecentsLockGuardEnabled)
        assertFalse(requireNotNull(DevicePolicyBundle.fromJsonOrNull("{}")).isRecentsLockGuardEnabled)
        assertFalse(DevicePolicyBundle.fromMap(emptyMap()).isRecentsLockGuardEnabled)

        val bundle = DevicePolicyBundle(isRecentsLockGuardEnabled = true)
        val map = bundle.toMap()
        assertEquals(true, map["isRecentsLockGuardEnabled"])
        assertTrue(DevicePolicyBundle.fromMap(map).isRecentsLockGuardEnabled)

        val fromJson = requireNotNull(DevicePolicyBundle.fromJsonOrNull(bundle.toJson()))
        assertTrue(fromJson.isRecentsLockGuardEnabled)
    }

    @Test
    fun hiddenBrowserShieldConfig_andSelfControlFlag_roundTripThroughMapAndJson() {
        val defaultPolicy = DevicePolicyBundle.defaultPolicy()
        assertFalse(defaultPolicy.hiddenBrowserShieldConfig.isEnabled)
        assertTrue(defaultPolicy.hiddenBrowserShieldConfig.appRules.isEmpty())
        assertTrue(defaultPolicy.selfControlHiddenBrowserAllowed)

        val custom = DevicePolicyBundle(
            selfControlHiddenBrowserAllowed = false,
            hiddenBrowserShieldConfig = com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig(
                isEnabled = true,
                appRules = mapOf(
                    "com.whatsapp" to com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode.BOTH,
                    "org.telegram.messenger" to com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode.WEBVIEW_ONLY
                ),
                reaction = com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserReaction.EXIT_AND_FREEZE,
                freezeDurationMinutes = 15,
                targetFortressId = "fortress_1"
            )
        )

        val fromMap = DevicePolicyBundle.fromMap(custom.toMap())
        assertFalse(fromMap.selfControlHiddenBrowserAllowed)
        assertEquals(custom.hiddenBrowserShieldConfig, fromMap.hiddenBrowserShieldConfig)

        val fromJson = requireNotNull(DevicePolicyBundle.fromJsonOrNull(custom.toJson()))
        assertFalse(fromJson.selfControlHiddenBrowserAllowed)
        assertEquals(custom.hiddenBrowserShieldConfig, fromJson.hiddenBrowserShieldConfig)
    }

    @Test
    fun screenAiSensitivity_defaultsToBalancedAndNormalizesInvalidValues() {
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
            DevicePolicyBundle.defaultPolicy().screenAiSensitivity
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
            DevicePolicyBundle.fromMap(emptyMap()).screenAiSensitivity
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
            DevicePolicyBundle.fromJson("{}").screenAiSensitivity
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
            DevicePolicyBundle.fromJson("""{"screenAiSensitivity": null}""").screenAiSensitivity
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
            DevicePolicyBundle.normalizeScreenAiSensitivity("UNKNOWN_VALUE")
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT,
            DevicePolicyBundle.normalizeScreenAiSensitivity(" strict ")
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
            DevicePolicyBundle.normalizeScreenAiSensitivity("quiet")
        )
    }

    @Test
    fun screenAiSensitivity_roundTripsAllModesThroughMapAndJson() {
        val modes = listOf(
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT,
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET
        )
        for (mode in modes) {
            val bundle = DevicePolicyBundle(screenAiSensitivity = mode)
            val map = bundle.toMap()
            assertEquals(mode, map["screenAiSensitivity"])
            assertEquals(mode, DevicePolicyBundle.fromMap(map).screenAiSensitivity)

            val fromJson = requireNotNull(DevicePolicyBundle.fromJsonOrNull(bundle.toJson()))
            assertEquals(mode, fromJson.screenAiSensitivity)
        }
    }

    @Test
    fun screenAiProtectionLevel_defaultsNormalizesAndPreservesUnknownFutureValue() {
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
            DevicePolicyBundle.defaultPolicy().screenAiProtectionLevel
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
            DevicePolicyBundle.fromMap(emptyMap()).screenAiProtectionLevel
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
            DevicePolicyBundle.fromJson("{}").screenAiProtectionLevel
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
            DevicePolicyBundle.fromJson("""{"screenAiProtectionLevel": null}""").screenAiProtectionLevel
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
            DevicePolicyBundle.normalizeScreenAiProtectionLevelForRoundTrip(" strict ")
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
            DevicePolicyBundle.normalizeScreenAiProtectionLevelForRoundTrip("  mAxImUm ")
        )
        assertEquals(
            "ULTRA",
            DevicePolicyBundle.normalizeScreenAiProtectionLevelForRoundTrip("  ULTRA  ")
        )
        val unknownFromMap = DevicePolicyBundle.fromMap(mapOf("screenAiProtectionLevel" to "ULTRA"))
        assertEquals("ULTRA", unknownFromMap.screenAiProtectionLevel)
        assertEquals("ULTRA", unknownFromMap.toMap()["screenAiProtectionLevel"])
        val unknownFromJson = requireNotNull(DevicePolicyBundle.fromJsonOrNull(unknownFromMap.toJson()))
        assertEquals("ULTRA", unknownFromJson.screenAiProtectionLevel)

        assertTrue(DevicePolicyBundle.isValidScreenAiProtectionLevel("balanced"))
        assertTrue(DevicePolicyBundle.isValidScreenAiProtectionLevel(" STRICT "))
        assertTrue(DevicePolicyBundle.isValidScreenAiProtectionLevel("MAXIMUM"))
        assertFalse(DevicePolicyBundle.isValidScreenAiProtectionLevel("ULTRA"))
        assertFalse(DevicePolicyBundle.isValidScreenAiProtectionLevel(""))
        assertFalse(DevicePolicyBundle.isValidScreenAiProtectionLevel(null))
    }

    @Test
    fun screenAiProtectionLevelAndSensitivity_roundTripAllNineCombinations() {
        val levels = listOf(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM
        )
        val sensitivities = listOf(
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT
        )
        for (level in levels) {
            for (sensitivity in sensitivities) {
                val bundle = DevicePolicyBundle(
                    screenAiProtectionLevel = level,
                    screenAiSensitivity = sensitivity
                )
                val fromMap = DevicePolicyBundle.fromMap(bundle.toMap())
                assertEquals(level, fromMap.screenAiProtectionLevel)
                assertEquals(sensitivity, fromMap.screenAiSensitivity)

                val fromJson = requireNotNull(DevicePolicyBundle.fromJsonOrNull(bundle.toJson()))
                assertEquals(level, fromJson.screenAiProtectionLevel)
                assertEquals(sensitivity, fromJson.screenAiSensitivity)
            }
        }
    }

    @Test
    fun defaultPolicy_leavesCustomBlockedUrlsEmptyAndFilterOff() {
        val policy = DevicePolicyBundle.defaultPolicy()
        assertEquals(DevicePolicyBundle.BROWSER_FILTER_OFF, policy.browserFilterMode)
        assertTrue(policy.customBlockedUrls.isEmpty())
        assertTrue(policy.isForceGoogleSearchEnabled)
    }

    @Test
    fun newInstallDefaultPolicy_seedsUnprotectedSearchEnginesBlocklist() {
        val policy = DevicePolicyBundle.newInstallDefaultPolicy()
        assertEquals(DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST, policy.browserFilterMode)
        assertEquals(
            com.drmohammed.antiporn.core.network.dns.UnprotectedSearchEnginesRegistry.DOMAINS,
            policy.customBlockedUrls
        )
        assertTrue(policy.isForceGoogleSearchEnabled)
    }

    @Test
    fun isForceGoogleSearchEnabled_defaultsToTrueWhenMissingAndRoundTripsFalse() {
        val emptyMapPolicy = DevicePolicyBundle.fromMap(emptyMap())
        assertTrue(emptyMapPolicy.isForceGoogleSearchEnabled)

        val emptyJsonPolicy = requireNotNull(DevicePolicyBundle.fromJsonOrNull("{}"))
        assertTrue(emptyJsonPolicy.isForceGoogleSearchEnabled)

        val disabled = DevicePolicyBundle.defaultPolicy().copy(isForceGoogleSearchEnabled = false)
        assertFalse(DevicePolicyBundle.fromMap(disabled.toMap()).isForceGoogleSearchEnabled)
        val parsed = requireNotNull(DevicePolicyBundle.fromJsonOrNull(disabled.toJson()))
        assertFalse(parsed.isForceGoogleSearchEnabled)
    }
}
