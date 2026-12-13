package com.drmohammed.antiporn.banking

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import timber.log.Timber

enum class BankingAppCategory {
    BANKING,
    ZERO_RATED_TELECOM
}

/**
 * نموذج بيانات يمثل تطبيقاً بنكياً مثبتاً على جهاز المستخدم.
 */
data class InstalledBankingApp(
    val packageName: String,
    val appName: String,
    val icon: Drawable,
    val category: BankingAppCategory = BankingAppCategory.BANKING
)

/**
 * السجل المرجعي المعتمد والحصري لحزم التطبيقات البنكية والمصرفية الموثوقة (Banking App Whitelist Registry).
 * 
 * يمنع حدوث أي ثغرة أمنية أو التفاف عبر تقييد وضع التخفي المؤقت (Banking Cloak)
 * وحصره حصرياً في الحزم المدرجة هنا في الكود (Hardcoded Immutable Set).
 */
object BankingAppRegistry {

    private const val TAG = "AntiPorn_BankingRegistry"
    private const val PURE_BANKING_CACHE_TTL_MS = 10_000L

    @Volatile
    private var cachedPureBankingPackages: Set<String>? = null

    @Volatile
    private var cachedPureBankingAtElapsedMs: Long = 0L

    @androidx.annotation.VisibleForTesting
    fun resetForTesting() {
        cachedPureBankingPackages = null
        cachedPureBankingAtElapsedMs = 0L
    }

    private fun safeElapsedRealtimeMs(): Long {
        return try {
            com.drmohammed.antiporn.core.time.TrustedTimeProvider.elapsedRealtimeProvider()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading elapsedRealtime; falling back to nanoTime")
            System.nanoTime() / 1_000_000L
        }
    }

