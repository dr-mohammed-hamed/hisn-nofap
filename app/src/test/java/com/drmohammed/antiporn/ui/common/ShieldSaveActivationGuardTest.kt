package com.drmohammed.antiporn.ui.common

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShieldSaveActivationGuardTest {

    @Test
    fun `prompts when shield started off, stays off, rules changed, and valid rules exist`() {
        assertTrue(
            ShieldSaveActivationGuard.shouldPromptMasterActivation(
                wasEnabledInitially = false,
                isEnabledNow = false,
                hasRuleChanges = true,
                hasEffectiveRules = true
            )
        )
    }

    @Test
    fun `does not prompt when shield was already enabled initially`() {
        assertFalse(
            ShieldSaveActivationGuard.shouldPromptMasterActivation(
                wasEnabledInitially = true,
                isEnabledNow = true,
                hasRuleChanges = true,
                hasEffectiveRules = true
            )
        )
    }

    @Test
    fun `does not prompt when user deliberately turns an enabled shield off`() {
        assertFalse(
            ShieldSaveActivationGuard.shouldPromptMasterActivation(
                wasEnabledInitially = true,
                isEnabledNow = false,
                hasRuleChanges = true,
                hasEffectiveRules = true
            )
        )
    }

    @Test
    fun `does not prompt when user already turned the disabled shield on`() {
        assertFalse(
            ShieldSaveActivationGuard.shouldPromptMasterActivation(
                wasEnabledInitially = false,
                isEnabledNow = true,
                hasRuleChanges = true,
                hasEffectiveRules = true
            )
        )
    }

    @Test
    fun `does not prompt when no internal rules changed or effective rules are empty`() {
        assertFalse(
            ShieldSaveActivationGuard.shouldPromptMasterActivation(
                wasEnabledInitially = false,
                isEnabledNow = false,
                hasRuleChanges = false,
                hasEffectiveRules = true
            )
        )
        assertFalse(
            ShieldSaveActivationGuard.shouldPromptMasterActivation(
                wasEnabledInitially = false,
                isEnabledNow = false,
                hasRuleChanges = true,
                hasEffectiveRules = false
            )
        )
    }
}
