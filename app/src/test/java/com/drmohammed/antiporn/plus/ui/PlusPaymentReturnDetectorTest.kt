package com.drmohammed.antiporn.plus.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlusPaymentReturnDetectorTest {

    @Test
    fun `returns_null_when_user_returns_too_fast_under_12s`() {
        var clock = 1_000L
        val detector = PlusPaymentReturnDetector(elapsedRealtimeProvider = { clock })

        detector.markPaymentActionStarted("instapay_eg")
        detector.onActivityStopped()
        clock = 12_999L

        assertNull(detector.consumeReturnChannelIfEligible())
    }

    @Test
    fun `returns_channel_when_user_leaves_and_returns_between_12s_and_20m`() {
        var clock = 5_000L
        val detector = PlusPaymentReturnDetector(elapsedRealtimeProvider = { clock })

        detector.markPaymentActionStarted("wallet_eg")
        detector.onActivityStopped()
        clock = 25_000L

        assertEquals("wallet_eg", detector.consumeReturnChannelIfEligible())
        // Consumed once; second call must return null
        assertNull(detector.consumeReturnChannelIfEligible())
    }

    @Test
    fun `returns_null_when_activity_never_stopped`() {
        var clock = 1_000L
        val detector = PlusPaymentReturnDetector(elapsedRealtimeProvider = { clock })

        detector.markPaymentActionStarted("instapay_eg")
        clock = 30_000L

        assertNull(detector.consumeReturnChannelIfEligible())
    }

    @Test
    fun `returns_null_after_20m_timeout`() {
        var clock = 1_000L
        val detector = PlusPaymentReturnDetector(elapsedRealtimeProvider = { clock })

        detector.markPaymentActionStarted("kofi_intl")
        detector.onActivityStopped()
        clock = 1_000L + PlusPaymentReturnDetector.MAX_RETURN_WINDOW_MS + 1L

        assertNull(detector.consumeReturnChannelIfEligible())
    }
}