    /**
     * القائمة البيضاء الثابتة للحزم البنكية والمحافظ الرقمية المعتمدة (مصر والدول العربية).
     * ملاحظة: يُحفظ نص الحزمة بحالة الأحرف الأصلية (Exact Case) لضمان التوافق مع PackageManager و BankingCloakManager.
     */
    val ALLOWED_BANKING_PACKAGES: Set<String> = setOf(
        // 1. شبكة المدفوعات اللحظية المصرية (IPN)
        "com.egyptianbanks.instapay", // InstaPay Egypt

        // 2. البنوك المصرية الحكومية والخاصة (معرفات Google Play الموثّقة + المعرفات السابقة للتوافق العكسي)
        // National Bank of Egypt (NBE)
        "com.ofss.obdx.and.nbe.com.eg", // NBE Mobile (verified Play Store ID)
        "eg.com.nbe.ebc.hce.prod", // NBE Tap & Pay (verified Play Store ID)
        "com.nbe.mobile", // National Bank of Egypt - legacy alias
        "com.nbe.alahly", // National Bank of Egypt - legacy alias
        "com.nbe.mobilebanking", // National Bank of Egypt - legacy alias

        // Banque Misr
        "com.BanqueMisr.MobileBanking", // BM Online (verified Play Store ID)
        "com.banquemisr.bmtonline", // Banque Misr - legacy alias
        "com.banquemisr.bmonline", // Banque Misr - legacy alias

        // CIB
        "com.cibeg.ddc1.digitalbanking.live", // CIB Mobile Banking App (verified Play Store ID)
        "com.emcrey.cibpay", // CIB Pay / Smart Wallet (verified Play Store ID)
        "com.cib.mobilebanking", // CIB - legacy alias
        "com.cib.cibpay", // CIB Pay - legacy alias
        "com.cib.cibmobilebanking", // CIB - legacy alias
        "com.cibeg.cib", // CIB - legacy alias

        // QNB Egypt
        "eg.com.qnb.eazymobile", // QNB Egypt Mobile Banking (verified Play Store ID)
        "com.vipera.ts.starter.QNB", // QNB Mobile (verified Play Store ID)
        "com.qnbalahli.bebasata", // QNB bebasata (verified Play Store ID)
        "com.qnb.qnbegypt", // QNB Egypt - legacy alias
        "com.qnb.alahli", // QNB AlAhli - legacy alias
        "com.qnb.egypt", // QNB Egypt - legacy alias
        "com.qnb.bebasata", // QNB bebasata - legacy alias

        // ALEXBANK
        "hr.asseco.android.intesa.isbd.mbanking.alex", // ALEXBANK Mobile Banking (verified Play Store ID)
        "com.alexbank.mobilebanking", // AlexBank - legacy alias
        "com.intesasanpaolo.alexbank", // AlexBank - legacy alias

        // Banque du Caire
        "com.bdc.eg.mobile", // BDC Digital Banking (verified Play Store ID)
        "com.bdc.mobilebanking", // Banque du Caire - legacy alias

        // ADIB Egypt
        "com.ADIBEgyptPhone", // ADIB Egypt Mobile Banking (verified Play Store ID)
        "com.adib.egypt", // ADIB Egypt - legacy alias
        "com.adibegypt.mobile", // ADIB Egypt - legacy alias

        // Faisal Islamic Bank of Egypt
        "com.fibe.mobile", // FIBE ONLINE (verified Play Store ID)
        "com.faisal.fibe", // Faisal - legacy alias
        "com.faisalbank.mobilebanking", // Faisal - legacy alias

        // Emirates NBD Egypt
        "enbd.mobilebanking.egyptmobile", // Emirates NBD Egypt (verified Play Store ID)
        "com.emiratesnbd.egypt", // Emirates NBD Egypt - legacy alias
        "com.enbd.egypt", // Emirates NBD Egypt - legacy alias

        // Credit Agricole Egypt
        "com.CA.Push", // banki Mobile (verified Play Store ID)
        "com.ca.egypt.mobile", // Credit Agricole Egypt - legacy alias
        "com.cae.mobilebanking", // Credit Agricole Egypt - legacy alias

        // AAIB & AIB
        "eg.com.aib.mobilebanking", // AIB Mobile App (verified Play Store ID)
        "com.aaib.mobilebanking", // AAIB Mobile Banking - legacy alias
        "com.aaib.mobile", // AAIB - legacy alias

        // HSBC Egypt
        "com.htsu.hsbcpersonalbanking", // HSBC EG (verified Play Store ID)
        "com.hsbc.hbegmobile", // HSBC Egypt - legacy alias
        "com.hsbc.hsbcegypt", // HSBC Egypt - legacy alias

        // ABK Egypt
        "com.live.abke.direct", // ABK-Egypt (verified Play Store ID)
        "com.abk.egypt", // ABK Egypt - legacy alias

        // Suez Canal Bank (SCB)
        "com.SCP.Not", // SCB Mobile (verified Play Store ID)
        "com.scb.mobilebanking", // SCB - legacy alias
        "com.scbank.mobile", // SCB - legacy alias

        // Housing and Development Bank (HDB)
        "com.hdb.mobilebanking", // HDB Mobile Banking (verified Play Store ID)
        "com.hdbegy.mobilebanking", // HDB - legacy alias

        // EGBANK
        "com.egbank.mobile.banking", // EGBANK Mobile Banking (verified Play Store ID)
        "com.egbank.mobilebanking", // EGBank - legacy alias
        "com.egbank.mobile", // EGBank - legacy alias

        // SAIB Bank
        "com.mbanking.saib", // saib Mobile Banking (verified Play Store ID)
        "com.saib.mobile.retail", // SAIB Mobile (verified Play Store ID)
        "com.saib.mobilebanking", // SAIB - legacy alias

        // Attijariwafa Bank Egypt
        "adria.com.awb.egypt.entreprises", // Attijari Mobile Egypt (verified Play Store ID)
        "com.attijariwafa.egypt", // Attijariwafa Egypt - legacy alias
        "com.attijariwafabank.egypt", // Attijariwafa Egypt - legacy alias

        // Al Baraka Bank Egypt
        "com.albarakaeg.retNew", // alBaraka Bank Egypt Mobile (verified Play Store ID)
        "com.albaraka.egypt.mobile", // Al Baraka Egypt - legacy alias
        "com.albaraka.egypt", // Al Baraka Egypt - legacy alias

        // FABMISR
        "com.bankaudi.eg", // FABMISR Mobile (verified Play Store ID)
        "com.fabmisr.mobile", // FABMISR - legacy alias

        // Mashreq Egypt
        "com.vipera.ts.starter.MashreqEG", // Mashreq Egypt (verified Play Store ID)
        "com.mashreq.egypt.mb", // Mashreq Egypt - legacy alias

        // Arab Bank Egypt
        "com.arabbank.arabimobilev2", // Arabi-Mobile (verified Play Store ID)
        "com.arabbank.arabilifegp", // Arab Bank - legacy alias

        // NBK Egypt
        "com.nbk.mobilegateway.egy", // NBK Egypt Mobile Banking (verified Play Store ID)
        "com.nbk.egypt", // NBK Egypt - legacy alias

        // EBank (Export Development Bank of Egypt)
        "com.ebe.mobilebanking", // EBank Mobile Banking (verified Play Store ID)
        "com.ebank.mobilebanking", // EBank - legacy alias

        // Bank NXT (formerly aiBANK)
        "com.aiBank.RetailMobile", // Bank NXT Mobile (verified Play Store ID)
        "com.banknxt.mobile", // Bank NXT - legacy alias

        // ADCB Egypt
        "com.adcb.mobileapp", // ADCB-Egypt Mobile (verified Play Store ID)
        "com.adcb.nexgen", // ADCB (verified Play Store ID)
        "com.adcb.egypt.mobile", // ADCB Egypt - legacy alias

        // MIDBANK
        "com.midbank.internetbanking", // MIDBANK Mobile Banking (verified Play Store ID)
        "com.midbank.mobilebanking", // MIDBANK - legacy alias

        // The United Bank
        "eg.intercom.banknet.tub", // UB Mobile Banking (verified Play Store ID)
        "com.ubc.mobilebanking", // The United Bank - legacy alias

        // 3. المحافظ البنكية ومحافظ الاتصالات والبريد المصري وشركات التقنية المالية (FinTech)
        // Telecom Apps & Mobile Wallets (Egypt)
        "com.emeint.android.myservices", // Ana Vodafone / Vodafone Cash (verified Play Store ID)
        "com.orange.mobinilandme", // Orange Max it - Egypt / Orange Cash (verified Play Store ID)
        "com.orange.eg.money", // Orange Cash Egypt (standalone legacy app)
        "io.paysky.orange", // Orange Cash Merchant (verified Play Store ID)
        "com.orange.eg.smarthub", // Orange Max it - legacy alias
        "com.orange.eg", // My Orange - legacy alias
        "com.orange.orangecash", // Orange Cash - legacy alias
        "com.etisalat", // My etisalat / My e& (verified Play Store ID)
        "com.etisalat.flous", // etisalat money - EG (verified Play Store ID)
        "com.its.android.myetisalat", // My Etisalat - legacy alias
        "com.ucare.we", // My WE (verified Play Store ID)
        "com.TE.WEWallet", // WE Pay EG (verified Play Store ID)
        "com.te.mywe", // My WE - legacy alias

        // Bank Wallets
        "com.emeint.android.mwallet", // NBE-PhoneCash (verified Play Store ID)
        "com.nbe.phonecash", // NBE PhoneCash - legacy alias
        "com.nbe.tapandpay", // NBE Tap & Pay - legacy alias
        "com.emeint.android.mwallet.bm", // BM Wallet (verified Play Store ID)
        "com.banquemisr.wallet", // BM Wallet - legacy alias
        "paymob.bdc.qahera", // Qahera Cash (verified Play Store ID)
        "com.BDC.QaheraCash", // Qahera Cash - legacy alias
        "com.emeint.android.mwallet.qnb", // QNB Egypt E-Wallet (verified Play Store ID)
        "com.fibe.wallet", // Faisal Cash (verified Play Store ID)
        "paymob.com.abkwallet", // ABK Wallet (verified Play Store ID)
        "paymob.saib.cashati", // saib wallet (verified Play Store ID)
        "com.ebe.wallet", // Gebe - EBank Wallet (verified Play Store ID)
        "com.emeint.android.mwallet.tub", // UB Digital Wallet (verified Play Store ID)
        "com.emeint.android.mwallet.smartwallet", // CIB Smart Wallet - legacy alias
        "com.fabmisr.cash2go", // FABMISR Cash2Go - legacy alias

        // Egypt Post & FinTech
        "io.paysky.yalla", // Yalla Super App - Egypt Post (verified Play Store ID)
        "com.paysky.yalla", // Yalla Super App - legacy alias
        "com.egyptpost.easypay", // Easy Pay - Egypt Post (verified Play Store ID)
        "com.efinance.easypay", // EasyPay - legacy alias
        "com.fawry.myfawry", // myFawry (verified Play Store ID)
        "io.telda.app", // Telda Egypt (verified Play Store ID)
        "com.telda.app", // Telda - legacy alias
        "com.klivvr.consumer", // Klivvr (verified Play Store ID)
        "com.klivvr.app", // Klivvr - legacy alias
        "com.axismarkets.thndr", // Thndr Investment (verified Play Store ID)
        "com.thndr.app", // Thndr - legacy alias
        "com.efgh.customer", // Valu (verified Play Store ID)
        "com.amansuperapp", // AMAN (verified Play Store ID)
        "com.nexta.nexta", // Nexta (verified Play Store ID)

        // 4. كبرى المصارف العربية والخليجية
        "com.alrajhiretailapp", // alrajhi bank (verified Play Store ID)
        "com.alrajhibank", // Al Rajhi Bank - legacy alias
        "com.alrajhicapital", // alrajhi capital (verified Play Store ID)
        "com.snb.alahlimobile", // SNB Mobile (verified Play Store ID)
        "com.alahli.mobile.banking", // SNB Mobile - legacy alias
        "com.riyadbank.digitalmobile", // Riyad Bank App (verified Play Store ID)
        "com.riyadbank.mobile", // Riyad Bank - legacy alias
        "com.alinma.retail.mobile.v4", // Alinma App (verified Play Store ID)
        "com.alinma.mobile", // Alinma Bank - legacy alias
        "sa.com.stcbank" // STC Bank (verified Play Store ID)
    )

