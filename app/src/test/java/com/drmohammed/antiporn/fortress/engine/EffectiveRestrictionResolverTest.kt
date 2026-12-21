package com.drmohammed.antiporn.fortress.engine

import android.content.Context
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.model.EffectiveAppPolicy
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import com.drmohammed.antiporn.testing.FakeTestDevicePolicyDao
import com.drmohammed.antiporn.testing.FakeTestPartnerDao
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.util.Calendar
import java.util.TimeZone

class EffectiveRestrictionResolverTest {

    private lateinit var context: FakeTestApplicationContext
    private lateinit var repository: PolicyRepository
    private lateinit var lockStore: SelfControlLockStore
    private var fakeElapsedMs = 100_000L
    private var fakeWallMs = 1_790_000_000_000L

    @Before
    fun setUp() {
        resetSingletons()
        TrustedTimeProvider.elapsedRealtimeProvider = { fakeElapsedMs }
        TrustedTimeProvider.wallTimeProvider = { fakeWallMs }
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)

        FortressSessionController.elapsedProvider = { fakeElapsedMs }
        FortressSessionController.wallProvider = { fakeWallMs }
        FortressSessionController.bootCountProvider = { 1 }
        CurfewAppResolver.elapsedRealtimeProvider = { fakeElapsedMs }

        context = FakeTestApplicationContext()
        val legacyRawPrefs = context.getSharedPreferences(SelfControlLockPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        val legacyPrefs = SelfControlLockPrefs(
            prefs = legacyRawPrefs,
            qrLockEnabledProvider = { SelfControlQrManager.getInstance(context).isQrLockEnabled() },
            elapsedRealtimeProvider = { fakeElapsedMs },
            defaultPhraseProvider = { "default phrase long enough for tests" },
            trustedTimeProvider = { fakeWallMs }
        )
        lockStore = SelfControlLockStore(
            prefs = context.getSharedPreferences(SelfControlLockStore.PREFS_NAME, Context.MODE_PRIVATE),
            qrManagerProvider = { SelfControlQrManager.getInstance(context) },
            legacyPrefs = legacyPrefs,
            legacyRawPrefsProvider = { legacyRawPrefs },
            trustedTimeProvider = { fakeWallMs },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { fakeElapsedMs }
        )
        startKoin {
            modules(module { single { lockStore } })
        }
        repository = PolicyRepository(context, FakeTestDevicePolicyDao(), FakeTestPartnerDao())
        runBlocking {
            withTimeout(5_000L) {
                while (!repository.isInitialPolicyLoaded) {
                    delay(5L)
                }
            }
        }
        PolicyRepository.setInstance(repository)
    }

    @After
    fun tearDown() {
        resetSingletons()
    }

    private fun resetSingletons() {
        stopKoin()
        PolicyRepository.setInstance(null)
        FortressSessionController.resetForTesting()
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { android.os.SystemClock.elapsedRealtime() }
        TrustedTimeProvider.wallTimeProvider = { System.currentTimeMillis() }
        CurfewAppResolver.elapsedRealtimeProvider = { android.os.SystemClock.elapsedRealtime() }
        CurfewAppResolver.invalidateCache()
        val qrInstanceField = SelfControlQrManager::class.java.getDeclaredField("instance")
        qrInstanceField.isAccessible = true
        qrInstanceField.set(null, null)
    }

    private fun calendarAt(hour: Int, minute: Int, dayOffset: Int = 0): Calendar {
        return Calendar.getInstance(TimeZone.getTimeZone(CurfewConfig.DEFAULT_TIMEZONE_ID)).apply {
            set(2026, Calendar.MAY, 13 + dayOffset, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }
    }

    @Test
    fun resolve_nightCurfewVsEmergencyVsCustomFortressInternetCut() {
        val studyCutOff = FortressProfile(
            id = "study_no_cut",
            name = "Study",
            durationMinutes = 45,
            isEmergency = false,
            isInternetCutEnabled = false,
            allowedPackages = setOf("com.xodo.pdf.reader", "com.whatsapp")
        )
        val studyCutOn = FortressProfile(
            id = "study_cut",
            name = "Deep Focus",
            durationMinutes = 45,
            isEmergency = false,
            isInternetCutEnabled = true,
            allowedPackages = setOf("com.xodo.pdf.reader", "com.whatsapp"),
            vpnBypassPackages = setOf("com.whatsapp")
        )
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isCurfewEnabled = true,
            curfewStartHour = 20,
            curfewStartMinute = 0,
            curfewEndHour = 7,
            curfewEndMinute = 0,
            isVpnBlackholeEnabled = true,
            customCurfewWhitelistPackages = setOf("com.whatsapp", "com.islamicapp.moshafy"),
            curfewVpnBypassPackages = setOf("com.whatsapp"),
            fortressesConfig = FortressesConfig.default().upsert(studyCutOff).upsert(studyCutOn)
        )
        repository.updateLocalPolicyWithoutEnforcing(policy)

        val nightCal = calendarAt(22, 0)
        val dayCal = calendarAt(14, 0)
        fakeWallMs = nightCal.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)

