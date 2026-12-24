package com.drmohammed.antiporn.provisioning.profiles

import com.drmohammed.antiporn.provisioning.profiles.specs.HonorHuaweiProfiles
import com.drmohammed.antiporn.provisioning.profiles.specs.OplusProfiles
import com.drmohammed.antiporn.provisioning.profiles.specs.SamsungProfiles
import com.drmohammed.antiporn.provisioning.profiles.specs.XiaomiProfiles
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivationProfileRegistryTest {

    @After
    fun tearDown() {
        ActivationProfileRegistry.resetForTesting()
    }

    private fun fp(
        manufacturer: String,
        brand: String = manufacturer,
        model: String = "TEST",
        device: String = "test",
        sdkInt: Int = 34,
        socManufacturer: String = "qualcomm",
        props: Map<String, String> = emptyMap(),
        settingsVersion: String = "14.0.0",
        totalRamMb: Int = 8192
    ): DeviceFingerprint = DeviceFingerprintCollector.collect(
        context = null,
        manufacturer = manufacturer,
        brand = brand,
        model = model,
        device = device,
        sdkInt = sdkInt,
        socManufacturer = socManufacturer,
        propReader = { key -> props[key] },
        settingsVersionProvider = { settingsVersion },
        totalRamMbProvider = { totalRamMb }
    )

    @Test
    fun colorOs6_disablesHighlightNavigationAndStillRequiresPermissionMonitor() {
        val profile = ActivationProfileRegistry.resolve(
            fp(
                manufacturer = "OPPO",
                model = "CPH1819",
                sdkInt = 28,
                props = mapOf("ro.build.version.opporom" to "V6.0"),
                settingsVersion = "2.2.10"
            )
        )
        assertEquals("oplus_coloros_6", profile.id)
        assertFalse(profile.navigation.supportsHighlightNavigation)
        assertTrue(profile.requiresOplusPermissionMonitor)
        assertFalse(profile.supportsWirelessAdb)
    }

    @Test
    fun oplusModern_colorOs15_realmeUi4_oxygenOs15_useSafecenterProhibitMonitorAndExtra() {
        val candidates = listOf(
            fp("OPPO", model = "PHY110", sdkInt = 35, props = mapOf("ro.build.version.oplusrom" to "V15.0.0"), settingsVersion = "15.001.0"),
            fp("realme", model = "RMX3478", sdkInt = 33, props = mapOf("ro.build.version.oplusrom" to "V13.0.0", "ro.product.system.brand" to "oplus"), settingsVersion = "13.0.5"),
            fp("OnePlus", model = "CPH2451", sdkInt = 35, props = mapOf("ro.build.version.oplusrom" to "V15.0.0"), settingsVersion = "15.0.0")
        )
        candidates.forEach { candidate ->
            val profile = ActivationProfileRegistry.resolve(candidate)
            assertEquals("oplus_coloros_7_to_16", profile.id)
            assertTrue(profile.requiresOplusPermissionMonitor)
            assertEquals(OplusProfiles.KEY_OPLUS_PROHIBIT_MONITOR, profile.primaryPermissionGate?.highlightKey)
            assertEquals(true, profile.navigation.extraHighlightBooleans[OplusProfiles.EXTRA_OPLUS_CATEGORY_HIGHLIGHTED])
        }
    }

    @Test
    fun realmeUnisoc_excludesOplusPermissionMonitor() {
        val profile = ActivationProfileRegistry.resolve(
            fp(
                manufacturer = "realme",
                model = "RMX3760",
                sdkInt = 33,
                socManufacturer = "Spreadtrum",
                props = mapOf("ro.board.platform" to "ums9230"),
                settingsVersion = "13"
            )
        )
        assertEquals("realme_unisoc_aosp", profile.id)
        assertFalse(profile.requiresOplusPermissionMonitor)
    }

    @Test
    fun onePlusPreMergeOos11_excludesOplusPermissionMonitorAndQsTileShortcut() {
        val profile = ActivationProfileRegistry.resolve(
            fp(
                manufacturer = "OnePlus",
                model = "GM1903",
                sdkInt = 30,
                settingsVersion = "11"
            )
        )
        assertEquals("oneplus_premerge_oos11", profile.id)
        assertFalse(profile.requiresOplusPermissionMonitor)
        assertFalse(profile.navigation.supportsQsTileWirelessShortcut)
        assertTrue(profile.navigation.wirelessDebuggingKeys.contains(OplusProfiles.KEY_ONEPLUS_LEGACY_WIRELESS))
    }

    @Test
    fun xiaomiMiui14AndHyperOs_requireAdbInputKey() {
        val miui = ActivationProfileRegistry.resolve(
            fp("Xiaomi", model = "23049PCD8G", sdkInt = 33, props = mapOf("ro.miui.ui.version.name" to "V14"))
        )
        val hyperOs2 = ActivationProfileRegistry.resolve(
            fp("Xiaomi", model = "2306EPN60G", sdkInt = 35, props = mapOf("ro.mi.os.version.code" to "2", "ro.mi.os.version.name" to "OS2.0"))
        )
        listOf(miui, hyperOs2).forEach { profile ->
            assertTrue(profile.requiresXiaomiSecuritySettings)
            assertEquals(XiaomiProfiles.KEY_XIAOMI_ADB_INPUT, profile.primaryPermissionGate?.highlightKey)
        }
    }

    @Test
    fun samsungOneUi7_enablesObservableAutoBlockerGate() {
        val profile = ActivationProfileRegistry.resolve(
            fp("samsung", model = "SM-A155F", sdkInt = 35, props = mapOf("ro.build.version.oneui" to "70000"), settingsVersion = "15")
        )
        assertTrue(profile.checksSamsungAutoBlocker)
        val gate = profile.primaryPermissionGate
        assertEquals(GateDetectability.CONFIRMED_OBSERVABLE, gate?.detectability)
        assertTrue(gate?.observableSecureKeys?.contains(SamsungProfiles.SECURE_KEY_RAMPART_BLOCKED_ADB_CMD) == true)
        assertTrue(gate?.observableSecureKeys?.contains(SamsungProfiles.SECURE_KEY_RAMPART_MAIN_SWITCH) == true)
    }

    @Test
    fun honorMagicOs14_usesTypoKeyAndSkipsQsTileShortcut() {
        val profile = ActivationProfileRegistry.resolve(
            fp("HONOR", model = "REA-NX9", sdkInt = 34, props = mapOf("ro.build.version.magic" to "MagicOS_8.0"), settingsVersion = "14.0.0.210")
        )
        assertEquals(HonorHuaweiProfiles.KEY_HONOR_WIRELESS_DEBUGGING, profile.navigation.wirelessDebuggingKeys.first())
        assertFalse(profile.navigation.supportsQsTileWirelessShortcut)
    }

    @Test
    fun huaweiEmui12Api29_usesUsbOrPcOnlyStrategy() {
        val profile = ActivationProfileRegistry.resolve(
            fp("HUAWEI", model = "ohosqssi", sdkInt = 29, props = mapOf("ro.build.version.emui" to "EmotionUI_12.0.0"), settingsVersion = "13.0.0.200")
        )
        assertFalse(profile.supportsWirelessAdb)
        assertEquals(PairingUxStrategy.USB_OR_PC_ONLY, profile.pairingUxStrategy)
    }

    @Test
    fun vivoFuntouchOs14_prefersSplitScreenAndNoPermissionGate() {
        val profile = ActivationProfileRegistry.resolve(
            fp("vivo", brand = "iQOO", model = "i2220", sdkInt = 34, props = mapOf("ro.vivo.os.name" to "Funtouch", "ro.vivo.os.version" to "14.0"))
        )
        assertEquals(PairingUxStrategy.SPLIT_SCREEN_PREFERRED, profile.pairingUxStrategy)
        assertTrue(profile.preFlightGates.isEmpty())
    }

    @Test
    fun transsionTecnoHiOs14_hasNoPermissionGateAndStandardWirelessKey() {
        val profile = ActivationProfileRegistry.resolve(
            fp("TECNO", model = "TECNO LH8n", sdkInt = 34, props = mapOf("ro.os_product.version" to "14.0"), settingsVersion = "6.1.1.066")
        )
        assertTrue(profile.preFlightGates.isEmpty())
        assertEquals(listOf("toggle_adb_wireless"), profile.navigation.wirelessDebuggingKeys)
    }

    @Test
    fun customModelOverride_beatsRomVersionAndOemFamily() {
        val overrideRule = ProfileRule(
            id = "rule_custom_override",
            priority = ProfileMatchPriority.MODEL_OR_SOC_OVERRIDE,
            matches = { it.model == "SM-SPECIAL" },
            buildProfile = {
                DeviceActivationProfile(
                    id = "custom_special",
                    oemFamily = OemFamily.SAMSUNG,
                    displayName = "Special Override",
                    evidenceNote = "Test override"
                )
            }
        )
        val oemRule = ProfileRule(
            id = "rule_oem_low",
            priority = ProfileMatchPriority.OEM_FAMILY,
            matches = { it.manufacturer == "samsung" },
            buildProfile = {
                DeviceActivationProfile(
                    id = "oem_low",
                    oemFamily = OemFamily.SAMSUNG,
                    displayName = "Low OEM",
                    evidenceNote = "Test low"
                )
            }
        )
        val resolved = ActivationProfileRegistry.resolve(
            fp("samsung", model = "SM-SPECIAL", sdkInt = 35),
            rules = listOf(oemRule, overrideRule)
        )
        assertEquals("custom_special", resolved.id)
    }

    @Test
    fun colorOs6_usesUsbOrPcOnlyStrategy() {
        val profile = ActivationProfileRegistry.resolve(
            fp(
                manufacturer = "OPPO",
                model = "CPH1819",
                sdkInt = 28,
                props = mapOf("ro.build.version.opporom" to "V6.0"),
                settingsVersion = "2.2.10"
            )
        )
        assertEquals(PairingUxStrategy.USB_OR_PC_ONLY, profile.pairingUxStrategy)
    }

    @Test
    fun oplusModern_observesLegacyGlobalDisablePermissionMonitorKey() {
        val profile = ActivationProfileRegistry.resolve(
            fp("OPPO", model = "PHY110", sdkInt = 35, props = mapOf("ro.build.version.oplusrom" to "V15.0.0"))
        )
        assertTrue(
            profile.primaryPermissionGate?.observableGlobalKeys?.contains(
                OplusProfiles.KEY_LEGACY_GLOBAL_DISABLE_PERMISSION_MONITOR
            ) == true
        )
    }

    @Test
    fun realmeNonUnisocWithoutProps_failsSafeToOplusModern() {
        val profile = ActivationProfileRegistry.resolve(
            fp(
                manufacturer = "realme",
                model = "RMX3478",
                sdkInt = 33,
                socManufacturer = "qualcomm",
                props = emptyMap(),
                settingsVersion = "13.0.5"
            )
        )
        assertEquals("oplus_coloros_7_to_16", profile.id)
        assertTrue(profile.requiresOplusPermissionMonitor)
    }

    @Test
    fun legacyHonorOnEmui_classifiesAsHuaweiEmuiUsbOnly() {
        val profile = ActivationProfileRegistry.resolve(
            fp(
                manufacturer = "HUAWEI",
                brand = "HONOR",
                model = "YAL-L21",
                sdkInt = 29,
                props = mapOf("ro.build.version.emui" to "EmotionUI_10.1.0"),
                settingsVersion = "10.1.0"
            )
        )
        assertEquals(OemFamily.HUAWEI, profile.oemFamily)
        assertEquals(PairingUxStrategy.USB_OR_PC_ONLY, profile.pairingUxStrategy)
    }

    @Test
    fun samsungNegativeOneUiVersion_doesNotMatchOneUi6Plus() {
        val profile = ActivationProfileRegistry.resolve(
            fp(
                manufacturer = "samsung",
                model = "SM-A525F",
                sdkInt = 33,
                props = mapOf("ro.build.version.oneui" to "-60000"),
                settingsVersion = "13"
            )
        )
        assertEquals("samsung_oneui_legacy", profile.id)
        assertFalse(profile.checksSamsungAutoBlocker)
    }

    @Test
    fun warmProfileAsync_returnsTestProfileOverrideAndCachesWithoutSettingsVersion() = runBlocking {
        val fakeContext = android.content.ContextWrapper(null)

        val overrideProfile = DeviceActivationProfile(
            id = "override_test",
            oemFamily = OemFamily.SAMSUNG,
            displayName = "Override Test",
            evidenceNote = "Unit test override"
        )
        ActivationProfileRegistry.testProfileOverride = overrideProfile
        assertEquals("override_test", ActivationProfileRegistry.warmProfileAsync(fakeContext).id)

        ActivationProfileRegistry.resetForTesting()
        val coldNoContextProfile = ActivationProfileRegistry.currentProfile(null)
        assertTrue(coldNoContextProfile.id.isNotEmpty())

        val firstWarm = ActivationProfileRegistry.warmProfileAsync(fakeContext)
        val secondWarm = ActivationProfileRegistry.warmProfileAsync(fakeContext)
        assertTrue(firstWarm.id.isNotEmpty())
        assertEquals(firstWarm.id, secondWarm.id)
        assertEquals(firstWarm.id, ActivationProfileRegistry.currentProfile().id)
        assertEquals(firstWarm.id, ActivationProfileRegistry.currentProfile(fakeContext).id)
    }
}
