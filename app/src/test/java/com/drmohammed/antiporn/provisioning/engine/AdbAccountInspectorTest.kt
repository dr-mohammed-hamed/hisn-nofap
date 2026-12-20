package com.drmohammed.antiporn.provisioning.engine

import android.util.AttributeSet
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.xmlpull.v1.XmlPullParser
import timber.log.Timber
import java.io.InputStream
import java.io.Reader
import java.util.Locale

class AdbAccountInspectorTest {

    private lateinit var context: FakeProvisioningContext
    private val capturedLogs = mutableListOf<String>()
    private val testTree = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            capturedLogs += "${tag.orEmpty()}: $message ${t?.message.orEmpty()}"
        }
    }

    @Before
    fun setUp() {
        context = FakeProvisioningContext()
        capturedLogs.clear()
        Timber.plant(testTree)
    }

    @After
    fun tearDown() {
        BlackBoxRecorder.awaitPendingWritesBlocking()
        Timber.uproot(testTree)
        capturedLogs.clear()
    }

    private fun shellOk(stdout: String = "", stderr: String = ""): ShellResult =
        ShellResult(stdout.toByteArray(), stderr.toByteArray(), 0)

    private fun shellFail(stdout: String = "", stderr: String = "", exitCode: Int = 1): ShellResult =
        ShellResult(stdout.toByteArray(), stderr.toByteArray(), exitCode)

    @Test
    fun parseCheckinOutput_handlesFlatUser0MultiUserZeroCountsAndMalformedLines() {
        val flatOutput = """
            com.google,2
            com.osp.app.signin,0
            com.whatsapp,1
            com.google,1
            malformed_line_without_comma
            com.bad,notanumber
            com.extra,1,2
            
        """.trimIndent()

        val flatUser0 = AdbAccountInspector.parseCheckinOutput(flatOutput, userId = 0)
        assertEquals(mapOf("com.google" to 3, "com.whatsapp" to 1), flatUser0)
        assertFalse(flatUser0.containsKey("com.osp.app.signin"))
        assertTrue(AdbAccountInspector.parseCheckinOutput(flatOutput, userId = 150).isEmpty())
        assertTrue(AdbAccountInspector.parseCheckinOutput("   \n  ", userId = 0).isEmpty())

        val multiUserOutput = """
            UserInfo{0:Owner:4c13}
              com.google,1
              com.osp.app.signin,1
              com.zero,0
            UserInfo{150:Secure Folder:10061030}
              com.samsung.knox,2
              com.whatsapp,1
              bad_line
        """.trimIndent()

        val user0Counts = AdbAccountInspector.parseCheckinOutput(multiUserOutput, userId = 0)
        assertEquals(mapOf("com.google" to 1, "com.osp.app.signin" to 1), user0Counts)

        val user150Counts = AdbAccountInspector.parseCheckinOutput(multiUserOutput, userId = 150)
        assertEquals(mapOf("com.samsung.knox" to 2, "com.whatsapp" to 1), user150Counts)

        assertTrue(AdbAccountInspector.parseCheckinOutput(multiUserOutput, userId = 10).isEmpty())
    }

    @Test
    fun parseRegisteredServicesMap_resolvesInlineMultilineStopsAtNextAuthAndRejectsInvalidPackages() {
        val dumpsysServices = """
            RegisteredServicesCache: 5 services
              ServiceInfo: AuthenticatorDescription {type=com.google}, ComponentInfo{com.google.android.gms/.auth.AccountService}, uid 10123
              ServiceInfo: AuthenticatorDescription {type=com.custom.multiline, labelRes=123}
                component=ComponentInfo{com.vendor.auth/.SyncService}
                uid 10200
              ServiceInfo: AuthenticatorDescription {type=com.custom.pkgattr}
                other=ignored
                packageName=com.vendor.pkgattr
              ServiceInfo: AuthenticatorDescription {type=com.orphaned}
              ServiceInfo: AuthenticatorDescription {type=com.next.entry}, ComponentInfo{com.next.pkg/.Auth}
              ServiceInfo: AuthenticatorDescription {type=com.bad.single}, ComponentInfo{singleword/.Auth}
              ServiceInfo: AuthenticatorDescription {type=com.bad.double}, packageName=com..double
              ServiceInfo: AuthenticatorDescription {type=com.too.far}
                line1
                line2
                line3
                packageName=com.too.far.pkg
        """.trimIndent()

        val resolved = AdbAccountInspector.parseRegisteredServicesMap(dumpsysServices)
        assertEquals("com.google.android.gms", resolved["com.google"])
        assertEquals("com.vendor.auth", resolved["com.custom.multiline"])
        assertEquals("com.vendor.pkgattr", resolved["com.custom.pkgattr"])
        assertEquals("com.next.pkg", resolved["com.next.entry"])
        assertFalse("Orphaned authenticator must not steal next authenticator's package", resolved.containsKey("com.orphaned"))
        assertFalse("Single-segment package name must be rejected", resolved.containsKey("com.bad.single"))
        assertFalse("Double-dot package name must be rejected", resolved.containsKey("com.bad.double"))
        assertFalse("Package beyond 3-line lookahead window must not attach", resolved.containsKey("com.too.far"))
    }

    @Test
    fun parseDumpsysAccountSummary_handlesZeroRedactedRelaxedNoSpaceAndMultiUser() {
        val zeroSummary = AdbAccountInspector.parseDumpsysAccountSummary(
            """
            User UserInfo{0:Owner:4c13}:
              Accounts: 0
            """.trimIndent(),
            userId = 0
        )
        assertEquals(0, zeroSummary.accountsHeaderCount)
        assertTrue(zeroSummary.accountTypes.isEmpty())
        assertFalse(zeroSummary.hasAnyAccountLine)

        val redactedSummary = AdbAccountInspector.parseDumpsysAccountSummary(
            """
            User UserInfo{0:Owner:4c13}:
              Accounts: 2
              RegisteredServicesCache: 10 services
            """.trimIndent(),
            userId = 0
        )
        assertEquals(2, redactedSummary.accountsHeaderCount)
        assertTrue(redactedSummary.accountTypes.isEmpty())
        assertFalse(redactedSummary.hasAnyAccountLine)

        val relaxedSummary = AdbAccountInspector.parseDumpsysAccountSummary(
            """
            User UserInfo{0:Owner:4c13}:
              Accounts: 2
                Account{name=user@gmail.com, type=com.google}
                Account{name=user, type=com.whatsapp}
            User UserInfo{150:Secure Folder:10061030}:
              Accounts: 1
                Account{name=knox, type=com.osp.app.signin}
            """.trimIndent(),
            userId = 0
        )
        assertEquals(2, relaxedSummary.accountsHeaderCount)
        assertTrue(relaxedSummary.hasAnyAccountLine)
        assertEquals(setOf("com.google", "com.whatsapp"), relaxedSummary.accountTypes)
        assertEquals(mapOf("com.google" to 1, "com.whatsapp" to 1), relaxedSummary.accountCountsByType)
    }

    @Test
    fun inspectAccountsWithShell_samsungAndroid11RedactedDumpsysWithCheckinDetectsGoogleGsfAndSamsung() = runBlocking {
        val report = AdbAccountInspector.inspectAccountsWithShell(
            context = context,
            userId = 0,
            shellExecutor = { cmd ->
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk("com.google,1\ncom.osp.app.signin,1\n")
                    "dumpsys account" -> shellOk(
                        """
                        User UserInfo{0:Owner:c13}:
                          Accounts: 2
                        """.trimIndent()
                    )
                    else -> error("Unexpected command: $cmd")
                }
            }
        )

        assertEquals(AccountAuditStatus.ACCOUNTS_DETECTED, report.status)
        assertTrue(report.hasAnyAccountEvidence)
        assertEquals(listOf("com.google", "com.osp.app.signin"), report.accountTypes)
        assertTrue(report.targetPackages.contains("com.google.android.gms"))
        assertTrue(report.targetPackages.contains("com.google.android.gsf"))
        assertTrue(report.targetPackages.contains("com.osp.app.signin"))
    }

    @Test
    fun inspectAccountsWithShell_verifiedZeroRequiresBothCleanCheckinAndAccountsZero() = runBlocking {
        val report = AdbAccountInspector.inspectAccountsWithShell(
            context = context,
            userId = 0,
            shellExecutor = { cmd ->
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk("")
                    "dumpsys account" -> shellOk(
                        """
                        User UserInfo{0:Owner:4c13}:
                          Accounts: 0
                        """.trimIndent()
                    )
                    else -> error("Unexpected command: $cmd")
                }
            }
        )

        assertEquals(AccountAuditStatus.VERIFIED_ZERO, report.status)
        assertFalse(report.hasAnyAccountEvidence)
        assertTrue(report.accountTypes.isEmpty())
        assertTrue(report.targetPackages.isEmpty())
    }

    @Test
    fun inspectAccountsWithShell_mixedCheckinFailureWithAccountsZero_neverReturnsVerifiedZero() = runBlocking {
        val report = AdbAccountInspector.inspectAccountsWithShell(
            context = context,
            userId = 0,
            shellExecutor = { cmd ->
                when (cmd) {
                    "dumpsys account --checkin" -> shellFail("", "Permission Denial: can't dump checkin")
                    "dumpsys account" -> shellOk("User UserInfo{0:Owner:4c13}:\n  Accounts: 0")
                    else -> error("Unexpected command: $cmd")
                }
            },
            recordAudit = false
        )

        assertEquals(AccountAuditStatus.UNKNOWN_OR_REDACTED, report.status)
        assertTrue(report.targetPackages.contains("com.google.android.gms"))
        assertTrue(report.targetPackages.contains("com.whatsapp"))
    }

    @Test
    fun inspectAccountsWithShell_redactedAccountsHeaderWithEmptyCheckin_resolvesSafeFallbacks() = runBlocking {
        val report = AdbAccountInspector.inspectAccountsWithShell(
            context = context,
            userId = 0,
            shellExecutor = { cmd ->
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk("")
                    "dumpsys account" -> shellOk("User UserInfo{0:Owner:4c13}:\n  Accounts: 2\n  RegisteredServicesCache: 8 services")
                    else -> error("Unexpected command: $cmd")
                }
            },
            recordAudit = false
        )

        assertEquals(AccountAuditStatus.ACCOUNTS_DETECTED, report.status)
        assertTrue(report.hasAnyAccountEvidence)
        assertTrue(report.targetPackages.contains("com.google.android.gms"))
        assertTrue(report.targetPackages.contains("com.google.android.gsf"))
        assertTrue(report.targetPackages.contains("com.whatsapp"))
        assertTrue(report.targetPackages.contains("org.telegram.messenger"))
    }

    @Test
    fun inspectAccountsWithShell_resolvesCustomTypesViaLocalAndShellAuthenticatorMaps() = runBlocking {
        val report = AdbAccountInspector.inspectAccountsWithShell(
            context = context,
            userId = 0,
            shellExecutor = { cmd ->
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk("com.custom.local,1\ncom.custom.shell,1")
                    "dumpsys account" -> shellOk(
                        """
                        Accounts: 2
                        RegisteredServicesCache: 1 services
                          ServiceInfo: AuthenticatorDescription {type=com.custom.shell}, ComponentInfo{com.vendor.shellauth/.Service}, uid 10100
                        """.trimIndent()
                    )
                    else -> error("Unexpected command: $cmd")
                }
            },
            localAuthenticatorMap = mapOf("com.custom.local" to "com.vendor.localauth"),
            recordAudit = false
        )

        assertEquals(AccountAuditStatus.ACCOUNTS_DETECTED, report.status)
        assertTrue(report.targetPackages.contains("com.vendor.localauth"))
        assertTrue(report.targetPackages.contains("com.vendor.shellauth"))
    }

    @Test
    fun inspectAccountsWithShell_redactedOrBlankDumpsysNeverReturnsVerifiedZeroAndSuppliesSafeFallbacks() = runBlocking {
        val payloads = listOf(
            shellOk("") to shellOk(""),
            shellOk("") to shellOk("RegisteredServicesCache: 12 services"),
            shellFail("", "Permission Denial: can't dump AccountManager") to shellFail("", "SecurityException: denied")
        )

        for ((checkinRes, dumpsysRes) in payloads) {
            val report = AdbAccountInspector.inspectAccountsWithShell(
                context = context,
                userId = 0,
                shellExecutor = { cmd ->
                    when (cmd) {
                        "dumpsys account --checkin" -> checkinRes
                        "dumpsys account" -> dumpsysRes
                        else -> error("Unexpected command: $cmd")
                    }
                }
            )
            assertEquals(AccountAuditStatus.UNKNOWN_OR_REDACTED, report.status)
            assertTrue(report.targetPackages.contains("com.google.android.gms"))
            assertTrue(report.targetPackages.contains("com.google.android.gsf"))
            assertTrue(report.targetPackages.contains("com.whatsapp"))
            assertTrue(report.targetPackages.contains("org.telegram.messenger"))
        }
    }

    @Test
    fun inspectAccountsWithShell_multiOemAndMessagingCoverage() = runBlocking {
        val expectedMappings = listOf(
            "com.xiaomi" to listOf("com.xiaomi.account"),
            "com.heytap.usercenter" to listOf("com.heytap.usercenter"),
            "com.oplus.account" to listOf("com.oplus.account"),
            "com.oneplus.account" to listOf("com.oneplus.account"),
            "com.huawei.hwid" to listOf("com.huawei.hwid"),
            "com.hihonor.id" to listOf("com.hihonor.id"),
            "com.bbk.account" to listOf("com.bbk.account"),
            "com.transsion.account" to listOf("com.transsion.account"),
            "com.whatsapp" to listOf("com.whatsapp"),
            "org.telegram.messenger" to listOf("org.telegram.messenger"),
            "com.microsoft.office.outlook" to listOf("com.microsoft.office.outlook")
        )

        for ((accountType, expectedPackages) in expectedMappings) {
            val report = AdbAccountInspector.inspectAccountsWithShell(
                context = context,
                userId = 0,
                shellExecutor = { cmd ->
                    when (cmd) {
                        "dumpsys account --checkin" -> shellOk("$accountType,1")
                        "dumpsys account" -> shellOk("Accounts: 1")
                        else -> error("Unexpected command: $cmd")
                    }
                },
                recordAudit = false
            )
            assertEquals("Expected ACCOUNTS_DETECTED for $accountType", AccountAuditStatus.ACCOUNTS_DETECTED, report.status)
            for (pkg in expectedPackages) {
                assertTrue("Expected $pkg for account type $accountType, got ${report.targetPackages}", pkg in report.targetPackages)
            }
        }
    }

    @Test
    fun inspectAccountsWithShell_zeroPiiInvariantExcludesEmailsAndUsernamesFromReportAndLogs() = runBlocking {
        val piiEmail = "secret_user@gmail.com"
        val piiPhone = "private_phone_999"

        val report = AdbAccountInspector.inspectAccountsWithShell(
            context = context,
            userId = 0,
            shellExecutor = { cmd ->
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk("com.google,1\ncom.whatsapp,1")
                    "dumpsys account" -> shellOk(
                        """
                        User UserInfo{0:Owner:4c13}:
                          Accounts: 2
                            Account {name=$piiEmail, type=com.google}
                            Account {name=$piiPhone, type=com.whatsapp}
                        """.trimIndent()
                    )
                    else -> error("Unexpected command: $cmd")
                }
            },
            recordAudit = true
        )

        assertEquals(AccountAuditStatus.ACCOUNTS_DETECTED, report.status)
        assertFalse("diagnosticsSummary must never contain PII email", report.diagnosticsSummary.contains(piiEmail))
        assertFalse("diagnosticsSummary must never contain PII phone", report.diagnosticsSummary.contains(piiPhone))
        assertFalse(report.accountTypes.any { it.contains(piiEmail) || it.contains(piiPhone) })
        assertFalse(report.targetPackages.any { it.contains(piiEmail) || it.contains(piiPhone) })
        assertFalse(
            "Timber logs (including BlackBox fallback) must never contain PII",
            capturedLogs.any { it.contains(piiEmail) || it.contains(piiPhone) }
        )
    }

    @Test
    fun resolveFriendlyAccountLabels_supportsArabicEnglishDeduplicationAndNullContext() {
        val types = listOf(
            "com.google",
            "com.google.android.gms.auth.account",
            "com.osp.app.signin",
            "com.xiaomi",
            "com.heytap.usercenter",
            "com.huawei.hwid",
            "com.hihonor.id",
            "com.bbk.account",
            "com.transsion.account",
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.telegram.messenger",
            "com.facebook.orca",
            "com.facebook.katana",
            "com.microsoft.office.outlook",
            "com.viber.voip",
            "   ",
            "com.example.custom_sync"
        )

        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ar"))
            val arabicLabels = AdbAccountInspector.resolveFriendlyAccountLabels(context, types)
            assertEquals(arabicLabels.distinct().size, arabicLabels.size)
            assertEquals(1, arabicLabels.count { it == "جوجل (Google)" })
            assertTrue(arabicLabels.contains("سامسونج (Samsung)"))
            assertTrue(arabicLabels.contains("شاومي (Xiaomi)"))
            assertTrue(arabicLabels.contains("أوبو / ريلمي / ون بلس"))
            assertTrue(arabicLabels.contains("هواوي (Huawei)"))
            assertTrue(arabicLabels.contains("هونر (Honor)"))
            assertTrue(arabicLabels.contains("فيفو (Vivo)"))
            assertTrue(arabicLabels.contains("ترانشن / تكنو / إنفينيكس"))
            assertTrue(arabicLabels.contains("واتساب (WhatsApp)"))
            assertTrue(arabicLabels.contains("واتساب للأعمال (WhatsApp Business)"))
            assertTrue(arabicLabels.contains("تيليجرام (Telegram)"))
            assertTrue(arabicLabels.contains("ماسنجر (Messenger)"))
            assertTrue(arabicLabels.contains("فيسبوك (Facebook)"))
            assertTrue(arabicLabels.contains("مايكروسوفت / أوتلوك (Microsoft)"))
            assertTrue(arabicLabels.contains("فايبر (Viber)"))
            assertTrue(arabicLabels.contains("Custom sync"))

            Locale.setDefault(Locale.ENGLISH)
            val englishLabels = AdbAccountInspector.resolveFriendlyAccountLabels(context, types)
            assertTrue(englishLabels.contains("Google"))
            assertTrue(englishLabels.contains("Samsung"))
            assertTrue(englishLabels.contains("Xiaomi"))
            assertTrue(englishLabels.contains("OPPO / Realme / OnePlus"))
            assertTrue(englishLabels.contains("Huawei"))
            assertTrue(englishLabels.contains("Honor"))
            assertTrue(englishLabels.contains("Vivo"))
            assertTrue(englishLabels.contains("Transsion / Tecno / Infinix"))
            assertTrue(englishLabels.contains("WhatsApp"))
            assertTrue(englishLabels.contains("WhatsApp Business"))
            assertTrue(englishLabels.contains("Telegram"))
            assertTrue(englishLabels.contains("Messenger"))
            assertTrue(englishLabels.contains("Facebook"))
            assertTrue(englishLabels.contains("Microsoft / Outlook"))
            assertTrue(englishLabels.contains("Viber"))
            assertTrue(englishLabels.contains("Custom sync"))

            val nullContextLabels = AdbAccountInspector.resolveFriendlyAccountLabels(null, listOf("com.google", "com.whatsapp"))
            assertEquals(listOf("Google", "WhatsApp"), nullContextLabels)
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun inspectAccountsWithShell_healthyDumpsysWithDebugHistoryExceptions_preservesHeaderCountAndShellAuthMap() = runBlocking {
        val dumpsysWithHistoryNoise = """
            User UserInfo{0:Owner:c13}:
              Accounts: 4
                Account {name=private_user@gmail.com, type=com.google}
                Account {name=samsung_user@mail.com, type=com.osp.app.signin}

              Account history:
                2026-11-28 19:00:00 Error: transient token refresh failed
                java.lang.SecurityException: historical binder check from third-party app

              Active Sessions: 0

              RegisteredServicesCache: 4 services
                ServiceInfo: AuthenticatorDescription {type=com.google}, ComponentInfo{com.google.android.gms/.auth.AccountService}, uid 10123
                ServiceInfo: AuthenticatorDescription {type=com.osp.app.signin}, ComponentInfo{com.osp.app.signin/.account.AuthService}, uid 10050
                ServiceInfo: AuthenticatorDescription {type=com.samsung.android.email}, ComponentInfo{com.samsung.android.email.provider/.AuthService}, uid 10090
                ServiceInfo: AuthenticatorDescription {type=com.vendor.custom}, ComponentInfo{com.vendor.customapp/.AuthService}, uid 10250
        """.trimIndent()

        val report = AdbAccountInspector.inspectAccountsWithShell(
            context = context,
            userId = 0,
            shellExecutor = { cmd ->
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk(
                        "com.google,1\ncom.osp.app.signin,1\ncom.samsung.android.email,1\ncom.vendor.custom,1\n"
                    )
                    "dumpsys account" -> shellOk(dumpsysWithHistoryNoise)
                    else -> error("Unexpected command: $cmd")
                }
            },
            recordAudit = true
        )

        assertEquals(AccountAuditStatus.ACCOUNTS_DETECTED, report.status)
        assertTrue("Expected headerCount=4 in summary, got: ${report.diagnosticsSummary}", report.diagnosticsSummary.contains("headerCount=4"))
        assertTrue("Expected dumpsysOk=true in summary, got: ${report.diagnosticsSummary}", report.diagnosticsSummary.contains("dumpsysOk=true"))
        assertTrue("Expected shellAuth=4 in summary, got: ${report.diagnosticsSummary}", report.diagnosticsSummary.contains("shellAuth=4"))
        assertTrue("Expected unmapped=0 in summary, got: ${report.diagnosticsSummary}", report.diagnosticsSummary.contains("unmapped=0"))
        assertTrue(report.targetPackages.contains("com.google.android.gms"))
        assertTrue(report.targetPackages.contains("com.google.android.gsf"))
        assertTrue(report.targetPackages.contains("com.osp.app.signin"))
        assertTrue(report.targetPackages.contains("com.samsung.android.email.provider"))
        assertTrue(report.targetPackages.contains("com.vendor.customapp"))
        assertFalse("Zero-PII invariant must hold", report.diagnosticsSummary.contains("private_user@gmail.com"))
        assertFalse("Zero-PII invariant must hold", report.diagnosticsSummary.contains("samsung_user@mail.com"))
    }

    @Test
    fun resolveFriendlyAccountLabels_mapsCommonThirdPartyTypesCleanly() {
        val labels = AdbAccountInspector.resolveFriendlyAccountLabels(
            null,
            listOf(
                "www.instagram.com",
                "com.truecaller.account",
                "com.egyptianbanks.instapay",
                "com.yandex.passport",
                "com.adobe.creativesdk.foundation.auth.adobeID.DC",
                "cn.wps.moffice"
            )
        )
        assertEquals(listOf("Instagram", "Truecaller", "Payment app", "Yandex", "Adobe", "WPS Office"), labels)
    }

    @Test
    fun parseLocalAuthCandidates_discoversMultipleApksResolvesStringResAndIsolatesMalformedApks() {
        val androidNs = "http://schemas.android.com/apk/res/android"
        val candidates = listOf(
            LocalAuthCandidate(
                packageName = "com.microsoft.office.word",
                openXmlParser = {
                    FakeAuthenticatorXmlParser(
                        tagName = "account-authenticator",
                        attributes = mapOf((androidNs to "accountType") to "com.microsoft.office")
                    )
                }
            ),
            LocalAuthCandidate(
                packageName = "com.microsoft.office.excel",
                openXmlParser = {
                    FakeAuthenticatorXmlParser(
                        tagName = "account-authenticator",
                        attributes = mapOf((androidNs to "accountType") to "@2131820544")
                    )
                },
                resolveStringRes = { resId -> if (resId == 2131820544) "com.microsoft.office" else null }
            ),
            LocalAuthCandidate(
                packageName = "com.microsoft.office.onenote",
                openXmlParser = {
                    FakeAuthenticatorXmlParser(
                        tagName = "account-authenticator",
                        attributes = mapOf((androidNs to "accountType") to "@string/account_type"),
                        resourceIds = mapOf((androidNs to "accountType") to 0x7f120001)
                    )
                },
                resolveStringRes = { resId -> if (resId == 0x7f120001) "com.microsoft.office" else null }
            ),
            LocalAuthCandidate(
                packageName = "com.microsoft.office.powerpoint",
                openXmlParser = {
                    FakeAuthenticatorXmlParser(
                        tagName = "account-authenticator",
                        attributes = mapOf((androidNs to "accountType") to "com.microsoft.office")
                    )
                }
            ),
            LocalAuthCandidate(
                packageName = "com.corrupt.apk",
                openXmlParser = { throw IllegalStateException("Corrupt manifest XML") }
            ),
            LocalAuthCandidate(
                packageName = "com.unresolved.res",
                openXmlParser = {
                    FakeAuthenticatorXmlParser(
                        tagName = "account-authenticator",
                        attributes = mapOf((androidNs to "accountType") to "@999999")
                    )
                },
                resolveStringRes = { null }
            ),
            LocalAuthCandidate(
                packageName = "bad; rm -rf /",
                openXmlParser = {
                    FakeAuthenticatorXmlParser(
                        tagName = "account-authenticator",
                        attributes = mapOf((androidNs to "accountType") to "com.evil.type")
                    )
                }
            )
        )

        val discovery = AdbAccountInspector.parseLocalAuthCandidates(
            candidates = candidates,
            initialSeed = mapOf("com.microsoft.office" to "com.microsoft.office.officehubrow")
        )

        assertEquals(
            setOf(
                "com.microsoft.office.officehubrow",
                "com.microsoft.office.word",
                "com.microsoft.office.excel",
                "com.microsoft.office.onenote",
                "com.microsoft.office.powerpoint"
            ),
            discovery.packagesByType["com.microsoft.office"]
        )
        assertEquals(4, discovery.xmlAuthCount)
        assertFalse(discovery.packagesByType.containsKey("com.evil.type"))
        assertFalse(discovery.packagesByType.containsKey("@999999"))
    }

    @Test
    fun inspectAccountsWithShell_surgicalUidExpansion_expandsAppUidExcludesNonAuthCollateralAndSkipsSystemUid() = runBlocking {
        val report = AdbAccountInspector.inspectAccountsWithShell(
            context = context,
            userId = 0,
            shellExecutor = { cmd ->
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk("com.microsoft.office,1\ncom.google,1\ncom.android.systemauth,1\ncom.unmapped.vendor,1")
                    "dumpsys account" -> shellOk(
                        """
                        User UserInfo{0:Owner:4c13}:
                          Accounts: 4
                            Account {name=secret_user@example.com, type=com.microsoft.office}
                          RegisteredServicesCache: 3 services
                            ServiceInfo: AuthenticatorDescription {type=com.microsoft.office}, ComponentInfo{com.microsoft.office.word/.AuthService}, uid 10241
                            ServiceInfo: AuthenticatorDescription {type=com.google}, ComponentInfo{com.google.android.gms/.AuthService}, uid 10085
                            ServiceInfo: AuthenticatorDescription {type=com.android.systemauth}, ComponentInfo{com.android.settings/.AuthService}, uid 1000
                        """.trimIndent()
                    )
                    "pm list packages -U --user 0" -> shellOk(
                        """
                        package:com.android.settings uid:1000
                        package:com.android.providers.settings uid:1000
                        package:com.microsoft.office.word uid:10241
                        package:com.microsoft.office.excel uid:10241
                        package:com.microsoft.office.powerpoint uid:10241
                        package:com.google.android.gms uid:10085
                        package:com.google.android.gsf uid:10085
                        package:com.android.vending uid:10085
                        """.trimIndent()
                    )
                    "cmd package query-services --user 0 -a android.accounts.AccountAuthenticator" -> shellOk(
                        """
                        Service #0:
                          ComponentInfo{com.microsoft.office.word/.AuthService}
                        Service #1:
                          ComponentInfo{com.microsoft.office.excel/.AuthService}
                        Service #2:
                          ComponentInfo{com.microsoft.office.powerpoint/.AuthService}
                        Service #3:
                          ComponentInfo{com.google.android.gms/.AuthService}
                        Service #4:
                          ComponentInfo{com.android.settings/.AuthService}
                        """.trimIndent()
                    )
                    else -> error("Unexpected command: $cmd")
                }
            },
            recordAudit = true
        )

        assertTrue(report.targetPackages.containsAll(listOf(
            "com.microsoft.office.word",
            "com.microsoft.office.excel",
            "com.microsoft.office.powerpoint",
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.android.settings"
        )))
        assertFalse("Non-authenticator UID sibling com.android.vending must be excluded", "com.android.vending" in report.targetPackages)
        assertFalse("System UID 1000 must never expand to com.android.providers.settings", "com.android.providers.settings" in report.targetPackages)
        assertEquals(2, report.uidExpandedCount)
        assertEquals(listOf("com.unmapped.vendor"), report.unmappedTypes)
        assertTrue(report.diagnosticsSummary.contains("uidExpanded=2"))
        assertTrue(report.diagnosticsSummary.contains("unmapped=1"))
        assertTrue(report.diagnosticsSummary.contains("unmappedTypes=com.unmapped.vendor"))
        assertFalse("Zero-PII invariant must hold", report.diagnosticsSummary.contains("secret_user@example.com"))
    }

    @Test
    fun inspectAccountsWithShell_uidExpansionGuards_respectsMaxCapAndAbortsWhenQueryServicesFails() = runBlocking {
        val oversizedPackages = (1..26).joinToString("\n") { "package:com.vendor.app$it uid:10300" }
        val oversizedServices = (1..26).joinToString("\n") { "  ComponentInfo{com.vendor.app$it/.Auth}" }

        val capSkippedReport = AdbAccountInspector.inspectAccountsWithShell(
            context = context,
            userId = 0,
            shellExecutor = { cmd ->
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk("com.vendor.bigsuite,1")
                    "dumpsys account" -> shellOk(
                        """
                        Accounts: 1
                        RegisteredServicesCache: 1 services
                          ServiceInfo: AuthenticatorDescription {type=com.vendor.bigsuite}, ComponentInfo{com.vendor.app1/.Auth}, uid 10300
                        """.trimIndent()
                    )
                    "pm list packages -U --user 0" -> shellOk(oversizedPackages)
                    "cmd package query-services --user 0 -a android.accounts.AccountAuthenticator" -> shellOk(oversizedServices)
                    else -> error("Unexpected command: $cmd")
                }
            },
            recordAudit = false
        )
        assertEquals(listOf("com.vendor.app1"), capSkippedReport.targetPackages)
        assertEquals(0, capSkippedReport.uidExpandedCount)

        val queryFailedReport = AdbAccountInspector.inspectAccountsWithShell(
            context = context,
            userId = 0,
            shellExecutor = { cmd ->
                when (cmd) {
                    "dumpsys account --checkin" -> shellOk("com.vendor.suite,1")
                    "dumpsys account" -> shellOk(
                        """
                        Accounts: 1
                        RegisteredServicesCache: 1 services
                          ServiceInfo: AuthenticatorDescription {type=com.vendor.suite}, ComponentInfo{com.vendor.pkg1/.Auth}, uid 10400
                        """.trimIndent()
                    )
                    "pm list packages -U --user 0" -> shellOk("package:com.vendor.pkg1 uid:10400\npackage:com.vendor.pkg2 uid:10400")
                    "cmd package query-services --user 0 -a android.accounts.AccountAuthenticator" -> shellFail("", "Unknown command: query-services")
                    else -> error("Unexpected command: $cmd")
                }
            },
            recordAudit = false
        )
        assertEquals(listOf("com.vendor.pkg1"), queryFailedReport.targetPackages)
        assertEquals(0, queryFailedReport.uidExpandedCount)
    }

    @Test
    fun parseQueryServicesPackages_handlesRealAospResolveInfoDumpExcludesDisabledAndResolvePackageName() {
        val aospDump = """
            2 services found:
              Service #0:
                priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true
                resolvePackageName=com.unrelated.resolver
                ServiceInfo:
                  name=com.microsoft.office.word.AuthService
                  packageName=com.microsoft.office.word
                  enabled=true exported=true directBootAware=false
                  permission=null
                  flags=0x0
                  ApplicationInfo:
                    packageName=com.microsoft.office.word
                    enabled=true
              Service #1:
                priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true
                ServiceInfo:
                  name=com.disabled.auth.AuthService
                  packageName=com.disabled.auth
                  enabled=false exported=true directBootAware=false
                  permission=null
                  flags=0x0
                  ApplicationInfo:
                    packageName=com.disabled.auth
              Service #2:
                ServiceInfo:
                  name=com.disabled.app.AuthService
                  packageName=com.disabled.app
                  enabled=true exported=true directBootAware=false
                  ApplicationInfo:
                    packageName=com.disabled.app
                    enabled=false
        """.trimIndent()

        val parsed = AdbAccountInspector.parseQueryServicesPackages(aospDump)
        assertEquals(setOf("com.microsoft.office.word"), parsed)
        assertFalse("resolvePackageName= must not match", "com.unrelated.resolver" in parsed)
        assertFalse("Service with enabled=false must be excluded", "com.disabled.auth" in parsed)
        assertFalse("App with ApplicationInfo enabled=false must be excluded", "com.disabled.app" in parsed)

        val compact = """
            ComponentInfo{com.compact.enabled/.Auth}
            packageName=com.compact.disabled enabled=false
            com.bare.pkg/.AuthService
        """.trimIndent()
        assertEquals(
            setOf("com.compact.enabled", "com.bare.pkg"),
            AdbAccountInspector.parseQueryServicesPackages(compact)
        )
    }

    @Test
    fun parsePmListPackagesWithUids_andParseRegisteredServicesWithUids_handleMultiUidAndUidEquals() {
        val pmOut = """
            package:com.microsoft.office.excel uid:10241,10010241
            package:com.android.settings uid:1000
        """.trimIndent()
        val uidMap = AdbAccountInspector.parsePmListPackagesWithUids(pmOut)
        assertEquals(setOf("com.microsoft.office.excel"), uidMap[10241])
        assertEquals(setOf("com.microsoft.office.excel"), uidMap[10010241])
        assertFalse(uidMap.containsKey(1000))

        val dumpsysOut = """
            RegisteredServicesCache: 1 services
              ServiceInfo: AuthenticatorDescription {type=com.microsoft.office}, ComponentInfo{com.microsoft.office.word/.AuthService}, uid=10241
        """.trimIndent()
        val services = AdbAccountInspector.parseRegisteredServicesWithUids(dumpsysOut)
        assertEquals(setOf("com.microsoft.office.word"), services.packagesByType["com.microsoft.office"])
        assertEquals(10241, services.uidsByPackage["com.microsoft.office.word"])
        assertEquals(setOf(10241), services.uidsByType["com.microsoft.office"])
    }

    private class FakeAuthenticatorXmlParser(
        private val tagName: String,
        private val attributes: Map<Pair<String?, String>, String>,
        private val resourceIds: Map<Pair<String?, String>, Int> = emptyMap()
    ) : XmlPullParser, AttributeSet {
        private var state = XmlPullParser.START_DOCUMENT
        override fun getEventType(): Int = state
        override fun next(): Int {
            state = when (state) {
                XmlPullParser.START_DOCUMENT -> XmlPullParser.START_TAG
                XmlPullParser.START_TAG -> XmlPullParser.END_TAG
                else -> XmlPullParser.END_DOCUMENT
            }
            return state
        }
        override fun getName(): String? = if (state == XmlPullParser.START_TAG || state == XmlPullParser.END_TAG) tagName else null
        override fun getAttributeValue(namespace: String?, name: String?): String? =
            if (state == XmlPullParser.START_TAG && name != null) attributes[namespace to name] else null
        override fun setFeature(name: String?, state: Boolean) {}
        override fun getFeature(name: String?): Boolean = false
        override fun setProperty(name: String?, value: Any?) {}
        override fun getProperty(name: String?): Any? = null
        override fun setInput(reader: Reader?) {}
        override fun setInput(inputStream: InputStream?, inputEncoding: String?) {}
        override fun getInputEncoding(): String? = null
        override fun defineEntityReplacementText(entityName: String?, replacementText: String?) {}
        override fun getNamespaceCount(depth: Int): Int = 0
        override fun getNamespacePrefix(pos: Int): String? = null
        override fun getNamespaceUri(pos: Int): String? = null
        override fun getNamespace(prefix: String?): String? = null
        override fun getDepth(): Int = if (state == XmlPullParser.START_TAG) 1 else 0
        override fun getPositionDescription(): String = "fake"
        override fun getLineNumber(): Int = 1
        override fun getColumnNumber(): Int = 1
        override fun isWhitespace(): Boolean = false
        override fun getText(): String? = null
        override fun getTextCharacters(holderForStartAndLength: IntArray?): CharArray? = null
        override fun getNamespace(): String? = null
        override fun getPrefix(): String? = null
        override fun isEmptyElementTag(): Boolean = true
        override fun getAttributeCount(): Int = attributes.size
        override fun getAttributeNamespace(index: Int): String? = attributes.keys.elementAtOrNull(index)?.first
        override fun getAttributeName(index: Int): String? = attributes.keys.elementAtOrNull(index)?.second
        override fun getAttributePrefix(index: Int): String? = null
        override fun getAttributeType(index: Int): String = "CDATA"
        override fun isAttributeDefault(index: Int): Boolean = false
        override fun getAttributeValue(index: Int): String? = attributes.values.elementAtOrNull(index)
        override fun getAttributeNameResource(index: Int): Int = 0
        override fun getAttributeListValue(namespace: String?, attribute: String?, options: Array<String>?, defaultValue: Int): Int = defaultValue
        override fun getAttributeListValue(index: Int, options: Array<String>?, defaultValue: Int): Int = defaultValue
        override fun getAttributeBooleanValue(namespace: String?, attribute: String?, defaultValue: Boolean): Boolean = defaultValue
        override fun getAttributeBooleanValue(index: Int, defaultValue: Boolean): Boolean = defaultValue
        override fun getAttributeResourceValue(namespace: String?, attribute: String?, defaultValue: Int): Int =
            if (state == XmlPullParser.START_TAG && attribute != null) resourceIds[namespace to attribute] ?: defaultValue
            else defaultValue
        override fun getAttributeResourceValue(index: Int, defaultValue: Int): Int {
            val key = attributes.keys.elementAtOrNull(index) ?: return defaultValue
            return if (state == XmlPullParser.START_TAG) resourceIds[key] ?: defaultValue else defaultValue
        }
        override fun getAttributeIntValue(namespace: String?, attribute: String?, defaultValue: Int): Int = defaultValue
        override fun getAttributeIntValue(index: Int, defaultValue: Int): Int = defaultValue
        override fun getAttributeUnsignedIntValue(namespace: String?, attribute: String?, defaultValue: Int): Int = defaultValue
        override fun getAttributeUnsignedIntValue(index: Int, defaultValue: Int): Int = defaultValue
        override fun getAttributeFloatValue(namespace: String?, attribute: String?, defaultValue: Float): Float = defaultValue
        override fun getAttributeFloatValue(index: Int, defaultValue: Float): Float = defaultValue
        override fun getIdAttribute(): String? = null
        override fun getClassAttribute(): String? = null
        override fun getIdAttributeResourceValue(defaultValue: Int): Int = defaultValue
        override fun getStyleAttribute(): Int = 0
        override fun nextToken(): Int = next()
        override fun require(type: Int, namespace: String?, name: String?) {}
        override fun nextText(): String = ""
        override fun nextTag(): Int = next()
    }
}
