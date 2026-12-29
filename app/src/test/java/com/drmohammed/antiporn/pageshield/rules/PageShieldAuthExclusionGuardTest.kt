package com.drmohammed.antiporn.pageshield.rules

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageShieldAuthExclusionGuardTest {

    @Test
    fun excludedPackages_returnTrue() {
        assertTrue(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.android.settings", null))
        assertTrue(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.android.settings.sub", null))
        assertTrue(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.google.android.gms", null))
        assertTrue(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.google.android.gms.auth", null))
        assertTrue(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.drmohammed.antiporn", null))
        assertTrue(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.android.systemui", null))
    }

    @Test
    fun excludedClassFragments_returnTrue() {
        assertTrue(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.instagram.android", "com.instagram.LoginActivity"))
        assertTrue(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.facebook.katana", "TwoFactorAuthFragment"))
        assertTrue(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.whatsapp", "androidx.biometric.BiometricPromptActivity"))
        assertTrue(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.snapchat.android", "PasswordActivity"))
        assertTrue(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.snapchat.android", "ConfirmDeviceCredentialActivity"))
    }

    @Test
    fun normalAppPackagesAndClasses_returnFalse() {
        assertFalse(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.instagram.android", "com.instagram.mainactivity.MainActivity"))
        assertFalse(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.whatsapp", "com.whatsapp.HomeActivity"))
        assertFalse(PageShieldAuthExclusionGuard.isExcludedPackageOrClass("com.snapchat.android", "com.snap.mushroom.MainActivity"))
    }
}