        val nightOnly = EffectiveRestrictionResolver.resolve(context, nightCal, policy)
        assertTrue(nightOnly.isBlockActive)
        assertTrue(nightOnly.shouldCutInternet)
        assertTrue(nightOnly.isNightCurfewActive)
        assertNull(nightOnly.activeFortress)
        assertEquals(setOf("com.whatsapp", "com.islamicapp.moshafy"), nightOnly.effectiveAllowedUserApps)
        assertEquals(setOf("com.whatsapp", context.packageName), nightOnly.effectiveVpnBypassPackages)

        fakeWallMs = dayCal.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)
        FortressSessionController.startFortress(context, studyCutOff)
        val customNoCut = EffectiveRestrictionResolver.resolve(context, dayCal, policy)
        assertTrue(customNoCut.isBlockActive)
        assertFalse(customNoCut.shouldCutInternet)
        assertEquals(setOf("com.xodo.pdf.reader", "com.whatsapp"), customNoCut.effectiveAllowedUserApps)
        assertEquals(setOf(context.packageName), customNoCut.effectiveVpnBypassPackages)

        FortressSessionController.clearForTeardown(context)
        FortressSessionController.startFortress(context, studyCutOn)
        val customWithCut = EffectiveRestrictionResolver.resolve(context, dayCal, policy)
        assertTrue(customWithCut.isBlockActive)
        assertTrue(customWithCut.shouldCutInternet)
        assertEquals(setOf("com.whatsapp", context.packageName), customWithCut.effectiveVpnBypassPackages)

        FortressSessionController.clearForTeardown(context)
        FortressSessionController.startFortress(context, FortressProfile.defaultEmergency())
        val emergencyOnly = EffectiveRestrictionResolver.resolve(context, dayCal, policy)
        assertTrue(emergencyOnly.isBlockActive)
        assertTrue(emergencyOnly.shouldCutInternet)
        assertTrue(emergencyOnly.effectiveAllowedUserApps.isEmpty())
        assertEquals(setOf(context.packageName), emergencyOnly.effectiveVpnBypassPackages)
    }

    @Test
    fun resolve_nightCurfewPlusFortress_enforcesStrictestWinsIntersection() {
        val customFortress = FortressProfile(
            id = "focus",
            name = "Focus",
            durationMinutes = 60,
            isEmergency = false,
            isInternetCutEnabled = false,
            allowedPackages = setOf("com.whatsapp", "com.xodo.pdf.reader", "com.android.chrome", "com.blocked.app")
        )
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isCurfewEnabled = true,
            curfewStartHour = 20,
            curfewStartMinute = 0,
            curfewEndHour = 7,
            curfewEndMinute = 0,
            isVpnBlackholeEnabled = true,
            customCurfewWhitelistPackages = setOf("com.whatsapp", "com.islamicapp.moshafy", "com.android.chrome", "com.blocked.app"),
            curfewVpnBypassPackages = setOf("com.whatsapp", "com.android.chrome", "com.blocked.app"),
            customBlacklistPackages = setOf("com.blocked.app"),
            fortressesConfig = FortressesConfig.default().upsert(customFortress)
        )
        repository.updateLocalPolicyWithoutEnforcing(policy)

        val nightCal = calendarAt(23, 0)
        fakeWallMs = nightCal.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)
        FortressSessionController.startFortress(context, customFortress)

        val mergedCustom = EffectiveRestrictionResolver.resolve(context, nightCal, policy)
        assertTrue(mergedCustom.isNightCurfewActive)
        assertNotNull(mergedCustom.activeFortress)
        assertTrue(mergedCustom.shouldCutInternet)
        assertEquals(setOf("com.whatsapp", "com.android.chrome"), mergedCustom.effectiveAllowedUserApps)
        assertEquals(
            setOf("com.whatsapp", "com.android.chrome", context.packageName),
            mergedCustom.effectiveVpnBypassPackages
        )

        // Adding Emergency Fortress kills all allowed apps and restricts VPN bypass to self only
        FortressSessionController.clearForTeardown(context)
        FortressSessionController.startFortress(context, FortressProfile.defaultEmergency())
        val mergedEmergency = EffectiveRestrictionResolver.resolve(context, nightCal, policy)
        assertTrue(mergedEmergency.shouldCutInternet)
        assertTrue(mergedEmergency.effectiveAllowedUserApps.isEmpty())
        assertEquals(setOf(context.packageName), mergedEmergency.effectiveVpnBypassPackages)
    }

    @Test
    fun curfewWindowOverride_unlocksCurrentWindowOnlyWithoutAffectingNextNightOrFortress() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isCurfewEnabled = true,
            curfewStartHour = 20,
            curfewStartMinute = 0,
            curfewEndHour = 7,
            curfewEndMinute = 0,
            timeZoneId = CurfewConfig.DEFAULT_TIMEZONE_ID,
            isSupervised = false,
            customCurfewWhitelistPackages = setOf("com.whatsapp")
        )
        repository.updateLocalPolicyWithoutEnforcing(policy)

        val night1 = calendarAt(22, 0, dayOffset = 0)
        fakeWallMs = night1.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)

        FortressSessionController.startFortress(context, FortressProfile.defaultEmergency())
        assertTrue(CurfewEnforcer.unlockCurfewForCurrentWindowDirect(context))

        // Curfew window overridden, but active Fortress keeps block ON
        val duringOverrideWithFortress = EffectiveRestrictionResolver.resolve(context, night1, policy)
        assertFalse(duringOverrideWithFortress.isNightCurfewActive)
        assertTrue(duringOverrideWithFortress.isBlockActive)
        assertNotNull(duringOverrideWithFortress.activeFortress)

        // Once Fortress ends, Night 1 remains unlocked until 07:00
        FortressSessionController.clearForTeardown(context)
        val night1Later = calendarAt(2, 0, dayOffset = 1)
        fakeWallMs = night1Later.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)
        assertFalse(EffectiveRestrictionResolver.resolve(context, night1Later, policy).isNightCurfewActive)

        // Subsequent night window reactivates automatically once windowEndWallMs passes
        val night2 = calendarAt(21, 0, dayOffset = 1)
        fakeWallMs = night2.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)
        assertTrue(EffectiveRestrictionResolver.resolve(context, night2, policy).isNightCurfewActive)
    }

    @Test
    fun fortressUnlockGates_enforceEmergencyQrCustomDirectAndGuardianPermissions() {
        val custom = FortressProfile(id = "custom", name = "Custom", durationMinutes = 30)
        val qrManager = SelfControlQrManager.getInstance(context)
        val qrToken = qrManager.generateAndSaveNewToken()

        // 1. Standalone with QR OFF: Emergency rejects direct, Custom allows direct
        repository.updateLocalPolicyWithoutEnforcing(DevicePolicyBundle.defaultPolicy())
        qrManager.setQrLockEnabled(false)

        FortressSessionController.startFortress(context, FortressProfile.defaultEmergency())
        assertFalse(FortressSessionController.unlockActiveFortressDirectWhenAllowed(context))
        assertTrue(FortressSessionController.isFortressActive(context))

        FortressSessionController.clearForTeardown(context)
        FortressSessionController.startFortress(context, custom)
        assertTrue(FortressSessionController.unlockActiveFortressDirectWhenAllowed(context))
        assertFalse(FortressSessionController.isFortressActive(context))

        // 2. QR ON: Custom rejects direct, allows valid QR; Emergency allows valid QR
        qrManager.setQrLockEnabled(true)
        assertTrue(
            lockStore.setRuleFor(
                LockTargetIds.FORTRESS_EARLY_UNLOCK,
                TargetLockRule(setOf(SelfControlLockType.QR_CODE))
            )
        )
        FortressSessionController.startFortress(context, custom)
        assertFalse(FortressSessionController.unlockActiveFortressDirectWhenAllowed(context))
        assertFalse(FortressSessionController.unlockActiveFortressWithQrToken(context, "bad_token"))
        assertTrue(FortressSessionController.unlockActiveFortressWithQrToken(context, qrToken))

        FortressSessionController.startFortress(context, FortressProfile.defaultEmergency())
        assertTrue(FortressSessionController.unlockActiveFortressWithQrToken(context, qrToken))

        // 3. Supervised with selfControlFortressUnlockAllowed == false: rejects even valid QR and direct
        repository.updateLocalPolicyWithoutEnforcing(
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = true,
                guardianUid = "guardian-1",
                isSelfControlAllowed = true,
                selfControlFortressUnlockAllowed = false
            )
        )
        FortressSessionController.startFortress(context, custom)
        assertFalse(FortressSessionController.unlockActiveFortressWithQrToken(context, qrToken))
        qrManager.setQrLockEnabled(false)
        lockStore.removeRuleFor(LockTargetIds.FORTRESS_EARLY_UNLOCK)
        assertFalse(FortressSessionController.unlockActiveFortressDirectWhenAllowed(context))
        assertTrue(FortressSessionController.isFortressActive(context))
    }

    @Test
    fun curfewAppResolver_grantsEssentialOnlyImmunityWithoutAutoExemptingBrowsersMediaOrReadingApps() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            customCurfewWhitelistPackages = emptySet(),
            customBlacklistPackages = setOf("com.custom.blacklisted")
        )
        repository.updateLocalPolicyWithoutEnforcing(policy)

        val essentialOnly = CurfewAppResolver.resolveEssentialImmunePackages(context, forceRefresh = true)
        assertTrue(essentialOnly.contains(context.packageName))
        assertTrue(essentialOnly.contains("com.google.android.deskclock"))
        assertTrue(essentialOnly.contains("com.android.settings"))
        assertFalse(essentialOnly.contains("com.google.android.apps.photos"))
        assertFalse(essentialOnly.contains("com.android.vending"))
        assertFalse(essentialOnly.contains("com.google.android.apps.searchlite"))
        assertFalse(essentialOnly.contains("com.custom.blacklisted"))

        val nonEssentialApps = listOf(
            "com.android.chrome",
            "com.google.android.youtube",
            "org.schabi.newpipe",
            "org.schabi.newpipe.debug",
            "com.mxtech.videoplayer.ad",
            "in.krosbits.musicolet",
            "com.xodo.pdf.reader",
            "com.islamicapp.moshafy"
        )
        val nightNoWhitelist = EffectiveRestrictionResolver.resolve(context, calendarAt(22, 0), policy)
        val nightImmune = CurfewAppResolver.resolveImmunePackages(context, nightNoWhitelist, forceRefresh = true)
        for (pkg in nonEssentialApps) {
            assertFalse("Essential immunity must not include $pkg", essentialOnly.contains(pkg))
            assertFalse("Night curfew must not auto-exempt $pkg unless whitelisted", nightImmune.contains(pkg))
        }

        val customFortress = FortressProfile(
            id = "study",
            name = "Study",
            durationMinutes = 60,
            isInternetCutEnabled = false,
            allowedPackages = setOf("com.xodo.pdf.reader")
        )
        val fortressPolicy = policy.copy(fortressesConfig = FortressesConfig.default().upsert(customFortress))
        repository.updateLocalPolicyWithoutEnforcing(fortressPolicy)
        FortressSessionController.startFortress(context, customFortress)

        val fortressProfile = EffectiveRestrictionResolver.resolve(context, calendarAt(14, 0), fortressPolicy)
        val fortressImmune = CurfewAppResolver.resolveImmunePackages(context, fortressProfile, forceRefresh = true)
        assertTrue(fortressImmune.contains("com.xodo.pdf.reader"))
        assertFalse(fortressImmune.contains("org.schabi.newpipe"))
        assertFalse(fortressImmune.contains("com.android.chrome"))
    }

    @Test
    fun curfewWindowUnlockWithQrAndSectionGates_respectGuardianPermissions() {
        val nightWallMs = calendarAt(23, 0).timeInMillis
        TrustedTimeProvider.wallTimeProvider = { nightWallMs }
        TrustedTimeProvider.setAnchorForTesting(nightWallMs, fakeElapsedMs)

        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian-1",
            isSelfControlAllowed = true,
            selfControlFortressesAllowed = false,
            selfControlFortressUnlockAllowed = false,
            isCurfewEnabled = true,
            curfewStartHour = 21,
            curfewStartMinute = 0,
            curfewEndHour = 7,
            curfewEndMinute = 0,
            timeZoneId = CurfewConfig.DEFAULT_TIMEZONE_ID
        )
        repository.updateLocalPolicyWithoutEnforcing(policy)

        assertFalse(SelfControlAccessGateRegistry.isSectionPermitted(context, SelfControlSection.FORTRESSES))
        assertFalse(SelfControlAccessGateRegistry.isSectionPermitted(context, SelfControlSection.FORTRESS_UNLOCK))
        assertFalse(CurfewEnforcer.unlockCurfewForCurrentWindowWithQr(context, "ANY_TOKEN"))

        val allowedPolicy = policy.copy(
            selfControlFortressesAllowed = true,
            selfControlFortressUnlockAllowed = true
        )
        repository.updateLocalPolicyWithoutEnforcing(allowedPolicy)
        assertTrue(SelfControlAccessGateRegistry.isSectionPermitted(context, SelfControlSection.FORTRESSES))
        assertTrue(SelfControlAccessGateRegistry.isSectionPermitted(context, SelfControlSection.FORTRESS_UNLOCK))

        val qrPrefs = context.getSharedPreferences(SelfControlQrManager.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        val sha256 = java.security.MessageDigest.getInstance("SHA-256")
            .digest("CURFEW_QR_OK".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        qrPrefs.edit()
            .putBoolean(SelfControlQrManager.KEY_QR_LOCK_ENABLED, true)
            .putString(SelfControlQrManager.KEY_SAVED_TOKEN_HASH, sha256)
            .commit()
        assertTrue(
            lockStore.setRuleFor(
                LockTargetIds.CURFEW_EARLY_UNLOCK,
                TargetLockRule(setOf(SelfControlLockType.QR_CODE))
            )
        )

        assertFalse(CurfewEnforcer.unlockCurfewForCurrentWindowWithQr(context, "BAD"))
        assertTrue(CurfewEnforcer.unlockCurfewForCurrentWindowWithQr(context, "CURFEW_QR_OK"))
        assertTrue(CurfewWindowOverrideStore.isWindowOverridden(context, nightWallMs))
    }

    @Test
    fun resolve_singleBlockListFortressAndNightCurfew_doNotCutInternetOrRestrictStores() {
        val blockedFortressApps = setOf("com.instagram.android", "com.zhiliaoapp.musically")
        val blockListFortress = FortressProfile(
            id = "social_block",
            name = "Social Block",
            durationMinutes = 45,
            isEmergency = false,
            isInternetCutEnabled = true, // normalized away in BLOCK_LIST
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = blockedFortressApps
        )
        val blockedCurfewApps = setOf("com.google.android.youtube", "com.reddit.frontpage")
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isCurfewEnabled = true,
            curfewStartHour = 20,
            curfewStartMinute = 0,
            curfewEndHour = 7,
            curfewEndMinute = 0,
            isVpnBlackholeEnabled = true,
            curfewAppMode = FortressAppMode.BLOCK_LIST,
            customCurfewBlacklistPackages = blockedCurfewApps,
            fortressesConfig = FortressesConfig.default().upsert(blockListFortress)
        )
        repository.updateLocalPolicyWithoutEnforcing(policy)

        // 1. Single BLOCK_LIST Night Curfew
        val nightCal = calendarAt(22, 0)
        fakeWallMs = nightCal.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)

        val curfewOnly = EffectiveRestrictionResolver.resolve(context, nightCal, policy)
        assertTrue(curfewOnly.isBlockActive)
        assertTrue(curfewOnly.isNightCurfewActive)
        assertFalse(curfewOnly.shouldCutInternet)
        assertFalse(curfewOnly.shouldRestrictAppStoresAndSearch)
        assertEquals(EffectiveAppPolicy.BlockList(blockedCurfewApps), curfewOnly.appPolicy)
        assertTrue(curfewOnly.isPackageTargeted("com.google.android.youtube", emptySet()))
        assertFalse(curfewOnly.isPackageTargeted("com.whatsapp", emptySet()))

        // 2. Single BLOCK_LIST Fortress during the day
        val dayCal = calendarAt(14, 0)
        fakeWallMs = dayCal.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)
        FortressSessionController.startFortress(context, blockListFortress)

        val fortressOnly = EffectiveRestrictionResolver.resolve(context, dayCal, policy)
        assertTrue(fortressOnly.isBlockActive)
        assertFalse(fortressOnly.isNightCurfewActive)
        assertFalse(fortressOnly.shouldCutInternet)
        assertFalse(fortressOnly.shouldRestrictAppStoresAndSearch)
        assertEquals(EffectiveAppPolicy.BlockList(blockedFortressApps), fortressOnly.appPolicy)
        assertTrue(fortressOnly.isPackageTargeted("com.instagram.android", emptySet()))
        assertFalse(fortressOnly.isPackageTargeted("com.xodo.pdf.reader", emptySet()))
    }

    @Test
    fun resolve_allowListIntersectBlockList_yieldsAllowListMinusBlockedAndRestrictsStores() {
        val blockListFortress = FortressProfile(
            id = "block_social",
            name = "Block Social",
            durationMinutes = 60,
            isEmergency = false,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("com.whatsapp", "com.instagram.android")
        )
        val allowListFortress = FortressProfile(
            id = "allow_study",
            name = "Allow Study",
            durationMinutes = 60,
            isEmergency = false,
            isInternetCutEnabled = false,
            appMode = FortressAppMode.ALLOW_LIST,
            allowedPackages = setOf("com.whatsapp", "com.xodo.pdf.reader")
        )

        val nightCal = calendarAt(22, 30)
        fakeWallMs = nightCal.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)

        // Case A: Night Curfew ALLOW_LIST {whatsapp, moshafy} ∩ Fortress BLOCK_LIST {whatsapp, instagram}
        // => AllowList({moshafy})
        val policyCurfewAllow = DevicePolicyBundle.defaultPolicy().copy(
            isCurfewEnabled = true,
            curfewStartHour = 20,
            curfewStartMinute = 0,
            curfewEndHour = 7,
            curfewEndMinute = 0,
            isVpnBlackholeEnabled = true,
            curfewAppMode = FortressAppMode.ALLOW_LIST,
            customCurfewWhitelistPackages = setOf("com.whatsapp", "com.islamicapp.moshafy"),
            fortressesConfig = FortressesConfig.default().upsert(blockListFortress)
        )
        repository.updateLocalPolicyWithoutEnforcing(policyCurfewAllow)
        FortressSessionController.startFortress(context, blockListFortress)

        val resolvedA = EffectiveRestrictionResolver.resolve(context, nightCal, policyCurfewAllow)
        assertTrue(resolvedA.isBlockActive)
        assertTrue(resolvedA.shouldRestrictAppStoresAndSearch)
        assertEquals(EffectiveAppPolicy.AllowList(setOf("com.islamicapp.moshafy")), resolvedA.appPolicy)
        assertEquals(setOf("com.islamicapp.moshafy"), resolvedA.effectiveAllowedUserApps)

        // Case B: Night Curfew BLOCK_LIST {whatsapp, instagram} ∩ Fortress ALLOW_LIST {whatsapp, xodo}
        // => AllowList({xodo})
        FortressSessionController.clearForTeardown(context)
        val policyCurfewBlock = DevicePolicyBundle.defaultPolicy().copy(
            isCurfewEnabled = true,
            curfewStartHour = 20,
            curfewStartMinute = 0,
            curfewEndHour = 7,
            curfewEndMinute = 0,
            curfewAppMode = FortressAppMode.BLOCK_LIST,
            customCurfewBlacklistPackages = setOf("com.whatsapp", "com.instagram.android"),
            fortressesConfig = FortressesConfig.default().upsert(allowListFortress)
        )
        repository.updateLocalPolicyWithoutEnforcing(policyCurfewBlock)
        FortressSessionController.startFortress(context, allowListFortress)

        val resolvedB = EffectiveRestrictionResolver.resolve(context, nightCal, policyCurfewBlock)
        assertTrue(resolvedB.isBlockActive)
        assertTrue(resolvedB.shouldRestrictAppStoresAndSearch)
        assertEquals(EffectiveAppPolicy.AllowList(setOf("com.xodo.pdf.reader")), resolvedB.appPolicy)
        assertEquals(setOf("com.xodo.pdf.reader"), resolvedB.effectiveAllowedUserApps)
    }

    @Test
    fun resolve_blockListIntersectBlockList_unionsBlockedAppsWithoutInternetCutOrStoreRestriction() {
        val blockFortress = FortressProfile(
            id = "block_fortress",
            name = "Block Fortress",
            durationMinutes = 60,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("com.instagram.android", "com.zhiliaoapp.musically")
        )
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isCurfewEnabled = true,
            curfewStartHour = 20,
            curfewStartMinute = 0,
            curfewEndHour = 7,
            curfewEndMinute = 0,
            curfewAppMode = FortressAppMode.BLOCK_LIST,
            customCurfewBlacklistPackages = setOf("com.google.android.youtube", "com.instagram.android"),
            fortressesConfig = FortressesConfig.default().upsert(blockFortress)
        )
        repository.updateLocalPolicyWithoutEnforcing(policy)

        val nightCal = calendarAt(22, 30)
        fakeWallMs = nightCal.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)
        FortressSessionController.startFortress(context, blockFortress)

        val resolved = EffectiveRestrictionResolver.resolve(context, nightCal, policy)
        assertTrue(resolved.isBlockActive)
        assertFalse(resolved.shouldCutInternet)
        assertFalse(resolved.shouldRestrictAppStoresAndSearch)
        assertEquals(
            EffectiveAppPolicy.BlockList(
                setOf("com.instagram.android", "com.zhiliaoapp.musically", "com.google.android.youtube")
            ),
            resolved.appPolicy
        )
    }

    @Test
    fun resolve_signatureChangesOnAppModeOrBlockedPackagesChange() {
        val dayCal = calendarAt(14, 0)
        fakeWallMs = dayCal.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)

        val pkgSet = setOf("com.instagram.android")
        val allowFortress = FortressProfile(
            id = "f1",
            name = "F1",
            durationMinutes = 30,
            isInternetCutEnabled = false,
            appMode = FortressAppMode.ALLOW_LIST,
            allowedPackages = pkgSet
        )
        val blockFortress1 = FortressProfile(
            id = "f1",
            name = "F1",
            durationMinutes = 30,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = pkgSet
        )
        val blockFortress2 = FortressProfile(
            id = "f1",
            name = "F1",
            durationMinutes = 30,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("com.instagram.android", "com.snapchat.android")
        )

        val policyAllow = DevicePolicyBundle.defaultPolicy().copy(
            fortressesConfig = FortressesConfig.default().upsert(allowFortress)
        )
        FortressSessionController.startFortress(context, allowFortress)
        val sigAllow = EffectiveRestrictionResolver.resolve(context, dayCal, policyAllow).signature

        val policyBlock1 = DevicePolicyBundle.defaultPolicy().copy(
            fortressesConfig = FortressesConfig.default().upsert(blockFortress1)
        )
        val sigBlock1 = EffectiveRestrictionResolver.resolve(context, dayCal, policyBlock1).signature

        val policyBlock2 = DevicePolicyBundle.defaultPolicy().copy(
            fortressesConfig = FortressesConfig.default().upsert(blockFortress2)
        )
        val sigBlock2 = EffectiveRestrictionResolver.resolve(context, dayCal, policyBlock2).signature

        assertNotEquals(sigAllow, sigBlock1)
        assertNotEquals(sigBlock1, sigBlock2)
    }

    @Test
    fun resolve_explicitlyExemptedRestrictedBrowsers_areAllowedAndRespectCustomBlacklist() {
        val dayCal = calendarAt(14, 0)
        fakeWallMs = dayCal.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)

        // 1. Emergency Fortress with Chrome explicitly allowed
        val emergencyWithChrome = FortressProfile.defaultEmergency().copy(
            allowedPackages = setOf("com.android.chrome")
        )
        val emergencyPolicy = DevicePolicyBundle.defaultPolicy().copy(
            fortressesConfig = FortressesConfig.default().upsert(emergencyWithChrome)
        )
        repository.updateLocalPolicyWithoutEnforcing(emergencyPolicy)
        FortressSessionController.startFortress(context, emergencyWithChrome)

        val emergencyProfile = EffectiveRestrictionResolver.resolve(context, dayCal, emergencyPolicy)
        assertEquals(setOf("com.android.chrome"), emergencyProfile.effectiveAllowedUserApps)
        assertEquals(setOf(context.packageName), emergencyProfile.effectiveVpnBypassPackages)
        assertTrue(
            CurfewAppResolver.resolveImmunePackages(context, emergencyProfile, forceRefresh = true)
                .contains("com.android.chrome")
        )
        assertFalse(CurfewAppResolver.isPackageTargetedForSuspension(context, "com.android.chrome", emergencyProfile))

        // 2. Custom Fortress (ALLOW_LIST) with Chrome and Brave allowed, Chrome in VPN bypass
        FortressSessionController.clearForTeardown(context)
        val customAllowFortress = FortressProfile(
            id = "allow_browsers",
            name = "Allow Browsers",
            durationMinutes = 60,
            isEmergency = false,
            isInternetCutEnabled = true,
            appMode = FortressAppMode.ALLOW_LIST,
            allowedPackages = setOf("com.android.chrome", "com.brave.browser"),
            vpnBypassPackages = setOf("com.android.chrome")
        )
        val customPolicy = DevicePolicyBundle.defaultPolicy().copy(
            fortressesConfig = FortressesConfig.default().upsert(customAllowFortress)
        )
        repository.updateLocalPolicyWithoutEnforcing(customPolicy)
        FortressSessionController.startFortress(context, customAllowFortress)

        val customProfile = EffectiveRestrictionResolver.resolve(context, dayCal, customPolicy)
        assertEquals(setOf("com.android.chrome", "com.brave.browser"), customProfile.effectiveAllowedUserApps)
        assertEquals(setOf("com.android.chrome", context.packageName), customProfile.effectiveVpnBypassPackages)

        // 3. Adding Brave to customBlacklistPackages strips it from allowed & VPN bypass and targets it
        val blacklistedPolicy = customPolicy.copy(
            customBlacklistPackages = setOf("com.brave.browser")
        )
        repository.updateLocalPolicyWithoutEnforcing(blacklistedPolicy)
        val blacklistedProfile = EffectiveRestrictionResolver.resolve(context, dayCal, blacklistedPolicy)
        assertEquals(setOf("com.android.chrome"), blacklistedProfile.effectiveAllowedUserApps)
        assertEquals(setOf("com.android.chrome", context.packageName), blacklistedProfile.effectiveVpnBypassPackages)
        assertTrue(blacklistedProfile.isPackageTargeted("com.brave.browser", blacklistedPolicy.customBlacklistPackages))
        assertFalse(blacklistedProfile.isPackageTargeted("com.android.chrome", blacklistedPolicy.customBlacklistPackages))
    }

    @Test
    fun blockListMode_doesNotForceTargetRestrictedBrowsersUnlessExplicitlyBlocked() {
        val nightCal = calendarAt(22, 0)
        fakeWallMs = nightCal.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)

        // 1. Night Curfew BLOCK_LIST without Chrome in blocked list
        val curfewBlockPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isCurfewEnabled = true,
            curfewStartHour = 20,
            curfewStartMinute = 0,
            curfewEndHour = 7,
            curfewEndMinute = 0,
            curfewAppMode = FortressAppMode.BLOCK_LIST,
            customCurfewBlacklistPackages = setOf("com.instagram.android")
        )
        repository.updateLocalPolicyWithoutEnforcing(curfewBlockPolicy)

        val curfewProfile = EffectiveRestrictionResolver.resolve(context, nightCal, curfewBlockPolicy)
        assertFalse(CurfewAppResolver.isPackageTargetedForSuspension(context, "com.android.chrome", curfewProfile))
        assertTrue(CurfewAppResolver.isPackageTargetedForSuspension(context, "com.instagram.android", curfewProfile))

        // 2. Custom Fortress BLOCK_LIST without Chrome in blockedPackages
        val dayCal = calendarAt(14, 0)
        fakeWallMs = dayCal.timeInMillis
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)

        val fortressWithoutChrome = FortressProfile(
            id = "block_social",
            name = "Block Social",
            durationMinutes = 60,
            isEmergency = false,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("com.instagram.android")
        )
        val fortressPolicy = DevicePolicyBundle.defaultPolicy().copy(
            fortressesConfig = FortressesConfig.default().upsert(fortressWithoutChrome)
        )
        repository.updateLocalPolicyWithoutEnforcing(fortressPolicy)
        FortressSessionController.startFortress(context, fortressWithoutChrome)

        val fortressProfile = EffectiveRestrictionResolver.resolve(context, dayCal, fortressPolicy)
        assertFalse(CurfewAppResolver.isPackageTargetedForSuspension(context, "com.android.chrome", fortressProfile))
        assertTrue(CurfewAppResolver.isPackageTargetedForSuspension(context, "com.instagram.android", fortressProfile))

        // 3. Adding Chrome to blockedPackages targets it
        FortressSessionController.clearForTeardown(context)
        val fortressWithChrome = fortressWithoutChrome.copy(
            blockedPackages = setOf("com.instagram.android", "com.android.chrome")
        )
        val fortressWithChromePolicy = DevicePolicyBundle.defaultPolicy().copy(
            fortressesConfig = FortressesConfig.default().upsert(fortressWithChrome)
        )
        repository.updateLocalPolicyWithoutEnforcing(fortressWithChromePolicy)
        FortressSessionController.startFortress(context, fortressWithChrome)

        val fortressWithChromeProfile = EffectiveRestrictionResolver.resolve(context, dayCal, fortressWithChromePolicy)
        assertTrue(CurfewAppResolver.isPackageTargetedForSuspension(context, "com.android.chrome", fortressWithChromeProfile))
    }
}
