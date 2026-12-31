package com.drmohammed.antiporn.provisioning.ui

import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightInspection
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightStatus
import com.drmohammed.antiporn.provisioning.profiles.ActivationProfileRegistry
import com.drmohammed.antiporn.provisioning.profiles.DeviceFingerprintCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WizardChecklistPlannerTest {

    private fun resolveProfile(
        manufacturer: String,
        brand: String = manufacturer,
        model: String = "TEST",
        sdkInt: Int = 34,
        socManufacturer: String = "qualcomm",
        props: Map<String, String> = emptyMap(),
        settingsVersion: String = "14.0.0"
    ) = ActivationProfileRegistry.resolve(
        DeviceFingerprintCollector.collect(
            context = null,
            manufacturer = manufacturer,
            brand = brand,
            model = model,
            sdkInt = sdkInt,
            socManufacturer = socManufacturer,
            propReader = { key -> props[key] },
            settingsVersionProvider = { settingsVersion },
            totalRamMbProvider = { 8192 }
        )
    )

    @Test
    fun samsungOneUi7_autoBlockerNeedsActionShowsEvenBeforeDevOptions_andAutoCollapsesWhenReady() {
        val profile = resolveProfile(
            manufacturer = "samsung",
            model = "SM-A155F",
            sdkInt = 35,
            props = mapOf("ro.build.version.oneui" to "70000"),
            settingsVersion = "15"
        )
        val needsActionPlan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = false,
                isDevOptionsEnabled = false,
                isWirelessDebuggingEnabled = false,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(
                    status = OemPreFlightStatus.NEEDS_ACTION,
                    oemType = OemPermissionType.SAMSUNG_AUTO_BLOCKER
                ),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                sdkInt = 35
            )
        )
        assertTrue(needsActionPlan.showOemPreFlightCard)
        assertFalse(needsActionPlan.showOemManualAckButton)
        assertEquals(0, needsActionPlan.completedStepCount)
        assertEquals(3, needsActionPlan.totalCoreStepCount)

        val readyPlan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = false,
                isWirelessDebuggingEnabled = false,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(
                    status = OemPreFlightStatus.READY,
                    oemType = OemPermissionType.SAMSUNG_AUTO_BLOCKER
                ),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                sdkInt = 35
            )
        )
        assertFalse(readyPlan.showOemPreFlightCard)
        assertFalse(readyPlan.showOemManualAckButton)
        assertEquals(2, readyPlan.completedStepCount)
        assertEquals(3, readyPlan.totalCoreStepCount)
        assertTrue(readyPlan.showCompletedSummaryChip)
    }

    @Test
    fun oplusColorOs15_unknownGateShowsManualAck_andHidesAfterAcknowledge() {
        val profile = resolveProfile(
            manufacturer = "OPPO",
            model = "PHY110",
            sdkInt = 35,
            props = mapOf("ro.build.version.oplusrom" to "V15.0.0"),
            settingsVersion = "15.001.0"
        )
        val beforeAck = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = false,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(
                    status = OemPreFlightStatus.UNKNOWN,
                    oemType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING
                ),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                sdkInt = 35
            )
        )
        assertTrue(beforeAck.showOemPreFlightCard)
        assertTrue(beforeAck.showOemManualAckButton)

        val afterAck = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = false,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(
                    status = OemPreFlightStatus.UNKNOWN,
                    oemType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING
                ),
                isOemUnknownAcknowledged = true,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                sdkInt = 35
            )
        )
        assertFalse(afterAck.showOemPreFlightCard)
        assertFalse(afterAck.showOemManualAckButton)
        assertEquals(2, afterAck.completedStepCount)
    }

    @Test
    fun realmeUnisoc_notApplicableHidesOemCardAndManualAck() {
        val profile = resolveProfile(
            manufacturer = "realme",
            model = "RMX3760",
            sdkInt = 33,
            socManufacturer = "Spreadtrum",
            props = mapOf("ro.board.platform" to "ums9230"),
            settingsVersion = "13"
        )
        val plan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = false,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(
                    status = OemPreFlightStatus.NOT_APPLICABLE,
                    oemType = null
                ),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                sdkInt = 33
            )
        )
        assertFalse(plan.showOemPreFlightCard)
        assertFalse(plan.showOemManualAckButton)
        assertEquals(2, plan.totalCoreStepCount)
    }

    @Test
    fun devOptionsAndWirelessEnabled_autoCollapsesDevOptionsCardAndShowsSummaryChip() {
        val profile = resolveProfile(
            manufacturer = "Google",
            model = "Pixel 8",
            sdkInt = 34
        )
        val plan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = true,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                sdkInt = 34
            )
        )
        assertFalse(plan.showDevOptionsCard)
        assertFalse(plan.showWifiCard)
        assertTrue(plan.showWirelessPairingCard)
        assertFalse("Duplicate summary chip must stay hidden when all core steps are complete", plan.showCompletedSummaryChip)
        assertTrue(plan.isAllCoreStepsComplete)
        assertTrue("Stepper step 1 must show completed once wireless debugging is ON", plan.isStep1Complete)
        assertFalse("Manual pairing section stays collapsed while no live pairing port exists", plan.showManualPairingInputsByDefault)
        assertEquals(2, plan.completedStepCount)
        assertEquals(2, plan.totalCoreStepCount)
    }

    @Test
    fun vivoIqoo_showsProactiveSplitScreenHint_andKeepsAlternativesCollapsedByDefault() {
        val profile = resolveProfile(
            manufacturer = "vivo",
            brand = "iQOO",
            model = "i2220",
            sdkInt = 34,
            props = mapOf("ro.vivo.os.name" to "Funtouch", "ro.vivo.os.version" to "14.0")
        )
        val plan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = false,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                sdkInt = 34
            )
        )
        assertTrue(plan.showProactiveSplitScreenHint)
        assertTrue(plan.emphasizeSplitScreenAsPrimary)
        assertFalse(plan.showAlternativeMethodsSection)
        assertFalse(plan.autoExpandAlternativesForUsbOnly)
    }

    @Test
    fun huaweiEmui12Api29_autoExpandsAlternativesAndHidesWirelessCards() {
        val profile = resolveProfile(
            manufacturer = "HUAWEI",
            brand = "HUAWEI",
            model = "ohosqssi",
            sdkInt = 29,
            props = mapOf("ro.build.version.emui" to "EmotionUI_12.0.0"),
            settingsVersion = "13.0.0.200"
        )
        val plan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = false,
                isDevOptionsEnabled = false,
                isWirelessDebuggingEnabled = false,
                isPairingPortFound = false,
                isNotificationReady = false,
                oemPreFlight = OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                sdkInt = 29
            )
        )
        assertTrue(plan.showAlternativeMethodsSection)
        assertTrue(plan.autoExpandAlternativesForUsbOnly)
        assertFalse(plan.showWifiCard)
        assertFalse(plan.showWirelessPairingCard)
        assertFalse(plan.showDevOptionsCard)
    }

    @Test
    fun api29AospAndSamsung_hideWirelessCardsAndAutoExpandAlternatives() {
        listOf(
            resolveProfile(manufacturer = "Google", model = "Pixel 3", sdkInt = 29),
            resolveProfile(manufacturer = "samsung", model = "SM-G973F", sdkInt = 29, props = mapOf("ro.build.version.oneui" to "20500"))
        ).forEach { profile ->
            val plan = WizardChecklistPlanner.plan(
                WizardChecklistInput(
                    profile = profile,
                    isWifiConnected = false,
                    isDevOptionsEnabled = false,
                    isWirelessDebuggingEnabled = false,
                    isPairingPortFound = false,
                    isNotificationReady = false,
                    oemPreFlight = OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null),
                    isOemUnknownAcknowledged = false,
                    isAlternativeMethodsExpanded = false,
                    isConnectRecovery = false,
                    isFastPathReady = false,
                    sdkInt = 29
                )
            )
            assertFalse("${profile.id} must hide Wi-Fi card on API 29", plan.showWifiCard)
            assertFalse("${profile.id} must hide notification card on API 29", plan.showNotificationHealthCard)
            assertFalse("${profile.id} must hide dev options card on API 29", plan.showDevOptionsCard)
            assertFalse("${profile.id} must hide wireless pairing card on API 29", plan.showWirelessPairingCard)
            assertTrue("${profile.id} must show alternatives on API 29", plan.showAlternativeMethodsSection)
            assertTrue("${profile.id} must auto-expand alternatives on API 29", plan.autoExpandAlternativesForUsbOnly)
        }
    }

    @Test
    fun samsungAutoBlockerUnknown_doesNotDeadlockSummaryCounter() {
        val profile = resolveProfile(
            manufacturer = "samsung",
            model = "SM-A155F",
            sdkInt = 35,
            props = mapOf("ro.build.version.oneui" to "70000"),
            settingsVersion = "15"
        )
        val plan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = true,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(
                    status = OemPreFlightStatus.UNKNOWN,
                    oemType = OemPermissionType.SAMSUNG_AUTO_BLOCKER
                ),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = true,
                sdkInt = 35
            )
        )
        assertFalse(plan.showOemPreFlightCard)
        assertFalse(plan.showOemManualAckButton)
        assertEquals(2, plan.completedStepCount)
        assertEquals(2, plan.totalCoreStepCount)
        assertTrue(plan.isAllCoreStepsComplete)
    }

    @Test
    fun manualConnectPortWithWirelessOff_doesNotCollapseDevOptionsCard() {
        val profile = resolveProfile(manufacturer = "Google", model = "Pixel 8", sdkInt = 34)
        val plan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = false,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = true,
                sdkInt = 34
            )
        )
        assertTrue(plan.showDevOptionsCard)
        assertFalse(plan.isAllCoreStepsComplete)
    }

    @Test
    fun vivoIqooConnectRecovery_disablesProactiveSplitScreenHint() {
        val profile = resolveProfile(
            manufacturer = "vivo",
            brand = "iQOO",
            model = "i2220",
            sdkInt = 34,
            props = mapOf("ro.vivo.os.name" to "Funtouch", "ro.vivo.os.version" to "14.0")
        )
        val plan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = false,
                isPairingPortFound = false,
                isNotificationReady = false,
                oemPreFlight = OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = true,
                isFastPathReady = false,
                sdkInt = 34
            )
        )
        assertTrue(plan.isSplitScreenPreferred)
        assertFalse(plan.showProactiveSplitScreenHint)
        assertFalse(plan.showNotificationHealthCard)
    }

    @Test
    fun unloadedPreFlight_doesNotCountOemGateOrShowPreFlightCard() {
        val profile = resolveProfile(
            manufacturer = "samsung",
            model = "SM-A155F",
            sdkInt = 35,
            props = mapOf("ro.build.version.oneui" to "70000"),
            settingsVersion = "15"
        )
        val plan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = true,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(OemPreFlightStatus.NEEDS_ACTION, OemPermissionType.SAMSUNG_AUTO_BLOCKER),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                isPreFlightLoaded = false,
                sdkInt = 35
            )
        )
        assertFalse(plan.isPreFlightLoaded)
        assertFalse(plan.showOemPreFlightCard)
        assertEquals(2, plan.totalCoreStepCount)
        assertTrue(plan.isAllCoreStepsComplete)
    }

    @Test
    fun xiaomiNeedsActionWithoutDevOptions_keepsOemCardHiddenUntilDevOptionsEnabled() {
        val profile = resolveProfile(
            manufacturer = "Xiaomi",
            model = "23127PN0CG",
            sdkInt = 34,
            props = mapOf("ro.mi.os.version.code" to "1", "ro.mi.os.version.name" to "OS1.0.3.0")
        )
        val plan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = false,
                isWirelessDebuggingEnabled = false,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(
                    status = OemPreFlightStatus.NEEDS_ACTION,
                    oemType = OemPermissionType.XIAOMI_SECURITY_SETTINGS
                ),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                sdkInt = 34
            )
        )
        assertFalse(plan.showOemPreFlightCard)
        assertEquals(3, plan.totalCoreStepCount)
        assertTrue(plan.emphasizeSplitScreenAsPrimary)
    }

    @Test
    fun pairingPortDiscovered_autoExpandsManualPairingInputs() {
        val profile = resolveProfile(manufacturer = "Google", model = "Pixel 8", sdkInt = 34)
        val plan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = true,
                isPairingPortFound = true,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                sdkInt = 34
            )
        )
        assertTrue(plan.isStep1Complete)
        assertTrue(plan.showManualPairingInputsByDefault)
        assertFalse(plan.emphasizeSplitScreenAsPrimary)
    }

    @Test
    fun u02_u05_discoveryDeniedOrManualPortsExpanded_keepsManualSectionOpenAcrossRerenders() {
        val profile = resolveProfile(manufacturer = "Google", model = "Pixel 8", sdkInt = 35)
        val deniedPlan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = true,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                sdkInt = 35,
                isDiscoveryDeniedOrUnavailable = true
            )
        )
        assertTrue("Discovery denial must open manual pairing inputs immediately", deniedPlan.showManualPairingInputsByDefault)

        val userExpandedPlan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = profile,
                isWifiConnected = true,
                isDevOptionsEnabled = true,
                isWirelessDebuggingEnabled = true,
                isPairingPortFound = false,
                isNotificationReady = true,
                oemPreFlight = OemPreFlightInspection(OemPreFlightStatus.NOT_APPLICABLE, null),
                isOemUnknownAcknowledged = false,
                isAlternativeMethodsExpanded = false,
                isConnectRecovery = false,
                isFastPathReady = false,
                sdkInt = 35,
                isManualPortsExpanded = true
            )
        )
        assertTrue("Manual ports expanded must keep manual pairing section open", userExpandedPlan.showManualPairingInputsByDefault)
    }
}
