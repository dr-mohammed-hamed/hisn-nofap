package com.drmohammed.antiporn.curfew

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlwaysOnVpnPolicyBridgeTest {
    private val calls = mutableListOf<String>()
    private fun runHandover(failAt: String? = null): Boolean {
        fun step(name: String): Boolean {
            calls.add(name)
            return name != failAt
        }
        return AlwaysOnVpnPolicyBridge.releaseLocalDnsAfterStrictReady(
            stillRequired = { step("policy") },
            prepare = { step("prepare") },
            strictReady = { step("verify") },
            clearOwnAlwaysOn = { step("clear") },
            release = { step("release") }
        )
    }

    @Test fun strictDnsIsVerifiedBeforeClearingAlwaysOnAndBeforeAndAfterRelease() {
        assertTrue(runHandover())
        assertEquals(listOf("policy", "prepare", "policy", "verify", "clear",
            "policy", "verify", "release", "policy", "verify"), calls)
    }

    @Test fun preflightFailureRetainsTunnel() {
        for (failure in listOf("policy", "prepare", "verify", "clear")) {
            calls.clear()
            assertFalse(runHandover(failure))
            assertFalse("release" in calls)
            if (failure != "clear") assertFalse("clear" in calls)
        }
    }

    @Test fun curfewStartingDuringPreparationCancelsRelease() {
        var allowed = true
        assertFalse(AlwaysOnVpnPolicyBridge.releaseLocalDnsAfterStrictReady(
            stillRequired = { allowed },
            prepare = { allowed = false; true },
            strictReady = { true },
            clearOwnAlwaysOn = { error("policy changed") },
            release = { error("policy changed") }
        ))
    }

    @Test fun lostStrictDnsAfterReleaseRequestsRecovery() {
        var stopped = false
        var recoveries = 0
        assertFalse(AlwaysOnVpnPolicyBridge.releaseLocalDnsAfterStrictReady(
            stillRequired = { true },
            prepare = { true },
            strictReady = { !stopped },
            clearOwnAlwaysOn = { true },
            release = { stopped = true; true },
            onVerificationFailedAfterRelease = { recoveries++ }
        ))
        assertTrue(stopped)
        assertEquals(1, recoveries)
    }

    @Test fun releaseTimeoutIsPropagated() {
        assertFalse(runHandover("release"))
    }
}
