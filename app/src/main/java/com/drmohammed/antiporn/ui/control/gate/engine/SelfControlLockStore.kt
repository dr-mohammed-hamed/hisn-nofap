package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.model.EmergencyDelayBounds
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import com.drmohammed.antiporn.ui.control.gate.model.UnlockSessionPolicy
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

class SelfControlLockStore @VisibleForTesting internal constructor(
    private val prefs: SharedPreferences,
    private val qrManagerProvider: () -> SelfControlQrManager?,
    private val legacyPrefs: SelfControlLockPrefs,
    private val legacyRawPrefsProvider: () -> SharedPreferences?,
    private val trustedTimeProvider: () -> Long,
    private val isTrustedTimeProvider: () -> Boolean,
    private val elapsedRealtimeProvider: () -> Long,
    private val onStateMutated: () -> Unit = {},
    payloadSigner: LockPayloadSigner = NoOpLockPayloadSigner,
    onRegistryTamper: (String) -> Unit = {},
    private val isDeviceOwnerProvider: () -> Boolean = { true },
    @Volatile var guardianApprovalGrantStore: GuardianApprovalGrantStore? = null,
    private val onDelayedUnlockScheduled: (targetId: String, remainingMs: Long) -> Unit = { _, _ -> },
    private val onDelayedUnlockCancelled: (targetId: String) -> Unit = {},
    private val onEmergencyRecoveryScheduled: (type: SelfControlLockType, remainingMs: Long) -> Unit = { _, _ -> },
    private val onEmergencyRecoveryCancelled: (type: SelfControlLockType) -> Unit = {},
    private val schedulerAppContext: Context? = null
) {
    constructor(context: Context) : this(context, SelfControlLockPrefs(context))

    constructor(context: Context, legacyPrefs: SelfControlLockPrefs) : this(
        prefs = (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        qrManagerProvider = { SelfControlQrManager.getInstance(context.applicationContext ?: context) },
        legacyPrefs = legacyPrefs,
        legacyRawPrefsProvider = {
            (context.applicationContext ?: context).getSharedPreferences(
                SelfControlLockPrefs.PREFS_NAME,
                Context.MODE_PRIVATE
            )
        },
        trustedTimeProvider = { TrustedTimeProvider.currentTimeMillis(context.applicationContext ?: context) },
        isTrustedTimeProvider = { TrustedTimeProvider.isTrusted() },
        elapsedRealtimeProvider = { SystemClock.elapsedRealtime() },
        onStateMutated = {
            com.drmohammed.antiporn.data.repository.WardActiveModesTelemetrySyncer.syncAsync(
                context.applicationContext ?: context
            )
        },
        payloadSigner = AndroidKeyStoreLockHmacSigner(),
        onRegistryTamper = { details ->
            runCatching {
                BlackBoxRecorder.recordGate(
                    context.applicationContext ?: context,
                    "OPTION_LOCK_REGISTRY_TAMPER",
                    isSuccess = false,
                    error = details
                )
            }
        },
        isDeviceOwnerProvider = {
            com.drmohammed.antiporn.core.engine.ProtectionEngine.isDeviceOwner(
                context.applicationContext ?: context
            )
        },
        schedulerAppContext = context.applicationContext ?: context
    )

    data class TelemetrySnapshot(
        val activeLockTypes: List<String>,
        val combinationMode: String,
        val timeLockUnlockAtMs: Long,
        val emergencyRecoveryLocks: List<String>,
        val lockedOptionIds: List<String>
    )

    private val lockSetGuard = Any()
    private val credentialsEpoch = AtomicLong(0L)
    private val timeLockEvaluator = TimeLockVaultEvaluator()
    private val _stateVersion = MutableStateFlow(0L)
    val stateVersion: StateFlow<Long> = _stateVersion.asStateFlow()

    private fun notifyStateMutated() {
        _stateVersion.update { it + 1L }
        onStateMutated()
    }

    private fun dispatchDelayedUnlockScheduled(targetId: String, remainingMs: Long) {
        val ctx = schedulerAppContext
        if (ctx != null) {
            DelayedUnlockNotificationScheduler.reconcile(
                ctx,
                targetId,
                tokenProvider = { getDelayedUnlockRequestToken(targetId) }
            ) { getDelayedUnlockStatus(targetId) }
        } else {
            onDelayedUnlockScheduled(targetId, remainingMs)
        }
    }

    private fun dispatchDelayedUnlockCancelled(targetId: String) {
        val ctx = schedulerAppContext
        if (ctx != null) {
            DelayedUnlockNotificationScheduler.clearNotifiedToken(ctx, targetId)
            DelayedUnlockNotificationScheduler.reconcile(
                ctx,
                targetId,
                tokenProvider = { getDelayedUnlockRequestToken(targetId) }
            ) { getDelayedUnlockStatus(targetId) }
        } else {
            onDelayedUnlockCancelled(targetId)
        }
    }

    private fun dispatchEmergencyRecoveryScheduled(type: SelfControlLockType, remainingMs: Long) {
        val ctx = schedulerAppContext
        if (ctx != null) {
            EmergencyRecoveryNotificationScheduler.reconcile(ctx, type, this)
        } else {
            onEmergencyRecoveryScheduled(type, remainingMs)
        }
    }

    private fun dispatchEmergencyRecoveryCancelled(type: SelfControlLockType) {
        val ctx = schedulerAppContext
        if (ctx != null) {
            EmergencyRecoveryNotificationScheduler.clearNotifiedToken(ctx, type)
            EmergencyRecoveryNotificationScheduler.reconcile(ctx, type, this)
        } else {
            onEmergencyRecoveryCancelled(type)
        }
    }

    @Volatile
    private var isMigrationEnsured = false

    private val accessGrantCoordinator = VerifiedAccessGrantCoordinator(
        lockSetGuard = lockSetGuard,
        elapsedRealtimeProvider = elapsedRealtimeProvider,
        ensureMigrated = { ensureMigrated() },
        isV3AuthoritativeLocked = { isV3AuthoritativeLocked() }
    )

    internal val optionLockRegistry = OptionLockRegistry(
        prefs = prefs,
        trustedTimeProvider = trustedTimeProvider,
        isTrustedTimeProvider = isTrustedTimeProvider,
        elapsedRealtimeProvider = elapsedRealtimeProvider,
        signer = payloadSigner,
        onTamperDetected = onRegistryTamper,
        guard = lockSetGuard
    )

    private val emergencyHelper = LockEmergencyRecoveryHelper(
        prefs = prefs,
        qrManagerProvider = qrManagerProvider,
        trustedTimeProvider = trustedTimeProvider,
        isTrustedTimeProvider = isTrustedTimeProvider,
        elapsedRealtimeProvider = elapsedRealtimeProvider,
        delayHoursProvider = { getEmergencyDelayHours() },
        guard = lockSetGuard
    )

    private val secretStore = SecretCodeCredentialStore(
        prefs = prefs,
        lockSetGuard = lockSetGuard,
        credentialsEpoch = credentialsEpoch,
        trustedTimeProvider = trustedTimeProvider,
        isTrustedTimeProvider = isTrustedTimeProvider,
        elapsedRealtimeProvider = elapsedRealtimeProvider,
        emergencyHelper = emergencyHelper
    )

    private val nfcStore = NfcCredentialStore(
        prefs = prefs,
        lockSetGuard = lockSetGuard,
        credentialsEpoch = credentialsEpoch,
        elapsedRealtimeProvider = elapsedRealtimeProvider,
        emergencyHelper = emergencyHelper
    )

    private fun ensureMigrated() {
        if (isMigrationEnsured) return
        synchronized(lockSetGuard) {
            if (isMigrationEnsured) return
            migrateFromLegacyIfNeeded()
        }
    }

    private fun getV2ActiveLocksLocked(): Set<SelfControlLockType> {
        val raw = prefs.getStringSet(KEY_ACTIVE_LOCKS, emptySet()).orEmpty()
        return raw.mapNotNull { SelfControlLockType.fromKey(it) }.toSet()
    }

    private fun isV3AuthoritativeLocked(): Boolean =
        prefs.getBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, false) || optionLockRegistry.hasAnyRules()

    /**
     * Pre-loads and HMAC-verifies the v3 lock registry on a background thread so
     * first UI reads on the main thread hit the in-memory cache without blocking on KeyStore.
     */
    fun warmUpCache() {
        synchronized(lockSetGuard) {
            ensureMigrated()
            optionLockRegistry.hasAnyRules()
        }
    }

    internal fun isV3Authoritative(): Boolean = synchronized(lockSetGuard) {
        ensureMigrated()
        isV3AuthoritativeLocked()
    }

    fun getActiveLocks(): Set<SelfControlLockType> = synchronized(lockSetGuard) {
        ensureMigrated()
        val v3Types = optionLockRegistry.getAllUsedLockTypes()
        if (prefs.getBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, false)) {
            return@synchronized v3Types
        }
        getV2ActiveLocksLocked() + v3Types
    }

    fun hasAnyActiveLock(): Boolean = synchronized(lockSetGuard) {
        ensureMigrated()
        if (prefs.getBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, false)) {
            return@synchronized optionLockRegistry.hasAnyRules()
        }
        getV2ActiveLocksLocked().isNotEmpty() || optionLockRegistry.hasAnyRules()
    }

    fun isLockEnabled(type: SelfControlLockType): Boolean {
        ensureMigrated()
        return type in getActiveLocks()
    }

    // ---- v3 Granular Target Lock APIs ----

    fun getRuleFor(targetId: String): TargetLockRule = synchronized(lockSetGuard) {
        ensureMigrated()
        val v3Rule = optionLockRegistry.getRule(targetId)
        if (v3Rule.isLocked) return@synchronized v3Rule
        if (prefs.getBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, false)) {
            return@synchronized v3Rule
        }
        // Pre-v3 fallback for legacy callers/tests that only mutate v2 global locks
        val v2Active = getV2ActiveLocksLocked()
        if (v2Active.isEmpty()) return@synchronized TargetLockRule()
        TargetLockRule(
            activeLocks = v2Active,
            combinationMode = getCombinationMode(),
            timeLockConfig = if (SelfControlLockType.TIME_LOCK_VAULT in v2Active) getTimeLockVaultConfig() else null
        )
    }

    fun setRuleFor(targetId: String, rule: TargetLockRule): Boolean {
        if (!isDeviceOwnerProvider()) return false
        var cancelDelayedNotification = false
        val saved = synchronized(lockSetGuard) {
            ensureMigrated()
            val hadDelayed = SelfControlLockType.DELAYED_UNLOCK in optionLockRegistry.getRule(targetId).activeLocks
            val ok = optionLockRegistry.setRule(targetId, rule)
            if (ok) {
                prefs.edit().putBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, true).commit()
                cancelDelayedNotification = hadDelayed && SelfControlLockType.DELAYED_UNLOCK !in rule.activeLocks
            }
            ok
        }
        if (saved) {
            if (cancelDelayedNotification) dispatchDelayedUnlockCancelled(targetId)
            notifyStateMutated()
        }
        return saved
    }

    fun setRulesForBatch(updates: Map<String, TargetLockRule>): Map<String, Boolean> {
        if (updates.isEmpty()) return emptyMap()
        if (!isDeviceOwnerProvider()) return updates.keys.associateWith { false }
        val cancelledDelayed = mutableListOf<String>()
        val results = synchronized(lockSetGuard) {
            ensureMigrated()
            val prevDelayed = updates.keys.filter {
                SelfControlLockType.DELAYED_UNLOCK in optionLockRegistry.getRule(it).activeLocks
            }.toSet()
            val batchResults = optionLockRegistry.setRulesBatch(updates)
            if (batchResults.values.any { it }) {
                prefs.edit().putBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, true).commit()
                for ((targetId, ok) in batchResults) {
                    if (ok && targetId in prevDelayed) {
                        val rule = updates[targetId]
                        if (rule != null && SelfControlLockType.DELAYED_UNLOCK !in rule.activeLocks) {
                            cancelledDelayed += targetId
                        }
                    }
                }
            }
            batchResults
        }
        if (results.values.any { it }) {
            cancelledDelayed.forEach(::dispatchDelayedUnlockCancelled)
            notifyStateMutated()
        }
        return results
    }

    fun removeRuleFor(targetId: String): Boolean {
        var cancelDelayedNotification = false
        val removed = synchronized(lockSetGuard) {
            ensureMigrated()
            val hadDelayed = SelfControlLockType.DELAYED_UNLOCK in optionLockRegistry.getRule(targetId).activeLocks
            val ok = optionLockRegistry.removeRule(targetId)
            if (ok) {
                prefs.edit().putBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, true).commit()
                cancelDelayedNotification = hadDelayed
            }
            ok
        }
        if (removed) {
            if (cancelDelayedNotification) dispatchDelayedUnlockCancelled(targetId)
            notifyStateMutated()
        }
        return removed
    }

    fun isTargetLocked(targetId: String): Boolean {
        ensureMigrated()
        return getRuleFor(targetId).isLocked
    }

    fun getEffectiveGuardianMode(
        targetId: String,
        policy: DevicePolicyBundle?
    ): GuardianTargetLockMode? = policy?.guardianLockModeFor(targetId)

    fun isTargetEffectivelyLocked(
        targetId: String,
        policy: DevicePolicyBundle?
    ): Boolean {
        ensureMigrated()
        return getRuleFor(targetId).isLocked || getEffectiveGuardianMode(targetId, policy) != null
    }

    fun removeGuardianApprovalLockByGuardian(targetId: String): Boolean {
        ensureMigrated()
        val removed = optionLockRegistry.removeGuardianApprovalLockUnchecked(targetId)
        val grantCleared = guardianApprovalGrantStore?.clearTargetState(targetId) == true
        if (removed || grantCleared) notifyStateMutated()
        return removed
    }

    fun releaseAllGuardianApprovalLocks(): Boolean {
        ensureMigrated()
        val removed = optionLockRegistry.releaseAllGuardianApprovalLocksUnchecked()
        val grantsCleared = guardianApprovalGrantStore?.clearAll() == true
        if (removed || grantsCleared) notifyStateMutated()
        return removed
    }

    private fun isLockTypeUsedAnywhereLocked(type: SelfControlLockType): Boolean {
        if (optionLockRegistry.isLockTypeUsed(type)) return true
        if (prefs.getBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, false)) return false
        return type in getV2ActiveLocksLocked()
    }

    fun isLockTypeUsedAnywhere(type: SelfControlLockType): Boolean = synchronized(lockSetGuard) {
        ensureMigrated()
        isLockTypeUsedAnywhereLocked(type)
    }

    fun getAllLockedTargetIds(): Set<String> {
        ensureMigrated()
        return optionLockRegistry.getAllLockedTargetIds()
    }

    fun getTargetIdsWithDelayedUnlock(): Set<String> {
        ensureMigrated()
        return optionLockRegistry.getTargetIdsWithDelayedUnlock()
    }

    fun getActiveEmergencyRecoveryTypes(): List<SelfControlLockType> {
        ensureMigrated()
        return SelfControlLockType.entries.filter {
            it.supportsEmergencyDelay && isEmergencyRecoveryRequested(it)
        }
    }

    fun reconcileAllScheduledNotifications(context: Context) {
        val appContext = context.applicationContext ?: context
        DelayedUnlockNotificationScheduler.reconcileAll(appContext, this)
        EmergencyRecoveryNotificationScheduler.reconcileAll(appContext, this)
    }

    fun getAllActiveLockTypesUnion(): Set<SelfControlLockType> = getActiveLocks()

    fun readTelemetrySnapshot(): TelemetrySnapshot = synchronized(lockSetGuard) {
        ensureMigrated()
        val activeTypes = getActiveLocks().map { it.storageKey }.sorted()
        val mode = LockCombinationMode.fromKey(prefs.getString(KEY_COMBINATION_MODE, null)).storageKey
        val unlockAt = getEarliestOrLatestActiveTimeLockUnlockAtMs()
        val emergencyLocks = SelfControlLockType.entries
            .filter { it.supportsEmergencyDelay && emergencyHelper.isRequested(it) }
            .map { it.storageKey }
        val lockedIds = optionLockRegistry.getAllLockedTargetIds().sorted()
        TelemetrySnapshot(activeTypes, mode, unlockAt, emergencyLocks, lockedIds)
    }

    fun getEarliestActiveTimeLockRemainingMs(): Long = synchronized(lockSetGuard) {
        ensureMigrated()
        val v3Min = optionLockRegistry.getEarliestActiveTimeLockRemainingMs()
        val v2Min = if (!isV3AuthoritativeLocked()) {
            val cfg = getTimeLockVaultConfig()
            if (SelfControlLockType.TIME_LOCK_VAULT in getV2ActiveLocksLocked() && cfg.isConfigured) {
                val nowTrusted = trustedTimeProvider()
                val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
                val status = timeLockEvaluator.evaluate(cfg, nowTrusted, isTrusted, elapsedRealtimeProvider())
                if (status.isLocked) status.remainingMs else 0L
            } else 0L
        } else 0L
        when {
            v3Min > 0L && v2Min > 0L -> minOf(v3Min, v2Min)
            v3Min > 0L -> v3Min
            else -> v2Min
        }
    }

    fun isTimeLockActiveForTarget(targetId: String): Boolean = synchronized(lockSetGuard) {
        ensureMigrated()
        if (isV3AuthoritativeLocked()) {
            optionLockRegistry.isTimeLockActiveForTarget(targetId)
        } else {
            SelfControlLockType.TIME_LOCK_VAULT in getV2ActiveLocksLocked() && isTimeLockCurrentlyLockedLocked()
        }
    }

    fun getEarliestOrLatestActiveTimeLockUnlockAtMs(): Long = synchronized(lockSetGuard) {
        ensureMigrated()
        val v3Max = optionLockRegistry.getLatestActiveTimeLockUnlockAtMs()
        val v2Cfg = getTimeLockVaultConfig()
        val v2UnlockAt = if (
            SelfControlLockType.TIME_LOCK_VAULT in getV2ActiveLocksLocked() &&
            v2Cfg.isConfigured &&
            isTimeLockCurrentlyLockedLocked()
        ) {
            v2Cfg.unlockAtTrustedMs.coerceAtLeast(0L)
        } else {
            0L
        }
        maxOf(v3Max, v2UnlockAt)
    }

    fun requestDelayedUnlock(targetId: String): Boolean {
        if (!isDeviceOwnerProvider()) return false
        var pendingRemainingMs: Long? = null
        val requested = synchronized(lockSetGuard) {
            ensureMigrated()
            val ok = optionLockRegistry.requestDelayedUnlock(targetId)
            if (ok) {
                val status = optionLockRegistry.getDelayedUnlockStatus(targetId)
                if (status is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending) {
                    pendingRemainingMs = status.remainingMs
                }
            }
            ok
        }
        if (requested) {
            pendingRemainingMs?.let { dispatchDelayedUnlockScheduled(targetId, it) }
            notifyStateMutated()
        }
        return requested
    }

    fun cancelDelayedUnlock(targetId: String) {
        synchronized(lockSetGuard) {
            ensureMigrated()
            optionLockRegistry.cancelDelayedUnlock(targetId)
        }
        dispatchDelayedUnlockCancelled(targetId)
        notifyStateMutated()
    }

    fun consumeDelayedUnlockIfReady(targetId: String): Boolean {
        val consumed = synchronized(lockSetGuard) {
            ensureMigrated()
            optionLockRegistry.consumeDelayedUnlockIfReady(targetId)
        }
        if (consumed) {
            dispatchDelayedUnlockCancelled(targetId)
            notifyStateMutated()
        }
        return consumed
    }

    fun getDelayedUnlockStatus(targetId: String): DelayedUnlockEvaluator.DelayedUnlockStatus {
        ensureMigrated()
        return optionLockRegistry.getDelayedUnlockStatus(targetId)
    }

    fun getDelayedUnlockRequestToken(targetId: String): String? {
        ensureMigrated()
        val cfg = optionLockRegistry.getRule(targetId).delayedUnlockConfig ?: return null
        if (!cfg.isConfigured) return null
        if (cfg.requestId.isNotBlank()) return cfg.requestId
        return if (cfg.isOfflineMonotonic) {
            "${cfg.requestedAtTrustedMs}_${cfg.requestedAtElapsedMs}_${cfg.delayHours}_true"
        } else {
            "${cfg.requestedAtTrustedMs}_${cfg.delayHours}_false"
        }
    }

    fun extendTimeLockForTarget(
        targetId: String,
        newUnlockAtTrustedMs: Long,
        durationMs: Long
    ): Boolean {
        if (!isDeviceOwnerProvider()) return false
        val ok = synchronized(lockSetGuard) {
            ensureMigrated()
            val saved = optionLockRegistry.extendTimeLock(targetId, newUnlockAtTrustedMs, durationMs)
            if (saved) {
                prefs.edit().putBoolean(LockV2ToV3Migrator.KEY_V3_AUTHORITATIVE, true).commit()
            }
            saved
        }
        if (ok) notifyStateMutated()
        return ok
    }

    // ---- Session & Scoped Target Grants ----

    fun grantVerifiedAccessWindow(
        section: SelfControlSection = SelfControlSection.GENERAL,
        durationMs: Long = VERIFIED_ACCESS_WINDOW_MS,
        satisfiedLockTypes: Set<SelfControlLockType> = emptySet()
    ) = accessGrantCoordinator.grantVerifiedAccessWindow(section, durationMs, satisfiedLockTypes)

    fun getPageSatisfiedLocks(section: SelfControlSection): Set<SelfControlLockType> =
        accessGrantCoordinator.getPageSatisfiedLocks(section)

    fun grantVerifiedTargetAccess(
        targetId: String,
        satisfiedTypes: Set<SelfControlLockType> = emptySet()
    ) = accessGrantCoordinator.grantVerifiedTargetAccess(targetId, satisfiedTypes)

    fun consumeVerifiedTargetAccess(targetId: String): Boolean =
        accessGrantCoordinator.consumeVerifiedTargetAccess(targetId)

    fun beginVerifiedActivitySession(section: SelfControlSection): Boolean =
        accessGrantCoordinator.beginVerifiedActivitySession(section)

    fun endVerifiedActivitySession(section: SelfControlSection) =
        accessGrantCoordinator.endVerifiedActivitySession(section)

    fun hasVerifiedAccessWindow(section: SelfControlSection? = null): Boolean =
        accessGrantCoordinator.hasVerifiedAccessWindow(section)

    fun consumeVerifiedAccessWindow(section: SelfControlSection): Boolean =
        accessGrantCoordinator.consumeVerifiedAccessWindow(section)

    fun revokeVerifiedAccessWindow() = accessGrantCoordinator.revokeAll()

    fun setLockEnabled(type: SelfControlLockType, enabled: Boolean) {
        trySetLockEnabled(type, enabled)
    }

    fun trySetLockEnabled(type: SelfControlLockType, enabled: Boolean): Boolean {
        if (enabled && !isDeviceOwnerProvider()) return false
        var cancelledDelayedTargets: Set<String> = emptySet()
        var cancelledEmergencyType: SelfControlLockType? = null
        val changed = synchronized(lockSetGuard) {
            ensureMigrated()
            if (!enabled && type == SelfControlLockType.GUARDIAN_APPROVAL) {
                return@synchronized false
            }
            if (!enabled && type == SelfControlLockType.TIME_LOCK_VAULT &&
                (isTimeLockCurrentlyLockedLocked() || optionLockRegistry.hasAnyActiveTimeLock())
            ) {
                return@synchronized false
            }
            val beforeDelayed = if (!enabled && type == SelfControlLockType.DELAYED_UNLOCK) {
                optionLockRegistry.getTargetIdsWithDelayedUnlock()
            } else {
                emptySet()
            }
            val updated = getV2ActiveLocksLocked().toMutableSet()
            if (enabled) updated.add(type) else updated.remove(type)
            prefs.edit()
                .putStringSet(KEY_ACTIVE_LOCKS, updated.map { it.storageKey }.toSet())
                .commit()
            if (!enabled) {
                optionLockRegistry.stripLockTypeFromAllTargets(
                    type = type,
                    preserveTimeLocked = isV3AuthoritativeLocked()
                )
                if (beforeDelayed.isNotEmpty()) {
                    val afterDelayed = optionLockRegistry.getTargetIdsWithDelayedUnlock()
                    cancelledDelayedTargets = beforeDelayed - afterDelayed
                }
                val stillActiveOnTargets = optionLockRegistry.getAllLockedTargetIds()
                    .any { type in optionLockRegistry.getRule(it).activeLocks }
                if (!stillActiveOnTargets && type.supportsEmergencyDelay && emergencyHelper.isRequested(type)) {
                    emergencyHelper.clearKeys(type)
                    cancelledEmergencyType = type
                }
            }
            if (type == SelfControlLockType.QR_CODE) {
                qrManagerProvider()?.setQrLockEnabled(enabled)
            }
            true
        }
        if (changed) {
            cancelledDelayedTargets.forEach(::dispatchDelayedUnlockCancelled)
            cancelledEmergencyType?.let(::dispatchEmergencyRecoveryCancelled)
            notifyStateMutated()
        }
        return changed
    }

    fun getCombinationMode(): LockCombinationMode {
        ensureMigrated()
        return LockCombinationMode.fromKey(prefs.getString(KEY_COMBINATION_MODE, null))
    }

    fun setCombinationMode(mode: LockCombinationMode) {
        trySetCombinationMode(mode)
    }

    fun trySetCombinationMode(mode: LockCombinationMode): Boolean {
        if (!isDeviceOwnerProvider()) return false
        val updated = synchronized(lockSetGuard) {
            ensureMigrated()
            if (mode == LockCombinationMode.ANY_ONE && isHardeningGuardActiveLocked()) {
                return@synchronized false
            }
            prefs.edit().putString(KEY_COMBINATION_MODE, mode.storageKey).apply()
            true
        }
        if (updated) notifyStateMutated()
        return updated
    }

    fun getUnlockSessionPolicy(): UnlockSessionPolicy {
        val timeoutMs = prefs.getLong(KEY_SESSION_TIMEOUT_MS, 0L)
        return if (timeoutMs > 0L) UnlockSessionPolicy.TimedWindow(timeoutMs) else UnlockSessionPolicy.SingleAction
    }

    fun getEmergencyDelayHours(): Int =
        prefs.getInt(KEY_EMERGENCY_DELAY_HOURS, EmergencyDelayBounds.DEFAULT_HOURS)
            .coerceIn(EmergencyDelayBounds.MIN_HOURS, EmergencyDelayBounds.MAX_HOURS)

    fun setEmergencyDelayHours(hours: Int) {
        trySetEmergencyDelayHours(hours)
    }

    fun trySetEmergencyDelayHours(hours: Int): Boolean {
        if (!isDeviceOwnerProvider()) return false
        val bounded = hours.coerceIn(EmergencyDelayBounds.MIN_HOURS, EmergencyDelayBounds.MAX_HOURS)
        val updated = synchronized(lockSetGuard) {
            ensureMigrated()
            val current = getEmergencyDelayHours()
            if (bounded < current && isHardeningGuardActiveLocked()) {
                return@synchronized false
            }
            prefs.edit().putInt(KEY_EMERGENCY_DELAY_HOURS, bounded).apply()
            qrManagerProvider()?.let { qr ->
                qr.setEmergencyDelayEnabled(qr.isEmergencyDelayEnabled(), bounded)
            }
            true
        }
        if (updated) _stateVersion.update { it + 1L }
        return updated
    }

    private fun isHardeningGuardActiveLocked(): Boolean {
        if (isTimeLockCurrentlyLockedLocked()) return true
        if (optionLockRegistry.hasAnyActiveTimeLock()) return true
        if (optionLockRegistry.hasAnyPendingDelayedUnlock()) return true
        return SelfControlLockType.entries.any {
            it.supportsEmergencyDelay && (emergencyHelper.isRequested(it) || isLockTypeUsedAnywhereLocked(it))
        }
    }

    fun getWillpowerWindowConfig(): WillpowerWindowConfig {
        val daysRaw = prefs.getStringSet(KEY_WILLPOWER_DAYS, null)
        val days = daysRaw
            ?.mapNotNull { it.toIntOrNull() }
            ?.filter { it in WillpowerWindowConfig.ALL_DAYS }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }
            ?: WillpowerWindowConfig.ALL_DAYS
        val start = prefs.getInt(KEY_WILLPOWER_START_MIN, 12 * 60).coerceIn(0, 23 * 60 + 59)
        val end = prefs.getInt(KEY_WILLPOWER_END_MIN, 13 * 60).coerceIn(0, 23 * 60 + 59)
        return WillpowerWindowConfig(allowedDays = days, startMinuteOfDay = start, endMinuteOfDay = end)
    }

    fun saveWillpowerWindowConfig(config: WillpowerWindowConfig): Boolean {
        if (!isDeviceOwnerProvider()) return false
        val start = config.startMinuteOfDay.coerceIn(0, 23 * 60 + 59)
        val end = config.endMinuteOfDay.coerceIn(0, 23 * 60 + 59)
        if (start == end) return false
        val validDays = config.allowedDays
            .filter { it in WillpowerWindowConfig.ALL_DAYS }
            .toSet()
            .ifEmpty { WillpowerWindowConfig.ALL_DAYS }
        prefs.edit()
            .putStringSet(KEY_WILLPOWER_DAYS, validDays.map { it.toString() }.toSet())
            .putInt(KEY_WILLPOWER_START_MIN, start)
            .putInt(KEY_WILLPOWER_END_MIN, end)
            .apply()
        return true
    }

    fun getTimeLockVaultConfig(): TimeLockVaultConfig = synchronized(lockSetGuard) {
        TimeLockVaultConfig(
            unlockAtTrustedMs = prefs.getLong(KEY_TIMELOCK_UNLOCK_AT_MS, 0L),
            startedAtElapsedMs = prefs.getLong(KEY_TIMELOCK_STARTED_ELAPSED_MS, 0L),
            durationMs = prefs.getLong(KEY_TIMELOCK_DURATION_MS, 0L),
            isOfflineMonotonic = prefs.getBoolean(KEY_TIMELOCK_OFFLINE_MONOTONIC, false),
            accumulatedElapsedMs = prefs.getLong(KEY_TIMELOCK_ACCUMULATED_ELAPSED_MS, 0L)
        )
    }

    fun activateOrExtendTimeLock(newUnlockAtTrustedMs: Long, durationMs: Long): Boolean {
        if (durationMs <= 0L) return false
        if (!isDeviceOwnerProvider()) return false
        synchronized(lockSetGuard) {
            val current = getTimeLockVaultConfig()
            val nowTrusted = trustedTimeProvider()
            val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
            val nowElapsed = elapsedRealtimeProvider()
            val isCurrentlyActive = (SelfControlLockType.TIME_LOCK_VAULT in getV2ActiveLocksLocked()) && current.isConfigured

            if (isCurrentlyActive) {
                val status = timeLockEvaluator.evaluate(current, nowTrusted, isTrusted, nowElapsed)
                if (status.isLocked) {
                    if (durationMs <= status.remainingMs) return false
                    if (!current.isOfflineMonotonic && !isTrusted) {
                        // Never downgrade an online trusted vault into offline monotonic mode
                        return false
                    }
                    if (!current.isOfflineMonotonic && isTrusted && newUnlockAtTrustedMs <= current.unlockAtTrustedMs) {
                        return false
                    }
                }
            }

            val computedUnlockAt = if (isTrusted) {
                val minimumTarget = if (durationMs > Long.MAX_VALUE - nowTrusted) {
                    Long.MAX_VALUE
                } else {
                    nowTrusted + durationMs
                }
                maxOf(newUnlockAtTrustedMs, minimumTarget)
            } else {
                0L
            }
            val updated = getV2ActiveLocksLocked().toMutableSet().apply { add(SelfControlLockType.TIME_LOCK_VAULT) }
            prefs.edit()
                .putLong(KEY_TIMELOCK_UNLOCK_AT_MS, computedUnlockAt)
                .putLong(KEY_TIMELOCK_STARTED_ELAPSED_MS, nowElapsed)
                .putLong(KEY_TIMELOCK_DURATION_MS, durationMs)
                .putLong(KEY_TIMELOCK_ACCUMULATED_ELAPSED_MS, 0L)
                .putBoolean(KEY_TIMELOCK_OFFLINE_MONOTONIC, !isTrusted)
                .putStringSet(KEY_ACTIVE_LOCKS, updated.map { it.storageKey }.toSet())
                .commit()
        }
        notifyStateMutated()
        return true
    }

    fun clearExpiredTimeLockIfElapsed(): Boolean {
        val changed = synchronized(lockSetGuard) {
            val v3Changed = optionLockRegistry.purgeExpiredTimeLocks()
            val v2Locks = getV2ActiveLocksLocked()
            if (SelfControlLockType.TIME_LOCK_VAULT !in v2Locks) return@synchronized v3Changed
            val current = getTimeLockVaultConfig()
            if (!current.isConfigured) {
                val updated = v2Locks.toMutableSet().apply { remove(SelfControlLockType.TIME_LOCK_VAULT) }
                prefs.edit().putStringSet(KEY_ACTIVE_LOCKS, updated.map { it.storageKey }.toSet()).commit()
                return@synchronized true
            }
            val nowTrusted = trustedTimeProvider()
            val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
            val nowElapsed = elapsedRealtimeProvider()
            val status = timeLockEvaluator.evaluate(current, nowTrusted, isTrusted, nowElapsed)
            if (!status.isLocked) {
                val updated = v2Locks.toMutableSet().apply { remove(SelfControlLockType.TIME_LOCK_VAULT) }
                prefs.edit()
                    .putStringSet(KEY_ACTIVE_LOCKS, updated.map { it.storageKey }.toSet())
                    .remove(KEY_TIMELOCK_UNLOCK_AT_MS)
                    .remove(KEY_TIMELOCK_STARTED_ELAPSED_MS)
                    .remove(KEY_TIMELOCK_DURATION_MS)
                    .remove(KEY_TIMELOCK_ACCUMULATED_ELAPSED_MS)
                    .remove(KEY_TIMELOCK_OFFLINE_MONOTONIC)
                    .commit()
                return@synchronized true
            }
            // Checkpoint offline progress on same boot (throttled to 60s) so reboot cannot reset timer
            if (current.isOfflineMonotonic && current.startedAtElapsedMs > 0L && nowElapsed > 0L) {
                if (nowElapsed > current.startedAtElapsedMs) {
                    val delta = nowElapsed - current.startedAtElapsedMs
                    if (delta >= OFFLINE_CHECKPOINT_INTERVAL_MS) {
                        val newAccumulated = safeAdd(current.accumulatedElapsedMs.coerceAtLeast(0L), delta)
                            .coerceAtMost(current.durationMs)
                        prefs.edit()
                            .putLong(KEY_TIMELOCK_STARTED_ELAPSED_MS, nowElapsed)
                            .putLong(KEY_TIMELOCK_ACCUMULATED_ELAPSED_MS, newAccumulated)
                            .commit()
                    }
                } else if (nowElapsed < current.startedAtElapsedMs) {
                    prefs.edit()
                        .putLong(KEY_TIMELOCK_STARTED_ELAPSED_MS, nowElapsed)
                        .commit()
                }
            }
            v3Changed
        }
        if (changed) notifyStateMutated()
        return changed
    }

    fun checkpointAllOfflineTimers() {
        checkpointOfflineTimersOnShutdown()
    }

    fun checkpointOfflineTimersOnShutdown() {
        synchronized(lockSetGuard) {
            ensureMigrated()
            val current = getTimeLockVaultConfig()
            val nowElapsed = elapsedRealtimeProvider()
            if ((SelfControlLockType.TIME_LOCK_VAULT in getV2ActiveLocksLocked()) &&
                current.isConfigured &&
                current.isOfflineMonotonic &&
                current.startedAtElapsedMs > 0L &&
                nowElapsed > current.startedAtElapsedMs
            ) {
                val newAccumulated = safeAdd(
                    current.accumulatedElapsedMs.coerceAtLeast(0L),
                    nowElapsed - current.startedAtElapsedMs
                ).coerceAtMost(current.durationMs)
                prefs.edit()
                    .putLong(KEY_TIMELOCK_STARTED_ELAPSED_MS, nowElapsed)
                    .putLong(KEY_TIMELOCK_ACCUMULATED_ELAPSED_MS, newAccumulated)
                    .commit()
            }
            optionLockRegistry.checkpointOfflineTimers()
            emergencyHelper.checkpointAllOnShutdown()
            qrManagerProvider()?.checkpointOfflineEmergency()
        }
    }

    fun reanchorOfflineTimersAfterBoot() {
        synchronized(lockSetGuard) {
            ensureMigrated()
            val current = getTimeLockVaultConfig()
            val nowElapsed = elapsedRealtimeProvider()
            if (nowElapsed > 0L &&
                (SelfControlLockType.TIME_LOCK_VAULT in getV2ActiveLocksLocked()) &&
                current.isConfigured &&
                current.isOfflineMonotonic
            ) {
                val editor = prefs.edit().putLong(KEY_TIMELOCK_STARTED_ELAPSED_MS, nowElapsed)
                if (current.startedAtElapsedMs > 0L && nowElapsed > current.startedAtElapsedMs) {
                    val newAccum = safeAdd(
                        current.accumulatedElapsedMs.coerceAtLeast(0L),
                        nowElapsed - current.startedAtElapsedMs
                    ).coerceAtMost(current.durationMs)
                    editor.putLong(KEY_TIMELOCK_ACCUMULATED_ELAPSED_MS, newAccum)
                }
                editor.commit()
            }
            optionLockRegistry.reanchorOfflineTimersAfterBoot()
            emergencyHelper.reanchorAllAfterBoot()
            qrManagerProvider()?.reanchorOfflineEmergencyAfterBoot()
        }
    }

    private fun isTimeLockCurrentlyLockedLocked(): Boolean {
        val current = getTimeLockVaultConfig()
        if (!current.isConfigured) return false
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        return timeLockEvaluator.evaluate(current, nowTrusted, isTrusted, elapsedRealtimeProvider()).isLocked
    }

    fun hasSecretCodeConfigured(): Boolean {
        ensureMigrated()
        return secretStore.hasConfigured()
    }
    fun isLegacyPinMode(): Boolean = secretStore.isLegacyPinMode()
    fun isSecretCodeCaseInsensitive(): Boolean = secretStore.isCaseInsensitiveMode()
    suspend fun saveSecretCode(code: String): Boolean {
        if (!isDeviceOwnerProvider()) return false
        secretStore.save(code)
        notifyStateMutated()
        return true
    }
    suspend fun verifySecretCode(input: String): Boolean = secretStore.verify(input)
    fun getSecretCodeCooldownSeconds(): Int = secretStore.getCooldownSeconds()

    fun hasNfcTagConfigured(): Boolean {
        ensureMigrated()
        return nfcStore.hasConfigured()
    }
    fun hasQrTokenConfigured(): Boolean {
        ensureMigrated()
        return qrManagerProvider()?.isQrReadyForUse() == true
    }
    fun getQrSetupState(): SelfControlQrManager.QrSetupState {
        ensureMigrated()
        return qrManagerProvider()?.getQrSetupState() ?: SelfControlQrManager.QrSetupState.NOT_CONFIGURED
    }
    fun isQrReadyForUse(): Boolean {
        ensureMigrated()
        return qrManagerProvider()?.isQrReadyForUse() == true
    }
    fun getNfcTagLabel(): String? = nfcStore.getLabel()
    suspend fun saveNfcTagUid(uidHex: String, label: String, enableLock: Boolean = false): Boolean {
        if (!isDeviceOwnerProvider()) return false
        nfcStore.save(uidHex, label, enableLock)
        return true
    }
    suspend fun verifyNfcTagUid(uidHex: String): Boolean = nfcStore.verify(uidHex)
    fun getNfcTagCooldownSeconds(): Int = nfcStore.getCooldownSeconds()

    fun requestEmergencyRecovery(type: SelfControlLockType): Boolean =
        emergencyHelper.request(type).also { requested ->
            if (requested) {
                val remainingMs = getEmergencyRecoveryRemainingMs(type)
                if (remainingMs > 0L) {
                    dispatchEmergencyRecoveryScheduled(type, remainingMs)
                }
                notifyStateMutated()
            }
        }

    fun cancelEmergencyRecovery(type: SelfControlLockType) {
        emergencyHelper.cancel(type)
        dispatchEmergencyRecoveryCancelled(type)
        notifyStateMutated()
    }
    fun isEmergencyRecoveryRequested(type: SelfControlLockType): Boolean = emergencyHelper.isRequested(type)
    fun getEmergencyRecoveryRemainingMs(type: SelfControlLockType): Long = emergencyHelper.getRemainingMs(type)
    fun isEmergencyRecoveryElapsed(type: SelfControlLockType): Boolean = emergencyHelper.isElapsed(type)
    fun getEmergencyRecoverySnapshotDelayHours(type: SelfControlLockType): Int = emergencyHelper.getSnapshotDelayHours(type)
    fun getEmergencyRecoveryRequestToken(type: SelfControlLockType): String? = emergencyHelper.getRequestToken(type)

    fun completeEmergencyRecovery(type: SelfControlLockType): Boolean {
        if (!type.supportsEmergencyDelay) return false
        val completed = synchronized(lockSetGuard) {
            ensureMigrated()
            if (!emergencyHelper.isElapsed(type)) return false
            val stillUsedOnTimeLockedTarget = optionLockRegistry.isLockTypeUsedOnActiveTimeLockedTarget(type)
            val updated = getV2ActiveLocksLocked().toMutableSet().apply { remove(type) }
            val editor = prefs.edit().putStringSet(KEY_ACTIVE_LOCKS, updated.map { it.storageKey }.toSet())
            when (type) {
                SelfControlLockType.RANDOM_SECRET_CODE -> {
                    if (!stillUsedOnTimeLockedTarget) secretStore.clearKeys(editor)
                    emergencyHelper.clearKeysInEditor(editor, type)
                }
                SelfControlLockType.NFC_TAG -> {
                    if (!stillUsedOnTimeLockedTarget) nfcStore.clearKeys(editor)
                    emergencyHelper.clearKeysInEditor(editor, type)
                }
                else -> Unit
            }
            val committed = editor.commit()
            if (!committed) return false
            credentialsEpoch.incrementAndGet()
            optionLockRegistry.stripLockTypeFromAllTargets(type, preserveTimeLocked = true)
            if (type == SelfControlLockType.QR_CODE) {
                if (!stillUsedOnTimeLockedTarget) {
                    qrManagerProvider()?.completeEmergencyUnlock()
                } else {
                    emergencyHelper.clearKeys(type)
                }
            }
            true
        }
        if (completed) {
            dispatchEmergencyRecoveryCancelled(type)
            notifyStateMutated()
        }
        return completed
    }

    /**
     * Force-removes a single lock type (used by Guardian remote reset).
     * Bypasses local Time-Lock Vault immutability guards across both v2 and v3 registries
     * and clears any stored credentials and pending emergency recovery timers for [type].
     * Returns true if the lock was active or had stored state that was cleared.
     */
    fun forceClearLock(type: SelfControlLockType): Boolean {
        ensureMigrated()
        var cancelledDelayedTargets: Set<String> = emptySet()
        val wasActive = synchronized(lockSetGuard) {
            val currentActive = getV2ActiveLocksLocked()
            val v2WasActive = currentActive.contains(type)
            if (type == SelfControlLockType.DELAYED_UNLOCK) {
                cancelledDelayedTargets = optionLockRegistry.getTargetIdsWithDelayedUnlock()
            }
            credentialsEpoch.incrementAndGet()
            accessGrantCoordinator.revokeAllLocked()
            val updated = currentActive.toMutableSet().apply { remove(type) }
            val editor = prefs.edit()
                .putStringSet(KEY_ACTIVE_LOCKS, updated.map { it.storageKey }.toSet())
            when (type) {
                SelfControlLockType.TIME_LOCK_VAULT -> {
                    editor
                        .remove(KEY_TIMELOCK_UNLOCK_AT_MS)
                        .remove(KEY_TIMELOCK_STARTED_ELAPSED_MS)
                        .remove(KEY_TIMELOCK_DURATION_MS)
                        .remove(KEY_TIMELOCK_ACCUMULATED_ELAPSED_MS)
                        .remove(KEY_TIMELOCK_OFFLINE_MONOTONIC)
                }
                SelfControlLockType.RANDOM_SECRET_CODE -> secretStore.clearKeys(editor)
                SelfControlLockType.NFC_TAG -> nfcStore.clearKeys(editor)
                SelfControlLockType.GUARDIAN_APPROVAL,
                SelfControlLockType.DELAYED_UNLOCK,
                SelfControlLockType.QR_CODE,
                SelfControlLockType.WILLPOWER_WINDOW,
                SelfControlLockType.CHARGER,
                SelfControlLockType.MOTIVATIONAL_PARAGRAPH -> Unit
            }
            editor.commit()
            val v3WasActive = optionLockRegistry.stripLockTypeFromAllTargets(type)
            when (type) {
                SelfControlLockType.RANDOM_SECRET_CODE -> emergencyHelper.clearKeys(SelfControlLockType.RANDOM_SECRET_CODE)
                SelfControlLockType.NFC_TAG -> emergencyHelper.clearKeys(SelfControlLockType.NFC_TAG)
                SelfControlLockType.QR_CODE -> qrManagerProvider()?.completeEmergencyUnlock()
                SelfControlLockType.GUARDIAN_APPROVAL -> guardianApprovalGrantStore?.clearAll()
                else -> Unit
            }
            v2WasActive || v3WasActive
        }
        cancelledDelayedTargets.forEach(::dispatchDelayedUnlockCancelled)
        if (type.supportsEmergencyDelay) dispatchEmergencyRecoveryCancelled(type)
        notifyStateMutated()
        return wasActive
    }

    fun clearAllLocks() {
        ensureMigrated()
        val cancelledDelayedTargets: Set<String>
        synchronized(lockSetGuard) {
            cancelledDelayedTargets = optionLockRegistry.getTargetIdsWithDelayedUnlock()
            credentialsEpoch.incrementAndGet()
            accessGrantCoordinator.revokeAllLocked()
            optionLockRegistry.clearAll()
            val editor = prefs.edit()
                .putStringSet(KEY_ACTIVE_LOCKS, emptySet())
                .remove(KEY_TIMELOCK_UNLOCK_AT_MS)
                .remove(KEY_TIMELOCK_STARTED_ELAPSED_MS)
                .remove(KEY_TIMELOCK_DURATION_MS)
                .remove(KEY_TIMELOCK_ACCUMULATED_ELAPSED_MS)
                .remove(KEY_TIMELOCK_OFFLINE_MONOTONIC)
            secretStore.clearKeys(editor)
            nfcStore.clearKeys(editor)
            editor.commit()
            emergencyHelper.clearKeys(SelfControlLockType.RANDOM_SECRET_CODE)
            emergencyHelper.clearKeys(SelfControlLockType.NFC_TAG)
            qrManagerProvider()?.completeEmergencyUnlock()
            guardianApprovalGrantStore?.clearAll()
        }
        cancelledDelayedTargets.forEach(::dispatchDelayedUnlockCancelled)
        SelfControlLockType.entries
            .filter { it.supportsEmergencyDelay }
            .forEach(::dispatchEmergencyRecoveryCancelled)
        notifyStateMutated()
    }

    fun migrateFromLegacyIfNeeded() {
        synchronized(lockSetGuard) {
            LegacyLockMigrator.migrateIfNeeded(
                prefs = prefs,
                qrManager = qrManagerProvider(),
                legacyPrefs = legacyPrefs,
                rawPrefs = legacyRawPrefsProvider(),
                elapsedRealtimeProvider = elapsedRealtimeProvider
            )
            LockV2ToV3Migrator.migrateIfNeeded(
                prefs = prefs,
                registry = optionLockRegistry,
                v2ActiveLocksProvider = { getV2ActiveLocksLocked() },
                v2CombinationModeProvider = {
                    LockCombinationMode.fromKey(prefs.getString(KEY_COMBINATION_MODE, null))
                },
                v2TimeLockConfigProvider = { getTimeLockVaultConfig() }
            )
            isMigrationEnsured = true
        }
    }

    companion object {
        const val PREFS_NAME = "hisn_self_control_lock_v2_prefs"
        internal const val KEY_ACTIVE_LOCKS = "active_locks"
        internal const val KEY_EMERGENCY_DELAY_HOURS = "emergency_delay_hours"
        private const val KEY_COMBINATION_MODE = "combination_mode"
        private const val KEY_SESSION_TIMEOUT_MS = "session_timeout_ms"

        private const val KEY_WILLPOWER_DAYS = "willpower_days"
        private const val KEY_WILLPOWER_START_MIN = "willpower_start_min"
        private const val KEY_WILLPOWER_END_MIN = "willpower_end_min"

        private const val KEY_TIMELOCK_UNLOCK_AT_MS = "timelock_unlock_at_ms"
        private const val KEY_TIMELOCK_STARTED_ELAPSED_MS = "timelock_started_elapsed_ms"
        private const val KEY_TIMELOCK_DURATION_MS = "timelock_duration_ms"
        private const val KEY_TIMELOCK_ACCUMULATED_ELAPSED_MS = "timelock_accumulated_elapsed_ms"
        private const val KEY_TIMELOCK_OFFLINE_MONOTONIC = "timelock_offline_monotonic"

        const val VERIFIED_ACCESS_WINDOW_MS = 60_000L
        const val HARD_SESSION_CAP_MS = 10 * 60_000L
        private const val OFFLINE_CHECKPOINT_INTERVAL_MS = 60_000L
    }
}
