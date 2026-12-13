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

    @Test
    fun testGetInstalledPureBankingPackages_excludesZeroRatedTelecomAndCachesWithinTtl() {
        BankingAppRegistry.resetForTesting()
        var queryCount = 0
        val installed = setOf(
            "com.egyptianbanks.instapay",
            "com.cibeg.ddc1.digitalbanking.live",
            "com.emeint.android.myservices", // ZERO_RATED_TELECOM -> must be excluded
            "com.android.chrome" // non-banking -> must be excluded
        )
        val pm = object : android.content.pm.PackageManager() {
            override fun getLaunchIntentForPackage(packageName: String): android.content.Intent? {
                queryCount++
                return if (packageName in installed) android.content.Intent() else null
            }
            override fun getPackageInfo(packageName: String, flags: Int) = throw NameNotFoundException()
            override fun getPackageInfo(packageName: String, flags: PackageInfoFlags) = throw NameNotFoundException()
            override fun getPackageInfo(versionedPackage: android.content.pm.VersionedPackage, flags: Int) = throw NameNotFoundException()
            override fun getPackageGids(packageName: String) = throw NameNotFoundException()
            override fun getPackageGids(packageName: String, flags: Int) = throw NameNotFoundException()
            override fun getPackageUid(packageName: String, flags: Int) = throw NameNotFoundException()
            override fun currentToCanonicalPackageNames(packageNames: Array<out String>) = emptyArray<String>()
            override fun canonicalToCurrentPackageNames(packageNames: Array<out String>) = emptyArray<String>()
            override fun getLeanbackLaunchIntentForPackage(packageName: String): android.content.Intent? = null
            override fun getPermissionInfo(permName: String, flags: Int) = throw NameNotFoundException()
            override fun queryPermissionsByGroup(permissionGroup: String?, flags: Int) = emptyList<android.content.pm.PermissionInfo>()
            override fun getPermissionGroupInfo(groupName: String, flags: Int) = throw NameNotFoundException()
            override fun getAllPermissionGroups(flags: Int) = emptyList<android.content.pm.PermissionGroupInfo>()
            override fun getApplicationInfo(packageName: String, flags: Int) = throw NameNotFoundException()
            override fun getActivityInfo(component: android.content.ComponentName, flags: Int) = throw NameNotFoundException()
            override fun getReceiverInfo(component: android.content.ComponentName, flags: Int) = throw NameNotFoundException()
            override fun getServiceInfo(component: android.content.ComponentName, flags: Int) = throw NameNotFoundException()
            override fun getProviderInfo(component: android.content.ComponentName, flags: Int) = throw NameNotFoundException()
            override fun getInstalledPackages(flags: Int) = emptyList<android.content.pm.PackageInfo>()
            override fun getPackagesHoldingPermissions(permissions: Array<out String>, flags: Int) = emptyList<android.content.pm.PackageInfo>()
            override fun checkPermission(permName: String, packageName: String) = PERMISSION_DENIED
            override fun isPermissionRevokedByPolicy(permName: String, packageName: String) = false
            override fun addPermission(info: android.content.pm.PermissionInfo) = false
            override fun addPermissionAsync(info: android.content.pm.PermissionInfo) = false
            override fun removePermission(permName: String) {}
            override fun checkSignatures(packageName1: String, packageName2: String) = SIGNATURE_NO_MATCH
            override fun checkSignatures(uid1: Int, uid2: Int) = SIGNATURE_NO_MATCH
            override fun getPackagesForUid(uid: Int): Array<String>? = null
            override fun getNameForUid(uid: Int): String? = null
            override fun getInstalledApplications(flags: Int) = emptyList<android.content.pm.ApplicationInfo>()
            override fun isInstantApp() = false
            override fun isInstantApp(packageName: String) = false
            override fun getInstantAppCookieMaxBytes() = 0
            override fun getInstantAppCookie() = byteArrayOf()
            override fun clearInstantAppCookie() {}
            override fun updateInstantAppCookie(cookie: ByteArray?) {}
            override fun getSystemSharedLibraryNames(): Array<String>? = null
            override fun getSharedLibraries(flags: Int) = emptyList<android.content.pm.SharedLibraryInfo>()
            override fun getChangedPackages(sequenceNumber: Int): android.content.pm.ChangedPackages? = null
            override fun getSystemAvailableFeatures() = emptyArray<android.content.pm.FeatureInfo>()
            override fun hasSystemFeature(featureName: String) = false
            override fun hasSystemFeature(featureName: String, version: Int) = false
            override fun resolveActivity(intent: android.content.Intent, flags: Int): android.content.pm.ResolveInfo? = null
            override fun queryIntentActivities(intent: android.content.Intent, flags: Int) = emptyList<android.content.pm.ResolveInfo>()
            override fun queryIntentActivityOptions(caller: android.content.ComponentName?, specifics: Array<out android.content.Intent>?, intent: android.content.Intent, flags: Int) = emptyList<android.content.pm.ResolveInfo>()
            override fun queryBroadcastReceivers(intent: android.content.Intent, flags: Int) = emptyList<android.content.pm.ResolveInfo>()
            override fun resolveService(intent: android.content.Intent, flags: Int): android.content.pm.ResolveInfo? = null
            override fun queryIntentServices(intent: android.content.Intent, flags: Int) = emptyList<android.content.pm.ResolveInfo>()
            override fun queryIntentContentProviders(intent: android.content.Intent, flags: Int) = emptyList<android.content.pm.ResolveInfo>()
            override fun resolveContentProvider(authority: String, flags: Int): android.content.pm.ProviderInfo? = null
            override fun queryContentProviders(processName: String?, uid: Int, flags: Int) = emptyList<android.content.pm.ProviderInfo>()
            override fun getInstrumentationInfo(className: android.content.ComponentName, flags: Int) = throw NameNotFoundException()
            override fun queryInstrumentation(targetPackage: String, flags: Int) = emptyList<android.content.pm.InstrumentationInfo>()
            override fun getDrawable(packageName: String, resid: Int, appInfo: android.content.pm.ApplicationInfo?): android.graphics.drawable.Drawable? = null
            override fun getActivityIcon(activityName: android.content.ComponentName) = throw NameNotFoundException()
            override fun getActivityIcon(intent: android.content.Intent) = throw NameNotFoundException()
            override fun getActivityBanner(activityName: android.content.ComponentName): android.graphics.drawable.Drawable? = null
            override fun getActivityBanner(intent: android.content.Intent): android.graphics.drawable.Drawable? = null
            override fun getDefaultActivityIcon() = throw UnsupportedOperationException()
            override fun getApplicationIcon(info: android.content.pm.ApplicationInfo) = throw UnsupportedOperationException()
            override fun getApplicationIcon(packageName: String) = throw NameNotFoundException()
            override fun getApplicationBanner(info: android.content.pm.ApplicationInfo): android.graphics.drawable.Drawable? = null
            override fun getApplicationBanner(packageName: String): android.graphics.drawable.Drawable? = null
            override fun getActivityLogo(activityName: android.content.ComponentName): android.graphics.drawable.Drawable? = null
            override fun getActivityLogo(intent: android.content.Intent): android.graphics.drawable.Drawable? = null
            override fun getApplicationLogo(info: android.content.pm.ApplicationInfo): android.graphics.drawable.Drawable? = null
            override fun getApplicationLogo(packageName: String): android.graphics.drawable.Drawable? = null
            override fun getUserBadgedIcon(drawable: android.graphics.drawable.Drawable, user: android.os.UserHandle) = drawable
            override fun getUserBadgedDrawableForDensity(drawable: android.graphics.drawable.Drawable, user: android.os.UserHandle, badgeLocation: android.graphics.Rect?, badgeDensity: Int) = drawable
            override fun getUserBadgedLabel(label: CharSequence, user: android.os.UserHandle) = label
            override fun getText(packageName: String, resid: Int, appInfo: android.content.pm.ApplicationInfo?): CharSequence? = null
            override fun getXml(packageName: String, resid: Int, appInfo: android.content.pm.ApplicationInfo?): android.content.res.XmlResourceParser? = null
            override fun getApplicationLabel(info: android.content.pm.ApplicationInfo) = ""
            override fun getResourcesForActivity(activityName: android.content.ComponentName) = throw NameNotFoundException()
            override fun getResourcesForApplication(app: android.content.pm.ApplicationInfo) = throw NameNotFoundException()
            override fun getResourcesForApplication(packageName: String) = throw NameNotFoundException()
            override fun verifyPendingInstall(id: Int, verificationCode: Int) {}
            override fun extendVerificationTimeout(id: Int, verificationCodeAtTimeout: Int, millisecondsToDelay: Long) {}
            override fun setInstallerPackageName(targetPackage: String, installerPackageName: String?) {}
            override fun getInstallerPackageName(packageName: String): String? = null
            override fun addPackageToPreferred(packageName: String) {}
            override fun removePackageFromPreferred(packageName: String) {}
            override fun getPreferredPackages(flags: Int) = emptyList<android.content.pm.PackageInfo>()
            override fun addPreferredActivity(filter: android.content.IntentFilter, match: Int, set: Array<out android.content.ComponentName>?, activity: android.content.ComponentName) {}
            override fun clearPackagePreferredActivities(packageName: String) {}
            override fun getPreferredActivities(outFilters: MutableList<android.content.IntentFilter>, outActivities: MutableList<android.content.ComponentName>, packageName: String?) = 0
            override fun setComponentEnabledSetting(componentName: android.content.ComponentName, newState: Int, flags: Int) {}
            override fun getComponentEnabledSetting(componentName: android.content.ComponentName) = COMPONENT_ENABLED_STATE_DEFAULT
            override fun setApplicationEnabledSetting(packageName: String, newState: Int, flags: Int) {}
            override fun getApplicationEnabledSetting(packageName: String) = COMPONENT_ENABLED_STATE_DEFAULT
            override fun isSafeMode() = false
            override fun setApplicationCategoryHint(packageName: String, categoryHint: Int) {}
            override fun getPackageInstaller() = throw UnsupportedOperationException()
            override fun canRequestPackageInstalls() = false
        }
        val context = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageManager(): android.content.pm.PackageManager = pm
        }

        val first = BankingAppRegistry.getInstalledPureBankingPackages(context)
        assertEquals(
            setOf("com.egyptianbanks.instapay", "com.cibeg.ddc1.digitalbanking.live"),
            first
        )
        val countAfterFirst = queryCount
        assertTrue(countAfterFirst > 0)

        // Second call within TTL must hit cache without querying PackageManager again
        val second = BankingAppRegistry.getInstalledPureBankingPackages(context)
        assertEquals(first, second)
        assertEquals(countAfterFirst, queryCount)

        BankingAppRegistry.resetForTesting()
    }
}
