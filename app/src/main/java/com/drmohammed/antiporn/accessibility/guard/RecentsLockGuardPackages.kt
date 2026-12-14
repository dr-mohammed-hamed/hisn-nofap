package com.drmohammed.antiporn.accessibility.guard

/**
 * Single source of truth for OEM security, RAM cleaner, stock Recents launcher,
 * and background-lock manager packages monitored by Recents Lock Guard across major Android skins.
 */
object RecentsLockGuardPackages {
    val OEM_SECURITY_PACKAGES: Set<String> = setOf(
        "com.miui.securitycenter",       // Xiaomi MIUI / HyperOS Security & Boost Speed
        "com.miui.powerkeeper",          // Xiaomi PowerKeeper background killer
        "com.oplus.athena",              // OPPO / Realme / OnePlus ColorOS Process Manager
        "com.oplus.phonemanager",        // OPPO / Realme / OnePlus ColorOS 14-16 Phone Manager
        "com.coloros.phonemanager",      // OPPO / Realme ColorOS Phone Manager
        "com.coloros.safecenter",        // Legacy ColorOS Security Center
        "com.oplus.safecenter",          // Modern ColorOS Security Center
        "com.oplus.battery",             // OPPO / Realme / OnePlus Battery & App Management
        "com.coloros.oppoguardelf",      // Legacy ColorOS Startup / Background Manager
        "com.oneplus.security",          // OnePlus OxygenOS Security
        "com.huawei.systemmanager",      // Huawei EMUI Optimizer / App Launch
        "com.hihonor.systemmanager",     // Honor MagicOS System Manager
        "com.iqoo.secure",               // Vivo / iQOO iManager
        "com.vivo.abe",                  // Vivo Background Engine
        "com.vivo.permissionmanager",    // Vivo Autostart / Permission Manager
        "com.transsion.phonemaster",     // Infinix / Tecno / itel Phone Master
        "com.transsion.powercenter",     // Transsion Battery / Power Center
        "com.samsung.android.lool",      // Samsung Device Care
        "com.samsung.android.sm"         // Samsung Smart Manager (legacy / regional)
    )

    val OEM_RECENTS_LAUNCHER_PACKAGES: Set<String> = setOf(
        "com.android.launcher",                  // Realme UI / ColorOS / OxygenOS System Launcher & Recents
        "com.oppo.launcher",                     // Legacy OPPO ColorOS Launcher
        "com.oplus.launcher",                    // Modern Oplus / Realme Launcher
        "com.coloros.recents",                   // Legacy ColorOS Recents
        "net.oneplus.launcher",                  // OnePlus Launcher
        "com.miui.home",                         // Xiaomi MIUI / HyperOS System Launcher
        "com.mi.android.globallauncher",         // POCO Launcher
        "com.sec.android.app.launcher",          // Samsung One UI Home & Recents
        "com.huawei.android.launcher",           // Huawei EMUI Home
        "com.hihonor.android.launcher",          // Honor MagicOS Home
        "com.bbk.launcher2",                     // Vivo / iQOO System Launcher
        "com.transsion.XOSLauncher",             // Infinix XOS Launcher
        "com.transsion.hilauncher",              // Tecno HiOS Launcher
        "com.transsion.itel.launcher",           // itel Launcher
        "com.google.android.apps.nexuslauncher", // Pixel Launcher
        "com.android.launcher3",                 // AOSP Launcher3
        "com.motorola.launcher3"                 // Motorola Launcher
    )

    const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    const val SETTINGS_PACKAGE = "com.android.settings"

    fun isLauncherOrRecentsPackage(packageName: String, isDefaultLauncher: Boolean): Boolean {
        if (isDefaultLauncher) return true
        return packageName == SYSTEM_UI_PACKAGE ||
            OEM_RECENTS_LAUNCHER_PACKAGES.contains(packageName)
    }

    fun isSecurityOrSettingsPackage(packageName: String): Boolean {
        return OEM_SECURITY_PACKAGES.contains(packageName) ||
            packageName == SETTINGS_PACKAGE
    }
}
