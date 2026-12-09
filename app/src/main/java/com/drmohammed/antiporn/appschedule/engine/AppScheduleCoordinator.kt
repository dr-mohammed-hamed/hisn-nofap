package com.drmohammed.antiporn.appschedule.engine

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.apptimer.engine.AppTimerSystemActions
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseNotificationHelper
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.data.repository.PolicyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import timber.log.Timber
import java.time.ZoneId
import java.util.concurrent.Executors

/**
 * Zero-polling Per-App Schedule enforcement coordinator.
 * Reconciles active [FreezeLeaseStore.SHIELD_APP_SCHEDULE] leases and schedules
 * a single next-transition alarm via [AppScheduleAlarmScheduler].
 */
class AppScheduleCoordinator(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val stateLock = Any()
    private val singleThreadDispatcher =
        Executors.newSingleThreadExecutor { r -> Thread(r, "HisnAppSchedCoord").apply { isDaemon = true } }
            .asCoroutineDispatcher()
    private val coordScope = CoroutineScope(singleThreadDispatcher + SupervisorJob())

    @VisibleForTesting @Volatile internal var nowEpochProvider: () -> Long = {
        AppTimerDateBoundaryHelper.currentEpochMs(appContext)
    }
    @VisibleForTesting @Volatile internal var zoneIdProvider: () -> ZoneId = {
        AppTimerDateBoundaryHelper.resolveZoneId(appContext)
    }
    @VisibleForTesting @Volatile internal var policyProvider: () -> DevicePolicyBundle = {
        PolicyRepository.getInstance(appContext).getCurrentPolicy()
    }
    @VisibleForTesting @Volatile internal var immunePackageChecker: (String) -> Boolean = { pkg ->
        pkg == appContext.packageName || AppPolicyRegistry.isImmune(pkg) || CurfewAppResolver.isSystemCriticalOrImmune(appContext, pkg)
    }
    @VisibleForTesting @Volatile internal var appLabelProvider: (String) -> String = { pkg ->
        AppTimerSystemActions.resolveAppLabel(appContext, pkg)
    }
    @VisibleForTesting @Volatile internal var freezeAcquireProvider: (String, String, Long) -> Boolean = { pkg, name, untilEpoch ->
        AppFreezeLeaseManager.acquireFreezeLeaseUntil(
            appContext,
            FreezeLeaseStore.SHIELD_APP_SCHEDULE,
            pkg,
            name,
            untilEpoch
        ) != null
    }
    @VisibleForTesting @Volatile internal var freezeReleaseProvider: (String) -> Boolean = { pkg ->
        AppFreezeLeaseManager.releaseFreezeLease(appContext, FreezeLeaseStore.SHIELD_APP_SCHEDULE, pkg) { released ->
            FreezeLeaseNotificationHelper.postDefaultUnfrozenNotification(appContext, released)
        }
    }
    @VisibleForTesting @Volatile internal var activeScheduleFrozenQuery: () -> List<String> = {
        AppFreezeLeaseManager.getAllLeasesForShield(appContext, FreezeLeaseStore.SHIELD_APP_SCHEDULE)
    }
    @VisibleForTesting @Volatile internal var activeScheduleLeaseEndProvider: (String) -> Long? = { pkg ->
        FreezeLeaseStore.getLease(appContext, FreezeLeaseStore.SHIELD_APP_SCHEDULE, pkg)?.freezeEndEpochMs
    }
    @VisibleForTesting @Volatile internal var inventorySyncProvider: () -> Unit = {
        AppTimerSystemActions.syncInventorySafely(appContext)
    }

    fun onPolicyUpdatedAsync(policy: DevicePolicyBundle) {
        coordScope.launch { reconcileSync(policy) }
    }

    fun onTransitionAlarmFired() {
        reconcileSync(null)
    }

    fun onBootOrTimeChanged() {
        coordScope.launch {
            runCatching { PolicyRepository.getInstance(appContext).awaitInitialPolicy() }
            reconcileSync(null)
        }
    }

    fun onPackageRemovedSync(packageName: String) {
        try {
            synchronized(stateLock) {
                if (packageName.isBlank()) return
                val active = activeScheduleFrozenQuery()
                if (packageName in active) {
                    freezeReleaseProvider(packageName)
                }
                reconcileLocked(policyOverride = null, excludedPackage = packageName)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error handling removed package in AppScheduleCoordinator")
        }
    }

    fun teardownAll() {
        synchronized(stateLock) {
            AppScheduleAlarmScheduler.cancelTransitionAlarm(appContext)
            Timber.tag(TAG).i("AppScheduleCoordinator teardown cancelled transition alarm")
        }
    }

    fun reconcileSync(policyOverride: DevicePolicyBundle? = null) {
        try {
            synchronized(stateLock) {
                reconcileLocked(policyOverride)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error reconciling app schedules")
        }
    }

    private fun reconcileLocked(policyOverride: DevicePolicyBundle?, excludedPackage: String? = null) {
        if (ProtectionTransitionGuard.isTeardownInProgress) return
        val nowEpoch = nowEpochProvider()
        val zoneId = zoneIdProvider()
        val config = (policyOverride ?: policyProvider()).appScheduleConfig.normalized()

        val shouldFreezeNow = linkedMapOf<String, Long>()
        if (config.isEnabled) {
            for ((pkg, windows) in config.appSchedules) {
                if (pkg == excludedPackage || immunePackageChecker(pkg)) continue
                val endEpoch = AppScheduleWindowMath.activeBlockEndEpochMs(windows, nowEpoch, zoneId)
                if (endEpoch != null && endEpoch > nowEpoch) {
                    shouldFreezeNow[pkg] = endEpoch
                }
            }
        }

        var changed = false
        val currentlyFrozen = activeScheduleFrozenQuery()
        for (pkg in currentlyFrozen) {
            if (pkg !in shouldFreezeNow) {
                if (freezeReleaseProvider(pkg)) {
                    changed = true
                }
            }
        }

        for ((pkg, endEpochMs) in shouldFreezeNow) {
            val wasFrozen = pkg in currentlyFrozen
            if (wasFrozen && activeScheduleLeaseEndProvider(pkg) == endEpochMs) continue
            val acquired = freezeAcquireProvider(pkg, appLabelProvider(pkg), endEpochMs)
            if (acquired && !wasFrozen) {
                changed = true
            }
        }

        val nextTransition = AppScheduleWindowMath.nextTransitionEpochMs(config, nowEpoch, zoneId)
        if (nextTransition != null) {
            AppScheduleAlarmScheduler.scheduleTransitionAlarm(appContext, nextTransition)
        } else {
            AppScheduleAlarmScheduler.cancelTransitionAlarm(appContext)
        }

        if (changed) {
            inventorySyncProvider()
        }
    }

    companion object {
        private const val TAG = "AntiPorn_AppSchedCoord"
        @Volatile
        private var fallbackInstance: AppScheduleCoordinator? = null

        fun resolve(context: Context): AppScheduleCoordinator {
            GlobalContext.getOrNull()?.get<AppScheduleCoordinator>()?.let { return it }
            val appCtx = context.applicationContext ?: context
            return fallbackInstance ?: synchronized(this) {
                fallbackInstance ?: AppScheduleCoordinator(appCtx).also { fallbackInstance = it }
            }
        }
    }
}
