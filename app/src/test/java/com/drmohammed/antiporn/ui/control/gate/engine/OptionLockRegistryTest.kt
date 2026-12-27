package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class OptionLockRegistryTest {

    private lateinit var prefs: GateTestSharedPreferences
    private var nowTrustedMs = 1_000_000_000L
    private var isTrusted = true
    private var nowElapsedMs = 50_000L
    private var tamperEvents = 0

    private val fakeSigner = object : LockPayloadSigner {
        override fun sign(payload: String): String = "sig:${payload.hashCode()}"
        override fun verify(payload: String, expectedMac: String?): LockPayloadSigner.VerificationResult {
            if (expectedMac == null) return LockPayloadSigner.VerificationResult.UNAVAILABLE
            return if (expectedMac == sign(payload)) {
                LockPayloadSigner.VerificationResult.VALID
            } else {
                LockPayloadSigner.VerificationResult.TAMPERED
            }
        }
    }

    @Before
    fun setUp() {
        prefs = GateTestSharedPreferences()
        nowTrustedMs = 1_000_000_000L
        isTrusted = true
        nowElapsedMs = 50_000L
        tamperEvents = 0
    }

    private fun createRegistry(targetPrefs: GateTestSharedPreferences = prefs) = OptionLockRegistry(
        prefs = targetPrefs,
        trustedTimeProvider = { nowTrustedMs },
        isTrustedTimeProvider = { isTrusted },
        elapsedRealtimeProvider = { nowElapsedMs },
        signer = fakeSigner,
        onTamperDetected = { tamperEvents++ }
    )

    @Test
    fun persistsRulesAcrossReloadAndDetectsHmacTampering() {
        val reg1 = createRegistry()
        val rule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.QR_CODE, SelfControlLockType.CHARGER),
            combinationMode = LockCombinationMode.ALL_REQUIRED
        )
        assertTrue(reg1.setRule(LockTargetIds.WEB_DNS, rule))
        assertEquals(setOf(LockTargetIds.WEB_DNS), reg1.getAllLockedTargetIds())

        val reg2 = createRegistry()
        assertEquals(rule, reg2.getRule(LockTargetIds.WEB_DNS))
        assertEquals(0, tamperEvents)

        // Tamper JSON directly without updating HMAC -> fail-closed restores verified shadow backup
        prefs.edit().putString(OptionLockRegistry.KEY_OPTION_LOCKS_JSON, "{}").commit()
        val reg3 = createRegistry()
        assertEquals(setOf(LockTargetIds.WEB_DNS), reg3.getAllLockedTargetIds())
        assertEquals(rule, reg3.getRule(LockTargetIds.WEB_DNS))
        assertEquals(1, tamperEvents)
    }

    @Test
    fun activeTimeLockPreventsStrippingCompanionLocksAndOfflineInflation() {
        val reg = createRegistry()
        val twoHours = TimeUnit.HOURS.toMillis(2)
        val target = LockTargetIds.WEB_DNS
        val initialRule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.TIME_LOCK_VAULT, SelfControlLockType.QR_CODE),
            combinationMode = LockCombinationMode.ALL_REQUIRED,
            timeLockConfig = TimeLockVaultConfig(
                unlockAtTrustedMs = nowTrustedMs + twoHours,
                startedAtElapsedMs = nowElapsedMs,
                durationMs = twoHours,
                isOfflineMonotonic = false,
                accumulatedElapsedMs = 0L
            )
        )
        assertTrue(reg.setRule(target, initialRule))

        // Cannot strip companion QR_CODE lock while Time-Lock is active
        assertFalse(
            reg.setRule(
                target,
                initialRule.copy(activeLocks = setOf(SelfControlLockType.TIME_LOCK_VAULT))
            )
        )
        // Cannot inflate accumulatedElapsedMs while online
        val initialTimeLock = requireNotNull(initialRule.timeLockConfig)
        assertFalse(
            reg.setRule(
                target,
                initialRule.copy(
                    timeLockConfig = initialTimeLock.copy(accumulatedElapsedMs = twoHours - 1_000L)
                )
            )
        )
    }

    @Test
    fun delayedUnlockDoesNotOverwriteReadyAndAnchorsOfflineToTrustedTime() {
        isTrusted = false
        nowTrustedMs = 0L
        nowElapsedMs = 100_000L
        val reg = createRegistry()
        val target = LockTargetIds.WEB_SITE_RULES

        assertTrue(
            reg.setRule(
                target,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
                    delayedUnlockConfig = DelayedUnlockConfig(delayHours = 2)
                )
            )
        )
        assertTrue(reg.requestDelayedUnlock(target))
        nowElapsedMs += TimeUnit.HOURS.toMillis(2)
        assertTrue(reg.getDelayedUnlockStatus(target) is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready)
        // Must not overwrite Ready status back to Pending
        assertFalse(reg.requestDelayedUnlock(target))

        // Trusted NTP becomes available -> purgeExpiredTimeLocks anchors offline monotonic delay to trusted time
        isTrusted = true
        nowTrustedMs = 5_000_000_000L
        assertTrue(reg.purgeExpiredTimeLocks())
        val anchored = requireNotNull(reg.getRule(target).delayedUnlockConfig)
        assertFalse(anchored.isOfflineMonotonic)
        assertTrue(anchored.requestedAtTrustedMs > 0L)
    }

    @Test
    fun protectsActiveTimeLockFromRemovalOrShorteningButAllowsStripForGuardian() {
        val reg = createRegistry()
        val twoHours = TimeUnit.HOURS.toMillis(2)
        val oneHour = TimeUnit.HOURS.toMillis(1)
        val target = LockTargetIds.CURFEW_MASTER

        assertTrue(reg.extendTimeLock(target, nowTrustedMs + twoHours, twoHours))
        assertFalse(reg.removeRule(target))
        assertFalse(reg.setRule(target, TargetLockRule(activeLocks = setOf(SelfControlLockType.CHARGER))))
        assertFalse(reg.extendTimeLock(target, nowTrustedMs + oneHour, oneHour))
        assertFalse(
            reg.setRule(
                target,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.TIME_LOCK_VAULT),
                    combinationMode = LockCombinationMode.ANY_ONE,
                    timeLockConfig = TimeLockVaultConfig(
                        unlockAtTrustedMs = nowTrustedMs + twoHours,
                        durationMs = twoHours
                    )
                )
            )
        )

        // Guardian strip bypasses local immutability
        assertTrue(reg.stripLockTypeFromAllTargets(SelfControlLockType.TIME_LOCK_VAULT))
        assertFalse(reg.getRule(target).isLocked)
    }

    @Test
    fun delayedUnlockLifecycleRequestCheckpointRebootAndConsume() {
        isTrusted = false
        nowTrustedMs = 0L
        nowElapsedMs = 100_000L
        val reg = createRegistry()
        val target = LockTargetIds.WEB_SITE_RULES

        assertTrue(
            reg.setRule(
                target,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
                    delayedUnlockConfig = DelayedUnlockConfig(delayHours = 3)
                )
            )
        )
        assertTrue(reg.getDelayedUnlockStatus(target) is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle)
        assertTrue(reg.requestDelayedUnlock(target))
        assertFalse(reg.requestDelayedUnlock(target)) // already pending

        // 1h elapses, shutdown checkpoint, reboot resets elapsedRealtime
        nowElapsedMs += TimeUnit.HOURS.toMillis(1)
        reg.checkpointOfflineTimers()
        nowElapsedMs = 5_000L
        reg.reanchorOfflineTimersAfterBoot()

        val afterBoot = reg.getDelayedUnlockStatus(target)
        assertEquals(DelayedUnlockEvaluator.DelayedUnlockStatus.Pending(TimeUnit.HOURS.toMillis(2), 3), afterBoot)

        // Remaining 2h elapses -> Ready -> consume resets back to Idle
        nowElapsedMs += TimeUnit.HOURS.toMillis(2)
        assertTrue(reg.getDelayedUnlockStatus(target) is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready)
        assertTrue(reg.consumeDelayedUnlockIfReady(target))
        assertTrue(reg.getDelayedUnlockStatus(target) is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle)
        assertFalse(reg.consumeDelayedUnlockIfReady(target))
    }

    @Test
    fun rejectsShorteningOnlineTimeLockWhileOfflineAndRejectsAccumulatedElapsedInflation() {
        val twoHours = TimeUnit.HOURS.toMillis(2)
        val targetOnline = LockTargetIds.WEB_DNS
        val reg = createRegistry()

        // 1. Activate online Time-Lock Vault, then go offline and try shortening unlockAtTrustedMs
        assertTrue(reg.extendTimeLock(targetOnline, nowTrustedMs + twoHours, twoHours))
        val originalUnlockAt = requireNotNull(reg.getRule(targetOnline).timeLockConfig).unlockAtTrustedMs
        isTrusted = false
        assertFalse(
            reg.setRule(
                targetOnline,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.TIME_LOCK_VAULT),
                    timeLockConfig = TimeLockVaultConfig(
                        unlockAtTrustedMs = 1L,
                        startedAtElapsedMs = nowElapsedMs,
                        durationMs = twoHours,
                        isOfflineMonotonic = false,
                        accumulatedElapsedMs = 0L
                    )
                )
            )
        )
        assertEquals(originalUnlockAt, requireNotNull(reg.getRule(targetOnline).timeLockConfig).unlockAtTrustedMs)

        // 2. Activate offline monotonic Time-Lock Vault and try inflating accumulatedElapsedMs
        val targetOffline = LockTargetIds.CURFEW_MASTER
        assertTrue(reg.extendTimeLock(targetOffline, 0L, twoHours))
        assertFalse(
            reg.setRule(
                targetOffline,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.TIME_LOCK_VAULT),
                    timeLockConfig = TimeLockVaultConfig(
                        unlockAtTrustedMs = 0L,
                        startedAtElapsedMs = nowElapsedMs,
                        durationMs = twoHours,
                        isOfflineMonotonic = true,
                        accumulatedElapsedMs = twoHours
                    )
                )
            )
        )
    }

    @Test
    fun delayedUnlockRemainsReadyAcrossPurgeUntilConsumedOrCancelled() {
        val reg = createRegistry()
        val target = LockTargetIds.WEB_SITE_RULES
        assertTrue(
            reg.setRule(
                target,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
                    delayedUnlockConfig = DelayedUnlockConfig(delayHours = 1)
                )
            )
        )
        assertTrue(reg.requestDelayedUnlock(target))
        nowTrustedMs += TimeUnit.DAYS.toMillis(3)
        assertEquals(
            DelayedUnlockEvaluator.DelayedUnlockStatus.Ready(Long.MAX_VALUE),
            reg.getDelayedUnlockStatus(target)
        )

        reg.purgeExpiredTimeLocks()
        assertEquals(
            DelayedUnlockEvaluator.DelayedUnlockStatus.Ready(Long.MAX_VALUE),
            reg.getDelayedUnlockStatus(target)
        )

        reg.cancelDelayedUnlock(target)
        assertTrue(reg.getDelayedUnlockStatus(target) is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle)

        assertTrue(reg.requestDelayedUnlock(target))
        nowTrustedMs += TimeUnit.HOURS.toMillis(2)
        assertEquals(
            DelayedUnlockEvaluator.DelayedUnlockStatus.Ready(Long.MAX_VALUE),
            reg.getDelayedUnlockStatus(target)
        )
        assertTrue(reg.consumeDelayedUnlockIfReady(target))
        assertTrue(reg.getDelayedUnlockStatus(target) is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle)
    }

    @Test
    fun activeTimeLockBlocksShorteningIdleDelayAndChangingWillpowerWindow() {
        val reg = createRegistry()
        val target = LockTargetIds.WEB_DNS
        val twoHours = TimeUnit.HOURS.toMillis(2)
        val baseTimeLock = TimeLockVaultConfig(
            unlockAtTrustedMs = nowTrustedMs + twoHours,
            durationMs = twoHours
        )
        val baseWillpower = com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig(
            allowedDays = setOf(java.util.Calendar.FRIDAY),
            startMinuteOfDay = 60,
            endMinuteOfDay = 120
        )
        val initial = TargetLockRule(
            activeLocks = setOf(
                SelfControlLockType.TIME_LOCK_VAULT,
                SelfControlLockType.DELAYED_UNLOCK,
                SelfControlLockType.WILLPOWER_WINDOW
            ),
            timeLockConfig = baseTimeLock,
            delayedUnlockConfig = DelayedUnlockConfig(delayHours = 72),
            customWillpowerConfig = baseWillpower
        )
        assertTrue(reg.setRule(target, initial))

        // Shortening Idle DELAYED_UNLOCK must be rejected while Time-Lock is active
        assertFalse(
            reg.setRule(
                target,
                initial.copy(delayedUnlockConfig = DelayedUnlockConfig(delayHours = 1))
            )
        )
        // Lengthening Idle DELAYED_UNLOCK is allowed
        assertTrue(
            reg.setRule(
                target,
                initial.copy(delayedUnlockConfig = DelayedUnlockConfig(delayHours = 96))
            )
        )
        // Widening or clearing WILLPOWER_WINDOW must be rejected while Time-Lock is active
        assertFalse(
            reg.setRule(
                target,
                initial.copy(
                    delayedUnlockConfig = DelayedUnlockConfig(delayHours = 96),
                    customWillpowerConfig = null
                )
            )
        )
        assertFalse(
            reg.setRule(
                target,
                initial.copy(
                    delayedUnlockConfig = DelayedUnlockConfig(delayHours = 96),
                    customWillpowerConfig = baseWillpower.copy(endMinuteOfDay = 1439)
                )
            )
        )
    }
}