    /**
     * مجموعة الحزم المعتمدة بأحرف صغيرة للتحقق السريع (O(1)) دون التأثر بحالة الأحرف.
     */
    private val ALLOWED_PACKAGES_LOWERCASE: Set<String> =
        ALLOWED_BANKING_PACKAGES.map { it.lowercase() }.toSet()

    /**
     * Telecom operator packages eligible for temporary Local DNS VPN per-app bypass
     * so they can open via carrier zero-rating without internet or balance.
     */
    val ZERO_RATED_TELECOM_PACKAGES: Set<String> = setOf(
        "com.emeint.android.myservices", // Ana Vodafone (Vodafone Cash)
        "com.orange.mobinilandme", // Orange Max it - Egypt (Orange Cash)
        "com.orange.eg.money", // Orange Cash Egypt (standalone legacy app)
        "io.paysky.orange", // Orange Cash Merchant
        "com.etisalat", // My etisalat / My e& (e& Egypt)
        "com.etisalat.flous", // etisalat money - EG (Etisalat Cash)
        "com.ucare.we", // My WE (Telecom Egypt)
        "com.TE.WEWallet" // WE Pay EG (Telecom Egypt Wallet)
    )

    private val ZERO_RATED_TELECOM_LOWERCASE: Set<String> =
        ZERO_RATED_TELECOM_PACKAGES.map { it.lowercase() }.toSet()

