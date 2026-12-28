package com.drmohammed.antiporn.ui.control.gate

import com.drmohammed.antiporn.ui.control.gate.engine.LockHashUtils
import com.drmohammed.antiporn.ui.control.gate.engine.SecretCodeCredentialStore
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.EmergencyDelayBounds
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar

class SelfControlLockStoreTest {

    private lateinit var storePrefs: GateTestSharedPreferences
    private lateinit var legacyRawPrefs: GateTestSharedPreferences
    private lateinit var qrPrefs: GateTestSharedPreferences
    private lateinit var qrManager: SelfControlQrManager
    private lateinit var legacyPrefs: SelfControlLockPrefs

    private var trustedTimeMs: Long = 1_000_000_000L
    private var isTrusted: Boolean = true
    private var elapsedMs: Long = 10_000L

    @Before
    fun setUp() {
        storePrefs = GateTestSharedPreferences()
        legacyRawPrefs = GateTestSharedPreferences()
        qrPrefs = GateTestSharedPreferences()
        trustedTimeMs = 1_000_000_000L
        isTrusted = true
        elapsedMs = 10_000L

        qrManager = SelfControlQrManager(
            qrPrefs,
            timeProvider = { trustedTimeMs },
            trustProvider = { isTrusted },
            monotonicTimeProvider = { elapsedMs }
        )
        legacyPrefs = SelfControlLockPrefs(
            prefs = legacyRawPrefs,
            qrLockEnabledProvider = { qrManager.isQrLockEnabled() },
            elapsedRealtimeProvider = { elapsedMs },
            defaultPhraseProvider = { "default phrase long enough for tests" },
            trustedTimeProvider = { trustedTimeMs }
        )
    }

    private fun createStore(onStateMutated: () -> Unit = {}): SelfControlLockStore = SelfControlLockStore(
        prefs = storePrefs,
        qrManagerProvider = { qrManager },
        legacyPrefs = legacyPrefs,
        legacyRawPrefsProvider = { legacyRawPrefs },
        trustedTimeProvider = { trustedTimeMs },
        isTrustedTimeProvider = { isTrusted },
        elapsedRealtimeProvider = { elapsedMs },
        onStateMutated = onStateMutated
    )

    @Test
    fun legacyQrTextChallengeAndPinMigrateIdempotentlyWithoutLosingLock() = runBlocking {
        qrManager.setQrLockEnabled(true)
        qrManager.setEmergencyDelayEnabled(true, 48)
        val storeQr = createStore()
        storeQr.migrateFromLegacyIfNeeded()
        assertTrue(SelfControlLockType.QR_CODE in storeQr.getActiveLocks())
        assertEquals(48, storeQr.getEmergencyDelayHours())
        storeQr.setLockEnabled(SelfControlLockType.QR_CODE, false)
        storeQr.migrateFromLegacyIfNeeded()
        assertFalse(SelfControlLockType.QR_CODE in storeQr.getActiveLocks())

        storePrefs = GateTestSharedPreferences()
        qrManager.setQrLockEnabled(false)
        legacyPrefs.setLockMode(SelfControlLockMode.TEXT_CHALLENGE)
        val storeText = createStore()
        storeText.migrateFromLegacyIfNeeded()
        assertTrue(SelfControlLockType.MOTIVATIONAL_PARAGRAPH in storeText.getActiveLocks())

        storePrefs = GateTestSharedPreferences()
        legacyPrefs.savePin("4829")
        legacyPrefs.setLockMode(SelfControlLockMode.PIN)
        val storePin = createStore()
        storePin.migrateFromLegacyIfNeeded()
        assertTrue(SelfControlLockType.RANDOM_SECRET_CODE in storePin.getActiveLocks())
        assertTrue(storePin.isLegacyPinMode())
        assertTrue(storePin.verifySecretCode("4829"))
        assertFalse(storePin.verifySecretCode("0000"))
    }

    @Test
    fun emergencyDelayHoursClampsTo12To720AndPreservesQrEnabledFlag() {
        val store = createStore()
        qrManager.setEmergencyDelayEnabled(false, 24)

        store.setEmergencyDelayHours(2)
        assertEquals(EmergencyDelayBounds.MIN_HOURS, store.getEmergencyDelayHours())
        assertEquals(EmergencyDelayBounds.MIN_HOURS, qrManager.getEmergencyDelayHours())
        assertFalse(qrManager.isEmergencyDelayEnabled())

        store.setEmergencyDelayHours(9999)
        assertEquals(EmergencyDelayBounds.MAX_HOURS, store.getEmergencyDelayHours())
        assertEquals(EmergencyDelayBounds.MAX_HOURS, qrManager.getEmergencyDelayHours())

        store.setEmergencyDelayHours(168)
        assertEquals(168, store.getEmergencyDelayHours())
        assertEquals(168, qrManager.getEmergencyDelayHours())
    }

    @Test
    fun timeLockVaultAllowsExtendingForwardRejectsShorteningAndCannotDisableAtStoreLevel() {
        val store = createStore()
        val oneHour = 3_600_000L
        val twoHours = 7_200_000L
        val thirtyMins = 1_800_000L

        assertTrue(store.activateOrExtendTimeLock(trustedTimeMs + oneHour, oneHour))
        assertTrue(store.isLockEnabled(SelfControlLockType.TIME_LOCK_VAULT))

        // Direct store-level disable must be rejected while active
        store.setLockEnabled(SelfControlLockType.TIME_LOCK_VAULT, false)
        assertTrue(store.isLockEnabled(SelfControlLockType.TIME_LOCK_VAULT))

        assertFalse(store.activateOrExtendTimeLock(trustedTimeMs + thirtyMins, thirtyMins))
        assertFalse(store.activateOrExtendTimeLock(trustedTimeMs + oneHour, oneHour))

        assertTrue(store.activateOrExtendTimeLock(trustedTimeMs + twoHours, twoHours))
        assertEquals(trustedTimeMs + twoHours, store.getTimeLockVaultConfig().unlockAtTrustedMs)

        // Extending an online vault while offline must be rejected (no downgrade)
        isTrusted = false
        assertFalse(store.activateOrExtendTimeLock(0L, twoHours * 2))
        assertFalse(store.getTimeLockVaultConfig().isOfflineMonotonic)

        // Expires cleanly when trusted time advances past target
        isTrusted = true
        trustedTimeMs += twoHours
        assertTrue(store.clearExpiredTimeLockIfElapsed())
        assertFalse(store.isLockEnabled(SelfControlLockType.TIME_LOCK_VAULT))
    }

