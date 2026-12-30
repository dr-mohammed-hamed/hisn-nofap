package com.drmohammed.antiporn.data

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DevicePolicyBundleSerializationTest {

    @Test
    fun testSerializationAndDeserialization_viaMap() {
        val original = DevicePolicyBundle(
            curfewStartHour = 22,
            curfewStartMinute = 15,
            curfewEndHour = 6,
            curfewEndMinute = 30,
            isCurfewEnabled = true,
            isWeekendCurfewEnabled = true,
            weekendCurfewStartHour = 23,
            weekendCurfewStartMinute = 45,
            weekendCurfewEndHour = 9,
            weekendCurfewEndMinute = 15,
            isVpnBlackholeEnabled = true,
            isIncognitoBlocked = true,
            lockNewInstallsUntilApproved = true,
            isSelfControlAllowed = false,
            isDateTimeLocked = true,
            isClearAppDataAllowed = false,
            isDualAppsAllowed = false,
            customBlacklistPackages = setOf("com.bad.app1", "com.bad.app2"),
            customCurfewWhitelistPackages = setOf("com.work.app1"),
            customAiScanPackages = setOf("com.target.ai1"),
            excludedAiScanPackages = setOf("com.excluded.ai1"),
            curfewVpnBypassPackages = setOf("com.bypass.app1"),
            protectedAppPackages = setOf("com.vital.app1", "com.vital.app2"),
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            isFullSystemFilteringEnabled = true,
            isAdBlockingEnabled = true,
            isLocalVpnFallbackEnabled = true,
            isBlockExternalVpnEnabled = false,
            customBlockedUrls = setOf("badsite.com", "gambling.org"),
            customAllowedUrls = setOf("safe.org"),
            dnsHost = "custom.family-dns.com",
            timeZoneId = "Africa/Cairo",
            lastHeartbeat = 1790000050000L,
            breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
            breakoutRequestedAt = 1790000000000L,
            breakoutUnlockAt = 1790086400000L,
            guardianPolicySnapshot = "{\"version\":40}",
            lastSelfModifiedAt = 1790000010000L,
            version = 42L,
            updatedAt = 1790000000000L,
            remoteSelfControlResetRequestedAt = 1790000020000L,
            remoteTeardownRequestedAt = 1790000030000L
        )

        val map = original.toMap()
        assertEquals(false, map["isInstantInternetKillEnabled"])
        val restored = DevicePolicyBundle.fromMap(map)

        assertEquals(original.curfewStartHour, restored.curfewStartHour)
        assertEquals(original.curfewStartMinute, restored.curfewStartMinute)
        assertEquals(original.curfewEndHour, restored.curfewEndHour)
        assertEquals(original.curfewEndMinute, restored.curfewEndMinute)
        assertEquals(original.isCurfewEnabled, restored.isCurfewEnabled)
        assertEquals(original.isWeekendCurfewEnabled, restored.isWeekendCurfewEnabled)
        assertEquals(original.weekendCurfewStartHour, restored.weekendCurfewStartHour)
        assertEquals(original.weekendCurfewStartMinute, restored.weekendCurfewStartMinute)
        assertEquals(original.weekendCurfewEndHour, restored.weekendCurfewEndHour)
        assertEquals(original.weekendCurfewEndMinute, restored.weekendCurfewEndMinute)
        assertEquals(original.isVpnBlackholeEnabled, restored.isVpnBlackholeEnabled)
        assertEquals(original.isIncognitoBlocked, restored.isIncognitoBlocked)
        assertEquals(original.lockNewInstallsUntilApproved, restored.lockNewInstallsUntilApproved)
        assertEquals(original.isSelfControlAllowed, restored.isSelfControlAllowed)
        assertEquals(original.isDateTimeLocked, restored.isDateTimeLocked)
        assertEquals(original.isClearAppDataAllowed, restored.isClearAppDataAllowed)
        assertEquals(original.isDualAppsAllowed, restored.isDualAppsAllowed)
        assertEquals(original.customBlacklistPackages, restored.customBlacklistPackages)
        assertEquals(original.customCurfewWhitelistPackages, restored.customCurfewWhitelistPackages)
        assertEquals(original.customAiScanPackages, restored.customAiScanPackages)
        assertEquals(original.excludedAiScanPackages, restored.excludedAiScanPackages)
        assertEquals(original.curfewVpnBypassPackages, restored.curfewVpnBypassPackages)
        assertEquals(original.protectedAppPackages, restored.protectedAppPackages)
        assertEquals(original.browserFilterMode, restored.browserFilterMode)
        assertEquals(original.isFullSystemFilteringEnabled, restored.isFullSystemFilteringEnabled)
        assertEquals(original.isAdBlockingEnabled, restored.isAdBlockingEnabled)
        assertEquals(original.isLocalVpnFallbackEnabled, restored.isLocalVpnFallbackEnabled)
        assertEquals(original.isBlockExternalVpnEnabled, restored.isBlockExternalVpnEnabled)
        assertEquals(original.customBlockedUrls, restored.customBlockedUrls)
        assertEquals(original.customAllowedUrls, restored.customAllowedUrls)
        assertEquals(original.dnsHost, restored.dnsHost)
        assertEquals(original.timeZoneId, restored.timeZoneId)
        assertEquals(original.lastHeartbeat, restored.lastHeartbeat)
        assertEquals(original.breakoutStatus, restored.breakoutStatus)
        assertEquals(original.breakoutRequestedAt, restored.breakoutRequestedAt)
        assertEquals(original.breakoutUnlockAt, restored.breakoutUnlockAt)
        assertEquals(original.guardianPolicySnapshot, restored.guardianPolicySnapshot)
        assertEquals(original.lastSelfModifiedAt, restored.lastSelfModifiedAt)
        assertEquals(original.version, restored.version)
        assertEquals(original.updatedAt, restored.updatedAt)
        assertEquals(original.remoteSelfControlResetRequestedAt, restored.remoteSelfControlResetRequestedAt)
        assertEquals(original.remoteTeardownRequestedAt, restored.remoteTeardownRequestedAt)
    }

    @Test
    fun testSerializationAndDeserialization_viaJson() {
        val original = DevicePolicyBundle(
            curfewStartHour = 21,
            curfewStartMinute = 0,
            curfewEndHour = 8,
            curfewEndMinute = 0,
            isCurfewEnabled = false,
            isWeekendCurfewEnabled = true,
            weekendCurfewStartHour = 22,
            weekendCurfewStartMinute = 30,
            weekendCurfewEndHour = 10,
            weekendCurfewEndMinute = 0,
            isVpnBlackholeEnabled = false,
            isIncognitoBlocked = false,
            lockNewInstallsUntilApproved = true,
            isSelfControlAllowed = false,
            isDateTimeLocked = true,
            isClearAppDataAllowed = false,
            isDualAppsAllowed = false,
            customBlacklistPackages = setOf("pkg.a"),
            customCurfewWhitelistPackages = setOf("pkg.b"),
            customAiScanPackages = setOf("pkg.ai.scan"),
            excludedAiScanPackages = setOf("pkg.ai.excluded"),
            curfewVpnBypassPackages = setOf("pkg.vpn.bypass"),
            protectedAppPackages = setOf("pkg.c"),
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            isFullSystemFilteringEnabled = true,
            isAdBlockingEnabled = true,
            isLocalVpnFallbackEnabled = true,
            isBlockExternalVpnEnabled = false,
            customBlockedUrls = setOf("blocked1.com", "blocked2.com"),
            customAllowedUrls = setOf("allowed1.com"),
            dnsHost = "custom.family-dns.com",
            timeZoneId = "Asia/Dubai",
            lastHeartbeat = 1234567890L,
            breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_COMPLETED,
            breakoutRequestedAt = 1234560000L,
            breakoutUnlockAt = 1234567800L,
            guardianPolicySnapshot = "{\"version\":4}",
            lastSelfModifiedAt = 1234560500L,
            version = 5L,
            updatedAt = 123456789L,
            remoteSelfControlResetRequestedAt = 1234560700L,
            remoteTeardownRequestedAt = 1234560900L
        )

        val json = original.toJson()
        val restored = DevicePolicyBundle.fromJson(json)

        assertEquals(original.curfewStartHour, restored.curfewStartHour)
        assertEquals(original.curfewStartMinute, restored.curfewStartMinute)
        assertEquals(original.curfewEndHour, restored.curfewEndHour)
        assertEquals(original.curfewEndMinute, restored.curfewEndMinute)
        assertEquals(original.isCurfewEnabled, restored.isCurfewEnabled)
        assertEquals(original.isWeekendCurfewEnabled, restored.isWeekendCurfewEnabled)
        assertEquals(original.weekendCurfewStartHour, restored.weekendCurfewStartHour)
        assertEquals(original.weekendCurfewStartMinute, restored.weekendCurfewStartMinute)
        assertEquals(original.weekendCurfewEndHour, restored.weekendCurfewEndHour)
        assertEquals(original.weekendCurfewEndMinute, restored.weekendCurfewEndMinute)
        assertEquals(original.isVpnBlackholeEnabled, restored.isVpnBlackholeEnabled)
        assertEquals(original.isIncognitoBlocked, restored.isIncognitoBlocked)
        assertEquals(original.lockNewInstallsUntilApproved, restored.lockNewInstallsUntilApproved)
        assertEquals(original.isSelfControlAllowed, restored.isSelfControlAllowed)
        assertEquals(original.isDateTimeLocked, restored.isDateTimeLocked)
        assertEquals(original.isClearAppDataAllowed, restored.isClearAppDataAllowed)
        assertEquals(original.isDualAppsAllowed, restored.isDualAppsAllowed)
        assertEquals(original.customBlacklistPackages, restored.customBlacklistPackages)
        assertEquals(original.customCurfewWhitelistPackages, restored.customCurfewWhitelistPackages)
        assertEquals(original.customAiScanPackages, restored.customAiScanPackages)
        assertEquals(original.excludedAiScanPackages, restored.excludedAiScanPackages)
        assertEquals(original.curfewVpnBypassPackages, restored.curfewVpnBypassPackages)
        assertEquals(original.protectedAppPackages, restored.protectedAppPackages)
        assertEquals(original.browserFilterMode, restored.browserFilterMode)
        assertEquals(original.isFullSystemFilteringEnabled, restored.isFullSystemFilteringEnabled)
        assertEquals(original.isAdBlockingEnabled, restored.isAdBlockingEnabled)
        assertEquals(original.isLocalVpnFallbackEnabled, restored.isLocalVpnFallbackEnabled)
        assertEquals(original.isBlockExternalVpnEnabled, restored.isBlockExternalVpnEnabled)
        assertEquals(original.customBlockedUrls, restored.customBlockedUrls)
        assertEquals(original.customAllowedUrls, restored.customAllowedUrls)
        assertEquals(original.dnsHost, restored.dnsHost)
        assertEquals(original.timeZoneId, restored.timeZoneId)
        assertEquals(original.lastHeartbeat, restored.lastHeartbeat)
        assertEquals(original.breakoutStatus, restored.breakoutStatus)
        assertEquals(original.breakoutRequestedAt, restored.breakoutRequestedAt)
        assertEquals(original.breakoutUnlockAt, restored.breakoutUnlockAt)
        assertEquals(original.guardianPolicySnapshot, restored.guardianPolicySnapshot)
        assertEquals(original.lastSelfModifiedAt, restored.lastSelfModifiedAt)
        assertEquals(original.version, restored.version)
        assertEquals(original.updatedAt, restored.updatedAt)
        assertEquals(original.remoteSelfControlResetRequestedAt, restored.remoteSelfControlResetRequestedAt)
        assertEquals(original.remoteTeardownRequestedAt, restored.remoteTeardownRequestedAt)
    }

    @Test
    fun testLegacyPolicyWithoutTimeZone_fallsBackToCairo() {
        val legacyJson = """
            {
                "curfewStartHour": 20,
                "curfewStartMinute": 0,
                "version": 1
            }
        """.trimIndent()
        val parsed = DevicePolicyBundle.fromJson(legacyJson)
        assertEquals(com.drmohammed.antiporn.curfew.CurfewConfig.DEFAULT_TIMEZONE_ID, parsed.timeZoneId)
        assertFalse(parsed.isDateTimeLocked)
        assertTrue(parsed.isSelfControlAllowed)
        assertNull(parsed.remoteTeardownRequestedAt)

        val legacyMap = mapOf<String, Any?>(
            "curfewStartHour" to 20,
            "curfewStartMinute" to 0
        )
        val fromMap = DevicePolicyBundle.fromMap(legacyMap)
        assertEquals(com.drmohammed.antiporn.curfew.CurfewConfig.DEFAULT_TIMEZONE_ID, fromMap.timeZoneId)
        assertFalse(fromMap.isDateTimeLocked)
        assertTrue(fromMap.isSelfControlAllowed)
        assertNull(fromMap.remoteTeardownRequestedAt)

        val emptyTzPolicy = DevicePolicyBundle(timeZoneId = "")
        val reconciled = DevicePolicyBundle.reconcileLegacyV1(emptyTzPolicy)
        assertEquals(com.drmohammed.antiporn.curfew.CurfewConfig.DEFAULT_TIMEZONE_ID, reconciled.timeZoneId)
    }

    @Test
    fun testCurfewWhitelist_intentionalEmptyVsMissing() {
        val missingJson = """
            {
                "version": 1
            }
        """.trimIndent()
        val parsedMissing = DevicePolicyBundle.fromJson(missingJson)
        assertEquals(com.drmohammed.antiporn.curfew.CurfewConfig.STATIC_WHITELIST, parsedMissing.customCurfewWhitelistPackages)

        val explicitEmptyJson = """
            {
                "version": 1,
                "customCurfewWhitelistPackages": []
            }
        """.trimIndent()
        val parsedEmpty = DevicePolicyBundle.fromJson(explicitEmptyJson)
        assertTrue(parsedEmpty.customCurfewWhitelistPackages.isEmpty())

        val missingMap = emptyMap<String, Any?>()
        val parsedMissingMap = DevicePolicyBundle.fromMap(missingMap)
        assertEquals(com.drmohammed.antiporn.curfew.CurfewConfig.STATIC_WHITELIST, parsedMissingMap.customCurfewWhitelistPackages)

        val explicitEmptyMap = mapOf<String, Any?>("customCurfewWhitelistPackages" to emptyList<String>())
        val parsedEmptyMap = DevicePolicyBundle.fromMap(explicitEmptyMap)
        assertTrue(parsedEmptyMap.customCurfewWhitelistPackages.isEmpty())
    }

    @Test
    fun testLegacyPayloadWithoutBrowserFilter_defaultsSafely() {
        val legacyJson = """
            {
                "curfewStartHour": 20,
                "version": 1
            }
        """.trimIndent()
        val parsed = DevicePolicyBundle.fromJson(legacyJson)
        assertEquals(DevicePolicyBundle.BROWSER_FILTER_OFF, parsed.browserFilterMode)
        assertTrue(parsed.customBlockedUrls.isEmpty())
        assertTrue(parsed.customAllowedUrls.isEmpty())

        val legacyMap = emptyMap<String, Any?>()
        val parsedMap = DevicePolicyBundle.fromMap(legacyMap)
        assertEquals(DevicePolicyBundle.BROWSER_FILTER_OFF, parsedMap.browserFilterMode)
        assertTrue(parsedMap.customBlockedUrls.isEmpty())
        assertTrue(parsedMap.customAllowedUrls.isEmpty())
    }

    @Test
    fun testFastSynchronousPolicySerializationRoundTrip() {
        val original = DevicePolicyBundle(
            curfewStartHour = 21,
            curfewStartMinute = 30,
            curfewEndHour = 8,
            curfewEndMinute = 0,
            isCurfewEnabled = true,
            version = 15L,
            updatedAt = 1750000000000L
        )
        val json = original.toJson()
        val deserialized = DevicePolicyBundle.fromJson(json)
        assertEquals(original.curfewStartHour, deserialized.curfewStartHour)
        assertEquals(original.curfewStartMinute, deserialized.curfewStartMinute)
        assertEquals(original.curfewEndHour, deserialized.curfewEndHour)
        assertEquals(original.curfewEndMinute, deserialized.curfewEndMinute)
        assertEquals(original.version, deserialized.version)
        assertEquals(original.isCurfewEnabled, deserialized.isCurfewEnabled)
    }

    @Test
    fun testDefaultPolicySerializationRoundTrip_preservesCurfewDisabled() {
        val defaults = DevicePolicyBundle.defaultPolicy()
        assertFalse(defaults.isCurfewEnabled)

        val json = defaults.toJson()
        val parsedJsonObj = org.json.JSONObject(json)
        assertTrue(parsedJsonObj.has("isCurfewEnabled"))
        assertFalse(parsedJsonObj.getBoolean("isCurfewEnabled"))
        assertFalse(DevicePolicyBundle.fromJson(json).isCurfewEnabled)

        val map = defaults.toMap()
        assertTrue(map.containsKey("isCurfewEnabled"))
        assertEquals(false, map["isCurfewEnabled"])
        assertFalse(DevicePolicyBundle.fromMap(map).isCurfewEnabled)
    }

    @Test
    fun testMissingCurfewEnabled_defaultsToFalseConsistentWithConstructor() {
        val legacyJson = """{"version": 1}"""
        assertFalse(DevicePolicyBundle.fromJson(legacyJson).isCurfewEnabled)

        val legacyMap = mapOf<String, Any?>("version" to 1L)
        assertFalse(DevicePolicyBundle.fromMap(legacyMap).isCurfewEnabled)
    }

    @Test
    fun testJsonNullNullableStrings_neverDeserializeAsLiteralNull() {
        val jsonWithNulls = """
            {
                "version": 2,
                "dnsHost": null,
                "guardianUid": null,
                "guardianName": null,
                "timeZoneId": null,
                "breakoutStatus": null,
                "deactivationStatus": null,
                "remoteTeardownRequestedAt": null,
                "guardianPolicySnapshot": null
            }
        """.trimIndent()
        val parsed = requireNotNull(DevicePolicyBundle.fromJsonOrNull(jsonWithNulls))
        assertEquals(DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST, parsed.dnsHost)
        assertNull(parsed.guardianUid)
        assertNull(parsed.guardianName)
        assertFalse(parsed.isSupervised)
        assertEquals(com.drmohammed.antiporn.curfew.CurfewConfig.DEFAULT_TIMEZONE_ID, parsed.timeZoneId)
        assertNull(parsed.breakoutStatus)
        assertNull(parsed.deactivationStatus)
        assertNull(parsed.remoteTeardownRequestedAt)
        assertNull(parsed.guardianPolicySnapshot)
    }

    @Test
    fun testMalformedJson_fallsBackToDefaultPolicyWithCurfewDisabled() {
        val fallback = DevicePolicyBundle.fromJson("{not valid json")
        val defaults = DevicePolicyBundle.defaultPolicy()
        assertFalse(fallback.isCurfewEnabled)
        assertTrue(fallback.isVpnBlackholeEnabled)
        assertEquals(defaults.curfewStartHour, fallback.curfewStartHour)
        assertEquals(defaults.curfewEndHour, fallback.curfewEndHour)
        assertEquals(defaults.dnsHost, fallback.dnsHost)
        assertEquals(defaults.customCurfewWhitelistPackages, fallback.customCurfewWhitelistPackages)
    }

    @Test
    fun testUpdatedAtDefaultIsZeroAndFromJsonOrNullDistinguishesCorruption() {
        val constructed = DevicePolicyBundle()
        assertEquals(0L, constructed.updatedAt)

        val partialJson = DevicePolicyBundle.fromJson("""{"version": 1}""")
        assertEquals(0L, partialJson.updatedAt)

        assertNull(DevicePolicyBundle.fromJsonOrNull("{corrupted"))
        assertNull(DevicePolicyBundle.fromJsonOrNull(""))
        assertNotNull(DevicePolicyBundle.fromJsonOrNull(constructed.toJson()))
    }

    @Test
    fun testLegacyScreenAiSchemaV1_migratesTrueToFalseAndUpgradesSchemaVersionTo2() {
        // 1. Missing screenAiSchemaVersion with legacy isScreenAiEnabledGlobally = true
        val legacyMapMissing = mapOf<String, Any?>(
            "isScreenAiEnabledGlobally" to true,
            "version" to 3L
        )
        val migratedFromMapMissing = DevicePolicyBundle.fromMap(legacyMapMissing)
        assertFalse(migratedFromMapMissing.isScreenAiEnabledGlobally)
        assertEquals(DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION, migratedFromMapMissing.screenAiSchemaVersion)
        assertEquals(2, migratedFromMapMissing.screenAiSchemaVersion)

        val legacyJsonMissing = """{"isScreenAiEnabledGlobally": true, "version": 3}"""
        val migratedFromJsonMissing = DevicePolicyBundle.fromJson(legacyJsonMissing)
        assertFalse(migratedFromJsonMissing.isScreenAiEnabledGlobally)
        assertEquals(2, migratedFromJsonMissing.screenAiSchemaVersion)

        // 2. Explicit screenAiSchemaVersion = 1 with isScreenAiEnabledGlobally = true
        val legacyMapV1 = mapOf<String, Any?>(
            "isScreenAiEnabledGlobally" to true,
            "screenAiSchemaVersion" to 1
        )
        val migratedFromMapV1 = DevicePolicyBundle.fromMap(legacyMapV1)
        assertFalse(migratedFromMapV1.isScreenAiEnabledGlobally)
        assertEquals(2, migratedFromMapV1.screenAiSchemaVersion)

        val legacyJsonV1 = """{"isScreenAiEnabledGlobally": true, "screenAiSchemaVersion": 1}"""
        val migratedFromJsonV1 = DevicePolicyBundle.fromJson(legacyJsonV1)
        assertFalse(migratedFromJsonV1.isScreenAiEnabledGlobally)
        assertEquals(2, migratedFromJsonV1.screenAiSchemaVersion)
    }

    @Test
    fun testScreenAiSchemaV2AndAbove_preservesIsScreenAiEnabledGloballyTrue() {
        val v2Map = mapOf<String, Any?>(
            "isScreenAiEnabledGlobally" to true,
            "screenAiSchemaVersion" to 2
        )
        val fromV2Map = DevicePolicyBundle.fromMap(v2Map)
        assertTrue(fromV2Map.isScreenAiEnabledGlobally)
        assertEquals(2, fromV2Map.screenAiSchemaVersion)

        val v2Json = """{"isScreenAiEnabledGlobally": true, "screenAiSchemaVersion": 2}"""
        val fromV2Json = DevicePolicyBundle.fromJson(v2Json)
        assertTrue(fromV2Json.isScreenAiEnabledGlobally)
        assertEquals(2, fromV2Json.screenAiSchemaVersion)

        // Future schema version (>= 2) also preserved alongside future protection level
        val v3Bundle = DevicePolicyBundle(
            isScreenAiEnabledGlobally = true,
            screenAiSchemaVersion = 3,
            screenAiProtectionLevel = "ULTRA"
        )
        val v3RoundTripMap = DevicePolicyBundle.fromMap(v3Bundle.toMap())
        assertTrue(v3RoundTripMap.isScreenAiEnabledGlobally)
        assertEquals(3, v3RoundTripMap.screenAiSchemaVersion)
        assertEquals("ULTRA", v3RoundTripMap.screenAiProtectionLevel)

        val v3RoundTripJson = DevicePolicyBundle.fromJson(v3Bundle.toJson())
        assertTrue(v3RoundTripJson.isScreenAiEnabledGlobally)
        assertEquals(3, v3RoundTripJson.screenAiSchemaVersion)
        assertEquals("ULTRA", v3RoundTripJson.screenAiProtectionLevel)

        // Disabled v2 also preserves explicit level
        val v2Disabled = DevicePolicyBundle(
            isScreenAiEnabledGlobally = false,
            screenAiSchemaVersion = 2,
            screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
            DevicePolicyBundle.fromMap(v2Disabled.toMap()).screenAiProtectionLevel
        )
        assertFalse(DevicePolicyBundle.fromJson(v2Disabled.toJson()).isScreenAiEnabledGlobally)
    }

    @Test
    fun selfControlLockPermissionsResetTargetAndTelemetry_roundTripCorrectly() {
        val defaults = DevicePolicyBundle.defaultPolicy()
        assertTrue(defaults.selfControlLockSettingsAllowed)
        assertTrue(defaults.hasAllSelfControlPermissionsEnabled())

        val denied = defaults.copy(selfControlLockSettingsAllowed = false)
        assertFalse(denied.hasAllSelfControlPermissionsEnabled())
        assertTrue(denied.withAllSelfControlPermissionsEnabled().selfControlLockSettingsAllowed)

        val bundle = DevicePolicyBundle(
            selfControlLockSettingsAllowed = false,
            remoteSelfControlResetRequestedAt = 1_750_000_000_000L,
            remoteSelfControlResetTarget = "nfc_tag",
            wardActiveLockTypes = listOf("qr_code", "time_lock_vault"),
            wardLockCombinationMode = "or",
            wardTimeLockUnlockAtMs = 1_750_100_000_000L,
            wardEmergencyRecoveryLocks = listOf("qr_code")
        )

        val map = bundle.toMap()
        assertEquals(false, map["selfControlLockSettingsAllowed"])
        assertEquals("nfc_tag", map["remoteSelfControlResetTarget"])
        assertFalse("toMap must NOT include wardActiveLockTypes", map.containsKey("wardActiveLockTypes"))
        assertFalse("toMap must NOT include wardLockCombinationMode", map.containsKey("wardLockCombinationMode"))
        assertFalse("toMap must NOT include wardTimeLockUnlockAtMs", map.containsKey("wardTimeLockUnlockAtMs"))
        assertFalse("toMap must NOT include wardEmergencyRecoveryLocks", map.containsKey("wardEmergencyRecoveryLocks"))

        val mapWithTelemetry = map.toMutableMap().apply {
            put("wardActiveLockTypes", listOf("qr_code", "time_lock_vault"))
            put("wardLockCombinationMode", "or")
            put("wardTimeLockUnlockAtMs", 1_750_100_000_000L)
            put("wardEmergencyRecoveryLocks", listOf("qr_code"))
        }
        val fromMap = DevicePolicyBundle.fromMap(mapWithTelemetry)
        assertEquals(false, fromMap.selfControlLockSettingsAllowed)
        assertEquals("nfc_tag", fromMap.remoteSelfControlResetTarget)
        assertEquals(listOf("qr_code", "time_lock_vault"), fromMap.wardActiveLockTypes)
        assertEquals("or", fromMap.wardLockCombinationMode)
        assertEquals(1_750_100_000_000L, fromMap.wardTimeLockUnlockAtMs)
        assertEquals(listOf("qr_code"), fromMap.wardEmergencyRecoveryLocks)

        val fromJson = DevicePolicyBundle.fromJsonOrNull(bundle.toJson())!!
        assertEquals(false, fromJson.selfControlLockSettingsAllowed)
        assertEquals("nfc_tag", fromJson.remoteSelfControlResetTarget)
        assertEquals(listOf("qr_code", "time_lock_vault"), fromJson.wardActiveLockTypes)
        assertEquals("or", fromJson.wardLockCombinationMode)
        assertEquals(1_750_100_000_000L, fromJson.wardTimeLockUnlockAtMs)
        assertEquals(listOf("qr_code"), fromJson.wardEmergencyRecoveryLocks)
    }

    @Test
    fun wardLockedOptionIds_excludedFromToMap_roundTripsAndCapsAt25() {
        val rawIds = (1..30).map { "opt:target_$it" } + listOf("", "   ", "opt:target_1")
        val bundle = DevicePolicyBundle(
            wardLockedOptionIds = rawIds.take(25)
        )

        val map = bundle.toMap()
        assertFalse("toMap must NOT include wardLockedOptionIds", map.containsKey("wardLockedOptionIds"))

        val mapWithTelemetry = map.toMutableMap().apply {
            put("wardLockedOptionIds", rawIds)
        }
        val fromMap = DevicePolicyBundle.fromMap(mapWithTelemetry)
        assertEquals(25, fromMap.wardLockedOptionIds.size)
        assertEquals((1..25).map { "opt:target_$it" }, fromMap.wardLockedOptionIds)

        val fromJson = DevicePolicyBundle.fromJsonOrNull(bundle.toJson())!!
        assertEquals(bundle.wardLockedOptionIds, fromJson.wardLockedOptionIds)
    }

    @Test
    fun customNewInstallFreezeConfig_roundTripsThroughToMapAndFromMap() {
        val cfg = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
            mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf("proxy_browsers", "VPN"),
            freezeUnmanagedBrowsers = true,
            freezeVpnApps = true,
            customPackages = setOf("Com.Instagram.Android", "com.tinder")
        )
        val bundle = DevicePolicyBundle(
            lockNewInstallsUntilApproved = false,
            newInstallFreezeConfig = cfg
        )
        val map = bundle.toMap()
        assertEquals(false, map["lockNewInstallsUntilApproved"])
        val restored = DevicePolicyBundle.fromMap(map)
        assertFalse(restored.lockNewInstallsUntilApproved)
        assertEquals(com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM, restored.newInstallFreezeConfig.mode)
        assertEquals(setOf("proxy_browsers", "vpn"), restored.newInstallFreezeConfig.frozenCategories)
        assertTrue(restored.newInstallFreezeConfig.freezeUnmanagedBrowsers)
        assertTrue(restored.newInstallFreezeConfig.freezeVpnApps)
        assertEquals(setOf("com.instagram.android", "com.tinder"), restored.newInstallFreezeConfig.customPackages)
    }

    @Test
    fun customNewInstallFreezeConfig_roundTripsThroughToJsonAndFromJson() {
        val cfg = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
            mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf("adult_dating"),
            freezeUnmanagedBrowsers = true,
            freezeVpnApps = false,
            customPackages = setOf("com.discord")
        )
        val bundle = DevicePolicyBundle(newInstallFreezeConfig = cfg)
        val restored = DevicePolicyBundle.fromJson(bundle.toJson())
        assertFalse(restored.lockNewInstallsUntilApproved)
        assertEquals(com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM, restored.newInstallFreezeConfig.mode)
        assertEquals(setOf("adult_dating"), restored.newInstallFreezeConfig.frozenCategories)
        assertTrue(restored.newInstallFreezeConfig.freezeUnmanagedBrowsers)
        assertFalse(restored.newInstallFreezeConfig.freezeVpnApps)
        assertEquals(setOf("com.discord"), restored.newInstallFreezeConfig.customPackages)
    }

    @Test
    fun legacyLockNewInstallsTrue_withoutNewInstallFreezeConfig_deserializesToModeAll() {
        val map = mapOf<String, Any?>("lockNewInstallsUntilApproved" to true)
        val fromMap = DevicePolicyBundle.fromMap(map)
        assertTrue(fromMap.lockNewInstallsUntilApproved)
        assertEquals(com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL, fromMap.newInstallFreezeConfig.mode)

        val json = """{"lockNewInstallsUntilApproved": true}"""
        val fromJson = DevicePolicyBundle.fromJson(json)
        assertTrue(fromJson.lockNewInstallsUntilApproved)
        assertEquals(com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL, fromJson.newInstallFreezeConfig.mode)
    }

    @Test
    fun emptyCustomNewInstallFreezeConfig_normalizesToOff() {
        val emptyCustom = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
            mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM
        )
        val norm = emptyCustom.normalized()
        assertEquals(com.drmohammed.antiporn.core.model.NewInstallFreezeMode.OFF, norm.mode)
        assertFalse(norm.isActive())
    }

    @Test
    fun malformedNewInstallFreezeConfig_fallsBackToLegacyLockTrue() {
        val emptyObjMap = mapOf<String, Any?>(
            "lockNewInstallsUntilApproved" to true,
            "newInstallFreezeConfig" to emptyMap<String, Any?>()
        )
        val fromEmptyMap = DevicePolicyBundle.fromMap(emptyObjMap)
        assertTrue(fromEmptyMap.lockNewInstallsUntilApproved)
        assertEquals(com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL, fromEmptyMap.newInstallFreezeConfig.mode)

        val unknownModeJson = """{"lockNewInstallsUntilApproved": true, "newInstallFreezeConfig": {"mode": "BOGUS"}}"""
        val fromUnknownJson = DevicePolicyBundle.fromJson(unknownModeJson)
        assertTrue(fromUnknownJson.lockNewInstallsUntilApproved)
        assertEquals(com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL, fromUnknownJson.newInstallFreezeConfig.mode)

        val emptyObjJson = """{"lockNewInstallsUntilApproved": true, "newInstallFreezeConfig": {}}"""
        val fromEmptyJson = DevicePolicyBundle.fromJson(emptyObjJson)
        assertTrue(fromEmptyJson.lockNewInstallsUntilApproved)
        assertEquals(com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL, fromEmptyJson.newInstallFreezeConfig.mode)
    }

    @Test
    fun newInstallFreezeConfig_fromJsonIgnoresNonStringArrayEntries() {
        val json = """{"newInstallFreezeConfig": {"mode": "CUSTOM", "frozenCategories": ["vpn", 123, true, {}], "customPackages": ["com.discord", 456, null]}}"""
        val restored = DevicePolicyBundle.fromJson(json)
        assertEquals(setOf("vpn"), restored.newInstallFreezeConfig.frozenCategories)
        assertEquals(setOf("com.discord"), restored.newInstallFreezeConfig.customPackages)
    }

    @Test
    fun newInstallFreezeConfig_roundTripsExcludedPackagesAndDefaultsWhenAbsent() {
        val cfg = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
            mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM,
            frozenCategories = setOf("high_risk_platforms"),
            excludedPackages = setOf("  Com.Dubox.Drive  ")
        )
        val fromJson = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig.fromJson(cfg.toJson())
        assertEquals(setOf("com.dubox.drive"), fromJson.excludedPackages)

        val fromMap = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig.fromMap(cfg.toMap())
        assertEquals(setOf("com.dubox.drive"), fromMap.excludedPackages)

        val legacyJson = org.json.JSONObject("""{"mode": "CUSTOM", "frozenCategories": ["vpn"]}""")
        assertTrue(com.drmohammed.antiporn.core.model.NewInstallFreezeConfig.fromJson(legacyJson).excludedPackages.isEmpty())

        val legacyMap = mapOf<String, Any?>("mode" to "CUSTOM", "frozenCategories" to listOf("vpn"))
        assertTrue(com.drmohammed.antiporn.core.model.NewInstallFreezeConfig.fromMap(legacyMap).excludedPackages.isEmpty())

        val conflicting = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
            mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM,
            customPackages = setOf("com.dubox.drive"),
            excludedPackages = setOf("com.dubox.drive", "com.bigo.live")
        ).normalized()
        assertEquals(setOf("com.dubox.drive"), conflicting.customPackages)
        assertEquals(setOf("com.bigo.live"), conflicting.excludedPackages)
    }
}
