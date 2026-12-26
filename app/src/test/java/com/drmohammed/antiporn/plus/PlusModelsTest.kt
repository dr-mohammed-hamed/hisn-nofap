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
    fun `defaultFallbackConfig has quarterly_150 as default and instapay_eg channel`() {
        val cfg = PlusConfig.defaultFallbackConfig()
        val defaultPlan = cfg.defaultPlan()
        assertNotNull(defaultPlan)
        assertEquals("quarterly_150", defaultPlan?.id)
        assertEquals(150, defaultPlan?.priceEgp)
        assertEquals(90, defaultPlan?.durationDays)
        assertTrue(cfg.enabledPlans().any { it.id == "monthly_50" && it.priceEgp == 50 })
        val instapay = cfg.enabledChannels().firstOrNull { it.id == "instapay_eg" }
        assertNotNull(instapay)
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
}
