package com.drmohammed.antiporn.fortress.engine

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.kiosk.HisnKioskController
import com.drmohammed.antiporn.core.kiosk.KioskConfig
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewScheduler
import com.drmohammed.antiporn.fortress.model.ActiveFortressSession
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * Thread-safe controller managing single active Fortress sessions with dual-clock anti-tamper
 * ([SystemClock.elapsedRealtime] + [TrustedTimeProvider], fail-closed OR), reboot sanitization,
 * legacy Nap migration, and strictly gated unlock pathways.
 */
object FortressSessionController {

    private const val TAG = "AntiPorn_FortressCtrl"
    const val PREFS_NAME = FortressSessionPrefsStore.PREFS_NAME
    private const val REMAINING_PERSIST_DEBOUNCE_MS = 60_000L

    private val defaultElapsedProvider: () -> Long = { SystemClock.elapsedRealtime() }
    private val defaultWallProvider: () -> Long = { TrustedTimeProvider.currentTimeMillis() }
    private val defaultBootCountProvider: (Context) -> Int = { ctx ->
        try {
            Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading Settings.Global.BOOT_COUNT")
            -1
        }
    }

    var elapsedProvider: () -> Long = defaultElapsedProvider
    var wallProvider: () -> Long = defaultWallProvider
    internal var bootCountProvider: (Context) -> Int = defaultBootCountProvider
    internal var isWallTrustedProvider: ((Context) -> Boolean)? = null

    @Volatile
    private var legacyMigrationChecked: Boolean = false

    @Volatile
    private var lastRemainingPersistElapsedMs: Long = 0L

    @Volatile
    internal var lastExpiredEndWallMs: Long = 0L

    private val _activeSessionFlow = MutableStateFlow<ActiveFortressSession?>(null)
    val activeSessionFlow: StateFlow<ActiveFortressSession?> = _activeSessionFlow.asStateFlow()

    private fun resolveLockStore(appContext: Context): SelfControlLockStore? =
        org.koin.core.context.GlobalContext.getOrNull()
            ?.getOrNull<SelfControlLockStore>()
            ?: runCatching { SelfControlLockStore(appContext) }.getOrNull()

    private fun resolveWallNow(context: Context): Long =
        if (wallProvider === defaultWallProvider) {
            TrustedTimeProvider.currentTimeMillis(context)
        } else {
            wallProvider()
        }

    private fun isWallTrusted(context: Context): Boolean {
        isWallTrustedProvider?.let { return it(context) }
        if (wallProvider !== defaultWallProvider) return true
        return TrustedTimeProvider.isTrusted()
    }

    internal fun computeActive(
        elapsed: Long,
        endElapsed: Long,
        wall: Long,
        endWall: Long,
        flagActive: Boolean
    ): Boolean = flagActive && (elapsed < endElapsed || wall < endWall)

    internal fun computeRemaining(
        elapsed: Long,
        endElapsed: Long,
        wall: Long,
        endWall: Long,
        flagActive: Boolean
    ): Long = if (!flagActive) 0L else maxOf(0L, maxOf(endElapsed - elapsed, endWall - wall))

    @Synchronized
    fun migrateLegacyNapSessionIfNeeded(context: Context) {
        if (legacyMigrationChecked) return
        val appContext = context.applicationContext ?: context
        if (FortressSessionPrefsStore.migrateLegacyNapIfNeeded(appContext)) {
            legacyMigrationChecked = true
        }
    }

