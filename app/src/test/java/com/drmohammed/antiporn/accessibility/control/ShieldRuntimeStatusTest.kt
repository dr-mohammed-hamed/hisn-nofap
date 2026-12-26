package com.drmohammed.antiporn.accessibility.control

import org.junit.Assert.assertEquals
import org.junit.Test

class ShieldRuntimeStatusTest {

    @Test
    fun `accessibility shield returns OFF when disabled or without rules`() {
        assertEquals(
            ShieldRuntimeStatus.OFF,
            resolveAccessibilityShieldStatus(
                isEnabledInPolicy = false,
                hasRules = true,
                isServiceBoundNow = true,
                isEnabledInSystemSettings = true,
                isStandbyHealthy = true,
                canWriteSecureSettings = true
            )
        )
        assertEquals(
            ShieldRuntimeStatus.OFF,
            resolveAccessibilityShieldStatus(
                isEnabledInPolicy = true,
                hasRules = false,
                isServiceBoundNow = true,
                isEnabledInSystemSettings = true,
                isStandbyHealthy = true,
                canWriteSecureSettings = true
            )
        )
    }

    @Test
    fun `accessibility shield returns ACTIVE when service is bound now`() {
        assertEquals(
            ShieldRuntimeStatus.ACTIVE,
            resolveAccessibilityShieldStatus(
                isEnabledInPolicy = true,
                hasRules = true,
                isServiceBoundNow = true,
                isEnabledInSystemSettings = false,
                isStandbyHealthy = false,
                canWriteSecureSettings = false
            )
        )
    }

    @Test
    fun `accessibility shield returns READY_ON_DEMAND when enabled in settings or standby or can write secure`() {
        assertEquals(
            ShieldRuntimeStatus.READY_ON_DEMAND,
            resolveAccessibilityShieldStatus(
                isEnabledInPolicy = true,
                hasRules = true,
                isServiceBoundNow = false,
                isEnabledInSystemSettings = true,
                isStandbyHealthy = false,
                canWriteSecureSettings = false
            )
        )
        assertEquals(
            ShieldRuntimeStatus.READY_ON_DEMAND,
            resolveAccessibilityShieldStatus(
                isEnabledInPolicy = true,
                hasRules = true,
                isServiceBoundNow = false,
                isEnabledInSystemSettings = false,
                isStandbyHealthy = true,
                canWriteSecureSettings = false
            )
        )
        assertEquals(
            ShieldRuntimeStatus.READY_ON_DEMAND,
            resolveAccessibilityShieldStatus(
                isEnabledInPolicy = true,
                hasRules = true,
                isServiceBoundNow = false,
                isEnabledInSystemSettings = false,
                isStandbyHealthy = false,
                canWriteSecureSettings = true
            )
        )
    }

    @Test
    fun `accessibility shield returns SAVED_PENDING_PERMISSION when all runtime capabilities missing`() {
        assertEquals(
            ShieldRuntimeStatus.SAVED_PENDING_PERMISSION,
            resolveAccessibilityShieldStatus(
                isEnabledInPolicy = true,
                hasRules = true,
                isServiceBoundNow = false,
                isEnabledInSystemSettings = false,
                isStandbyHealthy = false,
                canWriteSecureSettings = false
            )
        )
    }

    @Test
    fun `waqfa returns expected statuses across all permission branches`() {
        assertEquals(
            ShieldRuntimeStatus.OFF,
            resolveWaqfaRuntimeStatus(
                isEnabledInPolicy = false,
                hasApps = true,
                isA11yActive = true,
                isA11yReadyOnDemand = true,
                hasUsageStats = true
            )
        )
        assertEquals(
            ShieldRuntimeStatus.OFF,
            resolveWaqfaRuntimeStatus(
                isEnabledInPolicy = true,
                hasApps = false,
                isA11yActive = true,
                isA11yReadyOnDemand = true,
                hasUsageStats = true
            )
        )
        assertEquals(
            ShieldRuntimeStatus.ACTIVE,
            resolveWaqfaRuntimeStatus(
                isEnabledInPolicy = true,
                hasApps = true,
                isA11yActive = true,
                isA11yReadyOnDemand = false,
                hasUsageStats = false
            )
        )
        assertEquals(
            ShieldRuntimeStatus.READY_ON_DEMAND,
            resolveWaqfaRuntimeStatus(
                isEnabledInPolicy = true,
                hasApps = true,
                isA11yActive = false,
                isA11yReadyOnDemand = true,
                hasUsageStats = false
            )
        )
        assertEquals(
            ShieldRuntimeStatus.READY_ON_DEMAND,
            resolveWaqfaRuntimeStatus(
                isEnabledInPolicy = true,
                hasApps = true,
                isA11yActive = false,
                isA11yReadyOnDemand = false,
                hasUsageStats = true
            )
        )
        assertEquals(
            ShieldRuntimeStatus.SAVED_PENDING_PERMISSION,
            resolveWaqfaRuntimeStatus(
                isEnabledInPolicy = true,
                hasApps = true,
                isA11yActive = false,
                isA11yReadyOnDemand = false,
                hasUsageStats = false
            )
        )
    }
}
