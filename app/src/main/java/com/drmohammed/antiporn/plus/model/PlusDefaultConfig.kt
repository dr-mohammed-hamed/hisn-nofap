package com.drmohammed.antiporn.plus.model

internal object PlusDefaultConfig {
    fun build(): PlusConfig = PlusConfig(
        schemaVersion = 4,
        updatedAtMs = 0L,
        plans = listOf(
            PlusPlan(
                id = "quarterly_150",
                durationDays = 90,
                priceEgp = 150,
                monthlyEquivalentEgp = 50,
                isDefault = true,
                enabled = true,
                titleAr = "باقة 3 شهور (الأساسية)",
                titleEn = "3-Month Plan (Primary)",
                subtitleAr = "150 ج.م كل 3 شهور • تفتح جميع مزايا حِصْن بلس",
                subtitleEn = "150 EGP every 3 months • Unlocks all Hisn Plus features",
                badgeAr = "أقل من 2 جنيه في اليوم",
                badgeEn = "Less than 2 EGP/day"
            ),
            PlusPlan(
                id = "monthly_60",
                durationDays = 30,
                priceEgp = 60,
                monthlyEquivalentEgp = 60,
                isDefault = false,
                enabled = true,
                titleAr = "باقة شهر واحد",
                titleEn = "1-Month Plan",
                subtitleAr = "60 ج.م لمدة 30 يوماً",
                subtitleEn = "60 EGP for 30 days"
            ),
            PlusPlan(
                id = PlusPlan.PARTNER_500_ID,
                durationDays = 365,
                priceEgp = 500,
                monthlyEquivalentEgp = 42,
                isDefault = false,
                enabled = true,
                titleAr = "الباقة السنوية (500 ج.م)",
                titleEn = "Annual Plan (500 EGP)",
                subtitleAr = "اشتراك حِصْن بلس لمدة سنة كاملة (365 يوماً) بجميع المزايا",
                subtitleEn = "Full Hisn Plus subscription for 1 full year (365 days)",
                badgeAr = "سنة كاملة",
                badgeEn = "1 Full Year"
            ),
            PlusPlan(
                id = PlusPlan.PARTNER_1000_ID,
                durationDays = 365,
                priceEgp = 1000,
                monthlyEquivalentEgp = 84,
                isDefault = false,
                enabled = true,
                titleAr = "حزمة الراعي (1000 ج.م)",
                titleEn = "Patron Bundle (1000 EGP)",
                subtitleAr = "اشتراك سنة كاملة لك + كود قسيمة إهداء سنة كاملة (GIFT) لصديق",
                subtitleEn = "1 full year for you + 1-year gift license code (GIFT) for a friend",
                badgeAr = "سنة + قسيمة سنة",
                badgeEn = "1 Year + 1-Year Gift"
            )
        ),
        transparencyMeter = PlusTransparencyMeter(
            enabled = true,
            monthLabelAr = "الشهر الحالي",
            monthLabelEn = "Current Month",
            coveragePercent = 0,
            activeSupportersCount = 0,
            noteAr = "اشتراكات حِصْن بلس تغطي تكاليف الخوادم والذكاء الاصطناعي وتطوير التطبيق ليبقى الإصدار الأساسي مجانياً للجميع.",
            noteEn = "Hisn Plus subscriptions fund servers, AI infrastructure, and development so core protection stays free for everyone."
        ),
        channels = listOf(
            PlusPaymentChannel(
                id = "instapay_eg",
                type = PlusChannelType.INSTAPAY,
                enabled = true,
                titleAr = "إنستاباي (InstaPay)",
                titleEn = "InstaPay",
                displayValue = PlusConfig.DEFAULT_INSTAPAY_HANDLE,
                actionUrl = PlusConfig.DEFAULT_INSTAPAY_URL,
                targetPackage = PlusConfig.INSTAPAY_PACKAGE,
                requiresBankingCloak = true,
                instructionsAr = "اضغط لفتح إنستاباي والتحويل إلى العنوان أعلاه، ثم أدخل اسم المرسل أو آخر 4 أرقام لتأكيد التفعيل.",
                instructionsEn = "Tap to open InstaPay and transfer to the handle above, then enter the sender name or last 4 digits."
            ),
            PlusPaymentChannel(
                id = "kofi_intl",
                type = PlusChannelType.OTHER,
                enabled = true,
                titleAr = "خارج مصر — بطاقة بنكية / PayPal (Ko-fi)",
                titleEn = "International — Card / PayPal (Ko-fi)",
                displayValue = "ko-fi.com/dr_mohammed_hamed",
                actionUrl = PlusConfig.DEFAULT_KOFI_URL,
                targetPackage = null,
                requiresBankingCloak = false,
                instructionsAr = "لمن خارج مصر: افتح صفحة Ko-fi واشترِ باقة حِصْن بلس المناسبة (\$5 لـ 3 شهور أو \$15 لسنة)، ثم أدخل الاسم أو الإيميل المستخدم في الدفع لتأكيد التفعيل.",
                instructionsEn = "Outside Egypt: open Ko-fi and purchase a Hisn Plus pass (\$5 / 3 months or \$15 / year), then enter the payer name or email to confirm activation."
            )
        ),
        giftVaultEnabled = true,
        supportTelegramUrl = PlusConfig.DEFAULT_SUPPORT_TELEGRAM_URL
    )
}
