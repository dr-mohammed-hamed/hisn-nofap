package com.drmohammed.antiporn.plus.domain

import androidx.biometric.BiometricManager
import com.drmohammed.antiporn.plus.model.PlusAppLockTimeout
import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.ui.splash.SplashPresentationPolicy

/**
 * Pure-JVM policy for Hisn Plus biometric / device-credential app lock.
 * Contains zero Android runtime calls so all branches are covered by plain JUnit tests.
 */
object PlusAppLockPolicy {

    /**
     * `BIOMETRIC_WEAK | DEVICE_CREDENTIAL` is supported cleanly across API 24–36
     * (never combine `BIOMETRIC_STRONG | DEVICE_CREDENTIAL` on API < 30).
     */
    const val ALLOWED_AUTHENTICATORS: Int =
        BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL

    val EXCLUDED_ACTIVITY_SIMPLE_NAMES: Set<String> = setOf(
        "PlusAppLockActivity",
        "CrashRecoveryActivity",
        "HisnKioskHostActivity",
        "WaqfaGateActivity",
        "SafeBankingLauncherActivity",
        "TelegramLinkRouterActivity",
        "GalaxyStoreLauncherActivity",
        "EmergencyFortressWidgetConfirmActivity",
        "CoachCaptureConsentActivity",
        "CoachPhotoPickerActivity",
        "LocalDnsFallbackConsentActivity",
        "EnterpriseProvisioningActivity",
        "ProvisioningWizardActivity",
        "SilentActivationUpgradeActivity",
        "PostDoOnboardingActivity"
    )

    private const val APP_PACKAGE_PREFIX = "com.drmohammed.antiporn."

    fun isLockFeatureActive(isPlusActive: Boolean, isLockEnabled: Boolean): Boolean =
        isPlusActive && isLockEnabled

    fun isStealthIcon(iconId: PlusIconId): Boolean =
        SplashPresentationPolicy.isStealthIcon(iconId)

    fun isExcludedActivity(className: String): Boolean {
        if (!className.startsWith(APP_PACKAGE_PREFIX)) return false
        val simpleName = className.substringAfterLast('.')
        return simpleName in EXCLUDED_ACTIVITY_SIMPLE_NAMES
    }

    fun shouldLockForTimeout(
        lastBackgroundedElapsedMs: Long?,
        nowElapsedMs: Long,
        timeout: PlusAppLockTimeout,
        screenTurnedOffWhileBackground: Boolean
    ): Boolean {
        if (screenTurnedOffWhileBackground) return true
        if (lastBackgroundedElapsedMs == null) return true
        if (timeout == PlusAppLockTimeout.IMMEDIATE) return true
        if (nowElapsedMs < lastBackgroundedElapsedMs) return true
        return (nowElapsedMs - lastBackgroundedElapsedMs) >= timeout.timeoutMs
    }

    fun shouldInterceptActivity(
        className: String,
        isPlusActive: Boolean,
        isLockEnabled: Boolean,
        isSessionUnlocked: Boolean
    ): Boolean {
        if (!isLockFeatureActive(isPlusActive, isLockEnabled)) return false
        if (isSessionUnlocked) return false
        if (isExcludedActivity(className)) return false
        return true
    }

    /**
     * Fails open only for permanent absence of enrollment/hardware when no device credential
     * is configured. Transient or unknown errors keep the lock engaged with retry feedback.
     */
    fun shouldFailOpenForBiometricStatus(
        canAuthenticateResult: Int,
        isDeviceSecure: Boolean = false
    ): Boolean {
        if (isDeviceSecure) return false
        return canAuthenticateResult == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ||
            canAuthenticateResult == BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE
    }
}
