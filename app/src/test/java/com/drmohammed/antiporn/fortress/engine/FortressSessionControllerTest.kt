package com.drmohammed.antiporn.fortress.engine

import android.content.Context
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.model.FortressProfile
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

class FortressSessionControllerTest {

    private lateinit var context: FakeTestApplicationContext
    private lateinit var lockStore: SelfControlLockStore
    private var fakeElapsedMs = 10_000L
    private var fakeWallMs = 1_790_000_000_000L
    private var fakeBootCount = 3

    @Before
    fun setUp() {
        stopKoin()
        FortressSessionController.resetForTesting()
        context = FakeTestApplicationContext()
        FortressSessionController.elapsedProvider = { fakeElapsedMs }
        FortressSessionController.wallProvider = { fakeWallMs }
        FortressSessionController.bootCountProvider = { fakeBootCount }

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
    }

    @After
    fun tearDown() {
        stopKoin()
        PolicyRepository.setInstance(null)
        SelfControlAccessGateRegistry.isSelfControlAllowedWhenSupervised = true
        val qrInstanceField = SelfControlQrManager::class.java.getDeclaredField("instance")
        qrInstanceField.isAccessible = true
        qrInstanceField.set(null, null)
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { android.os.SystemClock.elapsedRealtime() }
        TrustedTimeProvider.wallTimeProvider = { System.currentTimeMillis() }
        FortressSessionController.resetForTesting()
    }

    @Test
    fun startFortress_enforcesSingleActiveSessionAndIsIdempotentForSameId() {
        val emergency = FortressProfile.defaultEmergency()
        val study = FortressProfile(id = "study", name = "Study", durationMinutes = 45)

        val firstEnd = FortressSessionController.startFortress(context, emergency)
        assertTrue(firstEnd > 0L)
        assertEquals(firstEnd, FortressSessionController.startFortress(context, emergency))

        val secondStartResult = FortressSessionController.startFortress(context, study)
        assertEquals(0L, secondStartResult)
        assertEquals(FortressProfile.EMERGENCY_FORTRESS_ID, FortressSessionController.getActiveSession(context)?.fortressId)
    }

    @Test
    fun extendActiveFortress_extendsByActiveProfileDurationAndReturnsZeroWhenIdle() {
        assertEquals(0L, FortressSessionController.extendActiveFortress(context))

        val custom = FortressProfile(id = "reading", name = "Reading", durationMinutes = 45)
        val initialEnd = FortressSessionController.startFortress(context, custom)
        assertEquals(fakeElapsedMs + 45 * 60_000L, initialEnd)

        fakeElapsedMs += 5 * 60_000L
        fakeWallMs += 5 * 60_000L
        val extendedEnd = FortressSessionController.extendActiveFortress(context)
        assertEquals(initialEnd + 45 * 60_000L, extendedEnd)
        assertEquals(85 * 60_000L, FortressSessionController.remainingMs(context))
    }

    @Test
    fun migrateLegacyNapSessionIfNeeded_migratesOnceAndMarksMigrated() {
        val legacyPrefs = context.getSharedPreferences("antiporn_nap_prefs", Context.MODE_PRIVATE)
        val napEndElapsed = fakeElapsedMs + 3_600_000L
        val napEndWall = fakeWallMs + 3_600_000L
        legacyPrefs.edit()
            .putBoolean("key_nap_active", true)
            .putLong("key_nap_start_elapsed", fakeElapsedMs)
            .putLong("key_nap_end_elapsed", napEndElapsed)
            .putLong("key_nap_end_wall_ms", napEndWall)
            .putInt("key_nap_boot_count", fakeBootCount)
            .commit()

        val migrated = FortressSessionController.getActiveSession(context)
        assertNotNull(migrated)
        assertEquals(FortressProfile.EMERGENCY_FORTRESS_ID, migrated?.fortressId)
        assertTrue(migrated?.isEmergency ?: false)
        assertEquals(napEndWall, migrated?.endWallMs)

        assertFalse(legacyPrefs.getBoolean("key_nap_active", true))
        assertTrue(legacyPrefs.getBoolean("key_nap_migrated_to_fortress", false))

        // Clearing the migrated session must NOT re-trigger migration from legacy prefs
        FortressSessionController.clearForTeardown(context)
        FortressSessionController.resetForTesting()
        FortressSessionController.elapsedProvider = { fakeElapsedMs }
        FortressSessionController.wallProvider = { fakeWallMs }
        FortressSessionController.bootCountProvider = { fakeBootCount }
        assertNull(FortressSessionController.getActiveSession(context))
    }