    /**
     * Starts a Fortress session for [profile]. Enforces single-active-fortress rule:
     * returns existing `endElapsed` if the same fortress is already active, or `0L` if
     * a different fortress is currently running.
     */
    @Synchronized
    fun startFortress(context: Context, profile: FortressProfile): Long {
        val appContext = context.applicationContext ?: context
        migrateLegacyNapSessionIfNeeded(appContext)
        return try {
            val normalized = profile.normalized()
            val existing = getActiveSessionLocked(appContext)
            if (existing != null) {
                return if (existing.fortressId == normalized.id) {
                    existing.endElapsedMs
                } else {
                    Timber.tag(TAG).w(
                        "Rejected startFortress(%s): fortress %s is already active",
                        normalized.id,
                        existing.fortressId
                    )
                    0L
                }
            }

            val elapsedNow = elapsedProvider()
            val wallNow = resolveWallNow(appContext)
            val durationMs = normalized.durationMinutes.toLong() * 60_000L
            val endElapsed = elapsedNow + durationMs
            val endWall = wallNow + durationMs
            val bootCount = bootCountProvider(appContext)

            FortressSessionPrefsStore.saveSession(
                appContext, normalized.id, normalized.name, normalized.isEmergency,
                normalized.durationMinutes, elapsedNow, wallNow, endElapsed, endWall, bootCount,
                isKioskModeEnabled = normalized.isKioskModeEnabled,
                isStrictNoEarlyUnlock = normalized.isStrictNoEarlyUnlock
            )
            lastRemainingPersistElapsedMs = elapsedNow
            _activeSessionFlow.value = ActiveFortressSession(
                normalized.id, normalized.name, normalized.isEmergency,
                normalized.durationMinutes, elapsedNow, endElapsed, endWall, durationMs,
                isKioskModeEnabled = normalized.isKioskModeEnabled,
                isStrictNoEarlyUnlock = normalized.isStrictNoEarlyUnlock
            )
            BlackBoxRecorder.recordCurfew(
                appContext, "FORTRESS_STARTED", isSuccess = true,
                details = "id=${normalized.id}, emergency=${normalized.isEmergency}, mins=${normalized.durationMinutes}"
            )
            com.drmohammed.antiporn.plus.widget.PlusWidgetRefresher.refreshEmergencyWidgets(appContext)
            endElapsed
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "startFortress failed")
            0L
        }
    }

    /**
     * Atomically replaces the currently active Fortress session with a stricter [targetProfile],
     * preserving at least the remaining duration of the prior session.
     */
    @Synchronized
    fun escalateToStricterFortress(context: Context, targetProfile: FortressProfile): Long {
        val appContext = context.applicationContext ?: context
        migrateLegacyNapSessionIfNeeded(appContext)
        return try {
            val normalized = targetProfile.normalized()
            val existing = getActiveSessionLocked(appContext)
            val elapsedNow = elapsedProvider()
            val wallNow = resolveWallNow(appContext)
            val targetDurationMs = normalized.durationMinutes.toLong() * 60_000L
            val effectiveDurationMs = maxOf(targetDurationMs, existing?.remainingMs ?: 0L)
            val effectiveMinutes = ((effectiveDurationMs + 59_999L) / 60_000L).toInt().coerceAtLeast(normalized.durationMinutes)
            val endElapsed = elapsedNow + effectiveDurationMs
            val endWall = wallNow + effectiveDurationMs
            val bootCount = bootCountProvider(appContext)

            val effectiveKiosk = normalized.isKioskModeEnabled || (existing?.isKioskModeEnabled == true)
            val effectiveStrict = normalized.isStrictNoEarlyUnlock || (existing?.isStrictNoEarlyUnlock == true)

            FortressSessionPrefsStore.saveSession(
                appContext, normalized.id, normalized.name, normalized.isEmergency,
                effectiveMinutes, elapsedNow, wallNow, endElapsed, endWall, bootCount,
                isKioskModeEnabled = effectiveKiosk,
                isStrictNoEarlyUnlock = effectiveStrict
            )
            lastRemainingPersistElapsedMs = elapsedNow
            _activeSessionFlow.value = ActiveFortressSession(
                normalized.id, normalized.name, normalized.isEmergency,
                effectiveMinutes, elapsedNow, endElapsed, endWall, effectiveDurationMs,
                isKioskModeEnabled = effectiveKiosk,
                isStrictNoEarlyUnlock = effectiveStrict
            )
            BlackBoxRecorder.recordCurfew(
                appContext, "FORTRESS_ESCALATED", isSuccess = true,
                details = "from=${existing?.fortressId ?: "none"}, to=${normalized.id}, emergency=${normalized.isEmergency}, mins=$effectiveMinutes"
            )
            com.drmohammed.antiporn.plus.widget.PlusWidgetRefresher.refreshEmergencyWidgets(appContext)
            endElapsed
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "escalateToStricterFortress failed")
            0L
        }
    }

    /**
     * Extends the currently active Fortress session by its own configured duration.
     * Returns the new `endElapsedMs`, or `0L` if no fortress is active.
     */
    @Synchronized
    fun extendActiveFortress(context: Context): Long {
        val appContext = context.applicationContext ?: context
        migrateLegacyNapSessionIfNeeded(appContext)
        return try {
            val existing = getActiveSessionLocked(appContext) ?: return 0L
            val elapsedNow = elapsedProvider()
            val wallNow = resolveWallNow(appContext)
            val prefs = FortressSessionPrefsStore.prefs(appContext)
            val sanitizedEndElapsed = getSanitizedEndElapsed(prefs, appContext, elapsedNow, wallNow, existing.endWallMs)
            if (!computeActive(elapsedNow, sanitizedEndElapsed, wallNow, existing.endWallMs, true)) {
                clearSessionLocked(appContext)
                return 0L
            }

            val stepMs = existing.durationMinutes.coerceAtLeast(1).toLong() * 60_000L
            val newEndElapsed = sanitizedEndElapsed + stepMs
            val newEndWall = existing.endWallMs + stepMs
            FortressSessionPrefsStore.updateTimingAfterExtend(
                appContext, elapsedNow, wallNow, newEndElapsed, newEndWall, bootCountProvider(appContext)
            )
            lastRemainingPersistElapsedMs = elapsedNow
            val remaining = computeRemaining(elapsedNow, newEndElapsed, wallNow, newEndWall, true)
            _activeSessionFlow.value = existing.copy(
                startElapsedMs = elapsedNow, endElapsedMs = newEndElapsed,
                endWallMs = newEndWall, remainingMs = remaining
            )
            if (existing.isKioskModeEnabled ||
                HisnKioskController.getActiveConfig(appContext)?.ownerTag == KioskConfig.OWNER_FORTRESS
            ) {
                HisnKioskController.updateActiveTiming(
                    context = appContext,
                    ownerTag = KioskConfig.OWNER_FORTRESS,
                    sessionId = existing.fortressId,
                    endElapsedMs = newEndElapsed,
                    endWallMs = newEndWall
                )
            }
            BlackBoxRecorder.recordCurfew(
                appContext, "FORTRESS_EXTENDED", isSuccess = true,
                details = "id=${existing.fortressId}, addedMins=${existing.durationMinutes}"
            )
            com.drmohammed.antiporn.plus.widget.PlusWidgetRefresher.refreshEmergencyWidgets(appContext)
            newEndElapsed
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "extendActiveFortress failed")
            0L
        }
    }

    @Synchronized
    fun isFortressActive(context: Context): Boolean = getActiveSession(context) != null

    @Synchronized
    fun getActiveSession(context: Context): ActiveFortressSession? {
        val appContext = context.applicationContext ?: context
        migrateLegacyNapSessionIfNeeded(appContext)
        return getActiveSessionLocked(appContext)
    }

    @Synchronized
    fun remainingMs(context: Context): Long = getActiveSession(context)?.remainingMs ?: 0L

    @Synchronized
    fun getEndWall(context: Context): Long = getActiveSession(context)?.endWallMs ?: 0L

    @Synchronized
    fun getEndElapsed(context: Context): Long = getActiveSession(context)?.endElapsedMs ?: 0L

    /**
     * Unlocks a custom (non-emergency) Fortress directly ONLY when QR lock is disabled AND
     * supervision policy permits [SelfControlSection.FORTRESS_UNLOCK].
     * Emergency Fortresses ALWAYS return false here.
     */
    @Synchronized
    fun unlockActiveFortressDirectWhenAllowed(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        migrateLegacyNapSessionIfNeeded(appContext)
        val session = getActiveSessionLocked(appContext) ?: return false
        if (session.isStrictNoEarlyUnlock) {
            return rejectUnlock(
                appContext,
                "FORTRESS_UNLOCK_REJECTED_STRICT_TIMER",
                "Fortress is configured as non-unlockable until timer expires"
            )
        }

        val lockStore = resolveLockStore(appContext)
        if (lockStore == null) {
            return rejectUnlock(appContext, "FORTRESS_UNLOCK_REJECTED_STORE_UNAVAILABLE", "SelfControlLockStore unavailable")
        }
        val targetId = com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.FORTRESS_EARLY_UNLOCK
        lockStore.clearExpiredTimeLockIfElapsed()
        val isV3 = lockStore.isV3Authoritative()

        if (session.isEmergency || session.fortressId == FortressProfile.EMERGENCY_FORTRESS_ID) {
            lockStore.consumeVerifiedTargetAccess(targetId)
            return rejectUnlock(appContext, "FORTRESS_UNLOCK_REJECTED_EMERGENCY", "Emergency fortress cannot be unlocked directly")
        }

        val hasActiveTimeLock = lockStore.isTimeLockActiveForTarget(targetId)
        if (hasActiveTimeLock) {
            return rejectUnlock(appContext, "FORTRESS_UNLOCK_REJECTED_TIMELOCK", "Active Time-Lock Vault blocks fortress unlock")
        }
        val currentPolicy = runCatching {
            com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(appContext).getCurrentPolicy()
        }.onFailure {
            Timber.tag(TAG).e(it, "Failed loading policy for direct fortress unlock check")
        }.getOrNull()
        val hasActiveFortressUnlockLock = if (isV3) {
            lockStore.isTargetEffectivelyLocked(targetId, currentPolicy)
        } else {
            lockStore.hasAnyActiveLock() || lockStore.getEffectiveGuardianMode(targetId, currentPolicy) != null
        }
        val hasVerifiedGrant = if (isV3) {
            lockStore.consumeVerifiedTargetAccess(targetId)
        } else {
            lockStore.consumeVerifiedTargetAccess(targetId) ||
                lockStore.consumeVerifiedAccessWindow(SelfControlSection.FORTRESS_UNLOCK)
        }
        val legacyQrRequired = !isV3 && SelfControlQrManager.getInstance(appContext).isQrLockEnabled()
        if ((legacyQrRequired || hasActiveFortressUnlockLock) && !hasVerifiedGrant) {
            return rejectUnlock(appContext, "FORTRESS_UNLOCK_REJECTED_QR_REQUIRED", "Self-control lock is enabled")
        }
        if (!hasVerifiedGrant && !hasActiveFortressUnlockLock && !isV3 &&
            !SelfControlAccessGateRegistry.getActiveGate().canAccess(appContext)
        ) {
            return rejectUnlock(appContext, "FORTRESS_UNLOCK_REJECTED_GATE_LOCKED", "Active access gate is locked")
        }
        if (!SelfControlAccessGateRegistry.isSectionPermitted(appContext, SelfControlSection.FORTRESS_UNLOCK)) {
            return rejectUnlock(appContext, "FORTRESS_UNLOCK_DENIED_BY_GUARDIAN", "FORTRESS_UNLOCK not permitted by supervision policy")
        }

        clearSessionLocked(appContext)
        consumeGrantAndScheduleRemoteAck(lockStore, targetId)
        BlackBoxRecorder.recordGate(appContext, "FORTRESS_UNLOCKED_DIRECT", isSuccess = true, details = "id=${session.fortressId}")
        return true
    }

    /**
     * Unlocks any active Fortress (including Emergency Fortress) after [SelfControlGuard] has
     * verified the user's active lock combination (e.g. ANY_ONE non-QR lock while QR is enabled).
     */
    @Synchronized
    fun unlockActiveFortressViaVerifiedGate(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        migrateLegacyNapSessionIfNeeded(appContext)
        val session = getActiveSessionLocked(appContext) ?: return false
        if (session.isStrictNoEarlyUnlock) {
            return rejectUnlock(
                appContext,
                "FORTRESS_UNLOCK_REJECTED_STRICT_TIMER",
                "Fortress is configured as non-unlockable until timer expires"
            )
        }
        val lockStore = resolveLockStore(appContext)
        if (lockStore == null) {
            return rejectUnlock(appContext, "FORTRESS_UNLOCK_REJECTED_STORE_UNAVAILABLE", "SelfControlLockStore unavailable")
        }
        val targetId = com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.FORTRESS_EARLY_UNLOCK
        lockStore.clearExpiredTimeLockIfElapsed()
        val isV3 = lockStore.isV3Authoritative()
        if (lockStore.isTimeLockActiveForTarget(targetId)) {
            return rejectUnlock(appContext, "FORTRESS_UNLOCK_REJECTED_TIMELOCK", "Active Time-Lock Vault blocks fortress unlock")
        }
        val currentPolicy = runCatching {
            com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(appContext).getCurrentPolicy()
        }.onFailure {
            Timber.tag(TAG).e(it, "Failed loading policy for verified-gate fortress unlock check")
        }.getOrNull()
        if (session.isEmergency || session.fortressId == FortressProfile.EMERGENCY_FORTRESS_ID) {
            val isLockEnforced = if (isV3) {
                lockStore.isTargetEffectivelyLocked(targetId, currentPolicy)
            } else {
                lockStore.hasAnyActiveLock() || lockStore.getEffectiveGuardianMode(targetId, currentPolicy) != null
            }
            if (!isLockEnforced) {
                lockStore.consumeVerifiedTargetAccess(targetId)
                return rejectUnlock(appContext, "FORTRESS_UNLOCK_REJECTED_EMERGENCY_UNLOCKED", "Emergency fortress requires an active lock to unlock via gate")
            }
        }
        val hasVerifiedGrant = if (isV3) {
            lockStore.consumeVerifiedTargetAccess(targetId)
        } else {
            lockStore.consumeVerifiedTargetAccess(targetId) ||
                lockStore.consumeVerifiedAccessWindow(SelfControlSection.FORTRESS_UNLOCK)
        }
        if (!hasVerifiedGrant) {
            return rejectUnlock(appContext, "FORTRESS_UNLOCK_REJECTED_GATE_LOCKED", "No verified gate session")
        }
        if (!SelfControlAccessGateRegistry.isSectionPermitted(appContext, SelfControlSection.FORTRESS_UNLOCK)) {
            return rejectUnlock(appContext, "FORTRESS_UNLOCK_DENIED_BY_GUARDIAN", "FORTRESS_UNLOCK not permitted by supervision policy")
        }
        clearSessionLocked(appContext)
        consumeGrantAndScheduleRemoteAck(lockStore, targetId)
        BlackBoxRecorder.recordGate(appContext, "FORTRESS_UNLOCKED_VERIFIED_GATE", isSuccess = true, details = "id=${session.fortressId}")
        return true
    }

    /**
     * Unlocks the active Fortress (including Emergency Fortress) using a verified QR token
     * or after completed QR Emergency Delay bypass, subject to guardian supervision permission.
     */
    @Synchronized
    fun unlockActiveFortressWithQrToken(
        context: Context,
        rawScannedToken: String,
        isEmergencyBypassCompleted: Boolean = false
    ): Boolean {
        val appContext = context.applicationContext ?: context
        migrateLegacyNapSessionIfNeeded(appContext)
        val session = getActiveSessionLocked(appContext) ?: return false
        if (session.isStrictNoEarlyUnlock) {
            return rejectUnlock(
                appContext,
                "FORTRESS_UNLOCK_REJECTED_STRICT_TIMER",
                "Fortress is configured as non-unlockable until timer expires"
            )
        }

        if (!SelfControlAccessGateRegistry.isSectionPermitted(appContext, SelfControlSection.FORTRESS_UNLOCK)) {
            return rejectUnlock(appContext, "FORTRESS_QR_UNLOCK_DENIED_BY_GUARDIAN", "FORTRESS_UNLOCK not permitted by supervision policy")
        }

        val lockStore = resolveLockStore(appContext)
        if (lockStore == null) {
            return rejectUnlock(appContext, "FORTRESS_QR_UNLOCK_REJECTED_STORE_UNAVAILABLE", "SelfControlLockStore unavailable")
        }
        val targetId = com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.FORTRESS_EARLY_UNLOCK
        lockStore.clearExpiredTimeLockIfElapsed()
        val isV3 = lockStore.isV3Authoritative()
        if (lockStore.isTimeLockActiveForTarget(targetId)) {
            return rejectUnlock(appContext, "FORTRESS_QR_UNLOCK_REJECTED_TIMELOCK", "Active Time-Lock Vault blocks fortress unlock")
        }
        val rule = lockStore.getRuleFor(targetId)
        val currentPolicy = runCatching {
            com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(appContext).getCurrentPolicy()
        }.onFailure {
            Timber.tag(TAG).e(it, "Failed loading policy for fortress QR unlock check")
        }.getOrNull()
        val hasGuardianHardOverride =
            lockStore.getEffectiveGuardianMode(targetId, currentPolicy) != null ||
                com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType.GUARDIAN_APPROVAL in rule.activeLocks
        val hasOtherAllRequired = rule.combinationMode ==
            com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode.ALL_REQUIRED &&
            rule.activeLocks.any { it != com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType.QR_CODE }
        val hasVerifiedGrant = if (isV3) {
            lockStore.consumeVerifiedTargetAccess(targetId)
        } else {
            lockStore.consumeVerifiedTargetAccess(targetId) ||
                lockStore.consumeVerifiedAccessWindow(SelfControlSection.FORTRESS_UNLOCK)
        }
        if ((hasOtherAllRequired || hasGuardianHardOverride) && !hasVerifiedGrant) {
            return rejectUnlock(
                appContext,
                "FORTRESS_QR_UNLOCK_REJECTED_COMPANION_LOCK",
                if (hasGuardianHardOverride) "Guardian lock not verified" else "Companion ALL_REQUIRED lock not verified"
            )
        }

        val qrManager = SelfControlQrManager.getInstance(appContext)
        val qrEnabledForTarget = if (isV3) {
            com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType.QR_CODE in rule.activeLocks &&
                qrManager.hasToken()
        } else {
            qrManager.isQrLockEnabled()
        }
        if (isEmergencyBypassCompleted) {
            if (!hasVerifiedGrant) {
                return rejectUnlock(appContext, "FORTRESS_QR_UNLOCK_REJECTED_NO_GRANT", "Verified gate grant required for emergency bypass")
            }
            if (qrEnabledForTarget) {
                Timber.tag(TAG).w("Rejected emergency bypass unlock: QR lock is still enabled")
                return false
            }
            clearSessionLocked(appContext)
            consumeGrantAndScheduleRemoteAck(lockStore, targetId)
            BlackBoxRecorder.recordGate(
                appContext,
                "FORTRESS_UNLOCKED_QR_EMERGENCY_BYPASS",
                isSuccess = true,
                details = "id=${session.fortressId}, emergency=${session.isEmergency}"
            )
            return true
        }

        if (!qrEnabledForTarget || !qrManager.verifyToken(rawScannedToken)) {
            return rejectUnlock(appContext, "FORTRESS_QR_UNLOCK_INVALID_TOKEN", "QR token verification failed")
        }

        clearSessionLocked(appContext)
        consumeGrantAndScheduleRemoteAck(lockStore, targetId)
        BlackBoxRecorder.recordGate(
            appContext,
            "FORTRESS_UNLOCKED_QR",
            isSuccess = true,
            details = "id=${session.fortressId}, emergency=${session.isEmergency}"
        )
        return true
    }

    private fun consumeGrantAndScheduleRemoteAck(lockStore: SelfControlLockStore, targetId: String) {
        val nonce = lockStore.guardianApprovalGrantStore?.consumeGrant(targetId) ?: return
        if (nonce.isNotBlank()) {
            org.koin.core.context.GlobalContext.getOrNull()
                ?.getOrNull<com.drmohammed.antiporn.data.repository.UnlockRequestRepository>()
                ?.scheduleMarkRemoteConsumed(targetId)
        }
    }

    @Synchronized
    fun unlockActiveFortressViaEmergencyBypass(context: Context): Boolean =
        unlockActiveFortressWithQrToken(context, rawScannedToken = "", isEmergencyBypassCompleted = true)

    @Synchronized
    internal fun unlockActiveFortressByGuardian(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        migrateLegacyNapSessionIfNeeded(appContext)
        val session = getActiveSessionLocked(appContext)
        clearSessionLocked(appContext)
        if (session != null) {
            BlackBoxRecorder.recordGate(
                appContext,
                "FORTRESS_UNLOCKED_BY_GUARDIAN",
                isSuccess = true,
                details = "id=${session.fortressId}, emergency=${session.isEmergency}"
            )
            return true
        }
        return false
    }

    @Synchronized
    internal fun clearForTeardown(context: Context) {
        clearSessionLocked(context.applicationContext ?: context)
    }

    /**
     * Synchronously checkpoints remaining Fortress duration on OS shutdown so that
     * an offline reboot without trusted NTP can safely resume from the exact remaining budget
     * instead of relying on an untrusted wall clock.
     */
    @Synchronized
    fun checkpointOnShutdown(context: Context) {
        val appContext = context.applicationContext ?: context
        try {
            val prefs = FortressSessionPrefsStore.prefs(appContext)
            if (!prefs.getBoolean(FortressSessionPrefsStore.KEY_ACTIVE, false)) return
            val elapsedNow = elapsedProvider()
            val wallNow = resolveWallNow(appContext)
            val endWall = prefs.getLong(FortressSessionPrefsStore.KEY_END_WALL_MS, 0L)
            val endElapsed = getSanitizedEndElapsed(prefs, appContext, elapsedNow, wallNow, endWall)
            if (endElapsed <= 0L) return
            val remaining = if (isWallTrusted(appContext)) {
                computeRemaining(elapsedNow, endElapsed, wallNow, endWall, true)
            } else {
                maxOf(0L, endElapsed - elapsedNow)
            }
            lastRemainingPersistElapsedMs = elapsedNow
            FortressSessionPrefsStore.updateRemainingMs(appContext, remaining, synchronous = true)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "checkpointOnShutdown failed")
        }
    }

    private fun rejectUnlock(appContext: Context, action: String, reason: String): Boolean {
        Timber.tag(TAG).w("Rejected fortress unlock (%s): %s", action, reason)
        BlackBoxRecorder.recordGate(appContext, action, isSuccess = false, error = reason)
        return false
    }

    private fun getActiveSessionLocked(appContext: Context): ActiveFortressSession? {
        return try {
            val prefs = FortressSessionPrefsStore.prefs(appContext)
            if (!prefs.getBoolean(FortressSessionPrefsStore.KEY_ACTIVE, false)) {
                if (_activeSessionFlow.value != null) {
                    _activeSessionFlow.value = null
                }
                return null
            }

            val elapsedNow = elapsedProvider()
            val wallNow = resolveWallNow(appContext)
            val endWall = prefs.getLong(FortressSessionPrefsStore.KEY_END_WALL_MS, 0L)
            val endElapsed = getSanitizedEndElapsed(prefs, appContext, elapsedNow, wallNow, endWall)
            if (endElapsed <= 0L || !computeActive(elapsedNow, endElapsed, wallNow, endWall, true)) {
                clearSessionLocked(appContext, naturalExpiry = true)
                return null
            }

            val fortressId = prefs.getString(FortressSessionPrefsStore.KEY_FORTRESS_ID, null)
                ?.takeIf { it.isNotBlank() }
                ?: FortressProfile.EMERGENCY_FORTRESS_ID
            val isEmergency = prefs.getBoolean(
                FortressSessionPrefsStore.KEY_IS_EMERGENCY,
                fortressId == FortressProfile.EMERGENCY_FORTRESS_ID
            )
            val fortressName = prefs.getString(FortressSessionPrefsStore.KEY_FORTRESS_NAME, "") ?: ""
            val durationMinutes = prefs.getInt(
                FortressSessionPrefsStore.KEY_DURATION_MINUTES,
                FortressProfile.LEGACY_EMERGENCY_DURATION_MINUTES
            ).coerceAtLeast(1)
            val startElapsed = prefs.getLong(FortressSessionPrefsStore.KEY_START_ELAPSED, 0L)
            val isKioskMode = prefs.getBoolean(FortressSessionPrefsStore.KEY_IS_KIOSK_MODE, false)
            val isStrictNoEarlyUnlock = prefs.getBoolean(FortressSessionPrefsStore.KEY_IS_STRICT_NO_EARLY_UNLOCK, false)
            val remaining = computeRemaining(elapsedNow, endElapsed, wallNow, endWall, true)

            if (lastRemainingPersistElapsedMs == 0L ||
                elapsedNow < lastRemainingPersistElapsedMs ||
                elapsedNow - lastRemainingPersistElapsedMs >= REMAINING_PERSIST_DEBOUNCE_MS
            ) {
                lastRemainingPersistElapsedMs = elapsedNow
                FortressSessionPrefsStore.updateRemainingMs(appContext, remaining, synchronous = false)
            }

            val activeSession = ActiveFortressSession(
                fortressId = fortressId,
                fortressName = fortressName,
                isEmergency = isEmergency,
                durationMinutes = durationMinutes,
                startElapsedMs = startElapsed,
                endElapsedMs = endElapsed,
                endWallMs = endWall,
                remainingMs = remaining,
                isKioskModeEnabled = isKioskMode,
                isStrictNoEarlyUnlock = isStrictNoEarlyUnlock
            )
            val currentFlowValue = _activeSessionFlow.value
            if (currentFlowValue == null ||
                currentFlowValue.fortressId != activeSession.fortressId ||
                currentFlowValue.endElapsedMs != activeSession.endElapsedMs ||
                currentFlowValue.endWallMs != activeSession.endWallMs ||
                currentFlowValue.isKioskModeEnabled != activeSession.isKioskModeEnabled ||
                currentFlowValue.isStrictNoEarlyUnlock != activeSession.isStrictNoEarlyUnlock
            ) {
                _activeSessionFlow.value = activeSession
            }
            activeSession
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "getActiveSessionLocked failed")
            val isStillMarkedActive = runCatching {
                FortressSessionPrefsStore.prefs(appContext).getBoolean(FortressSessionPrefsStore.KEY_ACTIVE, false)
            }.getOrDefault(false)
            if (!isStillMarkedActive) return null
            _activeSessionFlow.value ?: run {
                val nowElapsed = runCatching { elapsedProvider() }.getOrDefault(0L)
                val nowWall = runCatching { resolveWallNow(appContext) }.getOrDefault(0L)
                val fallbackDurationMs = FortressProfile.LEGACY_EMERGENCY_DURATION_MINUTES.toLong() * 60_000L
                val fallbackKiosk = runCatching {
                    FortressSessionPrefsStore.prefs(appContext)
                        .getBoolean(FortressSessionPrefsStore.KEY_IS_KIOSK_MODE, false)
                }.getOrDefault(false)
                val fallbackStrict = runCatching {
                    FortressSessionPrefsStore.prefs(appContext)
                        .getBoolean(FortressSessionPrefsStore.KEY_IS_STRICT_NO_EARLY_UNLOCK, true)
                }.getOrDefault(true)
                ActiveFortressSession(
                    fortressId = FortressProfile.EMERGENCY_FORTRESS_ID,
                    fortressName = "",
                    isEmergency = true,
                    durationMinutes = FortressProfile.LEGACY_EMERGENCY_DURATION_MINUTES,
                    startElapsedMs = nowElapsed,
                    endElapsedMs = nowElapsed + fallbackDurationMs,
                    endWallMs = nowWall + fallbackDurationMs,
                    remainingMs = fallbackDurationMs,
                    isKioskModeEnabled = fallbackKiosk,
                    isStrictNoEarlyUnlock = fallbackStrict
                )
            }
        }
    }

    private fun getSanitizedEndElapsed(
        prefs: SharedPreferences,
        context: Context,
        elapsedNow: Long,
        wallNow: Long,
        endWall: Long
    ): Long {
        val startElapsed = prefs.getLong(FortressSessionPrefsStore.KEY_START_ELAPSED, 0L)
        val startWallMs = prefs.getLong(FortressSessionPrefsStore.KEY_START_WALL_MS, 0L)
        var endElapsed = prefs.getLong(FortressSessionPrefsStore.KEY_END_ELAPSED, 0L)
        val savedBootCount = prefs.getInt(FortressSessionPrefsStore.KEY_BOOT_COUNT, -1)
        val currentBootCount = bootCountProvider(context)
        val wallTrusted = isWallTrusted(context)
        val durationMinutes = prefs.getInt(
            FortressSessionPrefsStore.KEY_DURATION_MINUTES,
            FortressProfile.LEGACY_EMERGENCY_DURATION_MINUTES
        ).coerceAtLeast(1)
        val totalDurationMs = maxOf(
            durationMinutes.toLong() * 60_000L,
            if (startWallMs > 0L && endWall > startWallMs) endWall - startWallMs else 0L
        )
        val bootCountChanged = savedBootCount >= 0 && currentBootCount >= 0 && savedBootCount != currentBootCount
        val canUseTrustedWallFallback =
            (savedBootCount < 0 || currentBootCount < 0) &&
                startWallMs > 0L &&
                startElapsed > 0L &&
                elapsedNow >= startElapsed &&
                wallTrusted &&
                (TrustedTimeProvider.hasEverSynced() || wallProvider !== defaultWallProvider) &&
                ((wallNow - startWallMs) - (elapsedNow - startElapsed) > 60_000L)

        if (bootCountChanged || (startElapsed > 0L && elapsedNow < startElapsed) || canUseTrustedWallFallback) {
            if (wallTrusted) {
                if (wallNow >= endWall) {
                    clearSessionLocked(context, naturalExpiry = true)
                    return 0L
                }
                val remaining = endWall - wallNow
                endElapsed = elapsedNow + remaining
                prefs.edit()
                    .putLong(FortressSessionPrefsStore.KEY_START_ELAPSED, elapsedNow)
                    .putLong(FortressSessionPrefsStore.KEY_START_WALL_MS, wallNow)
                    .putLong(FortressSessionPrefsStore.KEY_END_ELAPSED, endElapsed)
                    .putLong(FortressSessionPrefsStore.KEY_REMAINING_MS, remaining)
                    .putBoolean(FortressSessionPrefsStore.KEY_NEEDS_TRUSTED_RECONCILE, false)
                    .putInt(FortressSessionPrefsStore.KEY_BOOT_COUNT, currentBootCount)
                    .commit()
                lastRemainingPersistElapsedMs = elapsedNow
            } else {
                val savedRemaining = prefs.getLong(FortressSessionPrefsStore.KEY_REMAINING_MS, totalDurationMs)
                    .coerceIn(0L, totalDurationMs)
                if (savedRemaining <= 0L) {
                    clearSessionLocked(context, naturalExpiry = true)
                    return 0L
                }
                endElapsed = elapsedNow + savedRemaining
                prefs.edit()
                    .putLong(FortressSessionPrefsStore.KEY_START_ELAPSED, elapsedNow)
                    .putLong(FortressSessionPrefsStore.KEY_END_ELAPSED, endElapsed)
                    .putLong(FortressSessionPrefsStore.KEY_REMAINING_MS, savedRemaining)
                    .putBoolean(FortressSessionPrefsStore.KEY_NEEDS_TRUSTED_RECONCILE, true)
                    .putInt(FortressSessionPrefsStore.KEY_BOOT_COUNT, currentBootCount)
                    .commit()
                lastRemainingPersistElapsedMs = elapsedNow
            }
            syncKioskTimingAfterReanchor(prefs, context, endElapsed, endWall)
            return endElapsed
        }

        if (prefs.getBoolean(FortressSessionPrefsStore.KEY_NEEDS_TRUSTED_RECONCILE, false) && wallTrusted) {
            if (wallNow >= endWall) {
                clearSessionLocked(context)
                return 0L
            }
            val remaining = endWall - wallNow
            endElapsed = elapsedNow + remaining
            prefs.edit()
                .putLong(FortressSessionPrefsStore.KEY_START_ELAPSED, elapsedNow)
                .putLong(FortressSessionPrefsStore.KEY_START_WALL_MS, wallNow)
                .putLong(FortressSessionPrefsStore.KEY_END_ELAPSED, endElapsed)
                .putLong(FortressSessionPrefsStore.KEY_REMAINING_MS, remaining)
                .putBoolean(FortressSessionPrefsStore.KEY_NEEDS_TRUSTED_RECONCILE, false)
                .putInt(FortressSessionPrefsStore.KEY_BOOT_COUNT, currentBootCount)
                .commit()
            lastRemainingPersistElapsedMs = elapsedNow
            syncKioskTimingAfterReanchor(prefs, context, endElapsed, endWall)
        }

        return endElapsed
    }

    private fun syncKioskTimingAfterReanchor(
        prefs: SharedPreferences,
        context: Context,
        endElapsed: Long,
        endWall: Long
    ) {
        val fortressId = prefs.getString(FortressSessionPrefsStore.KEY_FORTRESS_ID, null)
            ?.takeIf { it.isNotBlank() }
            ?: FortressProfile.EMERGENCY_FORTRESS_ID
        HisnKioskController.updateActiveTiming(
            context = context,
            ownerTag = KioskConfig.OWNER_FORTRESS,
            sessionId = fortressId,
            endElapsedMs = endElapsed,
            endWallMs = endWall
        )
    }

    private fun clearSessionLocked(appContext: Context, naturalExpiry: Boolean = false) {
        if (naturalExpiry) {
            val endWall = FortressSessionPrefsStore.prefs(appContext)
                .getLong(FortressSessionPrefsStore.KEY_END_WALL_MS, 0L)
            if (endWall > 0L) {
                lastExpiredEndWallMs = endWall
            }
        }
        FortressSessionPrefsStore.clearSession(appContext)
        lastRemainingPersistElapsedMs = 0L
        _activeSessionFlow.value = null
        CurfewScheduler.cancelFortressEndAlarm(appContext)
        HisnKioskController.exitKiosk(
            context = appContext,
            reason = if (naturalExpiry) "fortress_expired" else "fortress_cleared",
            ownerTagFilter = KioskConfig.OWNER_FORTRESS,
            clearIfOrphaned = true
        )
        com.drmohammed.antiporn.plus.widget.PlusWidgetRefresher.refreshEmergencyWidgets(appContext)
    }

    @VisibleForTesting
    @Synchronized
    internal fun resetForTesting() {
        elapsedProvider = defaultElapsedProvider
        wallProvider = defaultWallProvider
        bootCountProvider = defaultBootCountProvider
        isWallTrustedProvider = null
        legacyMigrationChecked = false
        lastRemainingPersistElapsedMs = 0L
        lastExpiredEndWallMs = 0L
        _activeSessionFlow.value = null
    }
}