    fun isZeroRatedTelecom(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName.trim().lowercase() in ZERO_RATED_TELECOM_LOWERCASE
    }

    fun getCategory(packageName: String?): BankingAppCategory {
        return if (isZeroRatedTelecom(packageName)) {
            BankingAppCategory.ZERO_RATED_TELECOM
        } else {
            BankingAppCategory.BANKING
        }
    }

    /**
     * التحقق مما إذا كانت الحزمة تنتمي للقائمة المرجعية المعتمدة.
     */
    fun isAllowed(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName.trim().lowercase() in ALLOWED_PACKAGES_LOWERCASE
    }

    /**
     * Returns installed packages from [ALLOWED_BANKING_PACKAGES] whose category is
     * [BankingAppCategory.BANKING] (excluding [BankingAppCategory.ZERO_RATED_TELECOM]),
     * without loading app labels or icons. Cached for a short TTL.
     */
    @Synchronized
    fun getInstalledPureBankingPackages(context: Context): Set<String> {
        val nowMs = safeElapsedRealtimeMs()
        val cached = cachedPureBankingPackages
        if (cached != null && nowMs - cachedPureBankingAtElapsedMs in 0 until PURE_BANKING_CACHE_TTL_MS) {
            return cached
        }

        val appContext = context.applicationContext ?: context
        val pm = try {
            appContext.packageManager
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Unable to access PackageManager for pure banking query")
            null
        } ?: return emptySet()

        val result = LinkedHashSet<String>()
        var hadTransientError = false
        for (pkg in ALLOWED_BANKING_PACKAGES) {
            if (getCategory(pkg) != BankingAppCategory.BANKING) continue
            try {
                if (pm.getLaunchIntentForPackage(pkg) != null) {
                    result.add(pkg)
                }
            } catch (e: PackageManager.NameNotFoundException) {
                // Not installed on this device, skip silently
            } catch (e: Exception) {
                hadTransientError = true
                Timber.tag(TAG).w(e, "Error querying launch intent for pure banking package: $pkg")
            }
        }
        val immutableResult = result.toSet()
        if (!hadTransientError || immutableResult.isNotEmpty()) {
            cachedPureBankingPackages = immutableResult
            cachedPureBankingAtElapsedMs = nowMs
        }
        return immutableResult
    }

