package com.drmohammed.antiporn.accessibility.guard

/**
 * Single source of truth for OEM security, RAM cleaner, and background-lock manager packages
 * monitored by Recents Lock Guard across major Android skins.
 */
object RecentsLockGuardPackages {
    val OEM_SECURITY_PACKAGES: Set<String> = setOf(
        "com.miui.securitycenter",       // Xiaomi MIUI / HyperOS Security & Boost Speed
        "com.oplus.athena",              // OPPO / Realme / OnePlus ColorOS Process Manager
        "com.coloros.safecenter",        // Legacy ColorOS Security Center
        "com.oplus.safecenter",          // Modern ColorOS Security Center
        "com.oplus.battery",             // OPPO / Realme / OnePlus Battery & App Management
        "com.coloros.oppoguardelf",      // Legacy ColorOS Startup / Background Manager
        "com.huawei.systemmanager",      // Huawei EMUI Optimizer / App Launch
        "com.hihonor.systemmanager",     // Honor MagicOS System Manager
        "com.iqoo.secure",               // Vivo / iQOO iManager
        "com.vivo.abe",                  // Vivo Background Engine
        "com.transsion.phonemaster",     // Infinix / Tecno / itel Phone Master
        "com.samsung.android.lool"       // Samsung Device Care
    )

    const val SYSTEM_UI_PACKAGE = "com.android.systemui"
}
