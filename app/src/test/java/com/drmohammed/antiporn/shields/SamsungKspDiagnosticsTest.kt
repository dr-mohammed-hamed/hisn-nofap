package com.drmohammed.antiporn.shields

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SamsungKspDiagnosticsTest {

    @Test
    fun formatKspStatusLine_whenNotInstalled_includesAffectedAndSemPlatform() {
        val snapshot = SamsungKspDiagnosticSnapshot(
            isSamsung = true,
            affectedByKnoxLock = true,
            semPlatformInt = 170500,
            policyShowGalaxyStore = true,
            kspInstalled = false,
            kspVersion = "NONE",
            kspStopped = null,
            kspBatteryExempt = null,
            kspStoredProfile = "NONE",
            kspStoredShowValue = "NONE",
            kspStoredDebugMode = null,
            storePresent = true,
            storeInstalledForUser0 = true,
            storeHidden = false,
            storeEnabledSetting = 0,
            storeLaunchable = false
        )
        val line = snapshot.formatKspStatusLine()
        assertTrue(line.contains("NOT_INSTALLED"))
        assertTrue(line.contains("affected=true"))
        assertTrue(line.contains("semPlatform=170500"))
        assertTrue(line.contains("policyShow=true"))
    }

    @Test
    fun formatKspStatusLine_whenInstalled_includesVersionStoppedBatteryAndProfile() {
        val snapshot = SamsungKspDiagnosticSnapshot(
            isSamsung = true,
            affectedByKnoxLock = true,
            semPlatformInt = 170500,
            policyShowGalaxyStore = true,
            kspInstalled = true,
            kspVersion = "1.5.74 (157400)",
            kspStopped = false,
            kspBatteryExempt = true,
            kspStoredProfile = "Hisn_GalaxyStore_Show_v2_dbg_123_1",
            kspStoredShowValue = "SHOW",
            kspStoredDebugMode = true,
            storePresent = true,
            storeInstalledForUser0 = true,
            storeHidden = false,
            storeEnabledSetting = 0,
            storeLaunchable = true
        )
        val line = snapshot.formatKspStatusLine()
        assertTrue(line.contains("installed=true"))
        assertTrue(line.contains("ver=1.5.74 (157400)"))
        assertTrue(line.contains("stopped=false"))
        assertTrue(line.contains("batteryExempt=true"))
        assertTrue(line.contains("profile=Hisn_GalaxyStore_Show_v2_dbg_123_1"))
        assertTrue(line.contains("val=SHOW"))
        assertTrue(line.contains("debug=true"))
    }

    @Test
    fun formatGalaxyStoreLine_includesAllFiveStateFields() {
        val snapshot = SamsungKspDiagnosticSnapshot(
            isSamsung = true,
            affectedByKnoxLock = true,
            semPlatformInt = 170500,
            policyShowGalaxyStore = true,
            kspInstalled = true,
            kspVersion = "1.5.74 (157400)",
            kspStopped = false,
            kspBatteryExempt = false,
            kspStoredProfile = "Hisn_GalaxyStore_Show_v2",
            kspStoredShowValue = "SHOW",
            kspStoredDebugMode = false,
            storePresent = true,
            storeInstalledForUser0 = false,
            storeHidden = false,
            storeEnabledSetting = 0,
            storeLaunchable = false
        )
        val line = snapshot.formatGalaxyStoreLine()
        assertTrue(line.contains("present=true"))
        assertTrue(line.contains("installedUser0=false"))
        assertTrue(line.contains("hidden=false"))
        assertTrue(line.contains("enabledSetting=0"))
        assertTrue(line.contains("launchable=false"))
    }

    @Test
    fun extractBundleDiagnosticsFromMap_extractsStandardAndFallbackKeys() {
        val standard = SamsungKspDiagnostics.extractBundleDiagnosticsFromMap(
            mapOf(
                "profileName" to "Hisn_GalaxyStore_Show_v2_1",
                "debugMode" to true,
                "doPolicies" to mapOf(
                    "doAppMgmt" to mapOf(
                        "doAppMgmtShowGalaxyStoreApp" to "SHOW"
                    )
                )
            )
        )
        assertEquals("Hisn_GalaxyStore_Show_v2_1", standard.profileName)
        assertEquals("SHOW", standard.showValue)
        assertEquals(true, standard.debugMode)

        val fallback = SamsungKspDiagnostics.extractBundleDiagnosticsFromMap(
            mapOf(
                "profile_name" to "Hisn_Custom",
                "nested" to mapOf(
                    "debug_mode" to false,
                    "showGalaxyStore" to true
                )
            )
        )
        assertEquals("Hisn_Custom", fallback.profileName)
        assertEquals("true", fallback.showValue)
        assertEquals(false, fallback.debugMode)
    }

    @Test
    fun extractBundleDiagnosticsFromMap_extractsVerboseMode() {
        val diag = SamsungKspDiagnostics.extractBundleDiagnosticsFromMap(
            mapOf(
                "profileName" to "Hisn_GalaxyStore_Show_v2_dbg_123_1",
                "verboseMode" to true,
                "doPolicies" to mapOf(
                    "doAppMgmt" to mapOf(
                        "doAppMgmtShowGalaxyStoreApp" to "SHOW"
                    )
                )
            )
        )
        assertEquals("Hisn_GalaxyStore_Show_v2_dbg_123_1", diag.profileName)
        assertEquals("SHOW", diag.showValue)
        assertEquals(true, diag.debugMode)
    }

    @Test
    fun extractBundleDiagnosticsFromMap_doesNotLetFalseShadowTrue() {
        val rootDiag = SamsungKspDiagnostics.extractBundleDiagnosticsFromMap(
            mapOf(
                "profileName" to "Hisn_Test",
                "verboseMode" to false,
                "debugMode" to true
            )
        )
        assertEquals(true, rootDiag.debugMode)

        val nestedDiag = SamsungKspDiagnostics.extractBundleDiagnosticsFromMap(
            mapOf(
                "profileName" to "Hisn_Nested",
                "doPolicies" to mapOf(
                    "verboseMode" to false,
                    "debugMode" to "true"
                )
            )
        )
        assertEquals(true, nestedDiag.debugMode)
    }

    @Test
    fun extractBundleDiagnosticsFromMap_handlesSnakeCaseVerboseModeAndEmptyMap() {
        val snakeDiag = SamsungKspDiagnostics.extractBundleDiagnosticsFromMap(
            mapOf("verbose_mode" to true)
        )
        assertEquals(true, snakeDiag.debugMode)

        val emptyDiag = SamsungKspDiagnostics.extractBundleDiagnosticsFromMap(emptyMap())
        assertEquals("NONE", emptyDiag.profileName)
        assertEquals("NONE", emptyDiag.showValue)
        assertEquals(null, emptyDiag.debugMode)
    }

    @Test
    fun formatKspStatusLine_defaultsNullStoredDebugModeToFalseWhenKspInstalled() {
        val status = SamsungKspDiagnosticSnapshot(
            isSamsung = true,
            affectedByKnoxLock = true,
            semPlatformInt = 150500,
            policyShowGalaxyStore = true,
            kspInstalled = true,
            kspVersion = "1.5.0",
            kspStopped = false,
            kspBatteryExempt = true,
            kspStoredProfile = "Hisn_Profile",
            kspStoredShowValue = "SHOW",
            kspStoredDebugMode = null,
            storePresent = true,
            storeInstalledForUser0 = true,
            storeHidden = false,
            storeEnabledSetting = 0,
            storeLaunchable = true
        )
        val line = status.formatKspStatusLine()
        assertTrue(line.contains("debug=false"))
    }
}
