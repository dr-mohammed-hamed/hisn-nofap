package com.drmohammed.antiporn.banking

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Build
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TelecomZeroRatingSessionManagerTest {

    private lateinit var prefs: InMemorySharedPreferences
    private lateinit var context: TestContext
    private var fakeWallMs = 1_700_000_000_000L

    @Before
    fun setUp() {
        fakeWallMs = 1_700_000_000_000L
        prefs = InMemorySharedPreferences()
        context = TestContext(prefs)
        TelecomZeroRatingSessionManager.resetForTesting(context)
    }

    @After
    fun tearDown() {
        TelecomZeroRatingSessionManager.resetForTesting(context)
    }

    @Test
    fun isTelecomZeroRatingApp_matchesTelecomPackagesAndExcludesRegularBanks() {
        val telecomApps = listOf(
            "com.emeint.android.myservices",
            "COM.EMEINT.ANDROID.MYSERVICES",
            "com.te.mywe",
            "com.TE.WEWallet",
            "com.orange.eg.smarthub",
            "com.orange.eg",
            "com.its.android.myetisalat",
            "com.etisalat.flous"
        )
        for (pkg in telecomApps) {
            assertTrue("Expected $pkg to be recognized as telecom app", BankingAppRegistry.isTelecomZeroRatingApp(pkg))
        }
        assertFalse(BankingAppRegistry.isTelecomZeroRatingApp("com.egyptianbanks.instapay"))
        assertFalse(BankingAppRegistry.isTelecomZeroRatingApp("com.cib.mobilebanking"))
        assertFalse(BankingAppRegistry.isTelecomZeroRatingApp(null))
        assertFalse(BankingAppRegistry.isTelecomZeroRatingApp(""))
    }

    @Test
    fun beginSession_standaloneDot_enforcesVpnReadyBeforeSettingPrivateDnsOff() {
        val callOrder = mutableListOf<String>()
        var globalDnsMode = "hostname"
        var alwaysOnPkg: String? = null
        var alwaysOnLockdown = false
        var vpnConsent = false

        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = { VpnMode.IDLE },
            getAlwaysOnVpnPackage = { alwaysOnPkg },
            isAlwaysOnLockdown = { alwaysOnLockdown },
            setAlwaysOnVpnPackage = { _, pkg, lockdown ->
                callOrder.add("setAlwaysOn($pkg,$lockdown)")
                alwaysOnPkg = pkg
                alwaysOnLockdown = lockdown
                vpnConsent = pkg == context.packageName
                true
            },
            isVpnConsentGranted = { vpnConsent },
            syncVpnPolicy = {
                callOrder.add("syncVpnPolicy")
                assertTrue(TelecomZeroRatingSessionManager.isSessionActive(context))
                assertEquals("com.emeint.android.myservices", TelecomZeroRatingSessionManager.getActiveBypassedPackage(context))
            },
            waitForVpnReady = { _, mode ->
                callOrder.add("waitForVpnReady($mode)")
                mode == VpnMode.DNS_FILTERING_ONLY
            },
            getEffectiveDnsHost = { "family.cloudflare-dns.com" },
            setPrivateDnsOff = {
                callOrder.add("setPrivateDnsOff")
                globalDnsMode = "off"
                true
            },
            readGlobalDnsMode = { globalDnsMode }
        )

        val started = TelecomZeroRatingSessionManager.beginSessionBlocking(
            context = context,
            targetPackage = "com.emeint.android.myservices",
            timeoutMs = 180_000L
        )

        assertTrue(started)
        assertTrue(TelecomZeroRatingSessionManager.isSessionActive(context))
        assertEquals("com.emeint.android.myservices", TelecomZeroRatingSessionManager.getActiveBypassedPackage(context))
        assertEquals("off", globalDnsMode)
        assertEquals(
            listOf(
                "setAlwaysOn(com.drmohammed.antiporn,false)",
                "syncVpnPolicy",
                "waitForVpnReady(DNS_FILTERING_ONLY)",
                "setPrivateDnsOff"
            ),
            callOrder
        )
    }

    @Test
    fun beginSession_rollsBackBeforeTouchingPrivateDnsWhenVpnFails() {
        val callOrder = mutableListOf<String>()
        var alwaysOnPkg: String? = "com.other.vpn"
        var alwaysOnLockdown = true

        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = { VpnMode.IDLE },
            getAlwaysOnVpnPackage = { alwaysOnPkg },
            isAlwaysOnLockdown = { alwaysOnLockdown },
            setAlwaysOnVpnPackage = { _, pkg, lockdown ->
                callOrder.add("setAlwaysOn($pkg,$lockdown)")
                alwaysOnPkg = pkg
                alwaysOnLockdown = lockdown
                true
            },
            isVpnConsentGranted = { false },
            syncVpnPolicy = { callOrder.add("syncVpnPolicy") },
            waitForVpnReady = { _, _ ->
                callOrder.add("waitForVpnReady_FAIL")
                false
            },
            forceReleaseVpnAndAwait = { _, _ ->
                callOrder.add("forceReleaseVpn")
                true
            },
            getEffectiveDnsHost = { "family.cloudflare-dns.com" },
            setPrivateDnsOff = {
                callOrder.add("setPrivateDnsOff_SHOULD_NOT_HAPPEN")
                true
            }
        )

        val started = TelecomZeroRatingSessionManager.beginSessionBlocking(
            context = context,
            targetPackage = "com.emeint.android.myservices",
            timeoutMs = 180_000L
        )

        assertFalse(started)
        assertFalse(TelecomZeroRatingSessionManager.isSessionActive(context))
        assertFalse(TelecomZeroRatingSessionManager.hasPendingOrActiveSession(context))
        assertNull(TelecomZeroRatingSessionManager.getActiveBypassedPackage(context))
        assertEquals("com.other.vpn", alwaysOnPkg)
        assertTrue(alwaysOnLockdown)
        assertFalse(callOrder.contains("setPrivateDnsOff_SHOULD_NOT_HAPPEN"))
    }

    @Test
    fun restoreSession_standaloneDotOffline_preArmsFailClosedBeforeStoppingVpn() {
        val callOrder = mutableListOf<String>()
        var globalDnsMode = "hostname"
        var suppressFlagObserved: Boolean? = null

        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = { VpnMode.IDLE },
            getAlwaysOnVpnPackage = { null },
            isAlwaysOnLockdown = { false },
            setAlwaysOnVpnPackage = { _, pkg, lockdown ->
                callOrder.add("setAlwaysOn($pkg,$lockdown)")
                true
            },
            isVpnConsentGranted = { false },
            syncVpnPolicy = { callOrder.add("syncVpnPolicy") },
            waitForVpnReady = { _, _ -> true },
            getEffectiveDnsHost = { "family.cloudflare-dns.com" },
            setPrivateDnsOff = {
                globalDnsMode = "off"
                true
            },
            applyStandaloneDot = { _, host, suppress ->
                callOrder.add("applyStandaloneDot($host,suppress=$suppress)")
                suppressFlagObserved = suppress
                // Still active during RESTORING_DNS so VPN stays up
                assertTrue(TelecomZeroRatingSessionManager.isSessionActive(context))
                CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING to false
            },
            preArmStandaloneDotFailClosed = { _, host ->
                callOrder.add("preArmFailClosed($host)")
                assertTrue(TelecomZeroRatingSessionManager.isSessionActive(context))
                globalDnsMode = "hostname"
                true
            },
            forceReleaseVpnAndAwait = { _, _ ->
                callOrder.add("forceReleaseVpn")
                // Must already be inactive (RESTORING_VPN) when releasing VPN
                assertFalse(TelecomZeroRatingSessionManager.isSessionActive(context))
                true
            },
            readGlobalDnsMode = { globalDnsMode }
        )

        assertTrue(
            TelecomZeroRatingSessionManager.beginSessionBlocking(
                context = context,
                targetPackage = "com.emeint.android.myservices",
                timeoutMs = 180_000L
            )
        )
        callOrder.clear()

        val restored = TelecomZeroRatingSessionManager.restoreSessionBlocking(context)

        assertTrue(restored)
        assertEquals(true, suppressFlagObserved)
        assertFalse(TelecomZeroRatingSessionManager.isSessionActive(context))
        assertFalse(TelecomZeroRatingSessionManager.hasPendingOrActiveSession(context))
        assertEquals("hostname", globalDnsMode)
        assertEquals(
            listOf(
                "applyStandaloneDot(family.cloudflare-dns.com,suppress=true)",
                "preArmFailClosed(family.cloudflare-dns.com)",
                "setAlwaysOn(null,false)",
                "forceReleaseVpn"
            ),
            callOrder
        )
    }

    @Test
    fun beginSession_secondTelecomApp_preservesOriginalSnapshot() {
        var requiredMode = VpnMode.IDLE
        var alwaysOnPkg: String? = "com.prev.vpn"
        var alwaysOnLockdown = false
        var globalDnsMode = "hostname"
        var restoredHost: String? = null
        var restoredAlwaysOnPkg: String? = null

        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = {
                if (TelecomZeroRatingSessionManager.isSessionActive(context)) requiredMode else VpnMode.IDLE
            },
            getAlwaysOnVpnPackage = { alwaysOnPkg },
            isAlwaysOnLockdown = { alwaysOnLockdown },
            setAlwaysOnVpnPackage = { _, pkg, lockdown ->
                restoredAlwaysOnPkg = pkg
                alwaysOnPkg = pkg
                alwaysOnLockdown = lockdown
                true
            },
            isVpnConsentGranted = { true },
            syncVpnPolicy = { requiredMode = VpnMode.DNS_FILTERING_ONLY },
            waitForVpnReady = { _, _ -> true },
            getEffectiveDnsHost = { "family.adguard-dns.com" },
            setPrivateDnsOff = {
                globalDnsMode = "off"
                true
            },
            applyStandaloneDot = { _, host, _ ->
                restoredHost = host
                globalDnsMode = "hostname"
                CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR to false
            },
            forceReleaseVpnAndAwait = { _, _ -> true },
            readGlobalDnsMode = { globalDnsMode }
        )

        assertTrue(
            TelecomZeroRatingSessionManager.beginSessionBlocking(
                context = context,
                targetPackage = "com.emeint.android.myservices",
                timeoutMs = 180_000L
            )
        )

        // Advance time and open a second telecom app while session is active
        fakeWallMs += 60_000L
        assertTrue(
            TelecomZeroRatingSessionManager.beginSessionBlocking(
                context = context,
                targetPackage = "com.te.mywe",
                timeoutMs = 180_000L
            )
        )
        assertEquals("com.te.mywe", TelecomZeroRatingSessionManager.getActiveBypassedPackage(context))

        // Restore must still restore STANDALONE_DOT + original host + original Always-On
        assertTrue(TelecomZeroRatingSessionManager.restoreSessionBlocking(context))
        assertEquals("family.adguard-dns.com", restoredHost)
        assertEquals("com.prev.vpn", restoredAlwaysOnPkg)
    }

    @Test
    fun beginSession_rejectsDuringCurfewBlackhole() {
        var vpnSynced = false
        var dnsChanged = false

        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            isBlackoutActive = { true },
            syncVpnPolicy = { vpnSynced = true },
            setPrivateDnsOff = {
                dnsChanged = true
                true
            }
        )

        val started = TelecomZeroRatingSessionManager.beginSessionBlocking(
            context = context,
            targetPackage = "com.emeint.android.myservices",
            timeoutMs = 180_000L
        )

        assertFalse(started)
        assertFalse(vpnSynced)
        assertFalse(dnsChanged)
        assertFalse(TelecomZeroRatingSessionManager.isSessionActive(context))
    }

    @Test
    fun isSessionActive_remainsTrueAfterExpiryUntilRestoreRuns() {
        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = { VpnMode.DNS_FILTERING_ONLY },
            getAlwaysOnVpnPackage = { context.packageName },
            isAlwaysOnLockdown = { false },
            isVpnConsentGranted = { true },
            syncVpnPolicy = {},
            waitForVpnReady = { _, _ -> true },
            getEffectiveDnsHost = { "family.cloudflare-dns.com" },
            setPrivateDnsOff = { true },
            ensureOpportunisticDnsForLocalVpn = {
                assertFalse(TelecomZeroRatingSessionManager.isSessionActive(context))
                assertNull(TelecomZeroRatingSessionManager.getActiveBypassedPackage(context))
                true
            }
        )

        assertTrue(
            TelecomZeroRatingSessionManager.beginSessionBlocking(
                context = context,
                targetPackage = "com.orange.eg.smarthub",
                timeoutMs = 180_000L
            )
        )

        // Simulate expiry past 3 minutes
        fakeWallMs += 200_000L
        assertTrue(TelecomZeroRatingSessionManager.isSessionExpired(context))
        // Must STILL be active until restoreSessionBlocking runs (Fail-Closed)
        assertTrue(TelecomZeroRatingSessionManager.isSessionActive(context))
        assertEquals("com.orange.eg.smarthub", TelecomZeroRatingSessionManager.getActiveBypassedPackage(context))

        assertTrue(TelecomZeroRatingSessionManager.restoreSessionBlocking(context))
        assertFalse(TelecomZeroRatingSessionManager.isSessionActive(context))
        assertFalse(TelecomZeroRatingSessionManager.isSessionExpired(context))
        assertNull(TelecomZeroRatingSessionManager.getActiveBypassedPackage(context))
    }

    @Test
    fun resolveCanonicalTelecomPackage_normalizesExactCase() {
        assertEquals(
            "com.TE.WEWallet",
            BankingAppRegistry.resolveCanonicalTelecomPackage(" com.te.wewallet ")
        )
        assertNull(BankingAppRegistry.resolveCanonicalTelecomPackage("com.egyptianbanks.instapay"))
    }

    @Test
    fun beginSession_rejectsMainThread_nonDeviceOwner_missingWriteSecureSettings_teardown_andNonTelecom() {
        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            isMainThread = { true }
        )
        assertFalse(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.te.mywe"))

        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            isTeardownInProgress = { true },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true }
        )
        assertFalse(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.te.mywe"))

        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { false },
            canWriteSecureSettings = { true }
        )
        assertFalse(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.te.mywe"))

        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { false }
        )
        assertFalse(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.te.mywe"))
        assertFalse(TelecomZeroRatingSessionManager.canStartSessionPreFlight(context))

        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true }
        )
        assertFalse(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.egyptianbanks.instapay"))
    }

    @Test
    fun beginSession_rollsBackWhenSetPrivateDnsOffFails() {
        var releasedVpn = false
        var restoredDotHost: String? = null
        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = { VpnMode.IDLE },
            getAlwaysOnVpnPackage = { null },
            isAlwaysOnLockdown = { false },
            setAlwaysOnVpnPackage = { _, _, _ -> true },
            isVpnConsentGranted = { false },
            syncVpnPolicy = {},
            waitForVpnReady = { _, _ -> true },
            getEffectiveDnsHost = { "family.cloudflare-dns.com" },
            setPrivateDnsOff = { false },
            applyStandaloneDot = { _, host, _ ->
                restoredDotHost = host
                CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR to false
            },
            readGlobalDnsMode = { "hostname" },
            forceReleaseVpnAndAwait = { _, _ ->
                releasedVpn = true
                true
            }
        )

        assertFalse(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.te.wewallet"))
        assertEquals("family.cloudflare-dns.com", restoredDotHost)
        assertTrue(releasedVpn)
        assertFalse(TelecomZeroRatingSessionManager.isSessionActive(context))
        assertFalse(TelecomZeroRatingSessionManager.hasPendingOrActiveSession(context))
    }

    @Test
    fun restoreSession_standaloneDot_preservesCurfewBlackholeLockdownIfActivatedMidSession() {
        var blackoutActive = false
        var setAlwaysOnCalled = false
        var releasedVpn = false
        var syncedBlackhole = false
        var opportunisticCalled = false

        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            isTeardownInProgress = { false },
            isBlackoutActive = { blackoutActive },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = { if (blackoutActive) VpnMode.CURFEW_BLACKHOLE else VpnMode.IDLE },
            getAlwaysOnVpnPackage = { null },
            isAlwaysOnLockdown = { false },
            setAlwaysOnVpnPackage = { _, _, _ ->
                setAlwaysOnCalled = true
                true
            },
            isVpnConsentGranted = { true },
            syncVpnPolicy = { if (blackoutActive) syncedBlackhole = true },
            waitForVpnReady = { _, _ -> true },
            getEffectiveDnsHost = { "family.cloudflare-dns.com" },
            setPrivateDnsOff = { true },
            forceReleaseVpnAndAwait = { _, _ ->
                releasedVpn = true
                true
            },
            ensureOpportunisticDnsForLocalVpn = {
                opportunisticCalled = true
                true
            }
        )

        assertTrue(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.emeint.android.myservices"))
        blackoutActive = true
        setAlwaysOnCalled = false

        assertTrue(TelecomZeroRatingSessionManager.restoreSessionBlocking(context))
        assertFalse("Must NOT overwrite Curfew Blackhole Always-On VPN", setAlwaysOnCalled)
        assertFalse("Must NOT release VPN during active Curfew Blackhole", releasedVpn)
        assertTrue(syncedBlackhole)
        assertTrue(opportunisticCalled)
        assertFalse(TelecomZeroRatingSessionManager.hasPendingOrActiveSession(context))
    }

    @Test
    fun restoreSession_standaloneDot_abortsStoppingVpnIfDnsRestoreFailsFailClosed() {
        var vpnReleased = false
        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = { VpnMode.IDLE },
            getAlwaysOnVpnPackage = { context.packageName },
            isAlwaysOnLockdown = { false },
            isVpnConsentGranted = { true },
            syncVpnPolicy = {},
            waitForVpnReady = { _, _ -> true },
            getEffectiveDnsHost = { "family.cloudflare-dns.com" },
            setPrivateDnsOff = { true },
            applyStandaloneDot = { _, _, _ ->
                CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING to false
            },
            preArmStandaloneDotFailClosed = { _, _ -> false },
            readGlobalDnsMode = { "off" },
            forceReleaseVpnAndAwait = { _, _ ->
                vpnReleased = true
                true
            }
        )

        assertTrue(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.emeint.android.myservices"))
        assertFalse(TelecomZeroRatingSessionManager.restoreSessionBlocking(context))
        assertFalse("VPN must stay up when Private DNS cannot leave off mode", vpnReleased)
        assertTrue(TelecomZeroRatingSessionManager.isSessionActive(context))
    }

    @Test
    fun needsAuditRecovery_detectsBootCountMismatchAndAbandonedTransientStates() {
        var bootCount = 10
        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            bootCount = { bootCount },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = { VpnMode.IDLE },
            getAlwaysOnVpnPackage = { context.packageName },
            isAlwaysOnLockdown = { false },
            isVpnConsentGranted = { true },
            syncVpnPolicy = {},
            waitForVpnReady = { _, _ -> true },
            getEffectiveDnsHost = { "family.cloudflare-dns.com" },
            setPrivateDnsOff = { true }
        )

        assertTrue(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.te.mywe"))
        assertFalse(TelecomZeroRatingSessionManager.needsAuditRecovery(context))

        // Reboot increments BOOT_COUNT -> must immediately require recovery and report inactive
        bootCount = 11
        assertFalse(TelecomZeroRatingSessionManager.isSessionActive(context))
        assertTrue(TelecomZeroRatingSessionManager.needsAuditRecovery(context))

        // Abandoned RESTORING_DNS state in fresh process must require immediate recovery
        prefs.edit().putString("session_state", TelecomZeroRatingSessionManager.SessionState.RESTORING_DNS.name)
            .putInt("boot_count", 11)
            .commit()
        assertTrue(TelecomZeroRatingSessionManager.needsAuditRecovery(context))
    }

    @Test
    fun restoreStandaloneDot_restoresPreviousAlwaysOnBeforeReleasingVpn() {
        val callOrder = mutableListOf<String>()
        var alwaysOnPkg: String? = "com.prev.vpn"
        var alwaysOnLockdown = true
        var globalDnsMode = "hostname"
        var transitionGuardActiveDuringBegin = false
        var transitionGuardActiveDuringRestore = false

        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = { VpnMode.IDLE },
            getAlwaysOnVpnPackage = { alwaysOnPkg },
            isAlwaysOnLockdown = { alwaysOnLockdown },
            setAlwaysOnVpnPackage = { _, pkg, lockdown ->
                callOrder.add("setAlwaysOn($pkg,$lockdown)")
                alwaysOnPkg = pkg
                alwaysOnLockdown = lockdown
                true
            },
            isVpnConsentGranted = { false },
            syncVpnPolicy = {
                transitionGuardActiveDuringBegin = com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.hasActiveTransitions()
                callOrder.add("syncVpnPolicy")
            },
            waitForVpnReady = { _, _ -> true },
            getEffectiveDnsHost = { "family.cloudflare-dns.com" },
            setPrivateDnsOff = {
                globalDnsMode = "off"
                true
            },
            applyStandaloneDot = { _, host, _ ->
                transitionGuardActiveDuringRestore = com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.hasActiveTransitions()
                callOrder.add("applyStandaloneDot($host)")
                globalDnsMode = "hostname"
                CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR to false
            },
            forceReleaseVpnAndAwait = { _, _ ->
                callOrder.add("forceReleaseVpn")
                true
            },
            readGlobalDnsMode = { globalDnsMode }
        )

        assertTrue(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.emeint.android.myservices"))
        assertTrue("ProtectionTransitionGuard must be active during beginSessionBlocking", transitionGuardActiveDuringBegin)
        callOrder.clear()

        assertTrue(TelecomZeroRatingSessionManager.restoreSessionBlocking(context))
        assertTrue("ProtectionTransitionGuard must be active during restoreSessionBlocking", transitionGuardActiveDuringRestore)
        assertEquals("com.prev.vpn", alwaysOnPkg)
        assertTrue(alwaysOnLockdown)
        assertEquals(
            listOf(
                "applyStandaloneDot(family.cloudflare-dns.com)",
                "setAlwaysOn(com.prev.vpn,true)",
                "forceReleaseVpn"
            ),
            callOrder
        )
    }

    @Test
    fun `beginSessionBlocking aborts fail-closed and preserves original snapshot when prior restore fails`() {
        var dnsMode = "hostname"
        var alwaysOnPkg: String? = "com.prev.vpn"
        var alwaysOnLockdown = true

        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = {
                if (TelecomZeroRatingSessionManager.isSessionActive(context)) VpnMode.DNS_FILTERING_ONLY else VpnMode.IDLE
            },
            getAlwaysOnVpnPackage = { alwaysOnPkg },
            isAlwaysOnLockdown = { alwaysOnLockdown },
            setAlwaysOnVpnPackage = { _, pkg, lockdown ->
                alwaysOnPkg = pkg
                alwaysOnLockdown = lockdown
                true
            },
            isVpnConsentGranted = { false },
            syncVpnPolicy = {},
            waitForVpnReady = { _, _ -> true },
            getEffectiveDnsHost = { "family.cloudflare-dns.com" },
            setPrivateDnsOff = {
                dnsMode = "off"
                true
            },
            applyStandaloneDot = { _, _, _ ->
                -1 to false
            },
            preArmStandaloneDotFailClosed = { _, _ -> false },
            forceReleaseVpnAndAwait = { _, _ -> true },
            readGlobalDnsMode = { dnsMode }
        )

        assertTrue(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.emeint.android.myservices"))
        assertFalse(TelecomZeroRatingSessionManager.restoreSessionBlocking(context))
        assertTrue(TelecomZeroRatingSessionManager.hasPendingOrActiveSession(context))

        // Starting a new telecom session must abort fail-closed and NOT overwrite original snapshot
        assertFalse(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.orange.eg.smarthub"))
        assertTrue(TelecomZeroRatingSessionManager.hasPendingOrActiveSession(context))
        assertEquals("com.emeint.android.myservices", TelecomZeroRatingSessionManager.getActiveBypassedPackage(context))
    }

    @Test
    fun `beginSessionBlocking clamps huge timeoutMs to prevent Long overflow`() {
        fakeWallMs = 1_000_000L
        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = { VpnMode.IDLE },
            getAlwaysOnVpnPackage = { null },
            isAlwaysOnLockdown = { false },
            setAlwaysOnVpnPackage = { _, _, _ -> true },
            isVpnConsentGranted = { true },
            syncVpnPolicy = {},
            waitForVpnReady = { _, _ -> true },
            getEffectiveDnsHost = { "family.cloudflare-dns.com" },
            setPrivateDnsOff = { true },
            readGlobalDnsMode = { "off" }
        )

        assertTrue(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.emeint.android.myservices", Long.MAX_VALUE))
        assertFalse(TelecomZeroRatingSessionManager.isSessionExpired(context))

        fakeWallMs += 3_600_001L
        assertTrue(TelecomZeroRatingSessionManager.isSessionExpired(context))
    }

    @Test
    fun `restoreSessionBlocking in LOCAL_VPN returns false when ensureOpportunisticDnsForLocalVpn fails`() {
        TelecomZeroRatingSessionManager.deps = TelecomZeroRatingSessionManager.PlatformDeps(
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            isMainThread = { false },
            wallTimeMs = { fakeWallMs },
            isTeardownInProgress = { false },
            isBlackoutActive = { false },
            isDeviceOwner = { true },
            canWriteSecureSettings = { true },
            evaluateRequiredMode = { VpnMode.DNS_FILTERING_ONLY },
            getAlwaysOnVpnPackage = { null },
            isAlwaysOnLockdown = { false },
            setAlwaysOnVpnPackage = { _, _, _ -> true },
            isVpnConsentGranted = { true },
            syncVpnPolicy = {},
            waitForVpnReady = { _, _ -> true },
            getEffectiveDnsHost = { "family.cloudflare-dns.com" },
            setPrivateDnsOff = { true },
            ensureOpportunisticDnsForLocalVpn = { false },
            readGlobalDnsMode = { "off" }
        )

        assertTrue(TelecomZeroRatingSessionManager.beginSessionBlocking(context, "com.emeint.android.myservices"))
        assertFalse(TelecomZeroRatingSessionManager.restoreSessionBlocking(context))
        assertTrue(TelecomZeroRatingSessionManager.hasPendingOrActiveSession(context))
    }

    private class TestContext(
        private val sharedPrefs: SharedPreferences
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sharedPrefs
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            if (key != null && data.containsKey(key)) data[key] as? String else defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long) = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float) = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean) = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?) = apply {
                if (key != null) removals.add(key)
            }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for (key in removals) data.remove(key)
                for ((key, value) in pending) {
                    if (value == null) data.remove(key) else data[key] = value
                }
            }
        }
    }
}
