package com.drmohammed.antiporn.core.freeze

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * Unified Temporary App Freeze Lease Engine.
 *
 * Isolates temporary freeze leases by `ownerShieldId` (`waqfa`, `page_shield`, `word_shield`,
 * `app_timer`) so one shield's expiration never prematurely unsuspends an app still constrained
 * by another shield, Curfew, Blacklist, or Zero-Trust approval state.
 */
object AppFreezeLeaseManager {

    private const val TAG = "AntiPorn_FreezeMgr"

    @VisibleForTesting
    @Volatile
    internal var dpmSuspendOverride: ((Context, String, Boolean) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var externalConstraintOverride: ((Context, String) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var immuneCheckOverride: ((Context, String) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var alarmScheduleOverride: ((Context, String, Long?) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var nowEpochOverride: (() -> Long)? = null

    @VisibleForTesting
    @Volatile
    internal var rejectedCheckOverride: ((Context, String) -> Boolean)? = null

    private val _activeLeasesFlow =
        MutableStateFlow<Map<String, List<FreezeLeaseStore.FreezeLease>>>(emptyMap())
    val activeLeasesFlow: StateFlow<Map<String, List<FreezeLeaseStore.FreezeLease>>> =
        _activeLeasesFlow.asStateFlow()

    private fun nowEpochMs(context: Context): Long =
        nowEpochOverride?.invoke() ?: TrustedTimeProvider.currentTimeMillis(context)

    fun acquireFreezeLease(
        context: Context,
        ownerShieldId: String,
        packageName: String,
        appName: String,
        durationMinutes: Int
    ): FreezeLeaseStore.FreezeLease? {
        if (durationMinutes <= 0) return null
        val appContext = context.applicationContext ?: context
        val now = nowEpochMs(appContext)
        return acquireFreezeLeaseInternal(
            appContext = appContext,
            ownerShieldId = ownerShieldId,
            packageName = packageName,
            appName = appName,
            freezeStartEpochMs = now,
            freezeEndEpochMs = now + (durationMinutes * 60_000L),
            durationMinutes = durationMinutes
        )
    }

    /**
     * Acquires or renews a temporary freeze lease ending at an explicit [freezeEndEpochMs] timestamp
     * (used e.g. for `SHIELD_APP_TIMER` freezing accurately until next midnight).
     */
    fun acquireFreezeLeaseUntil(
        context: Context,
        ownerShieldId: String,
        packageName: String,
        appName: String,
        freezeEndEpochMs: Long
    ): FreezeLeaseStore.FreezeLease? {
        val appContext = context.applicationContext ?: context
        val now = nowEpochMs(appContext)
        if (freezeEndEpochMs <= now) return null
        val durationMins = maxOf(1, ((freezeEndEpochMs - now + 59_999L) / 60_000L).toInt())
        return acquireFreezeLeaseInternal(
            appContext = appContext,
            ownerShieldId = ownerShieldId,
            packageName = packageName,
            appName = appName,
            freezeStartEpochMs = now,
            freezeEndEpochMs = freezeEndEpochMs,
            durationMinutes = durationMins
        )
    }

    private fun acquireFreezeLeaseInternal(
        appContext: Context,
        ownerShieldId: String,
        packageName: String,
        appName: String,
        freezeStartEpochMs: Long,
        freezeEndEpochMs: Long,
        durationMinutes: Int
    ): FreezeLeaseStore.FreezeLease? {
        if (packageName.isBlank() || ownerShieldId.isBlank() || freezeEndEpochMs <= freezeStartEpochMs) {
            return null
        }
        if (isImmunePackage(appContext, packageName)) {
            Timber.tag(TAG).w("Immunity Guard: refusing freeze lease for immune package=%s (shield=%s)", packageName, ownerShieldId)
            return null
        }
        val lease = FreezeLeaseStore.FreezeLease(
            packageName = packageName,
            ownerShieldId = ownerShieldId,
            appName = appName.ifBlank { packageName },
            freezeStartEpochMs = freezeStartEpochMs,
            freezeEndEpochMs = freezeEndEpochMs,
            durationMinutes = durationMinutes
        )
        synchronized(CurfewEnforcer) {
            if (!suspendPackage(appContext, packageName, true)) {
                Timber.tag(TAG).w("Failed suspending %s; aborting freeze lease for shield=%s", packageName, ownerShieldId)
                return null
            }
            FreezeLeaseStore.upsertLease(appContext, lease)
            val earliest = FreezeLeaseStore.getEarliestLeaseForPackage(appContext, packageName)
            scheduleOrCancelAlarm(appContext, packageName, earliest?.freezeEndEpochMs)
            refreshActiveLeasesLocked(appContext, freezeStartEpochMs)
        }
        return lease
    }

    fun releaseFreezeLease(
        context: Context,
        ownerShieldId: String,
        packageName: String,
        onUnfrozenNotification: ((FreezeLeaseStore.FreezeLease) -> Unit)? = null
    ): Boolean {
        val appContext = context.applicationContext ?: context
        val removedLease: FreezeLeaseStore.FreezeLease?
        var shouldNotify = false
        var unsuspended = false

        synchronized(CurfewEnforcer) {
            removedLease = FreezeLeaseStore.removeLease(appContext, ownerShieldId, packageName)
            val now = nowEpochMs(appContext)
            val activeRemaining = pruneExpiredForPackageLocked(appContext, packageName, now)
            refreshActiveLeasesLocked(appContext, now)

            if (activeRemaining.isNotEmpty()) {
                val earliest = activeRemaining.minByOrNull { it.freezeEndEpochMs }
                scheduleOrCancelAlarm(appContext, packageName, earliest?.freezeEndEpochMs)
                Timber.tag(TAG).i(
                    "Released lease shield=%s for %s; remaining active leases=%d",
                    ownerShieldId, packageName, activeRemaining.size
                )
                return false
            }

            scheduleOrCancelAlarm(appContext, packageName, null)
            if (hasActiveExternalConstraint(appContext, packageName)) {
                Timber.tag(TAG).i(
                    "Released lease shield=%s for %s; kept suspended due to external constraint",
                    ownerShieldId, packageName
                )
                return false
            }

            unsuspended = suspendPackage(appContext, packageName, false)
            shouldNotify = unsuspended
        }

        if (shouldNotify && removedLease != null) {
            try {
                onUnfrozenNotification?.invoke(removedLease)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error invoking onUnfrozenNotification for %s", packageName)
            }
        }
        return unsuspended
    }

    fun onAlarmFired(context: Context, packageName: String) {
        val appContext = context.applicationContext ?: context
        val now = nowEpochMs(appContext)
        val expired: List<FreezeLeaseStore.FreezeLease>
        synchronized(CurfewEnforcer) {
            val leases = FreezeLeaseStore.getLeasesForPackage(appContext, packageName)
            if (leases.isEmpty()) {
                scheduleOrCancelAlarm(appContext, packageName, null)
                refreshActiveLeasesLocked(appContext, now)
                return
            }
            expired = leases.filter { it.isExpired(now) }
            if (expired.isEmpty()) {
                leases.minByOrNull { it.freezeEndEpochMs }?.let { earliest ->
                    scheduleOrCancelAlarm(appContext, packageName, earliest.freezeEndEpochMs)
                }
                refreshActiveLeasesLocked(appContext, now)
                return
            }
        }

        for (lease in expired) {
            val unsuspended = releaseFreezeLease(
                context = appContext,
                ownerShieldId = lease.ownerShieldId,
                packageName = packageName,
                onUnfrozenNotification = { released ->
                    FreezeLeaseNotificationHelper.postDefaultUnfrozenNotification(appContext, released)
                }
            )
            FreezeLeaseNotificationHelper.recordReleaseTelemetry(appContext, lease, unsuspended)
        }
    }

    fun getActiveLeasesSnapshot(context: Context): Map<String, List<FreezeLeaseStore.FreezeLease>> {
        val appContext = context.applicationContext ?: context
        val now = nowEpochMs(appContext)
        val grouped = FreezeLeaseStore.getActiveLeases(appContext, now).groupBy { it.packageName }
        _activeLeasesFlow.value = grouped
        return grouped
    }

    /**
     * Returns all package names holding a lease for [ownerShieldId], including expired leases
     * not yet pruned, so shield coordinators can release stale leases on day rollover or policy change.
     */
    fun getAllLeasesForShield(context: Context, ownerShieldId: String): List<String> {
        val appContext = context.applicationContext ?: context
        return FreezeLeaseStore.getAllLeases(appContext)
            .asSequence()
            .filter { it.ownerShieldId == ownerShieldId }
            .map { it.packageName }
            .distinct()
            .toList()
    }

    fun isTemporarilyFrozen(context: Context, packageName: String): Boolean {
        val appContext = context.applicationContext ?: context
        return FreezeLeaseStore.isPackageFrozen(appContext, packageName, nowEpochMs(appContext))
    }

    fun isFrozenByShield(context: Context, ownerShieldId: String, packageName: String): Boolean {
        val appContext = context.applicationContext ?: context
        return FreezeLeaseStore.isPackageFrozenByShield(
            appContext, ownerShieldId, packageName, nowEpochMs(appContext)
        )
    }

    fun onPackageRemoved(context: Context, packageName: String) {
        if (packageName.isBlank()) return
        val appContext = context.applicationContext ?: context
        synchronized(CurfewEnforcer) {
            FreezeLeaseStore.removeAllLeasesForPackage(appContext, packageName)
            scheduleOrCancelAlarm(appContext, packageName, null)
            refreshActiveLeasesLocked(appContext, nowEpochMs(appContext))
        }
    }

    fun onBoot(context: Context) {
        val appContext = context.applicationContext ?: context
        val now = nowEpochMs(appContext)
        val allLeases = FreezeLeaseStore.getAllLeases(appContext)
        if (allLeases.isEmpty()) {
            _activeLeasesFlow.value = emptyMap()
            return
        }

        val byPackage = allLeases.groupBy { it.packageName }
        for ((pkg, pkgLeases) in byPackage) {
            pkgLeases.filter { it.isExpired(now) }.forEach { lease ->
                releaseFreezeLease(appContext, lease.ownerShieldId, pkg) { released ->
                    FreezeLeaseNotificationHelper.postDefaultUnfrozenNotification(appContext, released)
                }
            }
            synchronized(CurfewEnforcer) {
                val active = FreezeLeaseStore.getLeasesForPackage(appContext, pkg).filter { !it.isExpired(now) }
                if (active.isNotEmpty()) {
                    suspendPackage(appContext, pkg, true)
                    scheduleOrCancelAlarm(appContext, pkg, active.minByOrNull { it.freezeEndEpochMs }?.freezeEndEpochMs)
                }
            }
        }
        synchronized(CurfewEnforcer) { refreshActiveLeasesLocked(appContext, now) }
    }

    fun teardownAll(context: Context) {
        val appContext = context.applicationContext ?: context
        synchronized(CurfewEnforcer) {
            val packages = FreezeLeaseStore.getAllLeases(appContext).map { it.packageName }.distinct()
            FreezeLeaseStore.clearAll(appContext)
            _activeLeasesFlow.value = emptyMap()
            for (pkg in packages) {
                scheduleOrCancelAlarm(appContext, pkg, null)
                if (!hasActiveExternalConstraint(appContext, pkg)) {
                    suspendPackage(appContext, pkg, false)
                }
            }
        }
    }

    internal fun isImmunePackage(context: Context, packageName: String): Boolean =
        FreezeLeaseConstraintHelper.isImmunePackage(context, packageName)

    fun hasActiveExternalConstraint(context: Context, packageName: String): Boolean =
        FreezeLeaseConstraintHelper.hasActiveExternalConstraint(context, packageName)

    private fun pruneExpiredForPackageLocked(
        appContext: Context,
        packageName: String,
        now: Long
    ): List<FreezeLeaseStore.FreezeLease> {
        val active = mutableListOf<FreezeLeaseStore.FreezeLease>()
        for (lease in FreezeLeaseStore.getLeasesForPackage(appContext, packageName)) {
            if (lease.isExpired(now)) {
                FreezeLeaseStore.removeLease(appContext, lease.ownerShieldId, packageName)
            } else {
                active.add(lease)
            }
        }
        return active
    }

    private fun refreshActiveLeasesLocked(appContext: Context, now: Long) {
        _activeLeasesFlow.value = FreezeLeaseStore.getActiveLeases(appContext, now).groupBy { it.packageName }
    }

    private fun suspendPackage(context: Context, packageName: String, suspend: Boolean): Boolean =
        FreezeLeaseConstraintHelper.suspendPackage(context, packageName, suspend)

    private fun scheduleOrCancelAlarm(context: Context, packageName: String, triggerEpochMs: Long?) {
        alarmScheduleOverride?.let {
            it(context, packageName, triggerEpochMs)
            return
        }
        if (triggerEpochMs != null) {
            FreezeLeaseAlarmScheduler.scheduleAlarm(context, packageName, triggerEpochMs)
        } else {
            FreezeLeaseAlarmScheduler.cancelAlarm(context, packageName)
        }
    }
}
