package com.drmohammed.antiporn.plus.domain

/**
 * Pure policy deciding which Activities receive the global Hisn Plus geometric backdrop.
 *
 * Self-managed screens, translucent dialogs/trampolines, system provisioning, kiosk isolation,
 * crash recovery, and full-screen media/slide viewers are explicitly excluded.
 */
object SubActivityBackdropPolicy {

    private val EXCLUDED_SIMPLE_NAMES: Set<String> = setOf(
        "MainActivity",
        "PlusAppLockActivity",
        "WaqfaGateActivity",
        "AppGuideActivity",
        "HisnKioskHostActivity",
        "EnterpriseProvisioningActivity",
        "CrashRecoveryActivity",
        "SafeBankingLauncherActivity",
        "TelegramLinkRouterActivity",
        "GalaxyStoreLauncherActivity",
        "LocalDnsFallbackConsentActivity",
        "EmergencyFortressWidgetConfirmActivity",
        "CoachCaptureConsentActivity",
        "CoachPhotoPickerActivity"
    )

    private const val APP_PACKAGE_PREFIX = "com.drmohammed.antiporn."

    fun shouldAttachBackdrop(className: String, isTranslucent: Boolean): Boolean {
        if (isTranslucent || className.isBlank()) return false
        if (!className.startsWith(APP_PACKAGE_PREFIX)) return false
        val simpleName = className.substringAfterLast('.')
        if (simpleName.contains("Splash")) return false
        return simpleName !in EXCLUDED_SIMPLE_NAMES
    }
}
