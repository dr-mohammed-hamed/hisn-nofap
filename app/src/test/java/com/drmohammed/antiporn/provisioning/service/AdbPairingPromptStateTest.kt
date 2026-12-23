package com.drmohammed.antiporn.provisioning.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbPairingPromptStateTest {

    @Test
    fun testDiscoverPairingAndConnectPorts_promptsOncePerPairingPort() {
        val state = AdbPairingPromptState()

        val connectOnly = state.onConnectPortDiscovered(38111)
        assertFalse(connectOnly.shouldPrompt)
        assertEquals(0, connectOnly.pairingPort)
        assertEquals(38111, connectOnly.connectPort)

        val firstPairing = state.onPairingPortDiscovered(37123)
        assertTrue(firstPairing.shouldPrompt)
        assertEquals(37123, firstPairing.pairingPort)
        assertEquals(38111, firstPairing.connectPort)

        val duplicatePairing = state.onPairingPortDiscovered(37123)
        assertFalse(duplicatePairing.shouldPrompt)
        assertEquals(37123, state.capturedPairingPort)

        val connectUpdate = state.onConnectPortDiscovered(38222)
        assertFalse(connectUpdate.shouldPrompt)
        assertEquals(38222, state.capturedConnectPort)
    }

    @Test
    fun testInvalidPorts_doNotOverwriteStateOrTriggerPrompt() {
        val state = AdbPairingPromptState()
        assertTrue(state.onPairingPortDiscovered(37123).shouldPrompt)
        state.onConnectPortDiscovered(38111)

        val invalidPair = state.onPairingPortDiscovered(0)
        assertFalse(invalidPair.shouldPrompt)
        assertEquals(37123, state.capturedPairingPort)

        val invalidConnect = state.onConnectPortDiscovered(-5)
        assertFalse(invalidConnect.shouldPrompt)
        assertEquals(38111, state.capturedConnectPort)
    }

    @Test
    fun testStickyOutcome_blocksSamePortEvenAfterPairingServiceLostFlicker() {
        val state = AdbPairingPromptState()
        assertTrue(state.onPairingPortDiscovered(37123).shouldPrompt)
        assertTrue(state.tryBeginPromotion())

        state.markStickyOutcome(37123)
        assertFalse(state.isPromoting)
        assertTrue(state.isShowingStickyOutcome)
        assertEquals(37123, state.stickyOutcomePairingPort)

        val lostSnapshot = state.onPairingServiceLost()
        assertEquals(0, lostSnapshot.pairingPort)
        assertEquals(0, state.capturedPairingPort)
        assertEquals(0, state.lastPromptedPairingPort)
        assertFalse("Sticky outcome notification must remain visible when pairing service drops", lostSnapshot.shouldCancelPrompt)
        assertTrue(lostSnapshot.shouldBroadcast)

        val samePortRediscovered = state.onPairingPortDiscovered(37123)
        assertFalse("Same pairing port must not re-prompt over active sticky outcome", samePortRediscovered.shouldPrompt)
        assertTrue(state.isShowingStickyOutcome)
        assertEquals(37123, state.stickyOutcomePairingPort)
    }

    @Test
    fun testDiscoveringNewPairingPort_resetsStickyOutcomeAndTriggersFreshPrompt() {
        val state = AdbPairingPromptState()
        assertTrue(state.onPairingPortDiscovered(37123).shouldPrompt)
        assertTrue(state.tryBeginPromotion())
        state.markStickyOutcome(37123)

        val lostSnapshot = state.onPairingServiceLost()
        assertFalse(lostSnapshot.shouldCancelPrompt)

        val newPortPrompt = state.onPairingPortDiscovered(41892)
        assertTrue("New pairing dialog port must clear sticky outcome and trigger fresh prompt", newPortPrompt.shouldPrompt)
        assertFalse(state.isShowingStickyOutcome)
        assertNull(state.stickyOutcomePairingPort)
        assertEquals(41892, state.capturedPairingPort)
    }

    @Test
    fun testDiscoveringNewPairingPortWithoutServiceLost_alsoResetsStickyOutcome() {
        val state = AdbPairingPromptState()
        assertTrue(state.onPairingPortDiscovered(37123).shouldPrompt)
        assertTrue(state.tryBeginPromotion())
        state.markStickyOutcome(37123)

        val directNewPort = state.onPairingPortDiscovered(42001)
        assertTrue(directNewPort.shouldPrompt)
        assertFalse(state.isShowingStickyOutcome)
        assertNull(state.stickyOutcomePairingPort)
    }

    @Test
    fun testClearStickyOutcome_resetsWhenIdleAndIgnoredWhilePromoting() {
        val state = AdbPairingPromptState()
        state.onPairingPortDiscovered(37123)
        state.onConnectPortDiscovered(38111)
        assertTrue(state.tryBeginPromotion())
        state.markStickyOutcome(37123)

        val blockedByExternal = state.clearStickyOutcome(isExternalPromotionActive = true)
        assertFalse(blockedByExternal.cleared)
        assertFalse("N20: sticky flags clear synchronously even if external promotion just started", state.isShowingStickyOutcome)
        assertNull(state.stickyOutcomePairingPort)

        state.markStickyOutcome(37123)
        val clearedWhenIdle = state.clearStickyOutcome(isExternalPromotionActive = false)
        assertTrue(clearedWhenIdle.cleared)
        assertTrue(clearedWhenIdle.shouldRefreshPrompt)
        assertEquals(37123, clearedWhenIdle.pairingPort)
        assertEquals(38111, clearedWhenIdle.connectPort)
        assertFalse(state.isShowingStickyOutcome)
        assertNull(state.stickyOutcomePairingPort)

        assertTrue(state.tryBeginPromotion())
        val ignoredWhilePromoting = state.clearStickyOutcome()
        assertFalse(ignoredWhilePromoting.cleared)
        assertFalse(ignoredWhilePromoting.shouldRefreshPrompt)
        assertTrue(state.isPromoting)
    }

    @Test
    fun testOnPairingServiceLost_cancelsPromptOnlyWhenNotStickyAndNotPromoting() {
        val state = AdbPairingPromptState()
        assertTrue(state.onPairingPortDiscovered(37123).shouldPrompt)

        val normalLost = state.onPairingServiceLost()
        assertTrue(normalLost.shouldCancelPrompt)
        assertTrue(normalLost.shouldBroadcast)
        assertEquals(0, state.capturedPairingPort)

        assertTrue(state.onPairingPortDiscovered(37124).shouldPrompt)
        assertTrue(state.tryBeginPromotion())
        val lostWhilePromoting = state.onPairingServiceLost()
        assertFalse("Must not cancel in-progress notification while promoting", lostWhilePromoting.shouldCancelPrompt)
        assertTrue("N05: broadcast cleared dead ephemeral port to UI", lostWhilePromoting.shouldBroadcast)
        assertEquals("N05: dead ephemeral pairing port must clear even during promotion", 0, state.capturedPairingPort)
        assertTrue("Active promotion metadata stays intact", state.isPromoting)
    }

    @Test
    fun testMarkRecoverableFailure_keepsLivePortRetryableAndNewPortFlagsClearedSticky() {
        val state = AdbPairingPromptState()
        assertTrue(state.onPairingPortDiscovered(37123).shouldPrompt)
        assertTrue(state.tryBeginPromotion())

        state.markRecoverableFailure()
        assertFalse(state.isPromoting)
        assertFalse(state.isShowingStickyOutcome)
        assertNull(state.stickyOutcomePairingPort)
        assertEquals(37123, state.capturedPairingPort)

        // Sticky outcome cleared on fresh pairing port sets clearedStickyOutcome = true
        assertTrue(state.tryBeginPromotion())
        state.markStickyOutcome(37123)
        val fresh = state.onPairingPortDiscovered(41111)
        assertTrue(fresh.clearedStickyOutcome)
        assertTrue(fresh.shouldPrompt)
    }

    @Test
    fun testOnConnectServiceLost_resetsWhenIdleAndWhilePromoting() {
        val state = AdbPairingPromptState()
        state.onPairingPortDiscovered(37123)
        state.onConnectPortDiscovered(38111)

        val lostWhenIdle = state.onConnectServiceLost()
        assertEquals(0, lostWhenIdle.connectPort)
        assertEquals(37123, lostWhenIdle.pairingPort)
        assertEquals(0, state.capturedConnectPort)
        assertTrue(lostWhenIdle.shouldBroadcast)

        state.onConnectPortDiscovered(38222)
        assertTrue(state.tryBeginPromotion())
        val lostWhilePromoting = state.onConnectServiceLost()
        assertEquals(0, lostWhilePromoting.connectPort)
        assertEquals(0, state.capturedConnectPort)
        assertTrue(lostWhilePromoting.shouldBroadcast)
        assertFalse(lostWhilePromoting.shouldCancelPrompt)
    }

    @Test
    fun clearLastPromptedPairingPort_allowsRepromptForSamePortOnlyWhenMatched() {
        val state = AdbPairingPromptState()
        val first = state.onPairingPortDiscovered(37123)
        assertTrue(first.shouldPrompt)
        assertFalse(state.onPairingPortDiscovered(37123).shouldPrompt)

        state.clearLastPromptedPairingPort(99999)
        assertFalse(state.onPairingPortDiscovered(37123).shouldPrompt)

        state.clearLastPromptedPairingPort(37123)
        assertTrue(state.onPairingPortDiscovered(37123).shouldPrompt)
    }
}
