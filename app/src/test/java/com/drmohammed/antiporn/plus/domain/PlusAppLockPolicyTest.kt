package com.drmohammed.antiporn.plus.domain

import androidx.biometric.BiometricManager
import com.drmohammed.antiporn.plus.model.PlusAppLockTimeout
import com.drmohammed.antiporn.plus.model.PlusIconId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlusAppLockPolicyTest {

    @Test
    fun isLockFeatureActive_requiresBothPlusAndEnabled() {
        assertTrue(PlusAppLockPolicy.isLockFeatureActive(isPlusActive = true, isLockEnabled = true))
        assertFalse(PlusAppLockPolicy.isLockFeatureActive(isPlusActive = true, isLockEnabled = false))
        assertFalse(PlusAppLockPolicy.isLockFeatureActive(isPlusActive = false, isLockEnabled = true))
        assertFalse(PlusAppLockPolicy.isLockFeatureActive(isPlusActive = false, isLockEnabled = false))
    }

    @Test
    fun shouldInterceptActivity_protectsMainAndSettingsScreens() {
        assertTrue(
            PlusAppLockPolicy.shouldInterceptActivity(
                className = "com.drmohammed.antiporn.MainActivity",
                isPlusActive = true,
                isLockEnabled = true,
                isSessionUnlocked = false
            )
        )
        assertTrue(
            PlusAppLockPolicy.shouldInterceptActivity(
                className = "com.drmohammed.antiporn.ui.control.other.OtherSettingsActivity",
                isPlusActive = true,
                isLockEnabled = true,
                isSessionUnlocked = false
            )
        )
        assertTrue(
            PlusAppLockPolicy.shouldInterceptActivity(
                className = "com.drmohammed.antiporn.plus.ui.PlusCustomizationActivity",
                isPlusActive = true,
                isLockEnabled = true,
                isSessionUnlocked = false
            )
        )
    }

    @Test
    fun shouldInterceptActivity_skipsExcludedAndUnlockedAndInactive() {
        val excluded = listOf(
            "com.drmohammed.antiporn.plus.ui.PlusAppLockActivity",
            "com.drmohammed.antiporn.ui.crash.CrashRecoveryActivity",
            "com.drmohammed.antiporn.core.kiosk.HisnKioskHostActivity",
            "com.drmohammed.antiporn.waqfa.ui.gate.WaqfaGateActivity",
            "com.drmohammed.antiporn.banking.SafeBankingLauncherActivity",
            "com.drmohammed.antiporn.telegramlink.TelegramLinkRouterActivity",
            "com.drmohammed.antiporn.shields.GalaxyStoreLauncherActivity",
            "com.drmohammed.antiporn.plus.widget.EmergencyFortressWidgetConfirmActivity",
            "com.drmohammed.antiporn.provisioning.coach.capture.CoachCaptureConsentActivity",
            "com.drmohammed.antiporn.provisioning.coach.capture.CoachPhotoPickerActivity",
            "com.drmohammed.antiporn.ui.control.web.LocalDnsFallbackConsentActivity",
            "com.drmohammed.antiporn.provisioning.ui.EnterpriseProvisioningActivity",
            "com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity",
            "com.drmohammed.antiporn.provisioning.ui.SilentActivationUpgradeActivity",
            "com.drmohammed.antiporn.ui.onboarding.PostDoOnboardingActivity"
        )
        excluded.forEach { className ->
            assertFalse(
                "Expected excluded: $className",
                PlusAppLockPolicy.shouldInterceptActivity(
                    className = className,
                    isPlusActive = true,
                    isLockEnabled = true,
                    isSessionUnlocked = false
                )
            )
        }

        assertFalse(
            PlusAppLockPolicy.shouldInterceptActivity(
                className = "com.drmohammed.antiporn.MainActivity",
                isPlusActive = true,
                isLockEnabled = true,
                isSessionUnlocked = true
            )
        )
        assertFalse(
            PlusAppLockPolicy.shouldInterceptActivity(
                className = "com.drmohammed.antiporn.MainActivity",
                isPlusActive = false,
                isLockEnabled = true,
                isSessionUnlocked = false
            )
        )
    }

    @Test
    fun shouldLockForTimeout_handlesImmediateBoundariesAndGuards() {
        assertTrue(
            PlusAppLockPolicy.shouldLockForTimeout(
                lastBackgroundedElapsedMs = 10_000L,
                nowElapsedMs = 10_001L,
                timeout = PlusAppLockTimeout.IMMEDIATE,
                screenTurnedOffWhileBackground = false
            )
        )
        assertTrue(
            PlusAppLockPolicy.shouldLockForTimeout(
                lastBackgroundedElapsedMs = null,
                nowElapsedMs = 5_000L,
                timeout = PlusAppLockTimeout.SECONDS_30,
                screenTurnedOffWhileBackground = false
            )
        )
        assertTrue(
            PlusAppLockPolicy.shouldLockForTimeout(
                lastBackgroundedElapsedMs = 10_000L,
                nowElapsedMs = 10_500L,
                timeout = PlusAppLockTimeout.MINUTE_1,
                screenTurnedOffWhileBackground = true
            )
        )
        assertTrue(
            PlusAppLockPolicy.shouldLockForTimeout(
                lastBackgroundedElapsedMs = 20_000L,
                nowElapsedMs = 15_000L,
                timeout = PlusAppLockTimeout.MINUTE_1,
                screenTurnedOffWhileBackground = false
            )
        )

        assertFalse(
            PlusAppLockPolicy.shouldLockForTimeout(
                lastBackgroundedElapsedMs = 10_000L,
                nowElapsedMs = 39_999L,
                timeout = PlusAppLockTimeout.SECONDS_30,
                screenTurnedOffWhileBackground = false
            )
        )
        assertTrue(
            PlusAppLockPolicy.shouldLockForTimeout(
                lastBackgroundedElapsedMs = 10_000L,
                nowElapsedMs = 40_000L,
                timeout = PlusAppLockTimeout.SECONDS_30,
                screenTurnedOffWhileBackground = false
            )
        )

        assertFalse(
            PlusAppLockPolicy.shouldLockForTimeout(
                lastBackgroundedElapsedMs = 10_000L,
                nowElapsedMs = 69_999L,
                timeout = PlusAppLockTimeout.MINUTE_1,
                screenTurnedOffWhileBackground = false
            )
        )
        assertTrue(
            PlusAppLockPolicy.shouldLockForTimeout(
                lastBackgroundedElapsedMs = 10_000L,
                nowElapsedMs = 70_000L,
                timeout = PlusAppLockTimeout.MINUTE_1,
                screenTurnedOffWhileBackground = false
            )
        )
    }

    @Test
    fun isExcludedActivity_requiresAppPackagePrefix() {
        assertTrue(PlusAppLockPolicy.isExcludedActivity("com.drmohammed.antiporn.plus.ui.PlusAppLockActivity"))
        assertFalse(PlusAppLockPolicy.isExcludedActivity("com.example.spoof.PlusAppLockActivity"))
    }

    @Test
    fun shouldFailOpenForBiometricStatus_matchesExpectedStatuses() {
        assertFalse(PlusAppLockPolicy.shouldFailOpenForBiometricStatus(BiometricManager.BIOMETRIC_SUCCESS))
        assertTrue(PlusAppLockPolicy.shouldFailOpenForBiometricStatus(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED))
        assertTrue(PlusAppLockPolicy.shouldFailOpenForBiometricStatus(BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE))
        assertFalse(
            PlusAppLockPolicy.shouldFailOpenForBiometricStatus(
                BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED,
                isDeviceSecure = true
            )
        )
        assertFalse(
            PlusAppLockPolicy.shouldFailOpenForBiometricStatus(
                BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
                isDeviceSecure = true
            )
        )
        assertFalse(PlusAppLockPolicy.shouldFailOpenForBiometricStatus(BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE))
        assertFalse(
            PlusAppLockPolicy.shouldFailOpenForBiometricStatus(BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED)
        )
        assertFalse(PlusAppLockPolicy.shouldFailOpenForBiometricStatus(BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED))
        assertFalse(PlusAppLockPolicy.shouldFailOpenForBiometricStatus(BiometricManager.BIOMETRIC_STATUS_UNKNOWN))
    }

    @Test
    fun timeoutFromWire_andStealthIcon_matchContract() {
        assertEquals(PlusAppLockTimeout.IMMEDIATE, PlusAppLockTimeout.fromWire("IMMEDIATE"))
        assertEquals(PlusAppLockTimeout.SECONDS_30, PlusAppLockTimeout.fromWire("SECONDS_30"))
        assertEquals(PlusAppLockTimeout.MINUTE_1, PlusAppLockTimeout.fromWire("MINUTE_1"))
        assertEquals(PlusAppLockTimeout.SECONDS_30, PlusAppLockTimeout.fromWire("UNKNOWN"))
        assertEquals(PlusAppLockTimeout.SECONDS_30, PlusAppLockTimeout.fromWire(null))

        assertTrue(PlusAppLockPolicy.isStealthIcon(PlusIconId.STEALTH_NOTES))
        assertFalse(PlusAppLockPolicy.isStealthIcon(PlusIconId.DEFAULT))
    }
}
