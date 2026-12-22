package com.drmohammed.antiporn.ui.home

import com.drmohammed.antiporn.core.engine.HighRiskReason
import com.drmohammed.antiporn.core.engine.SecondaryProfileRiskResult
import com.drmohammed.antiporn.core.model.ShieldStatus
import com.drmohammed.antiporn.curfew.UnaffiliatedDnsNoticeState
import com.drmohammed.antiporn.ui.ProtectionUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeProtectionRendererDecisionTest {

    private val highRiskWorkProfile = SecondaryProfileRiskResult.HighRisk(
        reason = HighRiskReason.NON_CLONE_PROFILE_PRESENT,
        affectedUserIds = listOf(10)
    )

    @Test
    fun `high risk profile and battery unexempt show simultaneously without shadowing`() {
        val decision = HomeProtectionRenderer.resolveHomeNoticeDecision(
            noticeState = UnaffiliatedDnsNoticeState.NONE,
            profileRisk = highRiskWorkProfile,
            hasUnifiedNetworkNotice = false,
            isDataSaverBlocked = false,
            isBatteryUnexempt = true
        )

        assertEquals(ActiveHomeNoticeKind.BATTERY, decision.primaryNoticeKind)
        assertTrue(decision.showSecondaryProfileRiskCard)
        assertEquals(HomeNoticeClickTarget.FIX_BATTERY, decision.primaryCardClickTarget)
    }

    @Test
    fun `high risk profile and data saver blocked show simultaneously when no unified network notice`() {
        val decision = HomeProtectionRenderer.resolveHomeNoticeDecision(
            noticeState = UnaffiliatedDnsNoticeState.NONE,
            profileRisk = highRiskWorkProfile,
            hasUnifiedNetworkNotice = false,
            isDataSaverBlocked = true,
            isBatteryUnexempt = true
        )

        assertEquals(ActiveHomeNoticeKind.DATA_SAVER, decision.primaryNoticeKind)
        assertTrue(decision.showSecondaryProfileRiskCard)
        assertEquals(HomeNoticeClickTarget.FIX_DATA_SAVER, decision.primaryCardClickTarget)
    }

    @Test
    fun `unified network notice suppresses data saver and lets battery show alongside high risk profile`() {
        val decision = HomeProtectionRenderer.resolveHomeNoticeDecision(
            noticeState = UnaffiliatedDnsNoticeState.NONE,
            profileRisk = highRiskWorkProfile,
            hasUnifiedNetworkNotice = true,
            isDataSaverBlocked = true,
            isBatteryUnexempt = true
        )

        assertEquals(ActiveHomeNoticeKind.BATTERY, decision.primaryNoticeKind)
        assertTrue(decision.showSecondaryProfileRiskCard)
        assertEquals(HomeNoticeClickTarget.FIX_BATTERY, decision.primaryCardClickTarget)
    }

    @Test
    fun `high risk profile alone keeps primary notice hidden and shows dedicated risk card`() {
        val decision = HomeProtectionRenderer.resolveHomeNoticeDecision(
            noticeState = UnaffiliatedDnsNoticeState.NONE,
            profileRisk = highRiskWorkProfile,
            hasUnifiedNetworkNotice = false,
            isDataSaverBlocked = false,
            isBatteryUnexempt = false
        )

        assertEquals(ActiveHomeNoticeKind.NONE, decision.primaryNoticeKind)
        assertTrue(decision.showSecondaryProfileRiskCard)
        assertEquals(HomeNoticeClickTarget.NONE, decision.primaryCardClickTarget)
    }

    @Test
    fun `unaffiliated dns notices route primary card click to secondary profiles and hide risk card`() {
        val emergencyDecision = HomeProtectionRenderer.resolveHomeNoticeDecision(
            noticeState = UnaffiliatedDnsNoticeState.EMERGENCY_VPN_ACTIVE,
            profileRisk = highRiskWorkProfile,
            hasUnifiedNetworkNotice = false,
            isDataSaverBlocked = true,
            isBatteryUnexempt = true
        )
        val dotLockedDecision = HomeProtectionRenderer.resolveHomeNoticeDecision(
            noticeState = UnaffiliatedDnsNoticeState.DOT_LOCKED_NO_CUSTOMIZE,
            profileRisk = highRiskWorkProfile,
            hasUnifiedNetworkNotice = false,
            isDataSaverBlocked = false,
            isBatteryUnexempt = true
        )

        assertEquals(ActiveHomeNoticeKind.UNAFFILIATED_DNS, emergencyDecision.primaryNoticeKind)
        assertFalse(emergencyDecision.showSecondaryProfileRiskCard)
        assertEquals(HomeNoticeClickTarget.MANAGE_SECONDARY_PROFILES, emergencyDecision.primaryCardClickTarget)

        assertEquals(ActiveHomeNoticeKind.UNAFFILIATED_DNS, dotLockedDecision.primaryNoticeKind)
        assertFalse(dotLockedDecision.showSecondaryProfileRiskCard)
        assertEquals(HomeNoticeClickTarget.MANAGE_SECONDARY_PROFILES, dotLockedDecision.primaryCardClickTarget)
    }

    @Test
    fun `primary card click routing maps every notice kind safely and never misroutes non-profile states`() {
        assertEquals(
            HomeNoticeClickTarget.FIX_DATA_SAVER,
            HomeProtectionRenderer.resolvePrimaryCardClickTarget(ActiveHomeNoticeKind.DATA_SAVER)
        )
        assertEquals(
            HomeNoticeClickTarget.FIX_BATTERY,
            HomeProtectionRenderer.resolvePrimaryCardClickTarget(ActiveHomeNoticeKind.BATTERY)
        )
        assertEquals(
            HomeNoticeClickTarget.MANAGE_SECONDARY_PROFILES,
            HomeProtectionRenderer.resolvePrimaryCardClickTarget(ActiveHomeNoticeKind.UNAFFILIATED_DNS)
        )
        assertEquals(
            HomeNoticeClickTarget.NONE,
            HomeProtectionRenderer.resolvePrimaryCardClickTarget(ActiveHomeNoticeKind.ERROR)
        )
        assertEquals(
            HomeNoticeClickTarget.NONE,
            HomeProtectionRenderer.resolvePrimaryCardClickTarget(ActiveHomeNoticeKind.NOT_DEVICE_OWNER)
        )
        assertEquals(
            HomeNoticeClickTarget.NONE,
            HomeProtectionRenderer.resolvePrimaryCardClickTarget(ActiveHomeNoticeKind.SHIELD_NEEDS_ENFORCE)
        )
        assertEquals(
            HomeNoticeClickTarget.NONE,
            HomeProtectionRenderer.resolvePrimaryCardClickTarget(ActiveHomeNoticeKind.NONE)
        )
    }

    @Test
    fun `render cache skips identical state when force is false and runs when force is true`() {
        val state = ProtectionUiState.Success(isDeviceOwner = true, shields = emptyMap())
        val key = state to false
        val otherKey = state to true

        assertFalse(HomeProtectionRenderer.shouldSkipRender(lastKey = null, newKey = key, force = false))
        assertTrue(HomeProtectionRenderer.shouldSkipRender(lastKey = key, newKey = key, force = false))
        assertFalse(HomeProtectionRenderer.shouldSkipRender(lastKey = key, newKey = otherKey, force = false))
        assertFalse(HomeProtectionRenderer.shouldSkipRender(lastKey = key, newKey = key, force = true))
    }

    @Test
    fun `hero shield visual state resolves loading active partial and inactive honestly`() {
        val ids = listOf("dns", "browser", "curfew")

        assertEquals(
            HeroShieldVisualState.LOADING,
            HomeProtectionRenderer.resolveHeroShieldVisualState(ProtectionUiState.Loading(), ids)
        )
        assertEquals(
            HeroShieldVisualState.INACTIVE,
            HomeProtectionRenderer.resolveHeroShieldVisualState(ProtectionUiState.Error("boom"), ids)
        )
        assertEquals(
            HeroShieldVisualState.INACTIVE,
            HomeProtectionRenderer.resolveHeroShieldVisualState(
                ProtectionUiState.Success(
                    isDeviceOwner = false,
                    shields = mapOf("dns" to ShieldStatus.Active("ok"))
                ),
                ids
            )
        )
        assertEquals(
            HeroShieldVisualState.ACTIVE,
            HomeProtectionRenderer.resolveHeroShieldVisualState(
                ProtectionUiState.Success(
                    isDeviceOwner = true,
                    shields = mapOf(
                        "dns" to ShieldStatus.Active("ok"),
                        "browser" to ShieldStatus.Active("ok"),
                        "curfew" to ShieldStatus.Unsupported(29)
                    )
                ),
                ids
            )
        )
        assertEquals(
            HeroShieldVisualState.PARTIAL,
            HomeProtectionRenderer.resolveHeroShieldVisualState(
                ProtectionUiState.Success(
                    isDeviceOwner = true,
                    shields = mapOf(
                        "dns" to ShieldStatus.Active("ok"),
                        "browser" to ShieldStatus.NeedsEnforcement("needs apply"),
                        "curfew" to ShieldStatus.Active("ok")
                    )
                ),
                ids
            )
        )
        assertEquals(
            HeroShieldVisualState.INACTIVE,
            HomeProtectionRenderer.resolveHeroShieldVisualState(
                ProtectionUiState.Success(
                    isDeviceOwner = true,
                    shields = mapOf(
                        "dns" to ShieldStatus.NeedsEnforcement("off"),
                        "browser" to ShieldStatus.Disabled("off"),
                        "curfew" to ShieldStatus.Unsupported(29)
                    )
                ),
                ids
            )
        )
    }
}
