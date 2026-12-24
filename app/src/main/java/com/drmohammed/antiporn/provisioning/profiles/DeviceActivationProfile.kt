package com.drmohammed.antiporn.provisioning.profiles

import com.drmohammed.antiporn.provisioning.engine.OemPermissionType

/**
 * Deterministic precedence tiers for [ActivationProfileRegistry].
 * Higher numeric priority wins when multiple rules match the same [DeviceFingerprint].
 */
enum class ProfileMatchPriority(val weight: Int) {
    AOSP_FALLBACK(0),
    OEM_FAMILY(40),
    ROM_FAMILY(60),
    ROM_VERSION(80),
    MODEL_OR_SOC_OVERRIDE(100)
}

enum class OemFamily {
    AOSP_GENERIC,
    OPLUS,
    XIAOMI,
    SAMSUNG,
    HONOR,
    HUAWEI,
    VIVO_IQOO,
    TRANSSION
}

enum class PairingUxStrategy {
    /** Standard Wireless Debugging + Heads-Up MessagingStyle direct-reply notification. */
    NOTIFICATION_DIRECT_REPLY,
    /** Recommend split-screen early (e.g., Vivo/OriginOS where dismissing pairing dialog cancels code/port). */
    SPLIT_SCREEN_PREFERRED,
    /** Wireless Debugging unavailable in system Settings (e.g., Huawei EMUI/HarmonyOS API 29); guide PC/USB. */
    USB_OR_PC_ONLY
}

/**
 * Tells Phase 2 single-page UI whether a pre-flight gate can be auto-collapsed deterministically
 * or must remain non-blocking with a manual "Already enabled / continue" affordance.
 */
enum class GateDetectability {
    CONFIRMED_OBSERVABLE,
    BEST_EFFORT_UNKNOWN
}

enum class PreFlightGateId {
    SAMSUNG_AUTO_BLOCKER,
    XIAOMI_SECURITY_SETTINGS,
    OPLUS_PERMISSION_MONITORING,
    HUAWEI_HONOR_CHARGING_ADB
}

data class PreFlightGateSpec(
    val id: PreFlightGateId,
    val oemPermissionType: OemPermissionType?,
    val detectability: GateDetectability,
    val highlightKey: String?,
    val extraBooleanFlags: Map<String, Boolean> = emptyMap(),
    val supportsSettingsHighlight: Boolean = true,
    val observableSecureKeys: List<String> = emptyList(),
    val observableGlobalKeys: List<String> = emptyList()
)

data class DevSettingNavigationSpec(
    /** First entry is the primary Settings highlight key launched via Intent; additional entries are documented OEM aliases. */
    val wirelessDebuggingKeys: List<String> = listOf("toggle_adb_wireless"),
    val usbDebuggingKey: String = "enable_adb",
    val supportsQsTileWirelessShortcut: Boolean = true,
    val supportsHighlightNavigation: Boolean = true,
    val extraHighlightBooleans: Map<String, Boolean> = emptyMap()
)

data class PromotionTuningSpec(
    val postPairingBackoffMs: LongArray = longArrayOf(800L, 1_200L, 1_800L, 2_500L),
    val requiresXiaomiPostDoAppOps: Boolean = false,
    val requiresPreActivationDangerAckByDefault: Boolean = false
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PromotionTuningSpec) return false
        return postPairingBackoffMs.contentEquals(other.postPairingBackoffMs) &&
            requiresXiaomiPostDoAppOps == other.requiresXiaomiPostDoAppOps &&
            requiresPreActivationDangerAckByDefault == other.requiresPreActivationDangerAckByDefault
    }

    override fun hashCode(): Int {
        var result = postPairingBackoffMs.contentHashCode()
        result = 31 * result + requiresXiaomiPostDoAppOps.hashCode()
        result = 31 * result + requiresPreActivationDangerAckByDefault.hashCode()
        return result
    }
}

/**
 * Single declarative Source of Truth for how Hisn guides, navigates, pre-checks,
 * and activates a specific OEM / ROM / device segment.
 */
data class DeviceActivationProfile(
    val id: String,
    val oemFamily: OemFamily,
    val displayName: String,
    val supportsWirelessAdb: Boolean = true,
    val pairingUxStrategy: PairingUxStrategy = PairingUxStrategy.NOTIFICATION_DIRECT_REPLY,
    val navigation: DevSettingNavigationSpec = DevSettingNavigationSpec(),
    val preFlightGates: List<PreFlightGateSpec> = emptyList(),
    val tuning: PromotionTuningSpec = PromotionTuningSpec(),
    val evidenceNote: String
) {
    val requiresOplusPermissionMonitor: Boolean
        get() = preFlightGates.any { it.id == PreFlightGateId.OPLUS_PERMISSION_MONITORING }

    val requiresXiaomiSecuritySettings: Boolean
        get() = preFlightGates.any { it.id == PreFlightGateId.XIAOMI_SECURITY_SETTINGS }

    val checksSamsungAutoBlocker: Boolean
        get() = preFlightGates.any { it.id == PreFlightGateId.SAMSUNG_AUTO_BLOCKER }

    val primaryPermissionGate: PreFlightGateSpec?
        get() = preFlightGates.firstOrNull { it.oemPermissionType != null }
}

data class ProfileRule(
    val id: String,
    val priority: ProfileMatchPriority,
    val matches: (DeviceFingerprint) -> Boolean,
    val buildProfile: (DeviceFingerprint) -> DeviceActivationProfile
)
