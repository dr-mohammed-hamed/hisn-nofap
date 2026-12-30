package com.drmohammed.antiporn.plus.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubActivityBackdropPolicyTest {

    @Test
    fun `returns false for translucent activities regardless of class name`() {
        assertFalse(
            SubActivityBackdropPolicy.shouldAttachBackdrop(
                className = "com.drmohammed.antiporn.ui.control.web.WebFilterSettingsActivity",
                isTranslucent = true
            )
        )
        assertFalse(
            SubActivityBackdropPolicy.shouldAttachBackdrop(
                className = "com.drmohammed.antiporn.plus.ui.HisnPlusActivity",
                isTranslucent = true
            )
        )
    }

    @Test
    fun `returns false for blank class name`() {
        assertFalse(SubActivityBackdropPolicy.shouldAttachBackdrop("", isTranslucent = false))
        assertFalse(SubActivityBackdropPolicy.shouldAttachBackdrop("   ", isTranslucent = false))
    }

    @Test
    fun `returns false for all excluded self-managed and utility activities`() {
        val excludedClassNames = listOf(
            "com.drmohammed.antiporn.MainActivity",
            "com.drmohammed.antiporn.plus.ui.PlusAppLockActivity",
            "com.drmohammed.antiporn.waqfa.ui.gate.WaqfaGateActivity",
            "com.drmohammed.antiporn.ui.guide.AppGuideActivity",
            "com.drmohammed.antiporn.core.kiosk.HisnKioskHostActivity",
            "com.drmohammed.antiporn.provisioning.ui.EnterpriseProvisioningActivity",
            "com.drmohammed.antiporn.ui.crash.CrashRecoveryActivity",
            "com.drmohammed.antiporn.ui.splash.SplashActivity",
            "com.drmohammed.antiporn.CustomSplashScreen",
            "com.drmohammed.antiporn.banking.SafeBankingLauncherActivity",
            "com.drmohammed.antiporn.telegramlink.TelegramLinkRouterActivity",
            "com.drmohammed.antiporn.shields.GalaxyStoreLauncherActivity",
            "com.drmohammed.antiporn.ui.control.web.LocalDnsFallbackConsentActivity",
            "com.drmohammed.antiporn.plus.widget.EmergencyFortressWidgetConfirmActivity",
            "com.drmohammed.antiporn.provisioning.coach.capture.CoachCaptureConsentActivity",
            "com.drmohammed.antiporn.provisioning.coach.capture.CoachPhotoPickerActivity"
        )

        excludedClassNames.forEach { className ->
            assertFalse(
                "Expected excluded activity $className to return false",
                SubActivityBackdropPolicy.shouldAttachBackdrop(className, isTranslucent = false)
            )
        }
    }

    @Test
    fun `returns true for standard sub-activities`() {
        val includedClassNames = listOf(
            "com.drmohammed.antiporn.ui.control.web.WebFilterSettingsActivity",
            "com.drmohammed.antiporn.fortress.ui.FortressesListActivity",
            "com.drmohammed.antiporn.fortress.ui.FortressEditorActivity",
            "com.drmohammed.antiporn.ui.control.curfew.CurfewSettingsActivity",
            "com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsActivity",
            "com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsActivity",
            "com.drmohammed.antiporn.hiddenbrowser.ui.HiddenBrowserShieldSettingsActivity",
            "com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsActivity",
            "com.drmohammed.antiporn.ui.accountability.GuardianControlActivity",
            "com.drmohammed.antiporn.ui.accountability.GuardianApprovalsHubActivity",
            "com.drmohammed.antiporn.ui.accountability.GuardianSelfControlSettingsActivity",
            "com.drmohammed.antiporn.ui.accountability.RemoteAppManagerActivity",
            "com.drmohammed.antiporn.ui.notification.NotificationCenterActivity",
            "com.drmohammed.antiporn.ui.settings.NotificationSettingsActivity",
            "com.drmohammed.antiporn.plus.ui.HisnPlusActivity",
            "com.drmohammed.antiporn.plus.ui.PlusCustomizationActivity",
            "com.drmohammed.antiporn.ui.control.other.OtherSettingsActivity",
            "com.drmohammed.antiporn.ui.control.gate.ui.SelfControlLockSettingsActivity",
            "com.drmohammed.antiporn.ui.settings.DiagnosticLogViewerActivity",
            "com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity",
            "com.drmohammed.antiporn.provisioning.ui.SilentActivationUpgradeActivity",
            "com.drmohammed.antiporn.provisioning.ui.SystemAppsManagerActivity",
            "com.drmohammed.antiporn.analytics.ui.ScreenTimeAnalyticsActivity",
            "com.drmohammed.antiporn.analytics.ui.AppGroupsActivity"
        )

        includedClassNames.forEach { className ->
            assertTrue(
                "Expected standard sub-activity $className to return true",
                SubActivityBackdropPolicy.shouldAttachBackdrop(className, isTranslucent = false)
            )
        }
    }

    @Test
    fun `returns false for third-party or external package activities`() {
        val externalClassNames = listOf(
            "com.google.android.gms.common.api.GoogleApiActivity",
            "com.google.android.gms.auth.api.signin.internal.SignInHubActivity",
            "com.google.firebase.auth.internal.RecaptchaActivity",
            "androidx.credentials.playservices.HiddenActivity",
            "com.google.android.play.core.common.PlayCoreDialogWrapperActivity"
        )
        externalClassNames.forEach { className ->
            assertFalse(
                "Expected external activity $className to return false",
                SubActivityBackdropPolicy.shouldAttachBackdrop(className, isTranslucent = false)
            )
        }
    }

    @Test
    fun `does not accidentally exclude unrelated classes containing excluded name substring`() {
        assertTrue(
            SubActivityBackdropPolicy.shouldAttachBackdrop(
                className = "com.drmohammed.antiporn.ui.MyMainActivityHelper",
                isTranslucent = false
            )
        )
        assertTrue(
            SubActivityBackdropPolicy.shouldAttachBackdrop(
                className = "com.drmohammed.antiporn.splash.SettingsActivity",
                isTranslucent = false
            )
        )
    }
}