    /**
     * استخراج قائمة التطبيقات البنكية المثبتة فعلياً على جهاز المستخدم والمطابقة للقائمة المرجعية.
     */
    fun getInstalledBankingApps(context: Context): List<InstalledBankingApp> {
        val appContext = context.applicationContext ?: context
        val pm = appContext.packageManager ?: return emptyList()
        val installedApps = mutableListOf<InstalledBankingApp>()

        for (pkg in ALLOWED_BANKING_PACKAGES) {
            try {
                val launchIntent: Intent? = pm.getLaunchIntentForPackage(pkg)
                if (launchIntent != null) {
                    val appInfo = pm.getApplicationInfo(pkg, 0)
                    val appName = pm.getApplicationLabel(appInfo)?.toString() ?: pkg
                    val icon: Drawable = pm.getApplicationIcon(appInfo)
                    installedApps.add(
                        InstalledBankingApp(
                            packageName = pkg,
                            appName = appName,
                            icon = icon,
                            category = getCategory(pkg)
                        )
                    )
                }
            } catch (e: PackageManager.NameNotFoundException) {
                // Not installed on this device, skip silently
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error querying package info for banking package: $pkg")
            }
        }

        // ترتيب القائمة: إنستاباي في المقدمة، ثم ترتيب أبجدي لباقي البنوك
        return installedApps.sortedWith(
            compareBy<InstalledBankingApp> { it.packageName != BankingCloakManager.INSTAPAY_PACKAGE }
                .thenBy { it.appName }
        )
    }
}