    @Test
    fun bootCountMismatchAndClockRollback_preservesUnexpiredAndExpiresElapsed() {
        val emergency = FortressProfile.defaultEmergency().copy(durationMinutes = 60)
        FortressSessionController.startFortress(context, emergency)

        // Wall-clock rollback while monotonic clock is still inside window -> stays active
        fakeWallMs -= 30 * 60_000L
        assertTrue(FortressSessionController.isFortressActive(context))

        // Reboot (bootCount increments) while wall clock is still inside window -> re-anchors elapsed and stays active
        fakeWallMs += 40 * 60_000L // 10 min after start
        fakeBootCount = 4
        fakeElapsedMs = 5_000L
        val sessionAfterReboot = FortressSessionController.getActiveSession(context)
        assertNotNull(sessionAfterReboot)
        assertEquals(50 * 60_000L, sessionAfterReboot?.remainingMs)

        // Reboot after wall clock passed endWall -> expires and clears synchronously
        fakeBootCount = 5
        fakeElapsedMs = 2_000L
        fakeWallMs += 60 * 60_000L
        assertFalse(FortressSessionController.isFortressActive(context))
        assertNull(FortressSessionController.activeSessionFlow.value)
    }

    @Test
    fun clearForTeardown_clearsSessionSynchronously() {
        val custom = FortressProfile(id = "focus", name = "Focus", durationMinutes = 30)
        FortressSessionController.startFortress(context, custom)
        assertTrue(FortressSessionController.isFortressActive(context))
        assertNotNull(FortressSessionController.activeSessionFlow.value)

        FortressSessionController.clearForTeardown(context)

        assertFalse(FortressSessionController.isFortressActive(context))
        assertNull(FortressSessionController.activeSessionFlow.value)
        assertEquals(0L, FortressSessionController.remainingMs(context))
        val prefs = context.getSharedPreferences(FortressSessionPrefsStore.PREFS_NAME, Context.MODE_PRIVATE)
        assertFalse(prefs.getBoolean(FortressSessionPrefsStore.KEY_ACTIVE, true))
        assertFalse(prefs.contains(FortressSessionPrefsStore.KEY_FORTRESS_ID))
    }

    @Test
    fun bootCountUnavailable_rebootPastEndWallWhenElapsedExceedsStartElapsed_expiresSession() {
        fakeBootCount = -1
        fakeElapsedMs = 15_000L
        val custom = FortressProfile(id = "study", name = "Study", durationMinutes = 60)
        FortressSessionController.startFortress(context, custom)

        // Simulate device powered off for 2 hours and booted again; elapsedNow (20_000L) > startElapsed (15_000L)
        fakeElapsedMs = 20_000L
        fakeWallMs += 2 * 60 * 60_000L

        assertFalse(FortressSessionController.isFortressActive(context))
        assertNull(FortressSessionController.activeSessionFlow.value)
    }

