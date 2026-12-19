package com.drmohammed.antiporn.banking

import android.content.Context
import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeveloperOptionsDisablerTest {

    private val dummyContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    @After
    fun tearDown() {
        com.drmohammed.antiporn.telemetry.BlackBoxRecorder.awaitPendingWritesBlocking()
        DeveloperOptionsDisabler.resetForTesting()
    }

    @Test
    fun testReturnsAlreadyDisabledWhenDevOptionsOff() {
        DeveloperOptionsDisabler.isEnabledChecker = { false }
        val outcome = DeveloperOptionsDisabler.disableOrOpenSettings(dummyContext)
        assertEquals(DeveloperOptionsDisabler.DisableOutcome.ALREADY_DISABLED, outcome)
    }

    @Test
    fun testDisablesSilentlyWhenDpmWriteSucceeds() {
        var devEnabled = true
        val writtenKeys = mutableListOf<String>()
        DeveloperOptionsDisabler.isEnabledChecker = { devEnabled }
        DeveloperOptionsDisabler.dpmGlobalWriteAction = { _, key, value ->
            writtenKeys += "$key=$value"
            if (writtenKeys.size >= 3) devEnabled = false
            true
        }
        val outcome = DeveloperOptionsDisabler.disableOrOpenSettings(dummyContext)
        assertEquals(DeveloperOptionsDisabler.DisableOutcome.DISABLED_SILENTLY, outcome)
        assertEquals(
            listOf(
                "${android.provider.Settings.Global.ADB_ENABLED}=0",
                "adb_wifi_enabled=0",
                "${android.provider.Settings.Global.DEVELOPMENT_SETTINGS_ENABLED}=0"
            ),
            writtenKeys
        )
    }

    @Test
    fun testTryDisableSilentlyReturnsFailedWithoutOpeningSettings() {
        var openedSettings = false
        DeveloperOptionsDisabler.isEnabledChecker = { true }
        DeveloperOptionsDisabler.dpmGlobalWriteAction = { _, _, _ -> false }
        DeveloperOptionsDisabler.settingsGlobalWriteAction = { _, _, _ -> false }
        DeveloperOptionsDisabler.openSettingsAction = {
            openedSettings = true
            true
        }

        val outcome = DeveloperOptionsDisabler.tryDisableSilently(dummyContext)
        assertEquals(DeveloperOptionsDisabler.DisableOutcome.FAILED, outcome)
        assertEquals(false, openedSettings)
    }

    @Test
    fun testFallbackToSettingsGlobalSucceedsWhenDpmWriteReturnsFalse() {
        var devEnabled = true
        val fallbackKeys = mutableListOf<String>()
        DeveloperOptionsDisabler.isEnabledChecker = { devEnabled }
        DeveloperOptionsDisabler.dpmGlobalWriteAction = { _, _, _ -> false }
        DeveloperOptionsDisabler.settingsGlobalWriteAction = { _, key, value ->
            fallbackKeys += "$key=$value"
            if (fallbackKeys.size >= 3) devEnabled = false
            true
        }

        val outcome = DeveloperOptionsDisabler.tryDisableSilently(dummyContext)
        assertEquals(DeveloperOptionsDisabler.DisableOutcome.DISABLED_SILENTLY, outcome)
        assertEquals(
            listOf(
                "${android.provider.Settings.Global.ADB_ENABLED}=0",
                "adb_wifi_enabled=0",
                "${android.provider.Settings.Global.DEVELOPMENT_SETTINGS_ENABLED}=0"
            ),
            fallbackKeys
        )
    }

    @Test
    fun testSecurityExceptionFallsBackToOpeningDeveloperSettings() {
        var openedSettings = false
        DeveloperOptionsDisabler.isEnabledChecker = { true }
        DeveloperOptionsDisabler.dpmGlobalWriteAction = { _, _, _ ->
            throw SecurityException("Not allowed on HyperOS")
        }
        DeveloperOptionsDisabler.settingsGlobalWriteAction = { _, _, _ ->
            throw SecurityException("WRITE_SECURE_SETTINGS denied")
        }
        DeveloperOptionsDisabler.openSettingsAction = {
            openedSettings = true
            true
        }

        val outcome = DeveloperOptionsDisabler.disableOrOpenSettings(dummyContext)
        assertTrue("Expected fallback to open Developer Settings", openedSettings)
        assertEquals(DeveloperOptionsDisabler.DisableOutcome.FALLBACK_OPENED_SETTINGS, outcome)
    }
}