    @Test
    fun emergencyRecoveryRejectsNonEligibleLocksAndPreventsOfflineInstantBypass() = runBlocking {
        val store = createStore()
        assertFalse(store.requestEmergencyRecovery(SelfControlLockType.TIME_LOCK_VAULT))
        assertFalse(store.requestEmergencyRecovery(SelfControlLockType.WILLPOWER_WINDOW))
        assertFalse(store.requestEmergencyRecovery(SelfControlLockType.CHARGER))
        assertFalse(store.requestEmergencyRecovery(SelfControlLockType.MOTIVATIONAL_PARAGRAPH))

        store.saveSecretCode("Ab3#Cd5%Ef7@Gh9")
        store.setLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE, true)
        store.setEmergencyDelayHours(24)

        // Simulate stale untrusted wall clock while offline
        isTrusted = false
        trustedTimeMs = 1_000L
        assertTrue(store.requestEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE))

        // NTP later syncs far in the future — must NOT instantly bypass the 24h recovery delay
        isTrusted = true
        trustedTimeMs = 999_999_999_999L
        assertFalse(store.isEmergencyRecoveryElapsed(SelfControlLockType.RANDOM_SECRET_CODE))
        assertEquals(24L * 3_600_000L, store.getEmergencyRecoveryRemainingMs(SelfControlLockType.RANDOM_SECRET_CODE))
        assertFalse(store.completeEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE))
        assertTrue(store.hasSecretCodeConfigured())
    }

    @Test
    fun secretCodeAndNfcTagEmergencyRecoveryHonorSnapshottedDelayHours() = runBlocking {
        val store = createStore()
        store.setEmergencyDelayHours(48)

        store.saveSecretCode("Ab3#Cd5%Ef7@Gh9")
        assertTrue(store.verifySecretCode("Ab3#Cd5%Ef7@Gh9"))

        store.saveNfcTagUid("04a1b2c3d4e5f6", "Elevator Card", enableLock = false)
        assertTrue(
            store.setRuleFor(
                LockTargetIds.WEB_DNS,
                TargetLockRule(activeLocks = setOf(SelfControlLockType.RANDOM_SECRET_CODE, SelfControlLockType.NFC_TAG))
            )
        )
        assertTrue(store.isLockEnabled(SelfControlLockType.NFC_TAG))
        assertTrue(store.verifyNfcTagUid("04A1B2C3D4E5F6"))
        assertFalse(store.verifyNfcTagUid("ffffffffffffff"))

        assertTrue(store.requestEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE))
        assertTrue(store.requestEmergencyRecovery(SelfControlLockType.NFC_TAG))

        // Lowering configured delay after initiation must NOT shorten the active request
        store.setEmergencyDelayHours(12)
        val expected48h = 48L * 3_600_000L
        assertEquals(expected48h, store.getEmergencyRecoveryRemainingMs(SelfControlLockType.RANDOM_SECRET_CODE))
        assertEquals(expected48h, store.getEmergencyRecoveryRemainingMs(SelfControlLockType.NFC_TAG))

        trustedTimeMs += expected48h
        assertTrue(store.isEmergencyRecoveryElapsed(SelfControlLockType.RANDOM_SECRET_CODE))
        assertTrue(store.isEmergencyRecoveryElapsed(SelfControlLockType.NFC_TAG))

        assertTrue(store.completeEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE))
        assertFalse(store.isLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE))
        assertFalse(store.hasSecretCodeConfigured())

        assertTrue(store.completeEmergencyRecovery(SelfControlLockType.NFC_TAG))
        assertFalse(store.isLockEnabled(SelfControlLockType.NFC_TAG))
        assertFalse(store.hasNfcTagConfigured())
    }

    @Test
    fun secretCodeEnforcesMonotonicExponentialCooldownAndIgnoresClockJump() = runBlocking {
        val store = createStore()
        store.saveSecretCode("Ab3#Cd5%Ef7@Gh9")
        repeat(5) {
            assertFalse(store.verifySecretCode("Wrong12345"))
        }
        assertEquals(60, store.getSecretCodeCooldownSeconds())

        // Advancing wall clock must NOT bypass monotonic cooldown
        trustedTimeMs += 300_000L
        assertEquals(60, store.getSecretCodeCooldownSeconds())
        assertFalse(store.verifySecretCode("Ab3#Cd5%Ef7@Gh9"))

        // After 60s monotonic elapsed, second burst doubles cooldown to 120s
        elapsedMs += 60_000L
        assertEquals(0, store.getSecretCodeCooldownSeconds())
        repeat(5) {
            assertFalse(store.verifySecretCode("Wrong12345"))
        }
        assertEquals(120, store.getSecretCodeCooldownSeconds())
    }

    @Test
    fun nfcRejectsAllZeroUidAndAppliesRateLimitCooldown() = runBlocking {
        val store = createStore()
        var threw = false
        try {
            store.saveNfcTagUid("00000000", "Invalid")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)

        store.saveNfcTagUid("04a1b2c3d4e5f6", "Desk Tag")
        repeat(5) {
            assertFalse(store.verifyNfcTagUid("04000000000001"))
        }
        assertEquals(30, store.getNfcTagCooldownSeconds())
        assertFalse(store.verifyNfcTagUid("04a1b2c3d4e5f6"))

        elapsedMs += 30_000L
        assertTrue(store.verifyNfcTagUid("04a1b2c3d4e5f6"))
    }

    @Test
    fun verifiedGrantIsSingleUseAndSectionScoped() {
        val store = createStore()
        store.grantVerifiedAccessWindow(SelfControlSection.FORTRESS_UNLOCK)
        assertFalse(store.consumeVerifiedAccessWindow(SelfControlSection.APP_MANAGER))
        assertTrue(store.consumeVerifiedAccessWindow(SelfControlSection.FORTRESS_UNLOCK))
        assertFalse(store.consumeVerifiedAccessWindow(SelfControlSection.FORTRESS_UNLOCK))
    }

    @Test
    fun offlineTimeLockCannotBeShortenedWhenWallClockAdvancesOrNtpSyncs() {
        isTrusted = false
        trustedTimeMs = 0L
        val store = createStore()
        val thirtyDaysMs = 30L * 24L * 3_600_000L
        val sixHoursMs = 6L * 3_600_000L

        assertTrue(store.activateOrExtendTimeLock(1_000_000L + thirtyDaysMs, thirtyDaysMs))
        elapsedMs += 60_000L
        isTrusted = true
        trustedTimeMs = 9_999_999_999L

        assertFalse(store.activateOrExtendTimeLock(trustedTimeMs + sixHoursMs, sixHoursMs))
        assertEquals(thirtyDaysMs, store.getTimeLockVaultConfig().durationMs)
    }

    @Test
    fun saveWillpowerWindowConfigRejectsZeroWidthAndFiltersInvalidDays() {
        val store = createStore()
        assertFalse(store.saveWillpowerWindowConfig(WillpowerWindowConfig(startMinuteOfDay = 540, endMinuteOfDay = 540)))
        assertTrue(
            store.saveWillpowerWindowConfig(
                WillpowerWindowConfig(allowedDays = setOf(Calendar.MONDAY, 99, -1), startMinuteOfDay = 480, endMinuteOfDay = 540)
            )
        )
        assertEquals(setOf(Calendar.MONDAY), store.getWillpowerWindowConfig().allowedDays)
    }

    @Test
    fun clearAllLocksRemovesAllActiveLocksAndCredentials() = runBlocking {
        val store = createStore()
        store.saveSecretCode("Ab3#Cd5%Ef7@Gh9")
        store.setLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE, true)
        store.saveNfcTagUid("04a1b2c3d4e5f6", "Card", enableLock = true)
        store.setLockEnabled(SelfControlLockType.QR_CODE, true)

        store.clearAllLocks()
        assertFalse(store.hasAnyActiveLock())
        assertFalse(store.hasSecretCodeConfigured())
        assertFalse(store.hasNfcTagConfigured())
        assertFalse(qrManager.isQrLockEnabled())
    }

    @Test
    fun legacyPinMigrationPreservesActivePinRecoveryAndCooldown() = runBlocking {
        legacyPrefs.savePin("4829")
        legacyPrefs.setLockMode(SelfControlLockMode.PIN)
        repeat(5) {
            assertFalse(legacyPrefs.verifyPin("0000"))
        }
        assertTrue(legacyPrefs.getRemainingCooldownSeconds() > 0)
        assertTrue(legacyPrefs.requestPinRecovery())
        val store = createStore()

        store.migrateFromLegacyIfNeeded()
        assertTrue(store.isEmergencyRecoveryRequested(SelfControlLockType.RANDOM_SECRET_CODE))
        assertTrue(store.getSecretCodeCooldownSeconds() > 0)
    }

    @Test
    fun verifiedActivitySessionStaysValidWhileActiveAndExpiresAfterEnd() {
        val store = createStore()
        store.grantVerifiedAccessWindow(SelfControlSection.PAGE_SHIELD, durationMs = 60_000L)
        store.beginVerifiedActivitySession(SelfControlSection.PAGE_SHIELD)

        // Stays valid well past 60s while activeStartedCount > 0 (no cross-section bridge under v3)
        elapsedMs += 300_000L
        assertTrue(store.hasVerifiedAccessWindow(SelfControlSection.PAGE_SHIELD))
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.HIDDEN_BROWSER_SHIELD))
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.CURFEW))

        // After ending session, expires 60s later
        store.endVerifiedActivitySession(SelfControlSection.PAGE_SHIELD)
        elapsedMs += 59_000L
        assertTrue(store.hasVerifiedAccessWindow(SelfControlSection.PAGE_SHIELD))

        elapsedMs += 2_000L
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.PAGE_SHIELD))

        // Revoke clears active session immediately
        store.grantVerifiedAccessWindow(SelfControlSection.PAGE_SHIELD, durationMs = 60_000L)
        store.beginVerifiedActivitySession(SelfControlSection.PAGE_SHIELD)
        assertTrue(store.hasVerifiedAccessWindow(SelfControlSection.PAGE_SHIELD))
        store.revokeVerifiedAccessWindow()
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.PAGE_SHIELD))
    }

    @Test
    fun stackedSectionGrantsKeepParentValidWithoutCrossSectionBypass() {
        val store = createStore()
        // Unlock WEB_FILTER and start its session
        store.grantVerifiedAccessWindow(SelfControlSection.WEB_FILTER, durationMs = 60_000L)
        assertTrue(store.beginVerifiedActivitySession(SelfControlSection.WEB_FILTER))
        assertTrue(store.hasVerifiedAccessWindow(SelfControlSection.WEB_FILTER))

        // Strict V3 isolation: WEB_FILTER grant must NOT unlock HIDDEN_BROWSER_SHIELD
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.HIDDEN_BROWSER_SHIELD))

        // Independently unlock HIDDEN_BROWSER_SHIELD, start child session, and stop parent (onStop during navigation)
        store.grantVerifiedAccessWindow(SelfControlSection.HIDDEN_BROWSER_SHIELD, durationMs = 60_000L)
        assertTrue(store.beginVerifiedActivitySession(SelfControlSection.HIDDEN_BROWSER_SHIELD))
        store.endVerifiedActivitySession(SelfControlSection.WEB_FILTER)

        // Stay inside HIDDEN_BROWSER_SHIELD longer than the 60s background window (under 10m hard cap)
        elapsedMs += 180_000L
        assertTrue(store.hasVerifiedAccessWindow(SelfControlSection.HIDDEN_BROWSER_SHIELD))
        assertTrue(store.hasVerifiedAccessWindow(SelfControlSection.WEB_FILTER))

        // Return to WEB_FILTER and close child session
        assertTrue(store.beginVerifiedActivitySession(SelfControlSection.WEB_FILTER))
        store.endVerifiedActivitySession(SelfControlSection.HIDDEN_BROWSER_SHIELD)
        assertTrue(store.hasVerifiedAccessWindow(SelfControlSection.WEB_FILTER))

        // Revoking clears all stacked grants immediately (e.g., returning to MainActivity)
        store.revokeVerifiedAccessWindow()
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.WEB_FILTER))
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.HIDDEN_BROWSER_SHIELD))
    }

    @Test
    fun consumeVerifiedAccessWindowRemovesAllCompatibleGrants() {
        val store = createStore()
        store.grantVerifiedAccessWindow(SelfControlSection.GENERAL, durationMs = 60_000L)
        store.grantVerifiedAccessWindow(SelfControlSection.FORTRESS_UNLOCK, durationMs = 60_000L)

        assertTrue(store.consumeVerifiedAccessWindow(SelfControlSection.FORTRESS_UNLOCK))
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.FORTRESS_UNLOCK))
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.GENERAL))
        assertFalse(store.consumeVerifiedAccessWindow(SelfControlSection.FORTRESS_UNLOCK))
    }

    @Test
    fun endVerifiedActivitySessionDecrementsActiveCompatibleGrantInsteadOfLeakingIt() {
        val store = createStore()
        store.grantVerifiedAccessWindow(SelfControlSection.GENERAL, durationMs = 60_000L)
        assertTrue(store.beginVerifiedActivitySession(SelfControlSection.WEB_FILTER))

        // Add a section-specific grant while GENERAL holds activeStartedCount = 1
        store.grantVerifiedAccessWindow(SelfControlSection.WEB_FILTER, durationMs = 60_000L)

        // Ending WEB_FILTER must decrement GENERAL's activeStartedCount so both expire after window
        store.endVerifiedActivitySession(SelfControlSection.WEB_FILTER)
        elapsedMs += 61_000L
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.WEB_FILTER))
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.GENERAL))
    }

    @Test
    fun grantVerifiedAccessWindowIgnoresNonPositiveElapsedTime() {
        elapsedMs = 0L
        val store = createStore()
        store.grantVerifiedAccessWindow(SelfControlSection.WEB_FILTER, durationMs = 60_000L)
        elapsedMs = 1_000L
        assertFalse(store.hasVerifiedAccessWindow(SelfControlSection.WEB_FILTER))
    }

    @Test
    fun secretCodeCooldownReanchorsAfterRebootInsteadOfWaitingDays() = runBlocking {
        isTrusted = false
        trustedTimeMs = 0L
        elapsedMs = 5L * 24L * 3_600_000L // 5 days uptime
        val store = createStore()
        store.saveSecretCode("Ab3#Cd5%Ef7@Gh9")

        repeat(5) {
            assertFalse(store.verifySecretCode("wrong-code"))
        }
        assertEquals(60, store.getSecretCodeCooldownSeconds())

        // Simulate reboot: elapsedRealtime resets to 10s
        elapsedMs = 10_000L
        val afterRebootCooldown = store.getSecretCodeCooldownSeconds()
        assertTrue("Expected <= 60s after reboot, got $afterRebootCooldown", afterRebootCooldown in 1..60)

        // Clears after 60s
        elapsedMs += 60_000L
        assertEquals(0, store.getSecretCodeCooldownSeconds())
    }

    @Test
    fun nfcCooldownReanchorsAfterRebootInsteadOfWaitingDays() = runBlocking {
        elapsedMs = 5L * 24L * 3_600_000L // 5 days uptime
        val store = createStore()
        store.saveNfcTagUid("04a1b2c3d4e5f6", "Card", enableLock = true)

        repeat(5) {
            assertFalse(store.verifyNfcTagUid("deadbeef"))
        }
        assertEquals(30, store.getNfcTagCooldownSeconds())

        // Simulate reboot: elapsedRealtime resets to 10s
        elapsedMs = 10_000L
        val afterRebootCooldown = store.getNfcTagCooldownSeconds()
        assertTrue("Expected <= 30s after reboot, got $afterRebootCooldown", afterRebootCooldown in 1..30)

        // Clears after 30s
        elapsedMs += 30_000L
        assertEquals(0, store.getNfcTagCooldownSeconds())
    }

    @Test
    fun offlineTimeLockCheckpointsOnShutdownAndReanchorsAfterBoot() {
        isTrusted = false
        trustedTimeMs = 0L
        elapsedMs = 100_000L
        val store = createStore()
        val twoHoursMs = 7_200_000L

        assertTrue(store.activateOrExtendTimeLock(1_000_000L + twoHoursMs, twoHoursMs))
        // 1 hour elapses before shutdown
        elapsedMs += 3_600_000L
        store.checkpointOfflineTimersOnShutdown()
        assertEquals(3_600_000L, store.getTimeLockVaultConfig().accumulatedElapsedMs)

        // Reboot resets elapsedRealtime to 5s
        elapsedMs = 5_000L
        store.reanchorOfflineTimersAfterBoot()
        assertEquals(5_000L, store.getTimeLockVaultConfig().startedAtElapsedMs)
        assertEquals(3_600_000L, store.getTimeLockVaultConfig().accumulatedElapsedMs)
        assertTrue(store.isLockEnabled(SelfControlLockType.TIME_LOCK_VAULT))

        // Remaining 1 hour elapses after boot -> expires
        elapsedMs += 3_600_000L
        store.clearExpiredTimeLockIfElapsed()
        assertFalse(store.isLockEnabled(SelfControlLockType.TIME_LOCK_VAULT))
    }

    @Test
    fun legacyPinMigrationMigratesCooldownToElapsedMsKey() = runBlocking {
        legacyPrefs.savePin("4829")
        legacyPrefs.setLockMode(SelfControlLockMode.PIN)
        repeat(5) {
            assertFalse(legacyPrefs.verifyPin("0000"))
        }
        val legacyCooldownUntil = legacyRawPrefs.getLong(SelfControlLockPrefs.KEY_PIN_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
        assertTrue(legacyCooldownUntil > elapsedMs)

        val store = createStore()
        store.migrateFromLegacyIfNeeded()

        assertEquals(
            legacyCooldownUntil,
            storePrefs.getLong(
                com.drmohammed.antiporn.ui.control.gate.engine.SecretCodeCredentialStore.KEY_SECRET_COOLDOWN_UNTIL_ELAPSED_MS,
                0L
            )
        )
        assertEquals(
            0L,
            storePrefs.getLong(
                com.drmohammed.antiporn.ui.control.gate.engine.SecretCodeCredentialStore.KEY_SECRET_COOLDOWN_UNTIL_MS,
                0L
            )
        )
    }

    @Test
    fun offlineEmergencyRecoveryCheckpointsOnShutdownAndReanchorsAfterBoot() {
        isTrusted = false
        trustedTimeMs = 0L
        elapsedMs = 100_000L
        val store = createStore()
        store.setEmergencyDelayHours(12)
        assertTrue(store.requestEmergencyRecovery(SelfControlLockType.NFC_TAG))

        // 5 hours elapse before shutdown
        elapsedMs += 5L * 3_600_000L
        store.checkpointOfflineTimersOnShutdown()
        assertEquals(7L * 3_600_000L, store.getEmergencyRecoveryRemainingMs(SelfControlLockType.NFC_TAG))

        // Reboot resets elapsedRealtime to 5s
        elapsedMs = 5_000L
        store.reanchorOfflineTimersAfterBoot()
        assertFalse(store.isEmergencyRecoveryElapsed(SelfControlLockType.NFC_TAG))
        assertEquals(7L * 3_600_000L, store.getEmergencyRecoveryRemainingMs(SelfControlLockType.NFC_TAG))

        // Remaining 7 hours elapse after boot
        elapsedMs += 7L * 3_600_000L
        assertTrue(store.isEmergencyRecoveryElapsed(SelfControlLockType.NFC_TAG))
    }

    @Test
    fun forceClearLock_removesOnlyTargetedLock_andBypassesTimeLockGuard() = runBlocking {
        var mutationCount = 0
        val store = createStore(onStateMutated = { mutationCount++ })
        store.saveSecretCode("Ab3#Cd5%Ef7@Gh9")
        assertTrue(
            store.setRuleFor(
                LockTargetIds.WEB_DNS,
                TargetLockRule(activeLocks = setOf(SelfControlLockType.RANDOM_SECRET_CODE, SelfControlLockType.QR_CODE))
            )
        )
        assertTrue(store.extendTimeLockForTarget(LockTargetIds.WEB_DNS, trustedTimeMs + 3_600_000L, 3_600_000L))
        val mutationsBeforeForceClear = mutationCount

        // Force-clear QR_CODE only: secret code & time-lock must remain active
        assertTrue(store.forceClearLock(SelfControlLockType.QR_CODE))
        assertEquals(mutationsBeforeForceClear + 1, mutationCount)
        assertFalse(store.isLockEnabled(SelfControlLockType.QR_CODE))
        assertTrue(store.isLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE))
        assertTrue(store.isLockEnabled(SelfControlLockType.TIME_LOCK_VAULT))

        // Force-clear TIME_LOCK_VAULT: must bypass local immutability guard
        assertTrue(store.forceClearLock(SelfControlLockType.TIME_LOCK_VAULT))
        assertEquals(mutationsBeforeForceClear + 2, mutationCount)
        assertFalse(store.isLockEnabled(SelfControlLockType.TIME_LOCK_VAULT))
        assertTrue(store.getRuleFor(LockTargetIds.WEB_DNS).timeLockConfig == null)
        assertTrue(store.isLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE))
    }

    @Test
    fun emergencyDelayCannotBeLoweredWhileEmergencyCapableLockIsActive() {
        val store = createStore()
        store.setEmergencyDelayHours(720)
        assertEquals(720, store.getEmergencyDelayHours())

        assertTrue(
            store.setRuleFor(
                LockTargetIds.WEB_DNS,
                TargetLockRule(activeLocks = setOf(SelfControlLockType.QR_CODE))
            )
        )
        assertFalse(store.trySetEmergencyDelayHours(12))
        assertEquals(720, store.getEmergencyDelayHours())
    }

    @Test
    fun completeEmergencyRecoveryForQrAlwaysFiresOnStateMutated() {
        var mutationCount = 0
        val store = createStore(onStateMutated = { mutationCount++ })
        qrManager.setQrLockEnabled(true)
        qrManager.setEmergencyDelayEnabled(true, 12)
        store.setLockEnabled(SelfControlLockType.QR_CODE, true)
        assertTrue(store.requestEmergencyRecovery(SelfControlLockType.QR_CODE))
        trustedTimeMs += 12L * 3_600_000L
        assertTrue(store.isEmergencyRecoveryElapsed(SelfControlLockType.QR_CODE))

        val beforeComplete = mutationCount
        assertTrue(store.completeEmergencyRecovery(SelfControlLockType.QR_CODE))
        assertEquals(beforeComplete + 1, mutationCount)
    }

    @Test
    fun hardeningGuardRejectsWeakeningComboModeOrDelayWhileTimeLockActive() {
        val store = createStore()
        store.setEmergencyDelayHours(48)
        assertTrue(store.activateOrExtendTimeLock(trustedTimeMs + 3_600_000L, 3_600_000L))

        assertFalse(store.trySetCombinationMode(com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode.ANY_ONE))
        assertFalse(store.trySetEmergencyDelayHours(12))
        assertEquals(48, store.getEmergencyDelayHours())
        assertTrue(store.trySetEmergencyDelayHours(72))
        assertEquals(72, store.getEmergencyDelayHours())
    }

    @Test
    fun verifiedSessionEnforcesHardCapAndTracksSatisfiedLockTypes() {
        val store = createStore()
        store.grantVerifiedAccessWindow(
            section = com.drmohammed.antiporn.ui.control.gate.SelfControlSection.WEB_FILTER,
            durationMs = 60_000L,
            satisfiedLockTypes = setOf(SelfControlLockType.QR_CODE)
        )
        assertEquals(
            setOf(SelfControlLockType.QR_CODE),
            store.getPageSatisfiedLocks(com.drmohammed.antiporn.ui.control.gate.SelfControlSection.WEB_FILTER)
        )
        assertTrue(store.beginVerifiedActivitySession(com.drmohammed.antiporn.ui.control.gate.SelfControlSection.WEB_FILTER))

        // Hard cap is 10 minutes; advancing 9m50s keeps it valid, ending caps expiry at 10m
        elapsedMs += 9 * 60_000L + 50_000L
        store.endVerifiedActivitySession(com.drmohammed.antiporn.ui.control.gate.SelfControlSection.WEB_FILTER)
        assertTrue(store.hasVerifiedAccessWindow(com.drmohammed.antiporn.ui.control.gate.SelfControlSection.WEB_FILTER))

        // Only 10s remain before hard ceiling — NOT a fresh 60s window
        elapsedMs += 11_000L
        assertFalse(store.hasVerifiedAccessWindow(com.drmohammed.antiporn.ui.control.gate.SelfControlSection.WEB_FILTER))
        assertTrue(store.getPageSatisfiedLocks(com.drmohammed.antiporn.ui.control.gate.SelfControlSection.WEB_FILTER).isEmpty())
    }

    @Test
    fun lockMutations_rejectedWhenNotDeviceOwner() {
        val store = SelfControlLockStore(
            prefs = storePrefs,
            qrManagerProvider = { qrManager },
            legacyPrefs = legacyPrefs,
            legacyRawPrefsProvider = { legacyRawPrefs },
            trustedTimeProvider = { trustedTimeMs },
            isTrustedTimeProvider = { isTrusted },
            elapsedRealtimeProvider = { elapsedMs },
            isDeviceOwnerProvider = { false }
        )

        val rule = TargetLockRule(activeLocks = setOf(SelfControlLockType.QR_CODE))
        assertFalse(store.setRuleFor(LockTargetIds.PAGE_WEB_FILTER, rule))
        assertFalse(store.activateOrExtendTimeLock(trustedTimeMs + 3_600_000L, 3_600_000L))
        assertFalse(store.extendTimeLockForTarget(LockTargetIds.PAGE_WEB_FILTER, trustedTimeMs + 3_600_000L, 3_600_000L))
        assertFalse(store.requestDelayedUnlock(LockTargetIds.PAGE_WEB_FILTER))
        assertFalse(store.trySetCombinationMode(com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode.ALL_REQUIRED))
        assertFalse(store.trySetEmergencyDelayHours(48))
        assertFalse(store.trySetLockEnabled(SelfControlLockType.QR_CODE, true))
        assertFalse(
            store.saveWillpowerWindowConfig(
                WillpowerWindowConfig(
                    allowedDays = WillpowerWindowConfig.ALL_DAYS,
                    startMinuteOfDay = 8 * 60,
                    endMinuteOfDay = 9 * 60
                )
            )
        )
        runBlocking {
            assertFalse(store.saveSecretCode("ABCD-1234"))
            assertFalse(store.saveNfcTagUid("01020304050607", "Tag", enableLock = true))
        }
        store.setLockEnabled(SelfControlLockType.QR_CODE, true)
        assertFalse(store.isLockEnabled(SelfControlLockType.QR_CODE))
    }

    @Test
    fun lockDisabling_stillAllowedWhenNotDeviceOwner() {
        var isDo = true
        val store = SelfControlLockStore(
            prefs = storePrefs,
            qrManagerProvider = { qrManager },
            legacyPrefs = legacyPrefs,
            legacyRawPrefsProvider = { legacyRawPrefs },
            trustedTimeProvider = { trustedTimeMs },
            isTrustedTimeProvider = { isTrusted },
            elapsedRealtimeProvider = { elapsedMs },
            isDeviceOwnerProvider = { isDo }
        )

        assertTrue(store.setRuleFor(LockTargetIds.PAGE_WEB_FILTER, TargetLockRule(activeLocks = setOf(SelfControlLockType.QR_CODE))))
        assertTrue(store.setRuleFor(LockTargetIds.PAGE_CURFEW, TargetLockRule(activeLocks = setOf(SelfControlLockType.RANDOM_SECRET_CODE))))
        store.setLockEnabled(SelfControlLockType.QR_CODE, true)
        assertTrue(store.isLockEnabled(SelfControlLockType.QR_CODE))

        isDo = false
        store.setLockEnabled(SelfControlLockType.QR_CODE, false)
        assertFalse(store.isLockEnabled(SelfControlLockType.QR_CODE))
        assertFalse(store.isTargetLocked(LockTargetIds.PAGE_WEB_FILTER))
        assertTrue(store.removeRuleFor(LockTargetIds.PAGE_CURFEW))
        assertFalse(store.isTargetLocked(LockTargetIds.PAGE_CURFEW))
    }

    @Test
    fun delayedUnlockLifecycleInvokesNotificationCallbacksSafely() {
        val scheduled = mutableListOf<Pair<String, Long>>()
        val cancelled = mutableListOf<String>()
        val store = SelfControlLockStore(
            prefs = storePrefs,
            qrManagerProvider = { qrManager },
            legacyPrefs = legacyPrefs,
            legacyRawPrefsProvider = { legacyRawPrefs },
            trustedTimeProvider = { trustedTimeMs },
            isTrustedTimeProvider = { isTrusted },
            elapsedRealtimeProvider = { elapsedMs },
            onDelayedUnlockScheduled = { id, rem -> scheduled += id to rem },
            onDelayedUnlockCancelled = { id -> cancelled += id }
        )

        val target = LockTargetIds.FORTRESS_EMERGENCY
        assertTrue(
            store.setRuleFor(
                target,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
                    delayedUnlockConfig = com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig(delayHours = 2)
                )
            )
        )
        assertTrue(store.requestDelayedUnlock(target))
        assertEquals(1, scheduled.size)
        assertEquals(target, scheduled.first().first)
        assertTrue(scheduled.first().second > 0L)

        store.cancelDelayedUnlock(target)
        assertEquals(listOf(target), cancelled)

        assertTrue(store.requestDelayedUnlock(target))
        trustedTimeMs += 2L * 3_600_000L
        assertTrue(store.consumeDelayedUnlockIfReady(target))
        assertEquals(listOf(target, target), cancelled)

        // Removing rule or replacing without DELAYED_UNLOCK must cancel scheduled work
        assertTrue(store.requestDelayedUnlock(target))
        assertTrue(
            store.setRuleFor(
                target,
                TargetLockRule(activeLocks = setOf(SelfControlLockType.CHARGER))
            )
        )
        assertEquals(3, cancelled.size)

        assertTrue(
            store.setRuleFor(
                target,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
                    delayedUnlockConfig = com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig(delayHours = 2)
                )
            )
        )
        assertTrue(store.requestDelayedUnlock(target))
        assertTrue(store.removeRuleFor(target))
        assertEquals(4, cancelled.size)

        assertTrue(
            store.setRuleFor(
                target,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
                    delayedUnlockConfig = com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig(delayHours = 2)
                )
            )
        )
        assertTrue(store.requestDelayedUnlock(target))
        store.clearAllLocks()
        assertEquals(5, cancelled.size)
    }

    @Test
    fun emergencyRecoveryCallbacksFireOnRequestCancelCompleteForceClearAndClearAll() = runBlocking {
        val scheduled = mutableListOf<Pair<SelfControlLockType, Long>>()
        val cancelled = mutableListOf<SelfControlLockType>()
        val store = SelfControlLockStore(
            prefs = storePrefs,
            qrManagerProvider = { qrManager },
            legacyPrefs = legacyPrefs,
            legacyRawPrefsProvider = { legacyRawPrefs },
            trustedTimeProvider = { trustedTimeMs },
            isTrustedTimeProvider = { isTrusted },
            elapsedRealtimeProvider = { elapsedMs },
            onEmergencyRecoveryScheduled = { type, rem -> scheduled.add(type to rem) },
            onEmergencyRecoveryCancelled = { type -> cancelled.add(type) }
        )

        store.saveSecretCode("Ab3#Cd5%Ef7@Gh9")
        store.setLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE, true)
        store.setEmergencyDelayHours(24)

        assertTrue(store.requestEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE))
        assertEquals(1, scheduled.size)
        assertEquals(SelfControlLockType.RANDOM_SECRET_CODE, scheduled.first().first)
        assertEquals(24L * 3_600_000L, scheduled.first().second)
        assertEquals(listOf(SelfControlLockType.RANDOM_SECRET_CODE), store.getActiveEmergencyRecoveryTypes())

        store.cancelEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE)
        assertEquals(listOf(SelfControlLockType.RANDOM_SECRET_CODE), cancelled)
        assertTrue(store.getActiveEmergencyRecoveryTypes().isEmpty())

        assertTrue(store.requestEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE))
        trustedTimeMs += 24L * 3_600_000L
        assertTrue(store.completeEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE))
        assertEquals(2, cancelled.size)

        store.saveNfcTagUid("04a1b2c3d4e5f6", "Card", enableLock = true)
        assertTrue(store.requestEmergencyRecovery(SelfControlLockType.NFC_TAG))
        store.forceClearLock(SelfControlLockType.NFC_TAG)
        assertTrue(SelfControlLockType.NFC_TAG in cancelled)

        val cancelledBeforeClearAll = cancelled.size
        store.clearAllLocks()
        val eligibleCount = SelfControlLockType.entries.count { it.supportsEmergencyDelay }
        assertEquals(cancelledBeforeClearAll + eligibleCount, cancelled.size)
    }

    @Test
    fun disablingQrLockCancelsQrEmergencyDelay() {
        val cancelled = mutableListOf<SelfControlLockType>()
        val store = SelfControlLockStore(
            prefs = storePrefs,
            qrManagerProvider = { qrManager },
            legacyPrefs = legacyPrefs,
            legacyRawPrefsProvider = { legacyRawPrefs },
            trustedTimeProvider = { trustedTimeMs },
            isTrustedTimeProvider = { isTrusted },
            elapsedRealtimeProvider = { elapsedMs },
            onEmergencyRecoveryCancelled = { type -> cancelled.add(type) }
        )

        qrManager.generateAndSaveNewToken()
        qrManager.setQrLockEnabled(true)
        assertTrue(store.requestEmergencyRecovery(SelfControlLockType.QR_CODE))
        assertTrue(qrManager.isEmergencyDelayRequested())

        assertTrue(store.trySetLockEnabled(SelfControlLockType.QR_CODE, false))
        assertFalse(qrManager.isEmergencyDelayRequested())
        assertTrue(SelfControlLockType.QR_CODE in cancelled)
    }

    @Test
    fun disablingLockPreservesEmergencyRecoveryWhenStillActiveOnTimeLockedTarget() = runBlocking {
        val cancelled = mutableListOf<SelfControlLockType>()
        val store = SelfControlLockStore(
            prefs = storePrefs,
            qrManagerProvider = { qrManager },
            legacyPrefs = legacyPrefs,
            legacyRawPrefsProvider = { legacyRawPrefs },
            trustedTimeProvider = { trustedTimeMs },
            isTrustedTimeProvider = { isTrusted },
            elapsedRealtimeProvider = { elapsedMs },
            onEmergencyRecoveryCancelled = { type -> cancelled.add(type) }
        )

        val target = "page:web_filter"
        store.saveSecretCode("Ab3#Cd5%Ef7@Gh9")
        store.setLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE, true)
        assertTrue(
            store.setRuleFor(
                target,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.RANDOM_SECRET_CODE, SelfControlLockType.TIME_LOCK_VAULT),
                    timeLockConfig = com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig(
                        unlockAtTrustedMs = trustedTimeMs + 24L * 3_600_000L,
                        startedAtElapsedMs = elapsedMs,
                        durationMs = 24L * 3_600_000L
                    )
                )
            )
        )
        assertTrue(store.requestEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE))
        assertTrue(store.trySetLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE, false))
        assertTrue(store.isEmergencyRecoveryRequested(SelfControlLockType.RANDOM_SECRET_CODE))
        assertTrue(cancelled.isEmpty())
    }

    @Test
    fun completeEmergencyRecovery_preservesLockOnActiveTimeLockedTarget_andStripsNonTimeLockedTarget() = runBlocking {
        val store = createStore()
        val timeLockedTarget = LockTargetIds.PAGE_WEB_FILTER
        val standardTarget = LockTargetIds.WEB_DNS
        val code = "Ab3#Cd5%Ef7@Gh9"

        store.setEmergencyDelayHours(EmergencyDelayBounds.MIN_HOURS)
        store.saveSecretCode(code)
        store.setLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE, true)
        assertTrue(
            store.setRuleFor(
                timeLockedTarget,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.RANDOM_SECRET_CODE, SelfControlLockType.TIME_LOCK_VAULT),
                    timeLockConfig = com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig(
                        unlockAtTrustedMs = trustedTimeMs + 48L * 3_600_000L,
                        startedAtElapsedMs = elapsedMs,
                        durationMs = 48L * 3_600_000L
                    )
                )
            )
        )
        assertTrue(
            store.setRuleFor(
                standardTarget,
                TargetLockRule(activeLocks = setOf(SelfControlLockType.RANDOM_SECRET_CODE))
            )
        )

        assertTrue(store.requestEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE))
        val delayMs = EmergencyDelayBounds.MIN_HOURS * 3_600_000L + 1_000L
        trustedTimeMs += delayMs
        elapsedMs += delayMs

        assertTrue(store.completeEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE))
        assertFalse(store.getRuleFor(standardTarget).isLocked)
        val preservedRule = store.getRuleFor(timeLockedTarget)
        assertTrue(SelfControlLockType.TIME_LOCK_VAULT in preservedRule.activeLocks)
        assertTrue(SelfControlLockType.RANDOM_SECRET_CODE in preservedRule.activeLocks)
        assertTrue(store.verifySecretCode(code))
        assertFalse(store.isEmergencyRecoveryRequested(SelfControlLockType.RANDOM_SECRET_CODE))
    }

    @Test
    fun removeRuleFor_andSetRuleForWithoutDelayed_dispatchCancelledCallback() {
        val cancelledTargets = mutableListOf<String>()
        val store = SelfControlLockStore(
            prefs = storePrefs,
            qrManagerProvider = { qrManager },
            legacyPrefs = legacyPrefs,
            legacyRawPrefsProvider = { legacyRawPrefs },
            trustedTimeProvider = { trustedTimeMs },
            isTrustedTimeProvider = { isTrusted },
            elapsedRealtimeProvider = { elapsedMs },
            onDelayedUnlockCancelled = { cancelledTargets.add(it) }
        )

        val targetA = LockTargetIds.WEB_DNS
        val targetB = LockTargetIds.WEB_INCOGNITO
        assertTrue(
            store.setRuleFor(
                targetA,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
                    delayedUnlockConfig = com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig(delayHours = 24)
                )
            )
        )
        assertTrue(
            store.setRuleFor(
                targetB,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
                    delayedUnlockConfig = com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig(delayHours = 24)
                )
            )
        )

        assertTrue(
            store.setRuleFor(
                targetA,
                TargetLockRule(activeLocks = setOf(SelfControlLockType.CHARGER))
            )
        )
        assertTrue(store.removeRuleFor(targetB))
        assertEquals(listOf(targetA, targetB), cancelledTargets)
    }

    @Test
    fun completeEmergencyRecovery_preservesV3OptionLocksWhenCommitFails() = runBlocking {
        val seedStore = createStore()
        val standardTarget = LockTargetIds.WEB_DNS
        val code = "Ab3#Cd5%Ef7@Gh9"

        seedStore.setEmergencyDelayHours(EmergencyDelayBounds.MIN_HOURS)
        seedStore.saveSecretCode(code)
        seedStore.setLockEnabled(SelfControlLockType.RANDOM_SECRET_CODE, true)
        assertTrue(
            seedStore.setRuleFor(
                standardTarget,
                TargetLockRule(activeLocks = setOf(SelfControlLockType.RANDOM_SECRET_CODE))
            )
        )
        assertTrue(seedStore.requestEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE))
        val delayMs = EmergencyDelayBounds.MIN_HOURS * 3_600_000L + 1_000L
        trustedTimeMs += delayMs
        elapsedMs += delayMs

        val failingPrefs = object : android.content.SharedPreferences by storePrefs {
            override fun edit(): android.content.SharedPreferences.Editor {
                val delegate = storePrefs.edit()
                return object : android.content.SharedPreferences.Editor {
                    override fun putString(key: String?, value: String?) = apply { delegate.putString(key, value) }
                    override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { delegate.putStringSet(key, values) }
                    override fun putInt(key: String?, value: Int) = apply { delegate.putInt(key, value) }
                    override fun putLong(key: String?, value: Long) = apply { delegate.putLong(key, value) }
                    override fun putFloat(key: String?, value: Float) = apply { delegate.putFloat(key, value) }
                    override fun putBoolean(key: String?, value: Boolean) = apply { delegate.putBoolean(key, value) }
                    override fun remove(key: String?) = apply { delegate.remove(key) }
                    override fun clear() = apply { delegate.clear() }
                    override fun commit(): Boolean = false
                    override fun apply() {}
                }
            }
        }
        val failingStore = SelfControlLockStore(
            prefs = failingPrefs,
            qrManagerProvider = { qrManager },
            legacyPrefs = legacyPrefs,
            legacyRawPrefsProvider = { legacyRawPrefs },
            trustedTimeProvider = { trustedTimeMs },
            isTrustedTimeProvider = { isTrusted },
            elapsedRealtimeProvider = { elapsedMs }
        )

        assertFalse(failingStore.completeEmergencyRecovery(SelfControlLockType.RANDOM_SECRET_CODE))
        assertTrue(
            "V3 option lock must NOT be stripped when prefs commit fails",
            seedStore.getRuleFor(standardTarget).isLocked
        )
        assertTrue(seedStore.isEmergencyRecoveryRequested(SelfControlLockType.RANDOM_SECRET_CODE))
    }

    @Test
    fun newSecretCodeVerifiesCaseInsensitivelyWithOrWithoutDashes() = runBlocking {
        val store = createStore()
        val versionBefore = store.stateVersion.value
        assertTrue(store.saveSecretCode("A7K9-M2P4-X8Q3"))
        assertTrue(store.stateVersion.value > versionBefore)
        assertTrue(store.isSecretCodeCaseInsensitive())
        assertTrue(store.verifySecretCode("a7k9 m2p4 x8q3"))
        assertTrue(store.verifySecretCode("A7K9M2P4X8Q3"))
    }

    @Test
    fun preExistingLegacy15CharSecretCodeRemainsCaseSensitiveWithoutFlag() = runBlocking {
        val salt = LockHashUtils.generateSaltHex()
        val legacyHash = LockHashUtils.hashSecret(salt, "Ab3#Cd5%Ef7@Gh9")
            ?: throw IllegalStateException("PBKDF2 failed")
        storePrefs.edit()
            .putString(SecretCodeCredentialStore.KEY_SECRET_SALT, salt)
            .putString(SecretCodeCredentialStore.KEY_SECRET_HASH, legacyHash)
            .commit()

        val store = createStore()
        assertFalse(store.isSecretCodeCaseInsensitive())
        assertFalse(store.verifySecretCode("ab3#cd5%ef7@gh9"))
        assertTrue(store.verifySecretCode("Ab3#C - d5%Ef - 7@Gh9"))
    }
}