    @Test
    fun unlockPathways_enforceEmergencyQrAndGuardianPermissions() {
        TrustedTimeProvider.elapsedRealtimeProvider = { fakeElapsedMs }
        TrustedTimeProvider.wallTimeProvider = { fakeWallMs }
        TrustedTimeProvider.setAnchorForTesting(fakeWallMs, fakeElapsedMs)
        val repo = PolicyRepository(context, FakeTestDevicePolicyDao(), FakeTestPartnerDao())
        PolicyRepository.setInstance(repo)

        // Emergency fortress cannot be unlocked directly even without QR or supervision
        FortressSessionController.startFortress(context, FortressProfile.defaultEmergency())
        assertFalse(FortressSessionController.unlockActiveFortressDirectWhenAllowed(context))
        assertTrue(FortressSessionController.unlockActiveFortressByGuardian(context))
        assertFalse(FortressSessionController.unlockActiveFortressByGuardian(context))

        // Custom fortress direct unlock fails when Guardian denies FORTRESS_UNLOCK
        repo.updateLocalPolicyWithoutEnforcing(
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = true,
                guardianUid = "g1",
                isSelfControlAllowed = true,
                selfControlFortressUnlockAllowed = false
            )
        )
        val custom = FortressProfile(id = "focus", name = "Focus", durationMinutes = 30)
        FortressSessionController.startFortress(context, custom)
        assertFalse(FortressSessionController.unlockActiveFortressDirectWhenAllowed(context))

