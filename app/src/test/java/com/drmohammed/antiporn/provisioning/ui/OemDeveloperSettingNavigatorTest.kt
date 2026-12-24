package com.drmohammed.antiporn.provisioning.ui

import android.content.Intent
import android.provider.Settings
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.profiles.ActivationProfileRegistry
import com.drmohammed.antiporn.provisioning.profiles.DeviceFingerprintCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OemDeveloperSettingNavigatorTest {

    @Test
    fun `resolvePermissionMonitorKey selects binary-verified key based on oemType and profile`() {
        assertEquals(
            "adb_input",
            OemDeveloperSettingNavigator.resolvePermissionMonitorKey(
                oemType = OemPermissionType.XIAOMI_SECURITY_SETTINGS
            )
        )
        assertEquals(
            "safecenter_prohibit_monitor",
            OemDeveloperSettingNavigator.resolvePermissionMonitorKey(
                oemType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING
            )
        )
        assertNull(
            OemDeveloperSettingNavigator.resolvePermissionMonitorKey(
                oemType = OemPermissionType.SAMSUNG_AUTO_BLOCKER
            )
        )
        val samsungOneUi7 = ActivationProfileRegistry.resolve(
            DeviceFingerprintCollector.collect(
                context = null,
                manufacturer = "samsung",
                model = "SM-A155F",
                sdkInt = 35,
                socManufacturer = "mediatek",
                propReader = { key -> if (key == "ro.build.version.oneui") "70000" else null },
                settingsVersionProvider = { "15" },
                totalRamMbProvider = { 6144 }
            )
        )
        assertNull(
            OemDeveloperSettingNavigator.resolvePermissionMonitorKey(
                oemType = null,
                profile = samsungOneUi7
            )
        )
        val aosp = ActivationProfileRegistry.resolve(
            DeviceFingerprintCollector.collect(
                context = null,
                manufacturer = "Google",
                model = "Pixel 8",
                sdkInt = 35,
                socManufacturer = "google",
                propReader = { null },
                settingsVersionProvider = { "15" },
                totalRamMbProvider = { 8192 }
            )
        )
        assertNull(
            OemDeveloperSettingNavigator.resolvePermissionMonitorKey(
                oemType = null,
                profile = aosp
            )
        )
        val oplus = ActivationProfileRegistry.resolve(
            DeviceFingerprintCollector.collect(
                context = null,
                manufacturer = "OPPO",
                model = "PHY110",
                sdkInt = 35,
                socManufacturer = "qualcomm",
                propReader = { key -> if (key == "ro.build.version.oplusrom") "V15.0.0" else null },
                settingsVersionProvider = { "15.001.0" },
                totalRamMbProvider = { 12288 }
            )
        )
        assertEquals(
            "safecenter_prohibit_monitor",
            OemDeveloperSettingNavigator.resolvePermissionMonitorKey(
                oemType = null,
                profile = oplus
            )
        )
        val xiaomi = ActivationProfileRegistry.resolve(
            DeviceFingerprintCollector.collect(
                context = null,
                manufacturer = "Xiaomi",
                model = "23049PCD8G",
                sdkInt = 34,
                socManufacturer = "qualcomm",
                propReader = { key -> if (key == "ro.miui.ui.version.name") "V14" else null },
                settingsVersionProvider = { "14" },
                totalRamMbProvider = { 8192 }
            )
        )
        assertEquals(
            "adb_input",
            OemDeveloperSettingNavigator.resolvePermissionMonitorKey(
                oemType = null,
                profile = xiaomi
            )
        )
    }

    @Test
    fun `resolveWirelessDebuggingKeys uses Honor typo key and skips QS tile shortcut`() {
        val honorProfile = ActivationProfileRegistry.resolve(
            DeviceFingerprintCollector.collect(
                context = null,
                manufacturer = "HONOR",
                model = "REA-NX9",
                sdkInt = 34,
                socManufacturer = "qualcomm",
                propReader = { key -> if (key == "ro.build.version.magic") "MagicOS_8.0" else null },
                settingsVersionProvider = { "14.0.0.210" },
                totalRamMbProvider = { 8192 }
            )
        )
        val keys = OemDeveloperSettingNavigator.resolveWirelessDebuggingKeys(honorProfile)
        assertEquals("adb_wireless_debuggin", keys.first())
        assertFalse(honorProfile.navigation.supportsQsTileWirelessShortcut)
    }

    @Test
    fun `buildHighlightedDevOptionsSpec attaches extra booleans when provided`() {
        val spec = OemDeveloperSettingNavigator.buildHighlightedDevOptionsSpec(
            preferenceKey = OemDeveloperSettingNavigator.KEY_OPLUS_PROHIBIT_MONITOR,
            inMultiWindow = false,
            extraBooleans = mapOf(OemDeveloperSettingNavigator.EXTRA_OPLUS_CATEGORY_HIGHLIGHTED to true)
        )
        assertEquals(true, spec.extraBooleans[OemDeveloperSettingNavigator.EXTRA_OPLUS_CATEGORY_HIGHLIGHTED])
    }

    @Test
    fun `buildHighlightedDevOptionsSpec sets action, key, and multi-window flags`() {
        val singleWindow = OemDeveloperSettingNavigator.buildHighlightedDevOptionsSpec(
            preferenceKey = OemDeveloperSettingNavigator.KEY_OPLUS_PROHIBIT_MONITOR,
            inMultiWindow = false
        )
        assertEquals(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, singleWindow.action)
        assertEquals(OemDeveloperSettingNavigator.KEY_OPLUS_PROHIBIT_MONITOR, singleWindow.preferenceKey)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP, singleWindow.flags)

        val multiWindow = OemDeveloperSettingNavigator.buildHighlightedDevOptionsSpec(
            preferenceKey = OemDeveloperSettingNavigator.KEY_TOGGLE_ADB_WIRELESS,
            inMultiWindow = true
        )
        assertEquals(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, multiWindow.action)
        assertEquals(OemDeveloperSettingNavigator.KEY_TOGGLE_ADB_WIRELESS, multiWindow.preferenceKey)
        assertEquals(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT,
            multiWindow.flags
        )
    }

    @Test
    fun `buildWirelessDebuggingTileSpec pins settings package and sets multi-window flags`() {
        val expectedAction = "android.service.quicksettings.action.QS_TILE_PREFERENCES"
        val expectedPackage = "com.android.settings"
        val expectedTileClass = "com.android.settings.development.qstile.DevelopmentTiles\$WirelessDebugging"

        val singleWindow = OemDeveloperSettingNavigator.buildWirelessDebuggingTileSpec(
            inMultiWindow = false
        )
        assertEquals(expectedAction, singleWindow.action)
        assertEquals(expectedPackage, singleWindow.targetPackage)
        assertEquals(expectedPackage, singleWindow.componentPackage)
        assertEquals(expectedTileClass, singleWindow.componentClass)
        assertEquals(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            singleWindow.flags
        )

        val multiWindow = OemDeveloperSettingNavigator.buildWirelessDebuggingTileSpec(
            inMultiWindow = true
        )
        assertEquals(expectedAction, multiWindow.action)
        assertEquals(expectedPackage, multiWindow.targetPackage)
        assertEquals(expectedPackage, multiWindow.componentPackage)
        assertEquals(expectedTileClass, multiWindow.componentClass)
        assertEquals(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT,
            multiWindow.flags
        )
    }

    @Test
    fun `launchWithFallback stops on first successful candidate`() {
        var attempts = 0
        var failedCalled = false
        val candidates = listOf("tile", "highlighted", "plain")

        val launched = OemDeveloperSettingNavigator.launchWithFallback(
            candidates = candidates,
            startAction = { attempts++ },
            onAllFailed = { failedCalled = true }
        )

        assertTrue(launched)
        assertEquals(1, attempts)
        assertFalse(failedCalled)
    }

    @Test
    fun `launchWithFallback falls back when earlier candidates throw`() {
        var attempts = 0
        var failedCalled = false
        val candidates = listOf("highlighted", "plain", "settings")

        val launched = OemDeveloperSettingNavigator.launchWithFallback(
            candidates = candidates,
            startAction = {
                attempts++
                if (attempts < 2) throw SecurityException("blocked")
            },
            onAllFailed = { failedCalled = true }
        )

        assertTrue(launched)
        assertEquals(2, attempts)
        assertFalse(failedCalled)
    }

    @Test
    fun `launchWithFallback invokes onAllFailed when every candidate throws`() {
        var attempts = 0
        var failedCalled = false
        val candidates = listOf("highlighted", "plain")

        val launched = OemDeveloperSettingNavigator.launchWithFallback(
            candidates = candidates,
            startAction = {
                attempts++
                throw IllegalStateException("no activity")
            },
            onAllFailed = { failedCalled = true }
        )

        assertFalse(launched)
        assertEquals(2, attempts)
        assertTrue(failedCalled)
    }
}
