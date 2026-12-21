package com.drmohammed.antiporn.provisioning.ui

import android.content.Intent
import android.provider.Settings
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OemDeveloperSettingNavigatorTest {

    @Test
    fun `resolvePermissionMonitorKey selects key based on oemType and device fallback`() {
        assertEquals(
            OemDeveloperSettingNavigator.KEY_XIAOMI_ENABLE_ADB,
            OemDeveloperSettingNavigator.resolvePermissionMonitorKey(
                oemType = OemPermissionType.XIAOMI_SECURITY_SETTINGS,
                isXiaomiDevice = false
            )
        )
        assertEquals(
            OemDeveloperSettingNavigator.KEY_DISABLE_PERMISSION_MONITOR,
            OemDeveloperSettingNavigator.resolvePermissionMonitorKey(
                oemType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING,
                isXiaomiDevice = true
            )
        )
        assertEquals(
            OemDeveloperSettingNavigator.KEY_XIAOMI_ENABLE_ADB,
            OemDeveloperSettingNavigator.resolvePermissionMonitorKey(
                oemType = null,
                isXiaomiDevice = true
            )
        )
        assertEquals(
            OemDeveloperSettingNavigator.KEY_DISABLE_PERMISSION_MONITOR,
            OemDeveloperSettingNavigator.resolvePermissionMonitorKey(
                oemType = null,
                isXiaomiDevice = false
            )
        )
    }

    @Test
    fun `buildHighlightedDevOptionsSpec sets action, key, and multi-window flags`() {
        val singleWindow = OemDeveloperSettingNavigator.buildHighlightedDevOptionsSpec(
            preferenceKey = OemDeveloperSettingNavigator.KEY_DISABLE_PERMISSION_MONITOR,
            inMultiWindow = false
        )
        assertEquals(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, singleWindow.action)
        assertEquals(OemDeveloperSettingNavigator.KEY_DISABLE_PERMISSION_MONITOR, singleWindow.preferenceKey)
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