        // Allowed when Guardian grants FORTRESS_UNLOCK and QR lock is off
        repo.updateLocalPolicyWithoutEnforcing(
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = true,
                guardianUid = "g1",
                isSelfControlAllowed = true,
                selfControlFortressUnlockAllowed = true
            )
        )
        assertTrue(FortressSessionController.unlockActiveFortressDirectWhenAllowed(context))
        assertFalse(FortressSessionController.isFortressActive(context))

        // With QR lock enabled, direct and emergency bypass fail; valid token succeeds
        val qrManager = SelfControlQrManager.getInstance(context)
        val qrPrefs = context.getSharedPreferences(SelfControlQrManager.PREFS_NAME, Context.MODE_PRIVATE)
        val sha256 = java.security.MessageDigest.getInstance("SHA-256")
            .digest("VALID_QR_TOKEN".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        qrPrefs.edit()
            .putBoolean(SelfControlQrManager.KEY_QR_LOCK_ENABLED, true)
            .putString(SelfControlQrManager.KEY_SAVED_TOKEN_HASH, sha256)
            .commit()
        assertTrue(
            lockStore.setRuleFor(
                LockTargetIds.FORTRESS_EARLY_UNLOCK,
                TargetLockRule(setOf(SelfControlLockType.QR_CODE))
            )
        )

        FortressSessionController.startFortress(context, custom)
        assertFalse(FortressSessionController.unlockActiveFortressDirectWhenAllowed(context))
        assertFalse(FortressSessionController.unlockActiveFortressViaEmergencyBypass(context))
        assertFalse(FortressSessionController.unlockActiveFortressWithQrToken(context, "WRONG_TOKEN"))
        assertTrue(FortressSessionController.unlockActiveFortressWithQrToken(context, "VALID_QR_TOKEN"))
        assertFalse(FortressSessionController.isFortressActive(context))

        // Emergency bypass requires a verified gate grant ([C-06]) AND QR lock cleared
        qrManager.setQrLockEnabled(false)
        lockStore.removeRuleFor(LockTargetIds.FORTRESS_EARLY_UNLOCK)
        FortressSessionController.startFortress(context, FortressProfile.defaultEmergency())
        assertFalse(FortressSessionController.unlockActiveFortressViaEmergencyBypass(context))
        assertTrue(FortressSessionController.isFortressActive(context))

        lockStore.grantVerifiedTargetAccess(LockTargetIds.FORTRESS_EARLY_UNLOCK)
        assertTrue(FortressSessionController.unlockActiveFortressViaEmergencyBypass(context))
        assertFalse(FortressSessionController.isFortressActive(context))
    }

    @Test
    fun getActiveSession_doesNotEmitFlowOnReadsDuringActiveSession() {
        val study = FortressProfile(id = "study", name = "Study", durationMinutes = 60)
        FortressSessionController.startFortress(context, study)
        val initialEmitted = FortressSessionController.activeSessionFlow.value
        assertNotNull(initialEmitted)

        // Advance clock while still active and call getActiveSession repeatedly (like RecyclerView bind)
        fakeElapsedMs += 5_000L
        fakeWallMs += 5_000L
        val read1 = FortressSessionController.getActiveSession(context)
        assertNotNull(read1)
        assertEquals(60 * 60_000L - 5_000L, read1?.remainingMs)
        // activeSessionFlow must keep the exact same reference so collectors don't re-enter layout
        assertTrue(FortressSessionController.activeSessionFlow.value === initialEmitted)

        // State transitions (extend / unlock) DO update activeSessionFlow
        FortressSessionController.extendActiveFortress(context)
        val afterExtend = FortressSessionController.activeSessionFlow.value
        assertNotNull(afterExtend)
        assertFalse(afterExtend === initialEmitted)

        assertTrue(FortressSessionController.unlockActiveFortressDirectWhenAllowed(context))
        assertNull(FortressSessionController.activeSessionFlow.value)
    }

    @Test
    fun offlineReboot_withUntrustedWallForwardTamper_preservesRemainingAndReconcilesOnNtp() {
        val startWall = fakeWallMs
        val emergency = FortressProfile.defaultEmergency().copy(durationMinutes = 60) // 60 minutes
        FortressSessionController.isWallTrustedProvider = { true }
        FortressSessionController.startFortress(context, emergency)

        // 10 minutes pass before shutdown
        fakeElapsedMs += 10 * 60_000L
        fakeWallMs += 10 * 60_000L
        FortressSessionController.checkpointOnShutdown(context)

        // Offline reboot where attacker jumps untrusted wall clock +48h past endWall
        fakeBootCount = 4
        fakeElapsedMs = 5_000L
        fakeWallMs = startWall + 48L * 3600_000L
        FortressSessionController.isWallTrustedProvider = { false }

        val offlineSession = FortressSessionController.getActiveSession(context)
        assertNotNull("Offline reboot with untrusted wall must NOT clear active Fortress", offlineSession)
        assertEquals(50 * 60_000L, offlineSession?.remainingMs)
        val prefs = context.getSharedPreferences(FortressSessionPrefsStore.PREFS_NAME, Context.MODE_PRIVATE)
        assertTrue(prefs.getBoolean(FortressSessionPrefsStore.KEY_NEEDS_TRUSTED_RECONCILE, false))

        // 5 minutes pass offline, then NTP syncs showing true wall is startWall + 20m (40m left)
        fakeElapsedMs += 5 * 60_000L
        fakeWallMs = startWall + 20 * 60_000L
        FortressSessionController.isWallTrustedProvider = { true }

        val reconciled = FortressSessionController.getActiveSession(context)
        assertNotNull(reconciled)
        assertEquals(40 * 60_000L, reconciled?.remainingMs)
        assertFalse(prefs.getBoolean(FortressSessionPrefsStore.KEY_NEEDS_TRUSTED_RECONCILE, true))
    }

    @Test
    fun offlineReboot_postNtpReconcile_expiresImmediatelyWhenTrueWallPastEndWall() {
        val startWall = fakeWallMs
        val emergency = FortressProfile.defaultEmergency() // 30 minutes
        FortressSessionController.isWallTrustedProvider = { true }
        FortressSessionController.startFortress(context, emergency)

        fakeElapsedMs += 10 * 60_000L
        fakeWallMs += 10 * 60_000L
        FortressSessionController.checkpointOnShutdown(context)

        // Offline reboot after 2 hours powered off, but NTP not yet synced
        fakeBootCount = 4
        fakeElapsedMs = 5_000L
        fakeWallMs = startWall + 2L * 3600_000L
        FortressSessionController.isWallTrustedProvider = { false }

        assertNotNull(FortressSessionController.getActiveSession(context))

        // NTP syncs and confirms true wall is 2 hours past start (past endWall) -> expires immediately
        FortressSessionController.isWallTrustedProvider = { true }
        assertNull(FortressSessionController.getActiveSession(context))
        assertFalse(FortressSessionController.isFortressActive(context))
        assertNull(FortressSessionController.activeSessionFlow.value)
    }

    @Test
    fun getActiveSession_hydratesFlowAfterColdStartAndTracksNaturalExpiryOnly() {
        val study = FortressProfile(id = "study", name = "Study", durationMinutes = 30)
        FortressSessionController.startFortress(context, study)
        val started = FortressSessionController.activeSessionFlow.value
        assertNotNull(started)
        val expectedEndWall = started!!.endWallMs

        // Simulate process restart: in-memory flow resets to null while prefs remain persisted
        val flowField = FortressSessionController::class.java.getDeclaredField("_activeSessionFlow")
        flowField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val mutableFlow = flowField.get(FortressSessionController) as kotlinx.coroutines.flow.MutableStateFlow<*>
        (mutableFlow as kotlinx.coroutines.flow.MutableStateFlow<Any?>).value = null
        assertNull(FortressSessionController.activeSessionFlow.value)

        // First read after restart must hydrate activeSessionFlow
        val hydrated = FortressSessionController.getActiveSession(context)
        assertNotNull(hydrated)
        assertEquals(expectedEndWall, FortressSessionController.activeSessionFlow.value?.endWallMs)

        // Advance past expiry -> natural expiry must stamp lastExpiredEndWallMs
        fakeElapsedMs += 31 * 60_000L
        fakeWallMs += 31 * 60_000L
        assertNull(FortressSessionController.getActiveSession(context))
        assertEquals(expectedEndWall, FortressSessionController.lastExpiredEndWallMs)

        // Manual unlock on a new session must NOT overwrite lastExpiredEndWallMs
        FortressSessionController.startFortress(context, study)
        assertTrue(FortressSessionController.unlockActiveFortressDirectWhenAllowed(context))
        assertEquals(expectedEndWall, FortressSessionController.lastExpiredEndWallMs)
    }

    @Test
    fun unlockActiveFortress_whenStrictNoEarlyUnlock_rejectsDirectGateAndQr() {
        val strictFortress = FortressProfile(
            id = "strict_focus",
            name = "Strict Focus",
            durationMinutes = 30,
            isStrictNoEarlyUnlock = true
        )
        FortressSessionController.startFortress(context, strictFortress)
        assertTrue(FortressSessionController.getActiveSession(context)?.isStrictNoEarlyUnlock == true)

        assertFalse(FortressSessionController.unlockActiveFortressDirectWhenAllowed(context))
        assertFalse(FortressSessionController.unlockActiveFortressViaVerifiedGate(context))
        assertFalse(FortressSessionController.unlockActiveFortressWithQrToken(context, "any_token"))
        assertNotNull(FortressSessionController.getActiveSession(context))
    }

    @Test
    fun unlockActiveFortressByGuardian_whenStrictNoEarlyUnlock_stillSucceeds() {
        val strictFortress = FortressProfile(
            id = "strict_focus",
            name = "Strict Focus",
            durationMinutes = 30,
            isStrictNoEarlyUnlock = true
        )
        FortressSessionController.startFortress(context, strictFortress)
        assertTrue(FortressSessionController.unlockActiveFortressByGuardian(context))
        assertNull(FortressSessionController.getActiveSession(context))
    }

    @Test
    fun escalateToStricterFortress_preservesKioskAndStrictFlagsFromActiveSession() {
        val initialKiosk = FortressProfile(
            id = "kiosk_study",
            name = "Kiosk Study",
            durationMinutes = 30,
            isEmergency = false,
            isInternetCutEnabled = true,
            allowedPackages = setOf("com.a", "com.b"),
            isKioskModeEnabled = true,
            isStrictNoEarlyUnlock = true
        )
        FortressSessionController.startFortress(context, initialKiosk)

        val emergencyNonKiosk = FortressProfile.defaultEmergency().copy(
            isKioskModeEnabled = false,
            isStrictNoEarlyUnlock = false
        )
        FortressSessionController.escalateToStricterFortress(context, emergencyNonKiosk)

        val active = FortressSessionController.getActiveSession(context)
        assertNotNull(active)
        assertTrue(active?.isEmergency == true)
        assertTrue(active?.isKioskModeEnabled == true)
        assertTrue(active?.isStrictNoEarlyUnlock == true)
    }

    @Test
    fun getActiveSession_missingDurationKey_preservesLegacy60Minutes() {
        val sessionPrefs = context.getSharedPreferences(FortressSessionPrefsStore.PREFS_NAME, Context.MODE_PRIVATE)
        sessionPrefs.edit()
            .putBoolean(FortressSessionPrefsStore.KEY_ACTIVE, true)
            .putString(FortressSessionPrefsStore.KEY_FORTRESS_ID, FortressProfile.EMERGENCY_FORTRESS_ID)
            .putBoolean(FortressSessionPrefsStore.KEY_IS_EMERGENCY, true)
            .putLong(FortressSessionPrefsStore.KEY_START_ELAPSED, fakeElapsedMs)
            .putLong(FortressSessionPrefsStore.KEY_END_ELAPSED, fakeElapsedMs + 10 * 60_000L)
            .putLong(FortressSessionPrefsStore.KEY_END_WALL_MS, fakeWallMs + 10 * 60_000L)
            .putInt(FortressSessionPrefsStore.KEY_BOOT_COUNT, fakeBootCount)
            .remove(FortressSessionPrefsStore.KEY_DURATION_MINUTES)
            .commit()

        val active = FortressSessionController.getActiveSession(context)
        assertNotNull(active)
        assertEquals(FortressProfile.LEGACY_EMERGENCY_DURATION_MINUTES, active?.durationMinutes)
    }

    @Test
    fun extendActiveFortress_syncsKioskControllerTiming() {
        val kioskPrefs = context.getSharedPreferences(
            com.drmohammed.antiporn.core.kiosk.HisnKioskController.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        kioskPrefs.edit().clear().commit()
        com.drmohammed.antiporn.core.kiosk.HisnKioskController.resetForTest()
        com.drmohammed.antiporn.core.kiosk.HisnKioskController.recordEventOverride = { _, _, _, _ -> }
        com.drmohammed.antiporn.core.kiosk.HisnKioskController.gatewayApplyOverride = { _, _ -> true }
        com.drmohammed.antiporn.core.kiosk.HisnKioskController.launchHostOverride = { _, _ -> true }
        try {
            val kioskProfile = FortressProfile(
                id = "kiosk_focus",
                name = "Kiosk Focus",
                durationMinutes = 30,
                isKioskModeEnabled = true
            )
            val startEndElapsed = FortressSessionController.startFortress(context, kioskProfile)
            val session = FortressSessionController.getActiveSession(context)!!
            com.drmohammed.antiporn.core.kiosk.HisnKioskController.enterKiosk(
                context,
                com.drmohammed.antiporn.core.kiosk.KioskConfig(
                    ownerTag = com.drmohammed.antiporn.core.kiosk.KioskConfig.OWNER_FORTRESS,
                    sessionId = session.fortressId,
                    title = session.fortressName,
                    endElapsedMs = session.endElapsedMs,
                    endWallMs = session.endWallMs
                )
            )

            val newEndElapsed = FortressSessionController.extendActiveFortress(context)
            assertTrue(newEndElapsed > startEndElapsed)
            val updatedKiosk = com.drmohammed.antiporn.core.kiosk.HisnKioskController.getActiveConfig(context)
            assertEquals(newEndElapsed, updatedKiosk?.endElapsedMs)
            assertEquals(FortressSessionController.getEndWall(context), updatedKiosk?.endWallMs)
        } finally {
            com.drmohammed.antiporn.core.kiosk.HisnKioskController.resetForTest()
            kioskPrefs.edit().clear().commit()
        }
    }
}
