package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.model.EmergencyDelayBounds
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import com.drmohammed.antiporn.ui.control.gate.model.UnlockSessionPolicy
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import java.util.concurrent.atomic.AtomicLong

class SelfControlLockStore @VisibleForTesting internal constructor(
    private val prefs: SharedPreferences,
    private val qrManagerProvider: () -> SelfControlQrManager?,
    private val legacyPrefs: SelfControlLockPrefs,
    private val legacyRawPrefsProvider: () -> SharedPreferences?,
    private val trustedTimeProvider: () -> Long,
    private val isTrustedTimeProvider: () -> Boolean,
    private val elapsedRealtimeProvider: () -> Long,
    private val onStateMutated: () -> Unit = {}
) {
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
        }
    )

    private data class VerifiedGrant(
        val section: SelfControlSection,
        val expiresAtElapsedMs: Long,
        val activeStartedCount: Int = 0,
        val backgroundedAtElapsedMs: Long = 0L
    )

    private val lockSetGuard = Any()
    private val credentialsEpoch = AtomicLong(0L)
    private val timeLockEvaluator = TimeLockVaultEvaluator()

    @Volatile
    private var verifiedGrant: VerifiedGrant? = null

    @Volatile
    private var isMigrationEnsured = false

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

    fun getActiveLocks(): Set<SelfControlLockType> = synchronized(lockSetGuard) {
        ensureMigrated()
        val raw = prefs.getStringSet(KEY_ACTIVE_LOCKS, emptySet()).orEmpty()
        raw.mapNotNull { SelfControlLockType.fromKey(it) }.toSet()
    }

    fun hasAnyActiveLock(): Boolean {
        ensureMigrated()
        return getActiveLocks().isNotEmpty()
    }

    fun isLockEnabled(type: SelfControlLockType): Boolean {
        ensureMigrated()
        return type in getActiveLocks()
    }

    private fun isSectionCompatible(
        grantedSection: SelfControlSection,
        requestedSection: SelfControlSection
    ): Boolean {
        if (grantedSection == SelfControlSection.GENERAL || grantedSection == requestedSection) return true
        return when (grantedSection) {
            SelfControlSection.FORTRESSES -> requestedSection == SelfControlSection.FORTRESS_UNLOCK
            SelfControlSection.FORTRESS_UNLOCK -> requestedSection == SelfControlSection.FORTRESSES
            SelfControlSection.PAGE_SHIELD -> requestedSection == SelfControlSection.HIDDEN_BROWSER_SHIELD
            SelfControlSection.WEB_FILTER -> requestedSection == SelfControlSection.HIDDEN_BROWSER_SHIELD
            else -> false
        }
    }

    fun grantVerifiedAccessWindow(
        section: SelfControlSection = SelfControlSection.GENERAL,
        durationMs: Long = VERIFIED_ACCESS_WINDOW_MS
    ) {
        if (durationMs <= 0L) return
        val boundedMs = durationMs.coerceAtMost(VERIFIED_ACCESS_WINDOW_MS)
        synchronized(lockSetGuard) {
            verifiedGrant = VerifiedGrant(
                section = section,
                expiresAtElapsedMs = elapsedRealtimeProvider() + boundedMs
            )
        }
    }

    fun beginVerifiedActivitySession(section: SelfControlSection): Boolean {
        synchronized(lockSetGuard) {
            val grant = verifiedGrant ?: return false
            if (!isSectionCompatible(grant.section, section)) return false
            val now = elapsedRealtimeProvider()
            val isValid = grant.activeStartedCount > 0 ||
                (now > 0L && now < grant.expiresAtElapsedMs && grant.expiresAtElapsedMs - now <= VERIFIED_ACCESS_WINDOW_MS)
            if (!isValid) {
                verifiedGrant = null
                return false
            }
            verifiedGrant = grant.copy(
                activeStartedCount = grant.activeStartedCount + 1,
                backgroundedAtElapsedMs = 0L
            )
            return true
        }
    }

    fun endVerifiedActivitySession(section: SelfControlSection) {
        synchronized(lockSetGuard) {
            val grant = verifiedGrant ?: return
            if (!isSectionCompatible(grant.section, section)) return
            val nextCount = (grant.activeStartedCount - 1).coerceAtLeast(0)
            if (nextCount == 0) {
                val bgAt = elapsedRealtimeProvider()
                verifiedGrant = grant.copy(
                    activeStartedCount = 0,
                    backgroundedAtElapsedMs = bgAt,
                    expiresAtElapsedMs = bgAt + VERIFIED_ACCESS_WINDOW_MS
                )
            } else {
                verifiedGrant = grant.copy(activeStartedCount = nextCount)
            }
        }
    }

    fun hasVerifiedAccessWindow(section: SelfControlSection? = null): Boolean {
        synchronized(lockSetGuard) {
            val grant = verifiedGrant ?: return false
            if (grant.activeStartedCount > 0) {
                return section == null || isSectionCompatible(grant.section, section)
            }
            val now = elapsedRealtimeProvider()
            if (now <= 0L || now >= grant.expiresAtElapsedMs || grant.expiresAtElapsedMs - now > VERIFIED_ACCESS_WINDOW_MS) {
                verifiedGrant = null
                return false
            }
            return section == null || isSectionCompatible(grant.section, section)
        }
    }

    fun consumeVerifiedAccessWindow(section: SelfControlSection): Boolean {
        synchronized(lockSetGuard) {
            val grant = verifiedGrant ?: return false
            if (grant.activeStartedCount == 0) {
                val now = elapsedRealtimeProvider()
                if (now <= 0L || now >= grant.expiresAtElapsedMs || grant.expiresAtElapsedMs - now > VERIFIED_ACCESS_WINDOW_MS) {
                    verifiedGrant = null
                    return false
                }
            }
            if (!isSectionCompatible(grant.section, section)) {
                return false
            }
            verifiedGrant = null
            return true
        }
    }

    fun revokeVerifiedAccessWindow() {
        synchronized(lockSetGuard) {
            verifiedGrant = null
        }
    }

    fun setLockEnabled(type: SelfControlLockType, enabled: Boolean) {
        synchronized(lockSetGuard) {
            if (!enabled && type == SelfControlLockType.TIME_LOCK_VAULT && isTimeLockCurrentlyLockedLocked()) {
                return
            }
            val updated = getActiveLocks().toMutableSet()
            if (enabled) updated.add(type) else updated.remove(type)
            prefs.edit()
                .putStringSet(KEY_ACTIVE_LOCKS, updated.map { it.storageKey }.toSet())
                .commit()
            if (type == SelfControlLockType.QR_CODE) {
                qrManagerProvider()?.setQrLockEnabled(enabled)
            }
        }
        onStateMutated()
    }

    fun getCombinationMode(): LockCombinationMode {
        ensureMigrated()
        return LockCombinationMode.fromKey(prefs.getString(KEY_COMBINATION_MODE, null))
    }

    fun setCombinationMode(mode: LockCombinationMode) {
        prefs.edit().putString(KEY_COMBINATION_MODE, mode.storageKey).apply()
        onStateMutated()
    }

    fun getUnlockSessionPolicy(): UnlockSessionPolicy {
        val timeoutMs = prefs.getLong(KEY_SESSION_TIMEOUT_MS, 0L)
        return if (timeoutMs > 0L) UnlockSessionPolicy.TimedWindow(timeoutMs) else UnlockSessionPolicy.SingleAction
    }

    fun getEmergencyDelayHours(): Int =
        prefs.getInt(KEY_EMERGENCY_DELAY_HOURS, EmergencyDelayBounds.DEFAULT_HOURS)
            .coerceIn(EmergencyDelayBounds.MIN_HOURS, EmergencyDelayBounds.MAX_HOURS)

    fun setEmergencyDelayHours(hours: Int) {
        val bounded = hours.coerceIn(EmergencyDelayBounds.MIN_HOURS, EmergencyDelayBounds.MAX_HOURS)
        synchronized(lockSetGuard) {
            prefs.edit().putInt(KEY_EMERGENCY_DELAY_HOURS, bounded).apply()
            qrManagerProvider()?.let { qr ->
                qr.setEmergencyDelayEnabled(qr.isEmergencyDelayEnabled(), bounded)
            }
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
        val start = prefs.getInt(KEY_WILLPOWER_START_MIN, 8 * 60).coerceIn(0, 23 * 60 + 59)
        val end = prefs.getInt(KEY_WILLPOWER_END_MIN, 9 * 60).coerceIn(0, 23 * 60 + 59)
        return WillpowerWindowConfig(allowedDays = days, startMinuteOfDay = start, endMinuteOfDay = end)
    }

    fun saveWillpowerWindowConfig(config: WillpowerWindowConfig): Boolean {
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
        synchronized(lockSetGuard) {
            val current = getTimeLockVaultConfig()
            val nowTrusted = trustedTimeProvider()
            val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
            val nowElapsed = elapsedRealtimeProvider()
            val isCurrentlyActive = isLockEnabled(SelfControlLockType.TIME_LOCK_VAULT) && current.isConfigured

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
            val updated = getActiveLocks().toMutableSet().apply { add(SelfControlLockType.TIME_LOCK_VAULT) }
            prefs.edit()
                .putLong(KEY_TIMELOCK_UNLOCK_AT_MS, computedUnlockAt)
                .putLong(KEY_TIMELOCK_STARTED_ELAPSED_MS, nowElapsed)
                .putLong(KEY_TIMELOCK_DURATION_MS, durationMs)
                .putLong(KEY_TIMELOCK_ACCUMULATED_ELAPSED_MS, 0L)
                .putBoolean(KEY_TIMELOCK_OFFLINE_MONOTONIC, !isTrusted)
                .putStringSet(KEY_ACTIVE_LOCKS, updated.map { it.storageKey }.toSet())
                .commit()
        }
        onStateMutated()
        return true
    }

    fun clearExpiredTimeLockIfElapsed(): Boolean = synchronized(lockSetGuard) {
        if (!isLockEnabled(SelfControlLockType.TIME_LOCK_VAULT)) return@synchronized false
        val current = getTimeLockVaultConfig()
        if (!current.isConfigured) {
            val updated = getActiveLocks().toMutableSet().apply { remove(SelfControlLockType.TIME_LOCK_VAULT) }
            prefs.edit().putStringSet(KEY_ACTIVE_LOCKS, updated.map { it.storageKey }.toSet()).commit()
            return@synchronized true
        }
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        val status = timeLockEvaluator.evaluate(current, nowTrusted, isTrusted, nowElapsed)
        if (!status.isLocked) {
            val updated = getActiveLocks().toMutableSet().apply { remove(SelfControlLockType.TIME_LOCK_VAULT) }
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
        // Checkpoint offline progress on same boot so a reboot cannot reset the entire timer
        if (current.isOfflineMonotonic && current.startedAtElapsedMs > 0L) {
            if (nowElapsed > current.startedAtElapsedMs) {
                val newAccumulated = (current.accumulatedElapsedMs + (nowElapsed - current.startedAtElapsedMs))
                    .coerceAtMost(current.durationMs)
                prefs.edit()
                    .putLong(KEY_TIMELOCK_STARTED_ELAPSED_MS, nowElapsed)
                    .putLong(KEY_TIMELOCK_ACCUMULATED_ELAPSED_MS, newAccumulated)
                    .commit()
            } else if (nowElapsed < current.startedAtElapsedMs) {
                // Unclean reboot without shutdown broadcast: re-anchor startedAtElapsedMs so countdown resumes
                prefs.edit()
                    .putLong(KEY_TIMELOCK_STARTED_ELAPSED_MS, nowElapsed)
                    .commit()
            }
        }
        false
    }

    fun checkpointOfflineTimersOnShutdown() {
        synchronized(lockSetGuard) {
            ensureMigrated()
            val current = getTimeLockVaultConfig()
            val nowElapsed = elapsedRealtimeProvider()
            if (isLockEnabled(SelfControlLockType.TIME_LOCK_VAULT) &&
                current.isConfigured &&
                current.isOfflineMonotonic &&
                current.startedAtElapsedMs > 0L &&
                nowElapsed > current.startedAtElapsedMs
            ) {
                val newAccumulated = (current.accumulatedElapsedMs + (nowElapsed - current.startedAtElapsedMs))
                    .coerceAtMost(current.durationMs)
                prefs.edit()
                    .putLong(KEY_TIMELOCK_STARTED_ELAPSED_MS, nowElapsed)
                    .putLong(KEY_TIMELOCK_ACCUMULATED_ELAPSED_MS, newAccumulated)
                    .commit()
            }
            emergencyHelper.checkpointAllOnShutdown()
            qrManagerProvider()?.checkpointOfflineEmergency()
        }
    }

    fun reanchorOfflineTimersAfterBoot() {
        synchronized(lockSetGuard) {
            ensureMigrated()
            val current = getTimeLockVaultConfig()
            if (isLockEnabled(SelfControlLockType.TIME_LOCK_VAULT) &&
                current.isConfigured &&
                current.isOfflineMonotonic
            ) {
                val nowElapsed = elapsedRealtimeProvider()
                prefs.edit()
                    .putLong(KEY_TIMELOCK_STARTED_ELAPSED_MS, nowElapsed)
                    .commit()
            }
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
    suspend fun saveSecretCode(code: String) = secretStore.save(code)
    suspend fun verifySecretCode(input: String): Boolean = secretStore.verify(input)
    fun getSecretCodeCooldownSeconds(): Int = secretStore.getCooldownSeconds()

    fun hasNfcTagConfigured(): Boolean {
        ensureMigrated()
        return nfcStore.hasConfigured()
    }
    fun hasQrTokenConfigured(): Boolean {
        ensureMigrated()
        return qrManagerProvider()?.hasToken() == true
    }
    fun getNfcTagLabel(): String? = nfcStore.getLabel()
    suspend fun saveNfcTagUid(uidHex: String, label: String, enableLock: Boolean = false) =
        nfcStore.save(uidHex, label, enableLock)
    suspend fun verifyNfcTagUid(uidHex: String): Boolean = nfcStore.verify(uidHex)
    fun getNfcTagCooldownSeconds(): Int = nfcStore.getCooldownSeconds()

    fun requestEmergencyRecovery(type: SelfControlLockType): Boolean =
        emergencyHelper.request(type).also { requested ->
            if (requested) onStateMutated()
        }

    fun cancelEmergencyRecovery(type: SelfControlLockType) {
        emergencyHelper.cancel(type)
        onStateMutated()
    }
    fun isEmergencyRecoveryRequested(type: SelfControlLockType): Boolean = emergencyHelper.isRequested(type)
    fun getEmergencyRecoveryRemainingMs(type: SelfControlLockType): Long = emergencyHelper.getRemainingMs(type)
    fun isEmergencyRecoveryElapsed(type: SelfControlLockType): Boolean = emergencyHelper.isElapsed(type)

    fun completeEmergencyRecovery(type: SelfControlLockType): Boolean {
        if (!type.supportsEmergencyDelay) return false
        synchronized(lockSetGuard) {
            if (!emergencyHelper.isElapsed(type)) return false
            credentialsEpoch.incrementAndGet()
            if (type == SelfControlLockType.QR_CODE) {
                val updated = getActiveLocks().toMutableSet().apply { remove(SelfControlLockType.QR_CODE) }
                prefs.edit().putStringSet(KEY_ACTIVE_LOCKS, updated.map { it.storageKey }.toSet()).commit()
                qrManagerProvider()?.completeEmergencyUnlock()
                return true
            }
            val updated = getActiveLocks().toMutableSet().apply { remove(type) }
            val editor = prefs.edit().putStringSet(KEY_ACTIVE_LOCKS, updated.map { it.storageKey }.toSet())
            when (type) {
                SelfControlLockType.RANDOM_SECRET_CODE -> secretStore.clearKeys(editor)
                SelfControlLockType.NFC_TAG -> nfcStore.clearKeys(editor)
                else -> Unit
            }
            editor.commit()
            emergencyHelper.clearKeys(type)
        }
        onStateMutated()
        return true
    }

    /**
     * Force-removes a single lock type (used by Guardian remote reset).
     * Bypasses local Time-Lock Vault immutability guards and clears any stored
     * credentials and pending emergency recovery timers for [type].
     * Returns true if the lock was active or had stored state that was cleared.
     */
    fun forceClearLock(type: SelfControlLockType): Boolean {
        ensureMigrated()
        val wasActive = synchronized(lockSetGuard) {
            val currentActive = getActiveLocks()
            val wasActive = currentActive.contains(type)
            credentialsEpoch.incrementAndGet()
            verifiedGrant = null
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
                SelfControlLockType.QR_CODE,
                SelfControlLockType.WILLPOWER_WINDOW,
                SelfControlLockType.CHARGER,
                SelfControlLockType.MOTIVATIONAL_PARAGRAPH -> Unit
            }
            editor.commit()
            when (type) {
                SelfControlLockType.RANDOM_SECRET_CODE -> emergencyHelper.clearKeys(SelfControlLockType.RANDOM_SECRET_CODE)
                SelfControlLockType.NFC_TAG -> emergencyHelper.clearKeys(SelfControlLockType.NFC_TAG)
                SelfControlLockType.QR_CODE -> qrManagerProvider()?.completeEmergencyUnlock()
                else -> Unit
            }
            wasActive
        }
        onStateMutated()
        return wasActive
    }

    fun clearAllLocks() {
        synchronized(lockSetGuard) {
            credentialsEpoch.incrementAndGet()
            verifiedGrant = null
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
        }
        onStateMutated()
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
    }
}
