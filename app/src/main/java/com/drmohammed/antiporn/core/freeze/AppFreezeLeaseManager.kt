package com.drmohammed.antiporn.core.freeze

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.pageshield.engine.PageShieldNotificationHelper
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.waqfa.engine.WaqfaNotificationHelper
import com.drmohammed.antiporn.wordshield.engine.WordShieldNotificationHelper
import timber.log.Timber

/**
 * Unified Temporary App Freeze Lease Engine.
 *
 * Isolates temporary freeze leases by `ownerShieldId` (e.g. Waqfa, PageShield, WordShield)
 * so one shield's expiration never prematurely unsuspends an app that is still leased by
 * another shield or constrained by Curfew / Blacklist / Zero-Trust.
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

    private fun nowEpochMs(context: Context): Long =
        nowEpochOverride?.invoke() ?: TrustedTimeProvider.currentTimeMillis(context)

    /**
     * Acquires or renews a temporary freeze lease for [packageName] owned by [ownerShieldId].
     * Enforces strict immunity for self, system immune apps, launchers, and active IMEs.
     *
     * @return the persisted [FreezeLeaseStore.FreezeLease], or `null` if rejected due to immunity
     * or invalid parameters.
     */
    fun acquireFreezeLease(
        context: Context,
        ownerShieldId: String,
        packageName: String,
        appName: String,
        durationMinutes: Int
    ): FreezeLeaseStore.FreezeLease? {
        val appContext = context.applicationContext ?: context
        if (packageName.isBlank() || ownerShieldId.isBlank() || durationMinutes <= 0) {
            return null
        }

        if (isImmunePackage(appContext, packageName)) {
            Timber.tag(TAG).w("Immunity Guard: refusing freeze lease for immune package=%s (shield=%s)", packageName, ownerShieldId)
            return null
        }

        val now = nowEpochMs(appContext)
        val lease = FreezeLeaseStore.FreezeLease(
            packageName = packageName,
            ownerShieldId = ownerShieldId,
            appName = appName.ifBlank { packageName },
            freezeStartEpochMs = now,
            freezeEndEpochMs = now + (durationMinutes * 60_000L),
            durationMinutes = durationMinutes
        )

        synchronized(CurfewEnforcer) {
            val suspended = suspendPackage(appContext, packageName, true)
            if (!suspended) {
                Timber.tag(TAG).w("Failed suspending %s; aborting freeze lease for shield=%s", packageName, ownerShieldId)
                return null
            }
            FreezeLeaseStore.upsertLease(appContext, lease)
            val earliest = FreezeLeaseStore.getEarliestLeaseForPackage(appContext, packageName)
            scheduleOrCancelAlarm(appContext, packageName, earliest?.freezeEndEpochMs)
        }
        return lease
    }

    /**
     * Releases ONLY [ownerShieldId]'s lease for [packageName] inside `synchronized(CurfewEnforcer)`.
     * Unsuspends the package ONLY when zero active freeze leases AND zero external shield
     * constraints (Curfew / Blacklist / Zero-Trust) remain.
     *
     * @return true if the package was unsuspended (or has no remaining constraints), false if kept suspended.
     */
    fun releaseFreezeLease(
        context: Context,
        ownerShieldId: String,
        packageName: String,
        onUnfrozenNotification: ((FreezeLeaseStore.FreezeLease) -> Unit)? = null
    ): Boolean {
        val appContext = context.applicationContext ?: context
        var removedLease: FreezeLeaseStore.FreezeLease?
        var shouldNotify = false
        var unsuspended = false

        synchronized(CurfewEnforcer) {
            removedLease = FreezeLeaseStore.removeLease(appContext, ownerShieldId, packageName)
            val now = nowEpochMs(appContext)

            // Purge any other already-expired leases for this package so they don't block release
            val remainingAll = FreezeLeaseStore.getLeasesForPackage(appContext, packageName)
            val activeRemaining = mutableListOf<FreezeLeaseStore.FreezeLease>()
            for (lease in remainingAll) {
                if (lease.isExpired(now)) {
                    FreezeLeaseStore.removeLease(appContext, lease.ownerShieldId, packageName)
                } else {
                    activeRemaining.add(lease)
                }
            }

            if (activeRemaining.isNotEmpty()) {
                val earliest = activeRemaining.minByOrNull { it.freezeEndEpochMs }
                scheduleOrCancelAlarm(appContext, packageName, earliest?.freezeEndEpochMs)
                Timber.tag(TAG).i(
                    "Released lease shield=%s for %s; remaining active leases=%d (earliest=%d)",
                    ownerShieldId, packageName, activeRemaining.size, earliest?.freezeEndEpochMs ?: -1L
                )
                return false
            }

            if (hasActiveExternalConstraint(appContext, packageName)) {
                scheduleOrCancelAlarm(appContext, packageName, null)
                Timber.tag(TAG).i(
                    "Released lease shield=%s for %s; kept suspended due to external shield constraint",
                    ownerShieldId, packageName
                )
                return false
            }

            scheduleOrCancelAlarm(appContext, packageName, null)
            unsuspended = suspendPackage(appContext, packageName, false)
            shouldNotify = unsuspended
        }

        val leaseToNotify = removedLease
        if (shouldNotify && leaseToNotify != null) {
            try {
                onUnfrozenNotification?.invoke(leaseToNotify)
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
                return
            }

            expired = leases.filter { it.isExpired(now) }
            if (expired.isEmpty()) {
                val earliest = leases.minByOrNull { it.freezeEndEpochMs }
                if (earliest != null) {
                    Timber.tag(TAG).w(
                        "Premature freeze lease alarm for %s (now=%d < end=%d); rescheduling",
                        packageName, now, earliest.freezeEndEpochMs
                    )
                    scheduleOrCancelAlarm(appContext, packageName, earliest.freezeEndEpochMs)
                }
                return
            }
        }

        for (lease in expired) {
            val unsuspended = releaseFreezeLease(
                context = appContext,
                ownerShieldId = lease.ownerShieldId,
                packageName = packageName,
                onUnfrozenNotification = { released ->
                    postDefaultUnfrozenNotification(appContext, released)
                }
            )
            if (!unsuspended && lease.ownerShieldId == FreezeLeaseStore.SHIELD_PAGE_SHIELD) {
                BlackBoxRecorder.recordPageShield(
                    context = appContext,
                    action = "UNFREEZE_SKIPPED_DUE_TO_OTHER_SHIELD",
                    isSuccess = true,
                    details = "pkg=$packageName, app=${lease.appName}"
                )
            } else if (unsuspended && lease.ownerShieldId == FreezeLeaseStore.SHIELD_PAGE_SHIELD) {
                BlackBoxRecorder.recordPageShield(
                    context = appContext,
                    action = "APP_UNFROZEN",
                    isSuccess = true,
                    details = "pkg=$packageName, app=${lease.appName}"
                )
            } else if (!unsuspended && lease.ownerShieldId == FreezeLeaseStore.SHIELD_WORD_SHIELD) {
                BlackBoxRecorder.recordWordShield(
                    context = appContext,
                    action = "UNFREEZE_SKIPPED_DUE_TO_OTHER_SHIELD",
                    isSuccess = true,
                    details = "pkg=$packageName, app=${lease.appName}"
                )
            } else if (unsuspended && lease.ownerShieldId == FreezeLeaseStore.SHIELD_WORD_SHIELD) {
                BlackBoxRecorder.recordWordShield(
                    context = appContext,
                    action = "APP_UNFROZEN",
                    isSuccess = true,
                    details = "pkg=$packageName, app=${lease.appName}"
                )
            }
        }
    }

    private fun postDefaultUnfrozenNotification(
        appContext: Context,
        released: FreezeLeaseStore.FreezeLease
    ) {
        when (released.ownerShieldId) {
            FreezeLeaseStore.SHIELD_WAQFA ->
                WaqfaNotificationHelper.postCooldownEndedNotification(
                    appContext,
                    released.appName,
                    packageName = released.packageName
                )
            FreezeLeaseStore.SHIELD_PAGE_SHIELD ->
                PageShieldNotificationHelper.postUnfreezeNotification(appContext, released.appName)
            FreezeLeaseStore.SHIELD_WORD_SHIELD ->
                WordShieldNotificationHelper.postUnfreezeNotification(appContext, released.appName)
        }
    }

    fun isTemporarilyFrozen(context: Context, packageName: String): Boolean {
        val appContext = context.applicationContext ?: context
        return FreezeLeaseStore.isPackageFrozen(appContext, packageName, nowEpochMs(appContext))
    }

    fun isFrozenByShield(context: Context, ownerShieldId: String, packageName: String): Boolean {
        val appContext = context.applicationContext ?: context
        return FreezeLeaseStore.isPackageFrozenByShield(
            appContext,
            ownerShieldId,
            packageName,
            nowEpochMs(appContext)
        )
    }

    fun onBoot(context: Context) {
        val appContext = context.applicationContext ?: context
        val now = nowEpochMs(appContext)
        val allLeases = FreezeLeaseStore.getAllLeases(appContext)
        if (allLeases.isEmpty()) return

        val byPackage = allLeases.groupBy { it.packageName }
        for ((pkg, pkgLeases) in byPackage) {
            val expired = pkgLeases.filter { it.isExpired(now) }
            for (lease in expired) {
                releaseFreezeLease(appContext, lease.ownerShieldId, pkg) { released ->
                    postDefaultUnfrozenNotification(appContext, released)
                }
            }
            synchronized(CurfewEnforcer) {
                val active = FreezeLeaseStore.getLeasesForPackage(appContext, pkg).filter { !it.isExpired(now) }
                if (active.isNotEmpty()) {
                    suspendPackage(appContext, pkg, true)
                    val earliest = active.minByOrNull { it.freezeEndEpochMs }
                    scheduleOrCancelAlarm(appContext, pkg, earliest?.freezeEndEpochMs)
                }
            }
        }
    }

    fun teardownAll(context: Context) {
        val appContext = context.applicationContext ?: context
        synchronized(CurfewEnforcer) {
            val allLeases = FreezeLeaseStore.getAllLeases(appContext)
            val packages = allLeases.map { it.packageName }.distinct()
            FreezeLeaseStore.clearAll(appContext)
            for (pkg in packages) {
                scheduleOrCancelAlarm(appContext, pkg, null)
                if (!hasActiveExternalConstraint(appContext, pkg)) {
                    suspendPackage(appContext, pkg, false)
                }
            }
        }
    }

    internal fun isImmunePackage(context: Context, packageName: String): Boolean {
        immuneCheckOverride?.let { return it(context, packageName) }
        if (packageName == context.packageName) return true
        if (AppPolicyRegistry.isImmune(packageName)) return true
        val essentialImmune = try {
            CurfewAppResolver.resolveEssentialImmunePackages(context)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving essential immune packages")
            emptySet()
        }
        if (essentialImmune.contains(packageName)) return true

        val isIme = try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.enabledInputMethodList?.any { it?.packageName == packageName } == true
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking enabled IME list")
            false
        }
        return isIme
    }

    fun hasActiveExternalConstraint(context: Context, packageName: String): Boolean {
        externalConstraintOverride?.let { return it(context, packageName) }

        if (CurfewEnforcer.isEffectiveBlockActive(context)) {
            val curfewTargets = CurfewAppResolver.getCurfewTargetPackages(context)
            val immunePackages = CurfewAppResolver.resolveImmunePackages(context)
            val trackedCurfew = CurfewConfig.getTrackedSuspendedPackages(context)
            val storesAndSearch = CurfewConfig.OEM_APP_STORES + CurfewConfig.CURFEW_SEARCH_APPS
            if (curfewTargets.contains(packageName) ||
                (trackedCurfew.contains(packageName) && !immunePackages.contains(packageName)) ||
                storesAndSearch.contains(packageName)
            ) {
                return true
            }
        }

        if (AppPolicyRegistry.isPermanentlyBlacklisted(packageName)) {
            return true
        }

        val policy = try {
            PolicyRepository.getInstance(context).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed reading policy in hasActiveExternalConstraint; failing closed")
            return true
        }

        if (policy.customBlacklistPackages.contains(packageName)) {
            return true
        }

        if (policy.lockNewInstallsUntilApproved) {
            try {
                val approvalRepo = ApprovalRepository.getInstance(context)
                val unapproved = approvalRepo.getLocalPendingApprovals()
                    .filter { !it.isApproved }
                    .map { it.packageName }
                if (unapproved.contains(packageName)) {
                    return true
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error checking approval repository for %s; failing closed", packageName)
                return true
            }
        }

        return false
    }

    private fun suspendPackage(context: Context, packageName: String, suspend: Boolean): Boolean {
        dpmSuspendOverride?.let { return it(context, packageName, suspend) }
        if (!SafeDpmGateway.isDeviceOwner(context)) {
            Timber.tag(TAG).w("Device Owner missing; skipping setPackagesSuspended(%s, %s)", packageName, suspend)
            return false
        }
        return try {
            val res = SafeDpmGateway.setPackagesSuspendedBlocking(context, arrayOf(packageName), suspend)
            res.isSuccess
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error setting package suspended=%s for %s", suspend, packageName)
            false
        }
    }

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
