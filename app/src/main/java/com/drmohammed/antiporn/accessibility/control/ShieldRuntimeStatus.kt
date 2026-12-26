package com.drmohammed.antiporn.accessibility.control

/**
 * Honest runtime status for local protection shields so the UI distinguishes
 * between a rule that is saved without permissions, a shield that is armed
 * on demand, and a shield whose service is actively bound right now.
 */
enum class ShieldRuntimeStatus {
    OFF,
    SAVED_PENDING_PERMISSION,
    READY_ON_DEMAND,
    ACTIVE
}

/**
 * Resolves the runtime status of an accessibility-backed shield
 * (Page Shield, Word Shield, Hidden Browser Shield).
 */
fun resolveAccessibilityShieldStatus(
    isEnabledInPolicy: Boolean,
    hasRules: Boolean,
    isServiceBoundNow: Boolean,
    isEnabledInSystemSettings: Boolean,
    isStandbyHealthy: Boolean,
    canWriteSecureSettings: Boolean
): ShieldRuntimeStatus {
    if (!isEnabledInPolicy || !hasRules) return ShieldRuntimeStatus.OFF
    if (isServiceBoundNow) return ShieldRuntimeStatus.ACTIVE
    if (isEnabledInSystemSettings || isStandbyHealthy || canWriteSecureSettings) {
        return ShieldRuntimeStatus.READY_ON_DEMAND
    }
    return ShieldRuntimeStatus.SAVED_PENDING_PERMISSION
}

/**
 * Resolves the runtime status of Waqfa, which can run via Accessibility
 * or fall back to UsageStats monitoring.
 */
fun resolveWaqfaRuntimeStatus(
    isEnabledInPolicy: Boolean,
    hasApps: Boolean,
    isA11yActive: Boolean,
    isA11yReadyOnDemand: Boolean,
    hasUsageStats: Boolean
): ShieldRuntimeStatus {
    if (!isEnabledInPolicy || !hasApps) return ShieldRuntimeStatus.OFF
    if (isA11yActive) return ShieldRuntimeStatus.ACTIVE
    if (isA11yReadyOnDemand || hasUsageStats) return ShieldRuntimeStatus.READY_ON_DEMAND
    return ShieldRuntimeStatus.SAVED_PENDING_PERMISSION
}
