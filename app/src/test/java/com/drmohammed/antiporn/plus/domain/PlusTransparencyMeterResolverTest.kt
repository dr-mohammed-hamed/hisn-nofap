package com.drmohammed.antiporn.plus.domain

import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import com.drmohammed.antiporn.plus.model.PlusEntitlementTokenPayload
import com.drmohammed.antiporn.plus.model.PlusGiftMode
import com.drmohammed.antiporn.plus.model.PlusMeterBaseline
import com.drmohammed.antiporn.plus.model.PlusPendingRequestSummary
import com.drmohammed.antiporn.plus.model.PlusTransparencyMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlusTransparencyMeterResolverTest {

    private fun activeState(): PlusEntitlementState.Active = PlusEntitlementState.Active(
        token = "tok",
        payload = PlusEntitlementTokenPayload(
            version = 1,
            licenseId = "lid-1",
            installId = "inst-1",
            planId = "quarterly_150",
            tier = "plus",
            issuedAtMs = 1_000L,
            expiresAtMs = 9_000_000L,
            epoch = 1
        ),
        inGracePeriod = false,
        daysRemaining = 90
    )

    private fun pendingSummary() = PlusPendingRequestSummary(
        requestId = "req-1",
        status = "PENDING",
        planId = "quarterly_150",
        giftMode = PlusGiftMode.SELF
    )

    @Test
    fun `disabled meter returns hidden`() {
        val meter = PlusTransparencyMeter(enabled = false, coveragePercent = 50, activeSupportersCount = 10)
        val ui = PlusTransparencyMeterResolver.resolve(
            meter = meter,
            entitlement = PlusEntitlementState.Free,
            latestRequest = null,
            baseline = PlusMeterBaseline()
        )
        assertFalse(ui.visible)
    }

    @Test
    fun `free user sees gold default meter matching server values`() {
        val meter = PlusTransparencyMeter(
            enabled = true,
            monthLabelAr = "ديسمبر",
            monthLabelEn = "December",
            coveragePercent = 40,
            activeSupportersCount = 12,
            noteAr = "ملاحظة",
            noteEn = "Note"
        )
        val ui = PlusTransparencyMeterResolver.resolve(
            meter = meter,
            entitlement = PlusEntitlementState.Free,
            latestRequest = null,
            baseline = PlusMeterBaseline(),
            isArabic = true
        )
        assertTrue(ui.visible)
        assertEquals(PlusMeterTone.GOLD_DEFAULT, ui.tone)
        assertEquals(40, ui.displayPercent)
        assertEquals(12, ui.displaySupportersCount)
        assertEquals(12, ui.serverSupportersCount)
        assertEquals("ديسمبر", ui.monthLabel)
        assertEquals("ملاحظة", ui.note)
        assertFalse(ui.userIncludedPending)
        assertFalse(ui.userIncludedApproved)
    }

    @Test
    fun `pending user sees amber tone with +1 supporter and minimum boost even from zero`() {
        val meter = PlusTransparencyMeter(enabled = true, coveragePercent = 0, activeSupportersCount = 0)
        val ui = PlusTransparencyMeterResolver.resolve(
            meter = meter,
            entitlement = PlusEntitlementState.Free,
            latestRequest = pendingSummary(),
            baseline = PlusMeterBaseline(supportersCountAtSubmit = 0, configUpdatedAtSubmitMs = 100L, submittedAtMs = 200L)
        )
        assertTrue(ui.visible)
        assertEquals(PlusMeterTone.AMBER_PENDING, ui.tone)
        assertEquals(1, ui.displaySupportersCount)
        assertEquals(PlusTransparencyMeterResolver.PENDING_MIN_PERCENT, ui.displayPercent)
        assertTrue(ui.userIncludedPending)
        assertFalse(ui.userIncludedApproved)
    }

    @Test
    fun `approved user sees green +1 when server count not yet updated`() {
        val meter = PlusTransparencyMeter(enabled = true, coveragePercent = 20, activeSupportersCount = 5)
        val ui = PlusTransparencyMeterResolver.resolve(
            meter = meter,
            entitlement = activeState(),
            latestRequest = null,
            baseline = PlusMeterBaseline(supportersCountAtSubmit = 5, configUpdatedAtSubmitMs = 100L, submittedAtMs = 200L)
        )
        assertEquals(PlusMeterTone.GREEN_APPROVED, ui.tone)
        assertEquals(6, ui.displaySupportersCount)
        assertEquals(22, ui.displayPercent)
        assertTrue(ui.userIncludedApproved)
    }

    @Test
    fun `approved user does not double count when server already bumped count`() {
        val meter = PlusTransparencyMeter(enabled = true, coveragePercent = 25, activeSupportersCount = 6)
        val ui = PlusTransparencyMeterResolver.resolve(
            meter = meter,
            entitlement = activeState(),
            latestRequest = null,
            baseline = PlusMeterBaseline(supportersCountAtSubmit = 5, configUpdatedAtSubmitMs = 100L, submittedAtMs = 200L)
        )
        assertEquals(PlusMeterTone.GREEN_APPROVED, ui.tone)
        assertEquals(6, ui.displaySupportersCount)
        assertEquals(25, ui.displayPercent)
        assertTrue(ui.userIncludedApproved)
    }

    @Test
    fun `active user with default -1 baseline floors supporters at 1 and clamps percent`() {
        val zeroMeter = PlusTransparencyMeter(enabled = true, coveragePercent = 0, activeSupportersCount = 0)
        val zeroUi = PlusTransparencyMeterResolver.resolve(
            meter = zeroMeter,
            entitlement = activeState(),
            latestRequest = null,
            baseline = PlusMeterBaseline()
        )
        assertEquals(PlusMeterTone.GREEN_APPROVED, zeroUi.tone)
        assertEquals(1, zeroUi.displaySupportersCount)
        assertTrue(zeroUi.displayPercent >= PlusTransparencyMeterResolver.APPROVED_MIN_PERCENT)

        val fullMeter = PlusTransparencyMeter(enabled = true, coveragePercent = 99, activeSupportersCount = 50)
        val fullUi = PlusTransparencyMeterResolver.resolve(
            meter = fullMeter,
            entitlement = activeState(),
            latestRequest = null,
            baseline = PlusMeterBaseline(supportersCountAtSubmit = 50, configUpdatedAtSubmitMs = 1L, submittedAtMs = 2L)
        )
        assertEquals(100, fullUi.displayPercent)
        assertEquals(51, fullUi.displaySupportersCount)
    }

    @Test
    fun `active user with concurrent gift pending stays green approved`() {
        val meter = PlusTransparencyMeter(enabled = true, coveragePercent = 30, activeSupportersCount = 10)
        val giftPending = PlusPendingRequestSummary(
            requestId = "req-gift",
            status = "PENDING",
            planId = "quarterly_150",
            giftMode = PlusGiftMode.DIRECT_CODE
        )
        val ui = PlusTransparencyMeterResolver.resolve(
            meter = meter,
            entitlement = activeState(),
            latestRequest = giftPending,
            baseline = PlusMeterBaseline()
        )
        assertEquals(PlusMeterTone.GREEN_APPROVED, ui.tone)
        assertFalse(ui.userIncludedPending)
        assertTrue(ui.userIncludedApproved)
    }

    @Test
    fun `free_user_below_threshold_hides_numeric_progress_bar`() {
        val meter = PlusTransparencyMeter(enabled = true, coveragePercent = 14, activeSupportersCount = 9)
        val ui = PlusTransparencyMeterResolver.resolve(
            meter = meter,
            entitlement = PlusEntitlementState.Free,
            latestRequest = null,
            baseline = PlusMeterBaseline()
        )
        assertTrue(ui.visible)
        assertFalse(ui.showNumericProgress)
    }

    @Test
    fun `free_user_at_or_above_10_supporters_or_15_percent_shows_numeric_progress_bar`() {
        val bySupporters = PlusTransparencyMeterResolver.resolve(
            meter = PlusTransparencyMeter(enabled = true, coveragePercent = 5, activeSupportersCount = 10),
            entitlement = PlusEntitlementState.Free,
            latestRequest = null,
            baseline = PlusMeterBaseline()
        )
        assertTrue(bySupporters.showNumericProgress)

        val byPercent = PlusTransparencyMeterResolver.resolve(
            meter = PlusTransparencyMeter(enabled = true, coveragePercent = 15, activeSupportersCount = 2),
            entitlement = PlusEntitlementState.Free,
            latestRequest = null,
            baseline = PlusMeterBaseline()
        )
        assertTrue(byPercent.showNumericProgress)
    }

    @Test
    fun `pending_or_active_user_always_shows_numeric_progress_bar`() {
        val zeroMeter = PlusTransparencyMeter(enabled = true, coveragePercent = 0, activeSupportersCount = 0)
        val pendingUi = PlusTransparencyMeterResolver.resolve(
            meter = zeroMeter,
            entitlement = PlusEntitlementState.Free,
            latestRequest = pendingSummary(),
            baseline = PlusMeterBaseline()
        )
        assertTrue(pendingUi.showNumericProgress)

        val activeUi = PlusTransparencyMeterResolver.resolve(
            meter = zeroMeter,
            entitlement = activeState(),
            latestRequest = null,
            baseline = PlusMeterBaseline()
        )
        assertTrue(activeUi.showNumericProgress)
    }
}
