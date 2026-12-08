package com.drmohammed.antiporn.shields

import android.content.RestrictionEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SamsungGalaxyStoreHelperTest {

    @Test
    fun constants_matchSamsungKspAndGalaxyStoreSpec() {
        assertEquals("com.samsung.android.knox.kpu", SamsungGalaxyStoreHelper.KSP_PACKAGE)
        assertEquals("com.sec.android.app.samsungapps", SamsungGalaxyStoreHelper.GALAXY_STORE_PACKAGE)
        assertEquals(
            "https://play.google.com/store/apps/details?id=com.samsung.android.knox.kpu",
            SamsungGalaxyStoreHelper.KSP_PLAY_STORE_URL
        )
    }

    @Test
    fun resolveChoiceValues_matchesExactLabelsAndFallbacks() {
        val values = listOf("0", "1", "2")
        val labels = listOf("Default", "Show Galaxy Store", "Hide")

        assertEquals("1", SamsungGalaxyStoreHelper.resolveChoiceValues(values, labels, showGalaxyStore = true))
        assertEquals("2", SamsungGalaxyStoreHelper.resolveChoiceValues(values, labels, showGalaxyStore = false))
        assertEquals(
            "0",
            SamsungGalaxyStoreHelper.resolveChoiceValues(
                listOf("0", "1"),
                listOf("Default", "Show"),
                showGalaxyStore = false
            )
        )

        assertEquals("SHOW", SamsungGalaxyStoreHelper.resolveChoiceValues(emptyList(), emptyList(), showGalaxyStore = true))
        assertEquals("NONE", SamsungGalaxyStoreHelper.resolveChoiceValues(emptyList(), emptyList(), showGalaxyStore = false))
    }

    @Test
    fun isGalaxyStoreKeyOrTitle_matchesExpectedVariantsAndRejectsUnrelated() {
        assertTrue(SamsungGalaxyStoreHelper.isGalaxyStoreKeyOrTitle("showGalaxyStore"))
        assertTrue(SamsungGalaxyStoreHelper.isGalaxyStoreKeyOrTitle("Show Galaxy Store"))
        assertTrue(SamsungGalaxyStoreHelper.isGalaxyStoreKeyOrTitle("galaxy_store_policy"))
        assertTrue(SamsungGalaxyStoreHelper.isGalaxyStoreKeyOrTitle("com.sec.android.app.samsungapps"))
        assertFalse(SamsungGalaxyStoreHelper.isGalaxyStoreKeyOrTitle(""))
        assertFalse(SamsungGalaxyStoreHelper.isGalaxyStoreKeyOrTitle("enableAppManagement"))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun buildKspPolicyMap_setsDoPoliciesIsControlledAndDoAppMgmtIsControlled_forRealKspSchema() {
        val kspManifest = listOf(
            SamsungGalaxyStoreHelper.KspRestrictionNode(
                key = "profileName",
                title = "Profile name(version)",
                type = RestrictionEntry.TYPE_STRING
            ),
            SamsungGalaxyStoreHelper.KspRestrictionNode(
                key = "doPolicies",
                title = "Device-wide policies",
                type = RestrictionEntry.TYPE_BUNDLE,
                children = listOf(
                    SamsungGalaxyStoreHelper.KspRestrictionNode(
                        key = "doPasswordBioFace",
                        title = "Allow face recognition",
                        type = RestrictionEntry.TYPE_BOOLEAN
                    ),
                    SamsungGalaxyStoreHelper.KspRestrictionNode(
                        key = "doPoliciesIsControlled",
                        title = "Enable device policy controls",
                        type = RestrictionEntry.TYPE_BOOLEAN
                    ),
                    SamsungGalaxyStoreHelper.KspRestrictionNode(
                        key = "doAppMgmt",
                        title = "Application management policies",
                        type = RestrictionEntry.TYPE_BUNDLE,
                        children = listOf(
                            SamsungGalaxyStoreHelper.KspRestrictionNode(
                                key = "doAppMgmtIsControlled",
                                title = "Enable application management controls",
                                type = RestrictionEntry.TYPE_BOOLEAN
                            ),
                            SamsungGalaxyStoreHelper.KspRestrictionNode(
                                key = "doAppMgmtShowGalaxyStoreApp",
                                title = "Show Galaxy Store application",
                                type = RestrictionEntry.TYPE_CHOICE,
                                choiceValues = listOf("NONE", "HIDE", "SHOW"),
                                choiceEntries = listOf("None", "Hide", "Show")
                            )
                        )
                    )
                )
            )
        )

        val showResult = SamsungGalaxyStoreHelper.buildKspPolicyMap(kspManifest, showGalaxyStore = true)
        assertEquals("Hisn_GalaxyStore_Show_v2", showResult.payload["profileName"])
        assertEquals("SHOW", showResult.selectedValue)

        val doPolicies = showResult.payload["doPolicies"] as? Map<String, Any>
        assertNotNull("doPolicies bundle must be present", doPolicies)
        assertEquals(true, doPolicies?.get("doPoliciesIsControlled"))
        assertFalse("Unrelated boolean sibling must not be set", doPolicies?.containsKey("doPasswordBioFace") == true)

        val doAppMgmt = doPolicies?.get("doAppMgmt") as? Map<String, Any>
        assertNotNull("doAppMgmt bundle must be present", doAppMgmt)
        assertEquals(true, doAppMgmt?.get("doAppMgmtIsControlled"))
        assertEquals("SHOW", doAppMgmt?.get("doAppMgmtShowGalaxyStoreApp"))
        assertTrue(showResult.usedKeys.contains("doPolicies.doPoliciesIsControlled=true"))
        assertTrue(showResult.usedKeys.contains("doPolicies.doAppMgmt.doAppMgmtIsControlled=true"))

        val hideResult = SamsungGalaxyStoreHelper.buildKspPolicyMap(kspManifest, showGalaxyStore = false)
        assertEquals("Hisn_GalaxyStore_Hide_v2", hideResult.payload["profileName"])
        assertEquals("NONE", hideResult.selectedValue)
        val hideDoPolicies = hideResult.payload["doPolicies"] as? Map<String, Any>
        assertEquals(true, hideDoPolicies?.get("doPoliciesIsControlled"))
        val hideDoAppMgmt = hideDoPolicies?.get("doAppMgmt") as? Map<String, Any>
        assertEquals(true, hideDoAppMgmt?.get("doAppMgmtIsControlled"))
        assertEquals("NONE", hideDoAppMgmt?.get("doAppMgmtShowGalaxyStoreApp"))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun buildKspPolicyMap_fallbackIncludesDoPoliciesIsControlledAndCorrectKspKeys() {
        val result = SamsungGalaxyStoreHelper.buildKspPolicyMap(emptyList(), showGalaxyStore = true)
        assertEquals("Hisn_GalaxyStore_Show_v2", result.payload["profileName"])
        assertEquals("SHOW", result.selectedValue)

        val doPolicies = result.payload["doPolicies"] as? Map<String, Any>
        assertEquals(true, doPolicies?.get("doPoliciesIsControlled"))

        val doAppMgmt = doPolicies?.get("doAppMgmt") as? Map<String, Any>
        assertEquals(true, doAppMgmt?.get("doAppMgmtIsControlled"))
        assertEquals("SHOW", doAppMgmt?.get("doAppMgmtShowGalaxyStoreApp"))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun buildKspPolicyMap_handlesDepth1AndDepth3BundlesAndRetrySuffix() {
        val depth1Manifest = listOf(
            SamsungGalaxyStoreHelper.KspRestrictionNode(
                key = "doAppMgmt",
                type = RestrictionEntry.TYPE_BUNDLE,
                children = listOf(
                    SamsungGalaxyStoreHelper.KspRestrictionNode(
                        key = "doAppMgmtShowGalaxyStoreApp",
                        type = RestrictionEntry.TYPE_CHOICE,
                        choiceValues = listOf("NONE", "SHOW"),
                        choiceEntries = listOf("None", "Show")
                    )
                )
            )
        )
        val depth1Result = SamsungGalaxyStoreHelper.buildKspPolicyMap(
            depth1Manifest,
            showGalaxyStore = true,
            profileNameSuffix = "_r1"
        )
        assertEquals("Hisn_GalaxyStore_Show_v2_r1", depth1Result.payload["profileName"])
        val depth1AppMgmt = depth1Result.payload["doAppMgmt"] as? Map<String, Any>
        assertEquals(true, depth1AppMgmt?.get("doAppMgmtIsControlled"))
        assertEquals("SHOW", depth1AppMgmt?.get("doAppMgmtShowGalaxyStoreApp"))

        val depth3Manifest = listOf(
            SamsungGalaxyStoreHelper.KspRestrictionNode(
                key = "rootGroup",
                type = RestrictionEntry.TYPE_BUNDLE,
                children = listOf(
                    SamsungGalaxyStoreHelper.KspRestrictionNode(
                        key = "doPolicies",
                        type = RestrictionEntry.TYPE_BUNDLE,
                        children = depth1Manifest
                    )
                )
            )
        )
        val depth3Result = SamsungGalaxyStoreHelper.buildKspPolicyMap(depth3Manifest, showGalaxyStore = false)
        assertEquals("NONE", depth3Result.selectedValue)
        val rootGroup = depth3Result.payload["rootGroup"] as? Map<String, Any>
        assertEquals(true, rootGroup?.get("rootGroupIsControlled"))
        val doPolicies = rootGroup?.get("doPolicies") as? Map<String, Any>
        assertEquals(true, doPolicies?.get("doPoliciesIsControlled"))
        val doAppMgmt = doPolicies?.get("doAppMgmt") as? Map<String, Any>
        assertEquals("NONE", doAppMgmt?.get("doAppMgmtShowGalaxyStoreApp"))
        assertTrue(depth3Result.usedKeys.contains("rootGroup.rootGroupIsControlled=true"))
        assertTrue(depth3Result.usedKeys.contains("rootGroup.doPolicies.doPoliciesIsControlled=true"))
        assertTrue(depth3Result.usedKeys.contains("rootGroup.doPolicies.doAppMgmt.doAppMgmtShowGalaxyStoreApp=NONE"))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun buildKspPolicyMap_handlesBooleanTargetAndIgnoresBundleProfileName() {
        val manifest = listOf(
            SamsungGalaxyStoreHelper.KspRestrictionNode(
                key = "profileNameGroup",
                title = "Profile name group",
                type = RestrictionEntry.TYPE_BUNDLE
            ),
            SamsungGalaxyStoreHelper.KspRestrictionNode(
                key = "doAppMgmt",
                type = RestrictionEntry.TYPE_BUNDLE,
                children = listOf(
                    SamsungGalaxyStoreHelper.KspRestrictionNode(
                        key = "showGalaxyStore",
                        title = "Show Galaxy Store",
                        type = RestrictionEntry.TYPE_BOOLEAN
                    )
                )
            )
        )
        val result = SamsungGalaxyStoreHelper.buildKspPolicyMap(manifest, showGalaxyStore = true)
        assertEquals("Hisn_GalaxyStore_Show_v2", result.payload["profileName"])
        assertFalse(result.payload.containsKey("profileNameGroup"))
        assertEquals("true", result.selectedValue)
        assertTrue(result.usedKeys.contains("doAppMgmt.showGalaxyStore=true"))
        val doAppMgmt = result.payload["doAppMgmt"] as? Map<String, Any>
        assertEquals(true, doAppMgmt?.get("showGalaxyStore"))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun buildKspPolicyMap_fallbackHide_usesNone() {
        val result = SamsungGalaxyStoreHelper.buildKspPolicyMap(emptyList(), showGalaxyStore = false)
        assertEquals("Hisn_GalaxyStore_Hide_v2", result.payload["profileName"])
        assertEquals("NONE", result.selectedValue)
        val doPolicies = result.payload["doPolicies"] as? Map<String, Any>
        val doAppMgmt = doPolicies?.get("doAppMgmt") as? Map<String, Any>
        assertEquals("NONE", doAppMgmt?.get("doAppMgmtShowGalaxyStoreApp"))
    }

    @Test
    fun resolveChoiceValues_skipsBlankValuesAndResolveEnableControlsKeyPrioritizesCorrectly() {
        assertEquals(
            "SHOW",
            SamsungGalaxyStoreHelper.resolveChoiceValues(
                values = listOf("", "  "),
                labels = listOf("Show", "Other"),
                showGalaxyStore = true
            )
        )
        assertEquals(
            "NONE",
            SamsungGalaxyStoreHelper.resolveChoiceValues(
                values = listOf("", "  "),
                labels = listOf("None", "Other"),
                showGalaxyStore = false
            )
        )

        val siblings = listOf(
            SamsungGalaxyStoreHelper.KspRestrictionNode(key = "enableCustom", title = "Enable", type = RestrictionEntry.TYPE_BOOLEAN),
            SamsungGalaxyStoreHelper.KspRestrictionNode(key = "otherIsControlled", type = RestrictionEntry.TYPE_BOOLEAN),
            SamsungGalaxyStoreHelper.KspRestrictionNode(key = "doAppMgmtIsControlled", type = RestrictionEntry.TYPE_BOOLEAN)
        )
        assertEquals(
            "doAppMgmtIsControlled",
            SamsungGalaxyStoreHelper.resolveEnableControlsKey(siblings, excludedKey = "target", parentBundleKey = "doAppMgmt")
        )
        assertEquals(
            "otherIsControlled",
            SamsungGalaxyStoreHelper.resolveEnableControlsKey(siblings.dropLast(1), excludedKey = "target", parentBundleKey = "doAppMgmt")
        )
        assertEquals(
            "enableCustom",
            SamsungGalaxyStoreHelper.resolveEnableControlsKey(siblings.take(1), excludedKey = "target", parentBundleKey = "doAppMgmt")
        )
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun buildKspPolicyMap_prefersDoPoliciesOverWorkProfilePolicies() {
        val manifest = listOf(
            SamsungGalaxyStoreHelper.KspRestrictionNode(
                key = "wpPolicies",
                title = "Work Profile policies",
                type = RestrictionEntry.TYPE_BUNDLE,
                children = listOf(
                    SamsungGalaxyStoreHelper.KspRestrictionNode(
                        key = "wpAppMgmt",
                        title = "Work Profile app management",
                        type = RestrictionEntry.TYPE_BUNDLE,
                        children = listOf(
                            SamsungGalaxyStoreHelper.KspRestrictionNode(
                                key = "wpAppMgmtShowGalaxyStoreApp",
                                title = "Show Galaxy Store application",
                                type = RestrictionEntry.TYPE_CHOICE,
                                choiceValues = listOf("NONE", "SHOW"),
                                choiceEntries = listOf("None", "Show")
                            )
                        )
                    )
                )
            ),
            SamsungGalaxyStoreHelper.KspRestrictionNode(
                key = "doPolicies",
                title = "Device-wide policies",
                type = RestrictionEntry.TYPE_BUNDLE,
                children = listOf(
                    SamsungGalaxyStoreHelper.KspRestrictionNode(
                        key = "doAppMgmt",
                        title = "Device Owner app management",
                        type = RestrictionEntry.TYPE_BUNDLE,
                        children = listOf(
                            SamsungGalaxyStoreHelper.KspRestrictionNode(
                                key = "doAppMgmtShowGalaxyStoreApp",
                                title = "Show Galaxy Store application",
                                type = RestrictionEntry.TYPE_CHOICE,
                                choiceValues = listOf("NONE", "SHOW"),
                                choiceEntries = listOf("None", "Show")
                            )
                        )
                    )
                )
            )
        )

        val result = SamsungGalaxyStoreHelper.buildKspPolicyMap(manifest, showGalaxyStore = true)
        assertFalse(result.payload.containsKey("wpPolicies"))
        val doPolicies = result.payload["doPolicies"] as? Map<String, Any>
        assertNotNull("doPolicies must be selected over wpPolicies", doPolicies)
        val doAppMgmt = doPolicies?.get("doAppMgmt") as? Map<String, Any>
        assertEquals("SHOW", doAppMgmt?.get("doAppMgmtShowGalaxyStoreApp"))
    }

    @Test
    fun buildKspPolicyMap_setsDebugModeWhenRequested() {
        val disabledResult = SamsungGalaxyStoreHelper.buildKspPolicyMap(
            emptyList(),
            showGalaxyStore = true,
            enableDebugMode = false
        )
        assertFalse(disabledResult.payload.containsKey("debugMode"))

        val enabledResult = SamsungGalaxyStoreHelper.buildKspPolicyMap(
            emptyList(),
            showGalaxyStore = true,
            enableDebugMode = true
        )
        assertEquals(true, enabledResult.payload["debugMode"])
        assertTrue(enabledResult.usedKeys.contains("debugMode=true"))
    }

    @Test
    fun buildKspPolicyMap_profileNameWithDebugSuffixStaysUnder50Chars() {
        val result = SamsungGalaxyStoreHelper.buildKspPolicyMap(
            emptyList(),
            showGalaxyStore = true,
            profileNameSuffix = "_dbg_99999_99",
            enableDebugMode = true
        )
        val profileName = result.payload["profileName"] as? String
        assertNotNull(profileName)
        assertTrue((profileName?.length ?: 0) < 50)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun buildKspPolicyMap_resolvesNestedDebugModeNodeAndAllowsPoliciesBundleName() {
        val manifest = listOf(
            SamsungGalaxyStoreHelper.KspRestrictionNode(
                key = "doPolicies",
                title = "Device-wide policies",
                type = RestrictionEntry.TYPE_BUNDLE,
                children = listOf(
                    SamsungGalaxyStoreHelper.KspRestrictionNode(
                        key = "policies",
                        title = "App management policies",
                        type = RestrictionEntry.TYPE_BUNDLE,
                        children = listOf(
                            SamsungGalaxyStoreHelper.KspRestrictionNode(
                                key = "doAppMgmtShowGalaxyStoreApp",
                                title = "Show Galaxy Store application",
                                type = RestrictionEntry.TYPE_CHOICE,
                                choiceValues = listOf("NONE", "SHOW"),
                                choiceEntries = listOf("None", "Show")
                            ),
                            SamsungGalaxyStoreHelper.KspRestrictionNode(
                                key = "debug_mode",
                                title = "Debug Mode",
                                type = RestrictionEntry.TYPE_BOOLEAN
                            )
                        )
                    )
                )
            )
        )

        val result = SamsungGalaxyStoreHelper.buildKspPolicyMap(
            manifest,
            showGalaxyStore = true,
            enableDebugMode = true
        )
        assertFalse(result.payload.containsKey("debugMode"))
        val doPolicies = result.payload["doPolicies"] as? Map<String, Any>
        val policies = doPolicies?.get("policies") as? Map<String, Any>
        assertNotNull("Bundle named 'policies' must not be excluded by po* filter", policies)
        assertEquals("SHOW", policies?.get("doAppMgmtShowGalaxyStoreApp"))
        assertEquals(true, policies?.get("debug_mode"))
    }

    @Test
    fun extractBundleDiagnosticsFromMap_detectsVerboseAndDebugMode_andNonDebugPolicyOmitsThem() {
        val diagVerbose = SamsungKspDiagnostics.extractBundleDiagnosticsFromMap(
            mapOf("profileName" to "Hisn_Show", "verboseMode" to true)
        )
        assertEquals(true, diagVerbose.debugMode)

        val diagDebug = SamsungKspDiagnostics.extractBundleDiagnosticsFromMap(
            mapOf("profileName" to "Hisn_Show", "debugMode" to true)
        )
        assertEquals(true, diagDebug.debugMode)

        val manifest = listOf(
            SamsungGalaxyStoreHelper.KspRestrictionNode(
                key = "verboseMode",
                title = "Verbose Mode",
                type = RestrictionEntry.TYPE_BOOLEAN
            ),
            SamsungGalaxyStoreHelper.KspRestrictionNode(
                key = "debugMode",
                title = "Debug Mode",
                type = RestrictionEntry.TYPE_BOOLEAN
            ),
            SamsungGalaxyStoreHelper.KspRestrictionNode(
                key = "doAppMgmtShowGalaxyStoreApp",
                title = "Show Galaxy Store application",
                type = RestrictionEntry.TYPE_CHOICE,
                choiceValues = listOf("NONE", "SHOW"),
                choiceEntries = listOf("None", "Show")
            )
        )
        val nonDebugResult = SamsungGalaxyStoreHelper.buildKspPolicyMap(
            manifest,
            showGalaxyStore = true,
            enableDebugMode = false
        )
        assertFalse(nonDebugResult.payload.containsKey("verboseMode"))
        assertFalse(nonDebugResult.payload.containsKey("debugMode"))
    }
}
