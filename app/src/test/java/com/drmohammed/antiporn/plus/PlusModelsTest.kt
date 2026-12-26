package com.drmohammed.antiporn.plus

import com.drmohammed.antiporn.plus.model.PlusAppearancePrefs
import com.drmohammed.antiporn.plus.model.PlusChannelType
import com.drmohammed.antiporn.plus.model.PlusConfig
import com.drmohammed.antiporn.plus.model.PlusGiftMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlusModelsTest {

    @Test
    fun `defaultFallbackConfig has schema v3 quarterly_150 default monthly_60 partner plans and telegram url`() {
        val cfg = PlusConfig.defaultFallbackConfig()
        assertEquals(3, cfg.schemaVersion)
        assertEquals("https://t.me/hisn_org", cfg.supportTelegramUrl)
        val defaultPlan = cfg.defaultPlan()
        assertNotNull(defaultPlan)
        assertEquals("quarterly_150", defaultPlan?.id)
        assertEquals(150, defaultPlan?.priceEgp)
        assertEquals(90, defaultPlan?.durationDays)
        assertEquals("أقل من 2 جنيه في اليوم", defaultPlan?.badgeAr)
        assertEquals("Less than 2 EGP/day", defaultPlan?.badgeEn)
        assertTrue(defaultPlan?.subtitleAr?.contains("وفّر 30") == false)
        assertTrue(defaultPlan?.subtitleEn?.contains("Save 30") == false)
        val monthly = cfg.enabledPlans().firstOrNull { it.id == "monthly_60" }
        assertNotNull(monthly)
        assertEquals(60, monthly?.priceEgp)
        assertEquals(60, monthly?.monthlyEquivalentEgp)
        assertEquals(30, monthly?.durationDays)
        assertNull(cfg.enabledPlans().firstOrNull { it.id == "monthly_50" })
        assertNotNull(cfg.enabledPlans().firstOrNull { it.id == "partner_500" && it.priceEgp == 500 })
        assertNotNull(cfg.enabledPlans().firstOrNull { it.id == "partner_1000" && it.priceEgp == 1000 })
        assertNotNull(cfg.enabledPlans().firstOrNull { it.id == "partner_custom" && it.allowCustomAmount })
        val instapay = cfg.enabledChannels().firstOrNull { it.id == "instapay_eg" }
        assertNotNull(instapay)
        assertEquals("mh22887565@instapay", instapay?.displayValue)
        assertEquals(PlusChannelType.INSTAPAY, instapay?.type)
        assertTrue(instapay?.requiresBankingCloak == true)
    }

    @Test
    fun `fromJson ignores unknown forward-compatible fields and parses channels`() {
        val raw = """
            {
              "schemaVersion": 2,
              "updatedAtMs": 1700000000000,
              "futureField": "ignored",
              "plans": [
                {
                  "id": "quarterly_150",
                  "durationDays": 90,
                  "priceEgp": 150,
                  "monthlyEquivalentEgp": 50,
                  "isDefault": true,
                  "enabled": true,
                  "titleAr": "3 شهور",
                  "titleEn": "3 Months",
                  "subtitleAr": "150 ج.م",
                  "subtitleEn": "150 EGP",
                  "newPlanField": 42
                }
              ],
              "channels": [
                {
                  "id": "wallet_vodafone",
                  "type": "MOBILE_WALLET",
                  "enabled": true,
                  "titleAr": "فودافون كاش",
                  "titleEn": "Vodafone Cash",
                  "displayValue": "01000000000"
                },
                {
                  "id": "future_rail",
                  "type": "CRYPTO_UNKNOWN",
                  "enabled": true,
                  "titleAr": "أخرى",
                  "titleEn": "Other",
                  "displayValue": "abc"
                }
              ],
              "transparencyMeter": {
                "enabled": true,
                "coveragePercent": 120,
                "activeSupportersCount": -5
              },
              "giftVaultEnabled": false
            }
        """.trimIndent()

        val parsed = PlusConfig.fromJson(raw)
        assertNotNull(parsed)
        assertEquals(2, parsed?.schemaVersion)
        assertEquals(1, parsed?.plans?.size)
        assertEquals(100, parsed?.transparencyMeter?.coveragePercent)
        assertEquals(0, parsed?.transparencyMeter?.activeSupportersCount)
        assertEquals(PlusChannelType.MOBILE_WALLET, parsed?.channels?.get(0)?.type)
        assertEquals(PlusChannelType.OTHER, parsed?.channels?.get(1)?.type)
        assertEquals(false, parsed?.giftVaultEnabled)
    }

    @Test
    fun `fromJson returns null on malformed json and defaults keep ribbon and star true`() {
        assertNull(PlusConfig.fromJson("{not-json"))
        assertNull(PlusConfig.fromJson("   "))

        val prefs = PlusAppearancePrefs()
        assertTrue(prefs.showHomeRibbon)
        assertTrue(prefs.showAccountabilityStar)
        assertEquals(PlusGiftMode.SELF, PlusGiftMode.fromWire("UNKNOWN"))
    }

    @Test
    fun `fromJson distinguishes missing supportTelegramUrl from explicit null`() {
        val omitted = PlusConfig.fromJson("""{"schemaVersion":1,"plans":[],"channels":[]}""")
        assertEquals(PlusConfig.DEFAULT_SUPPORT_TELEGRAM_URL, omitted?.supportTelegramUrl)

        val explicitNull = PlusConfig.fromJson("""{"schemaVersion":2,"plans":[],"channels":[],"supportTelegramUrl":null}""")
        assertNull(explicitNull?.supportTelegramUrl)
    }

    @Test
    fun `HisnPlusUiState redirects active subscribers to partner plan and does not fallback null custom amount`() {
        val activeState = com.drmohammed.antiporn.plus.ui.HisnPlusUiState(
            account = com.drmohammed.antiporn.plus.model.PlusAccountSnapshot(
                state = com.drmohammed.antiporn.plus.model.PlusEntitlementState.Active(
                    token = "tok_test",
                    payload = com.drmohammed.antiporn.plus.model.PlusEntitlementTokenPayload(
                        version = 1,
                        licenseId = "lic_1",
                        installId = "dev_1",
                        planId = "quarterly_150",
                        tier = "PLUS",
                        issuedAtMs = 1_000L,
                        expiresAtMs = Long.MAX_VALUE,
                        epoch = 1
                    ),
                    inGracePeriod = false,
                    daysRemaining = 90
                )
            ),
            selectedPlanId = "quarterly_150"
        )
        assertEquals("partner_500", activeState.selectedPlan?.id)
        assertEquals(500, activeState.effectiveSelectedAmountEgp)

        val customNullState = activeState.copy(selectedPlanId = "partner_custom", customPartnerAmountEgp = null)
        assertEquals("partner_custom", customNullState.selectedPlan?.id)
        assertNull(customNullState.effectiveSelectedAmountEgp)

        val customValidState = activeState.copy(selectedPlanId = "partner_custom", customPartnerAmountEgp = 750)
        assertEquals(750, customValidState.effectiveSelectedAmountEgp)
    }
}
