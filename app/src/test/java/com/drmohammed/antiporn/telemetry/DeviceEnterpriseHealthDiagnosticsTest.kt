package com.drmohammed.antiporn.telemetry

import android.os.Environment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceEnterpriseHealthDiagnosticsTest {

    @Test
    fun healthyDevice_producesCleanZeroAnomalyLines() {
        val snapshot = DeviceEnterpriseHealthDiagnostics.buildSnapshot(
            userSetupComplete = 1,
            deviceProvisioned = 1,
            activeUserRestrictions = emptyList(),
            screenCaptureDisabled = false,
            defaultHomePackage = "com.android.launcher",
            externalStorageState = Environment.MEDIA_MOUNTED,
            isCurfewActive = false,
            packages = listOf(
                DeviceEnterpriseHealthDiagnostics.PackageInspectionRow(
                    packageName = "com.android.settings",
                    isSystem = true,
                    isEnabled = true,
                    isInstalledForUser = true,
                    isDpmHidden = false,
                    isDpmSuspended = false
                )
            )
        )

        val provisioningLine = snapshot.formatProvisioningStateLine()
        val restrictionsLine = snapshot.formatRestrictionsLine()
        val launcherStorageLine = snapshot.formatLauncherAndStorageLine()
        val anomaliesLine = snapshot.formatPackageAnomaliesLine()

        assertFalse(provisioningLine.contains("[WARN]"))
        assertFalse(launcherStorageLine.contains("[WARN]"))
        assertEquals("screenCaptureDisabled=false, restrictions=[NONE]", restrictionsLine)
        assertEquals("dpmHidden=0 ; unexpectedSuspended=0 ; disabledSystem=0", anomaliesLine)
    }

    @Test
    fun stuckSetupAndUnmountedStorage_flagsWarnings() {
        val snapshot = DeviceEnterpriseHealthDiagnostics.buildSnapshot(
            userSetupComplete = 0,
            deviceProvisioned = 1,
            activeUserRestrictions = listOf("no_safe_boot"),
            screenCaptureDisabled = true,
            defaultHomePackage = null,
            externalStorageState = Environment.MEDIA_UNMOUNTED,
            isCurfewActive = false,
            packages = emptyList()
        )

        assertTrue(snapshot.formatProvisioningStateLine().contains("[WARN]"))
        assertTrue(snapshot.formatLauncherAndStorageLine().contains("[WARN]"))
        assertTrue(snapshot.formatLauncherAndStorageLine().contains("home=NONE"))
        assertEquals("screenCaptureDisabled=true, restrictions=[no_safe_boot]", snapshot.formatRestrictionsLine())
    }

    @Test
    fun disabledSystemAndHiddenPackages_areSeparatedAndCapped() {
        val rows = listOf(
            DeviceEnterpriseHealthDiagnostics.PackageInspectionRow(
                packageName = "com.hidden.by.dpm",
                isSystem = true,
                isEnabled = false,
                isInstalledForUser = false,
                isDpmHidden = true,
                isDpmSuspended = false
            ),
            DeviceEnterpriseHealthDiagnostics.PackageInspectionRow(
                packageName = "com.oem.disabled.a",
                isSystem = true,
                isEnabled = false,
                isInstalledForUser = true,
                isDpmHidden = false,
                isDpmSuspended = false
            ),
            DeviceEnterpriseHealthDiagnostics.PackageInspectionRow(
                packageName = "com.oem.disabled.b",
                isSystem = true,
                isEnabled = true,
                isInstalledForUser = false,
                isDpmHidden = false,
                isDpmSuspended = false
            ),
            DeviceEnterpriseHealthDiagnostics.PackageInspectionRow(
                packageName = "com.suspended.one",
                isSystem = false,
                isEnabled = true,
                isInstalledForUser = true,
                isDpmHidden = false,
                isDpmSuspended = true
            ),
            DeviceEnterpriseHealthDiagnostics.PackageInspectionRow(
                packageName = "com.suspended.two",
                isSystem = false,
                isEnabled = true,
                isInstalledForUser = true,
                isDpmHidden = false,
                isDpmSuspended = true
            )
        )

        val outsideCurfew = DeviceEnterpriseHealthDiagnostics.buildSnapshot(
            userSetupComplete = 1,
            deviceProvisioned = 1,
            activeUserRestrictions = emptyList(),
            screenCaptureDisabled = false,
            defaultHomePackage = "com.oplus.launcher",
            externalStorageState = Environment.MEDIA_MOUNTED,
            isCurfewActive = false,
            packages = rows
        )

        assertEquals(listOf("com.hidden.by.dpm"), outsideCurfew.dpmHiddenPackages)
        assertEquals(listOf("com.oem.disabled.a", "com.oem.disabled.b"), outsideCurfew.disabledSystemPackages)

        val cappedLine = outsideCurfew.formatPackageAnomaliesLine(maxItemsPerBucket = 1)
        assertEquals(
            "dpmHidden=1 [com.hidden.by.dpm] ; unexpectedSuspended=2 [com.suspended.one, +1 more] ; disabledSystem=2 [com.oem.disabled.a, +1 more]",
            cappedLine
        )

        val duringCurfew = outsideCurfew.copy(isCurfewActive = true)
        assertEquals(
            "dpmHidden=1 [com.hidden.by.dpm] ; curfewSuspended=2 ; disabledSystem=2 [com.oem.disabled.a, +1 more]",
            duringCurfew.formatPackageAnomaliesLine(maxItemsPerBucket = 1)
        )
    }

    @Test
    fun packageReadErrors_areAppendedToAnomaliesLine() {
        val snapshot = DeviceEnterpriseHealthDiagnostics.buildSnapshot(
            userSetupComplete = 1,
            deviceProvisioned = 1,
            activeUserRestrictions = emptyList(),
            screenCaptureDisabled = false,
            defaultHomePackage = "com.android.launcher",
            externalStorageState = Environment.MEDIA_MOUNTED,
            isCurfewActive = false,
            packages = emptyList(),
            packageReadErrors = 3
        )

        assertEquals(
            "dpmHidden=0 ; unexpectedSuspended=0 ; disabledSystem=0 ; readErrors=3",
            snapshot.formatPackageAnomaliesLine()
        )
        assertEquals(null, snapshot.formatSelfHealthLine())
    }

    @Test
    fun selfPackageAnomalies_surfaceWarningLineOnlyWhenUnhealthy() {
        val healthy = DeviceEnterpriseHealthDiagnostics.buildSnapshot(
            userSetupComplete = 1,
            deviceProvisioned = 1,
            activeUserRestrictions = emptyList(),
            screenCaptureDisabled = false,
            defaultHomePackage = "com.android.launcher",
            externalStorageState = Environment.MEDIA_MOUNTED,
            isCurfewActive = false,
            packages = emptyList(),
            hasShortSupportMessage = true
        )
        assertEquals(null, healthy.formatSelfHealthLine())

        val unhealthy = healthy.copy(
            selfDpmSuspended = true,
            selfFlagSuspended = true,
            hasShortSupportMessage = false
        )
        val line = unhealthy.formatSelfHealthLine()
        assertEquals(
            "[WARN] selfDpmSuspended=true, selfFlagSuspended=true, selfDpmHidden=false, mainActivityDisabled=false, shortSupportMsg=MISSING",
            line
        )

        val unknownSupportMainDisabled = healthy.copy(
            hasShortSupportMessage = null,
            selfMainActivityDisabled = true,
            selfDpmHidden = true,
            selfAppDisabled = true
        )
        assertEquals(
            "[WARN] selfDpmSuspended=false, selfFlagSuspended=false, selfDpmHidden=true, mainActivityDisabled=true, shortSupportMsg=unknown, selfAppDisabled=true",
            unknownSupportMainDisabled.formatSelfHealthLine()
        )
    }
}
