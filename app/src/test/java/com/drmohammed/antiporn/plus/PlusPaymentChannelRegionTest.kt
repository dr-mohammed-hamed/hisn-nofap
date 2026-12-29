package com.drmohammed.antiporn.plus

import com.drmohammed.antiporn.plus.model.PlusChannelType
import com.drmohammed.antiporn.plus.model.PlusPaymentChannel
import com.drmohammed.antiporn.plus.model.PlusPaymentChannelRegion
import com.drmohammed.antiporn.plus.model.PlusPaymentRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class PlusPaymentChannelRegionTest {

    private fun channel(
        id: String,
        type: PlusChannelType,
        enabled: Boolean = true
    ) = PlusPaymentChannel(
        id = id,
        type = type,
        enabled = enabled,
        titleAr = id,
        titleEn = id,
        displayValue = id
    )

    @Test
    fun classifiesInstapayAndWalletAsEgyptAndKofiAsInternational() {
        val instapay = channel("instapay_eg", PlusChannelType.INSTAPAY)
        val wallet = channel("wallet_eg", PlusChannelType.MOBILE_WALLET)
        val kofi = channel("kofi_intl", PlusChannelType.OTHER)
        val customIntl = channel("paypal_global", PlusChannelType.INSTAPAY)

        assertFalse(PlusPaymentChannelRegion.isInternational(instapay))
        assertFalse(PlusPaymentChannelRegion.isInternational(wallet))
        assertTrue(PlusPaymentChannelRegion.isInternational(kofi))
        assertTrue(PlusPaymentChannelRegion.isInternational(customIntl))
    }

    @Test
    fun partitionsChannelsExhaustively() {
        val instapay = channel("instapay_eg", PlusChannelType.INSTAPAY)
        val wallet = channel("wallet_eg", PlusChannelType.MOBILE_WALLET)
        val kofi = channel("kofi_intl", PlusChannelType.OTHER)

        val (egypt, intl) = PlusPaymentChannelRegion.partitionByRegion(listOf(instapay, kofi, wallet))
        assertEquals(listOf(instapay, wallet), egypt)
        assertEquals(listOf(kofi), intl)
    }

    @Test
    fun resolvesActiveRegionWithFallbackWhenPreferredEmpty() {
        val instapay = channel("instapay_eg", PlusChannelType.INSTAPAY)
        val kofi = channel("kofi_intl", PlusChannelType.OTHER)

        assertEquals(
            PlusPaymentRegion.EGYPT,
            PlusPaymentChannelRegion.resolveActiveRegion(listOf(instapay), PlusPaymentRegion.INTERNATIONAL)
        )
        assertEquals(
            PlusPaymentRegion.INTERNATIONAL,
            PlusPaymentChannelRegion.resolveActiveRegion(listOf(kofi), PlusPaymentRegion.EGYPT)
        )
        assertEquals(
            PlusPaymentRegion.INTERNATIONAL,
            PlusPaymentChannelRegion.resolveActiveRegion(listOf(instapay, kofi), PlusPaymentRegion.INTERNATIONAL)
        )
    }

    @Test
    fun channelsForRegionReturnsOnlyMatchingRegion() {
        val instapay = channel("instapay_eg", PlusChannelType.INSTAPAY)
        val kofi = channel("kofi_intl", PlusChannelType.OTHER)
        val all = listOf(instapay, kofi)

        assertEquals(listOf(instapay), PlusPaymentChannelRegion.channelsForRegion(all, PlusPaymentRegion.EGYPT))
        assertEquals(listOf(kofi), PlusPaymentChannelRegion.channelsForRegion(all, PlusPaymentRegion.INTERNATIONAL))
    }

    @Test
    fun handlesEmptyChannelListsSafely() {
        val (egypt, intl) = PlusPaymentChannelRegion.partitionByRegion(emptyList())
        assertTrue(egypt.isEmpty())
        assertTrue(intl.isEmpty())
        assertTrue(PlusPaymentChannelRegion.channelsForRegion(emptyList(), PlusPaymentRegion.EGYPT).isEmpty())
        assertTrue(PlusPaymentChannelRegion.channelsForRegion(emptyList(), PlusPaymentRegion.INTERNATIONAL).isEmpty())
        assertEquals(
            PlusPaymentRegion.INTERNATIONAL,
            PlusPaymentChannelRegion.resolveActiveRegion(emptyList(), PlusPaymentRegion.INTERNATIONAL)
        )
    }

    @Test
    fun classifiesTurkishLocaleAndWhitespaceIdsCorrectly() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale("tr", "TR"))
        try {
            val intlUpper = channel("  INSTAPAY_INTL  ", PlusChannelType.INSTAPAY)
            assertTrue(PlusPaymentChannelRegion.isInternational(intlUpper))
            assertEquals(PlusPaymentRegion.INTERNATIONAL, PlusPaymentChannelRegion.regionOf(intlUpper))

            val walletKofi = channel("ko-fi_wallet", PlusChannelType.MOBILE_WALLET)
            assertTrue(PlusPaymentChannelRegion.isInternational(walletKofi))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun avoidsSubstringFalsePositivesForEgyptianIds() {
        val printline = channel("printline_eg", PlusChannelType.INSTAPAY)
        val wallet = channel("vodafone_wallet_eg", PlusChannelType.MOBILE_WALLET)
        val otherNoMarker = channel("custom_other", PlusChannelType.OTHER)

        assertFalse(PlusPaymentChannelRegion.isInternational(printline))
        assertEquals(PlusPaymentRegion.EGYPT, PlusPaymentChannelRegion.regionOf(wallet))
        assertTrue(PlusPaymentChannelRegion.isInternational(otherNoMarker))
    }
}
