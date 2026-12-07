package com.drmohammed.antiporn.banking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BankingAppRegistryTest {

    @Test
    fun testAllowedPackagesContainKeyEgyptianAndArabBanks() {
        // Legacy aliases preserved for backward compatibility
        assertTrue("InstaPay must be allowed", BankingAppRegistry.isAllowed("com.egyptianbanks.instapay"))
        assertTrue("NBE legacy alias must be allowed", BankingAppRegistry.isAllowed("com.nbe.mobilebanking"))
        assertTrue("Banque Misr legacy alias must be allowed", BankingAppRegistry.isAllowed("com.banquemisr.bmonline"))
        assertTrue("CIB legacy alias must be allowed", BankingAppRegistry.isAllowed("com.cib.cibmobilebanking"))
        assertTrue("Vodafone Cash must be allowed", BankingAppRegistry.isAllowed("com.emeint.android.myservices"))
        assertTrue("Orange Cash legacy alias must be allowed", BankingAppRegistry.isAllowed("com.orange.orangecash"))
        assertTrue("Etisalat Cash legacy alias must be allowed", BankingAppRegistry.isAllowed("com.its.android.myetisalat"))
        assertTrue("WE Pay legacy alias must be allowed", BankingAppRegistry.isAllowed("com.te.mywe"))
        assertTrue("Telda must be allowed", BankingAppRegistry.isAllowed("com.telda.app"))
        assertTrue("myFawry must be allowed", BankingAppRegistry.isAllowed("com.fawry.myfawry"))
        assertTrue("Al Rajhi must be allowed", BankingAppRegistry.isAllowed("com.alrajhibank"))
        assertTrue("SNB AlAhli must be allowed", BankingAppRegistry.isAllowed("com.alahli.mobile.banking"))
    }

    @Test
    fun testNewlyAddedEgyptianBanksWalletsAndEgyptPostAreAllowed() {
        val newlyAddedPackages = listOf(
            // New & updated Egyptian bank Play Store IDs
            "com.nbe.mobile",
            "com.nbe.alahly",
            "com.BanqueMisr.MobileBanking",
            "com.banquemisr.bmtonline",
            "com.cib.mobilebanking",
            "com.cib.cibpay",
            "com.qnb.qnbegypt",
            "hr.asseco.android.intesa.isbd.mbanking.alex",
            "com.aaib.mobilebanking",
            "com.ca.egypt.mobile",
            "com.hsbc.hbegmobile",
            "com.scb.mobilebanking",
            "com.egbank.mobilebanking",
            "com.hdb.mobilebanking",
            "com.faisal.fibe",
            "com.emiratesnbd.egypt",
            "com.albaraka.egypt.mobile",
            "com.attijariwafa.egypt",
            "com.fabmisr.mobile",
            "com.mashreq.egypt.mb",
            "com.arabbank.arabilifegp",
            "com.nbk.egypt",
            "com.ebank.mobilebanking",
            "com.banknxt.mobile",
            "com.adcb.egypt.mobile",
            "com.midbank.mobilebanking",
            "com.ubc.mobilebanking",
            // Bank wallets, telecom wallets & Egypt Post
            "com.TE.WEWallet",
            "com.nbe.phonecash",
            "com.nbe.tapandpay",
            "com.banquemisr.wallet",
            "com.BDC.QaheraCash",
            "com.emeint.android.mwallet.smartwallet",
            "com.qnb.bebasata",
            "com.fabmisr.cash2go",
            "com.etisalat.flous",
            "com.orange.eg.smarthub",
            "com.orange.eg",
            "com.paysky.yalla",
            "com.efinance.easypay"
        )

        for (pkg in newlyAddedPackages) {
            assertTrue("Expected newly added banking/wallet package to be allowed: $pkg", BankingAppRegistry.isAllowed(pkg))
        }
    }

    @Test
    fun testMixedCasePackagesPreserveExactCasingAndValidateCaseInsensitively() {
        val mixedCasePackages = listOf(
            "com.TE.WEWallet",
            "com.BDC.QaheraCash",
            "com.BanqueMisr.MobileBanking"
        )

        for (exactPkg in mixedCasePackages) {
            assertTrue(
                "ALLOWED_BANKING_PACKAGES must preserve exact casing for PackageManager: $exactPkg",
                BankingAppRegistry.ALLOWED_BANKING_PACKAGES.contains(exactPkg)
            )
            assertTrue("Exact case must pass isAllowed(): $exactPkg", BankingAppRegistry.isAllowed(exactPkg))
            assertTrue("Lowercase variation must pass isAllowed(): ${exactPkg.lowercase()}", BankingAppRegistry.isAllowed(exactPkg.lowercase()))
            assertTrue("Uppercase variation must pass isAllowed(): ${exactPkg.uppercase()}", BankingAppRegistry.isAllowed(exactPkg.uppercase()))
            assertTrue("Trimmed mixed-case variation must pass isAllowed()", BankingAppRegistry.isAllowed("  $exactPkg  "))
        }
    }

    @Test
    fun testRejectsUnauthorizedAndDangerousPackages() {
        // Browsers
        assertFalse("Chrome must never be allowed as banking app", BankingAppRegistry.isAllowed("com.android.chrome"))
        assertFalse("Firefox must never be allowed as banking app", BankingAppRegistry.isAllowed("org.mozilla.firefox"))
        assertFalse("Edge must never be allowed as banking app", BankingAppRegistry.isAllowed("com.microsoft.emmx"))
        // Social & video apps
        assertFalse("YouTube must never be allowed as banking app", BankingAppRegistry.isAllowed("com.google.android.youtube"))
        assertFalse("Instagram must never be allowed as banking app", BankingAppRegistry.isAllowed("com.instagram.android"))
        assertFalse("TikTok must never be allowed as banking app", BankingAppRegistry.isAllowed("com.zhiliaoapp.musically"))
        assertFalse("Telegram must never be allowed as banking app", BankingAppRegistry.isAllowed("org.telegram.messenger"))
        // Untrusted / blank
        assertFalse("Random package must be rejected", BankingAppRegistry.isAllowed("com.random.untrusted.app"))
        assertFalse("Null must be rejected", BankingAppRegistry.isAllowed(null))
        assertFalse("Empty string must be rejected", BankingAppRegistry.isAllowed(""))
        assertFalse("Whitespace must be rejected", BankingAppRegistry.isAllowed("   "))
    }

    @Test
    fun testCaseInsensitiveAndTrimmingValidation() {
        assertTrue("Case insensitive check", BankingAppRegistry.isAllowed("COM.EGYPTIANBANKS.INSTAPAY"))
        assertTrue("Trimming check", BankingAppRegistry.isAllowed("  com.egyptianbanks.instapay  "))
    }

    @Test
    fun testVerifiedPlayStoreTelecomBanksAndFintechAreAllowed() {
        val verifiedPlayStorePackages = listOf(
            // Verified Egyptian telecoms & wallets
            "com.emeint.android.myservices", // Ana Vodafone
            "com.orange.mobinilandme", // Orange Max it - Egypt (Orange Cash)
            "com.orange.eg.money", // Orange Cash Egypt (standalone legacy app)
            "io.paysky.orange", // Orange Cash Merchant
            "com.etisalat", // My etisalat / My e&
            "com.etisalat.flous", // etisalat money - EG
            "com.ucare.we", // My WE
            "com.TE.WEWallet", // WE Pay EG
            // Verified major Egyptian banks & bank wallets
            "com.ofss.obdx.and.nbe.com.eg", // NBE Mobile
            "eg.com.nbe.ebc.hce.prod", // NBE Tap & Pay
            "com.emeint.android.mwallet", // NBE-PhoneCash
            "com.BanqueMisr.MobileBanking", // BM Online
            "com.emeint.android.mwallet.bm", // BM Wallet
            "com.cibeg.ddc1.digitalbanking.live", // CIB Mobile Banking
            "com.emcrey.cibpay", // CIB Pay
            "eg.com.qnb.eazymobile", // QNB Egypt Mobile Banking
            "com.vipera.ts.starter.QNB", // QNB Mobile
            "com.emeint.android.mwallet.qnb", // QNB Egypt E-Wallet
            "com.qnbalahli.bebasata", // QNB bebasata
            "com.bdc.eg.mobile", // BDC Digital Banking
            "paymob.bdc.qahera", // Qahera Cash
            "com.ADIBEgyptPhone", // ADIB Egypt Mobile
            "com.fibe.mobile", // FIBE ONLINE
            "com.fibe.wallet", // Faisal Cash
            "enbd.mobilebanking.egyptmobile", // Emirates NBD Egypt
            "com.CA.Push", // Credit Agricole banki Mobile
            "eg.com.aib.mobilebanking", // AIB Mobile
            "com.htsu.hsbcpersonalbanking", // HSBC EG
            "com.live.abke.direct", // ABK-Egypt
            "paymob.com.abkwallet", // ABK Wallet
            "com.SCP.Not", // SCB Mobile
            "com.egbank.mobile.banking", // EGBANK Mobile
            "com.mbanking.saib", // saib Mobile Banking
            "com.saib.mobile.retail", // SAIB Mobile
            "paymob.saib.cashati", // saib wallet
            "adria.com.awb.egypt.entreprises", // Attijari Mobile Egypt
            "com.albarakaeg.retNew", // alBaraka Bank Egypt Mobile
            "com.bankaudi.eg", // FABMISR Mobile
            "com.vipera.ts.starter.MashreqEG", // Mashreq Egypt
            "com.arabbank.arabimobilev2", // Arabi-Mobile
            "com.nbk.mobilegateway.egy", // NBK Egypt Mobile
            "com.ebe.mobilebanking", // EBank Mobile
            "com.ebe.wallet", // Gebe Wallet
            "com.aiBank.RetailMobile", // Bank NXT Mobile
            "com.adcb.mobileapp", // ADCB-Egypt Mobile
            "com.adcb.nexgen", // ADCB
            "com.midbank.internetbanking", // MIDBANK Mobile
            "eg.intercom.banknet.tub", // UB Mobile Banking
            "com.emeint.android.mwallet.tub", // UB Digital Wallet
            // Verified Egypt Post & FinTech
            "io.paysky.yalla", // Yalla Super App
            "com.egyptpost.easypay", // Easy Pay
            "io.telda.app", // Telda
            "com.klivvr.consumer", // Klivvr
            "com.axismarkets.thndr", // Thndr
            "com.efgh.customer", // Valu
            "com.amansuperapp", // AMAN
            "com.nexta.nexta", // Nexta
            // Verified Saudi/Arab banks
            "com.alrajhiretailapp", // alrajhi bank
            "com.snb.alahlimobile", // SNB Mobile
            "com.riyadbank.digitalmobile", // Riyad Bank
            "com.alinma.retail.mobile.v4", // Alinma App
            "sa.com.stcbank" // STC Bank
        )

        for (pkg in verifiedPlayStorePackages) {
            assertTrue("Expected verified Play Store banking/telecom package to be allowed: $pkg", BankingAppRegistry.isAllowed(pkg))
        }
    }

    @Test
    fun testZeroRatedTelecomIdentifiesAllFourEgyptianTelecomOperatorsAndWallets() {
        val zeroRatedTelecoms = listOf(
            "com.emeint.android.myservices", // Ana Vodafone
            "com.orange.mobinilandme", // Orange Max it - Egypt
            "com.orange.eg.money", // Orange Cash (standalone legacy app)
            "io.paysky.orange", // Orange Cash Merchant
            "com.etisalat", // My etisalat / My e&
            "com.etisalat.flous", // etisalat money - EG
            "com.ucare.we", // My WE
            "com.TE.WEWallet" // WE Pay EG
        )
        for (pkg in zeroRatedTelecoms) {
            assertTrue("Expected zero-rated telecom for $pkg", BankingAppRegistry.isZeroRatedTelecom(pkg))
            assertTrue("Expected case-insensitive zero-rated match for $pkg", BankingAppRegistry.isZeroRatedTelecom("  ${pkg.uppercase()}  "))
            assertEquals(
                BankingAppCategory.ZERO_RATED_TELECOM,
                BankingAppRegistry.getCategory(pkg)
            )
        }
    }

    @Test
    fun testNonTelecomAndOtherWalletsRemainBankingCategory() {
        val nonZeroRated = listOf(
            "com.egyptianbanks.instapay",
            "com.cibeg.ddc1.digitalbanking.live",
            "com.emeint.android.mwallet",
            "io.telda.app",
            "com.fawry.myfawry",
            "com.te.mywe",
            "com.orange.eg",
            "com.android.chrome",
            null,
            ""
        )
        for (pkg in nonZeroRated) {
            assertFalse("Expected non-zero-rated for $pkg", BankingAppRegistry.isZeroRatedTelecom(pkg))
            assertEquals(BankingAppCategory.BANKING, BankingAppRegistry.getCategory(pkg))
        }
    }
}
