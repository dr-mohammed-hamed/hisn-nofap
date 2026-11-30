package com.drmohammed.antiporn.apptimer.engine

import android.content.Context
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.banking.BankingCloakManager
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseNotificationHelper
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.data.repository.PolicyRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import timber.log.Timber
import java.util.concurrent.Executors

/**
 * Zero-polling Daily App Timer enforcement and consumption coordinator.
 * Delegates session slicing to [AppTimerSessionFlusher] and system actions to [AppTimerSystemActions].
 */
class AppTimerCoordinator(
    context: Context,
    private val repository: AppTimerRepository = AppTimerRepository.getInstance(context),
    private val sessionStore: AppTimerActiveSessionStore = AppTimerActiveSessionStore(context)
) {

    private val appContext = context.applicationContext ?: context
    private val stateLock = Any()
    private val singleThreadDispatcher =
        Executors.newSingleThreadExecutor { r -> Thread(r, "HisnAppTimerCoord").apply { isDaemon = true } }
            .asCoroutineDispatcher()
    private val coordScope = CoroutineScope(singleThreadDispatcher + SupervisorJob())

    @VisibleForTesting @Volatile internal var elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() }
    @VisibleForTesting @Volatile internal var policyProvider: () -> DevicePolicyBundle = { PolicyRepository.getInstance(appContext).getCurrentPolicy() }
    @VisibleForTesting @Volatile internal var interactiveUnlockedChecker: () -> Boolean = { AppTimerSystemActions.checkScreenInteractiveUnlocked(appContext) }
    @VisibleForTesting @Volatile internal var immunePackageChecker: (String) -> Boolean = { pkg ->
        pkg == appContext.packageName || AppPolicyRegistry.isImmune(pkg) || CurfewAppResolver.isSystemCriticalOrImmune(appContext, pkg)
    }
    @VisibleForTesting @Volatile internal var appLabelProvider: (String) -> String = { pkg -> AppTimerSystemActions.resolveAppLabel(appContext, pkg) }
    @VisibleForTesting @Volatile internal var freezeAcquireProvider: (String, String, Long) -> Boolean = { pkg, name, untilEpoch ->
        AppFreezeLeaseManager.acquireFreezeLeaseUntil(appContext, FreezeLeaseStore.SHIELD_APP_TIMER, pkg, name, untilEpoch) != null
    }
    @VisibleForTesting @Volatile internal var freezeReleaseProvider: (String) -> Boolean = { pkg ->
        AppFreezeLeaseManager.releaseFreezeLease(appContext, FreezeLeaseStore.SHIELD_APP_TIMER, pkg) { released ->
            FreezeLeaseNotificationHelper.postDefaultUnfrozenNotification(appContext, released)
        }
    }
    @VisibleForTesting @Volatile internal var activeTimerFrozenQuery: () -> List<String> = {
        AppFreezeLeaseManager.getActiveLeasesSnapshot(appContext)
            .filterValues { list -> list.any { it.ownerShieldId == FreezeLeaseStore.SHIELD_APP_TIMER } }
            .keys.toList()
    }
    @VisibleForTesting @Volatile internal var notifyWarningProvider: (String, String, Int, String) -> Unit = { pkg, name, mins, day ->
        AppTimerNotificationHelper.postWarningNotification(appContext, pkg, name, mins, day)
    }
    @VisibleForTesting @Volatile internal var notifyFrozenProvider: (String, String, Int, String) -> Unit = { pkg, name, mins, day ->
        AppTimerNotificationHelper.postQuotaFrozenNotification(appContext, pkg, name, mins, day)
    }
    @VisibleForTesting @Volatile internal var navigateHomeProvider: () -> Unit = { AppTimerSystemActions.launchHomeScreen(appContext) }
    @VisibleForTesting @Volatile internal var inventorySyncProvider: () -> Unit = { AppTimerSystemActions.syncInventorySafely(appContext) }
    @VisibleForTesting @Volatile internal var gapSyncProvider: (Set<String>, Long, Long) -> Set<String> = { pkgs, from, to ->
        AppTimerUsageStatsSyncer.reconcileGapFromSystemIfPermitted(appContext, repository, sessionStore, pkgs, from, to)
    }
    @VisibleForTesting @Volatile internal var usageAccessGrantedChecker: () -> Boolean = {
        AppTimerUsageStatsSyncer.hasUsageStatsPermission(appContext)
    }

    @Volatile
    private var lastObservedForegroundPackage: String? = null

    fun onForegroundChangedAsync(foregroundPackage: String, visiblePackages: Set<String> = emptySet()) {
        coordScope.launch { onForegroundChangedSync(foregroundPackage, visiblePackages) }
    }

    fun onScreenStateChangedAsync(isInteractiveAndUnlocked: Boolean) {
        coordScope.launch { onScreenStateChangedSync(isInteractiveAndUnlocked) }
    }

    fun onAccessibilityStateChangedAsync(isActive: Boolean) {
        coordScope.launch { onAccessibilityStateChangedSync(isActive) }
    }

    fun onPolicyUpdatedAsync(policy: DevicePolicyBundle) {
        coordScope.launch { onPolicyUpdatedSync(policy) }
    }

    fun onPackageRemovedAsync(packageName: String) {
        coordScope.launch { onPackageRemovedSync(packageName) }
    }

    fun onForegroundChangedSync(foregroundPackage: String, visiblePackages: Set<String> = emptySet()) {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            ensureDayRolloverLocked(nowEpoch, nowElapsed)

            lastObservedForegroundPackage = foregroundPackage
            val policy = policyProvider()
            val config = policy.appTimerConfig
            val trackedPkg = resolveTrackedPackage(foregroundPackage, visiblePackages, config.dailyLimitsMinutes.keys)

            val currentSession = sessionStore.getActiveSession()
            if (currentSession != null && currentSession.packageName != trackedPkg) {
                AppTimerAlarmScheduler.cancelMilestoneAlarm(appContext)
                AppTimerSessionFlusher.flushDelta(repository, sessionStore, currentSession, nowEpoch, nowElapsed, keepSessionOpen = false)
            }

            if (trackedPkg == null || !config.isEnabled || !interactiveUnlockedChecker()) return
            val limitMins = config.limitMinutesFor(trackedPkg) ?: return
            val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
            evaluateOrStartSessionLocked(trackedPkg, limitMins, config.warnAt5Minutes, config.warnAt1Minute, dayKey, nowEpoch, nowElapsed)
        }
    }

    fun onScreenStateChangedSync(isInteractiveAndUnlocked: Boolean) {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            ensureDayRolloverLocked(nowEpoch, nowElapsed)

            if (!isInteractiveAndUnlocked) {
                sessionStore.getActiveSession()?.let { session ->
                    AppTimerAlarmScheduler.cancelMilestoneAlarm(appContext)
                    AppTimerSessionFlusher.flushDelta(repository, sessionStore, session, nowEpoch, nowElapsed, keepSessionOpen = false)
                }
                return
            }

            reconcilePendingGapLocked(nowEpoch)
            val policy = policyProvider()
            val resumePkg = lastObservedForegroundPackage ?: return
            if (!policy.appTimerConfig.isEffectivelyActive() || !interactiveUnlockedChecker()) return
            val trackedPkg = resolveTrackedPackage(resumePkg, emptySet(), policy.appTimerConfig.dailyLimitsMinutes.keys) ?: return
            val limitMins = policy.appTimerConfig.limitMinutesFor(trackedPkg) ?: return
            val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
            evaluateOrStartSessionLocked(
                trackedPkg, limitMins, policy.appTimerConfig.warnAt5Minutes, policy.appTimerConfig.warnAt1Minute,
                dayKey, nowEpoch, nowElapsed
            )
        }
    }

    fun onAccessibilityStateChangedSync(isActive: Boolean) {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            ensureDayRolloverLocked(nowEpoch, nowElapsed)

            val policy = policyProvider()
            if (!isActive) {
                sessionStore.getActiveSession()?.let { session ->
                    AppTimerAlarmScheduler.cancelMilestoneAlarm(appContext)
                    AppTimerSessionFlusher.flushDelta(repository, sessionStore, session, nowEpoch, nowElapsed, keepSessionOpen = false)
                }
                if (policy.appTimerConfig.isEffectivelyActive()) {
                    sessionStore.setAccessibilityDroppedAtEpochMsSync(nowEpoch)
                    val isCloaked = try { BankingCloakManager.isCloaked(appContext) } catch (_: Exception) { false }
                    if (!isCloaked && !usageAccessGrantedChecker()) {
                        AppTimerNotificationHelper.postTrackingPausedNotice(appContext)
                    }
                }
            } else {
                reconcilePendingGapLocked(nowEpoch)
            }
        }
    }

    fun onAlarmMilestoneFired(packageName: String, expectedDayKey: String, milestone: String) {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            ensureDayRolloverLocked(nowEpoch, nowElapsed)

            val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
            val active = sessionStore.getActiveSession() ?: return
            if (dayKey != expectedDayKey || active.packageName != packageName || active.dayKey != dayKey) return

            val policy = policyProvider()
            val limitMins = policy.appTimerConfig.limitMinutesFor(packageName)
            if (limitMins == null || !interactiveUnlockedChecker()) {
                AppTimerAlarmScheduler.cancelMilestoneAlarm(appContext)
                AppTimerSessionFlusher.flushDelta(repository, sessionStore, active, nowEpoch, nowElapsed, keepSessionOpen = false)
                return
            }

            val usedMs = AppTimerSessionFlusher.flushDelta(repository, sessionStore, active, nowEpoch, nowElapsed, keepSessionOpen = true)
            val remainingMs = (limitMins * 60_000L) - usedMs
            if (remainingMs <= 0L || (milestone == AppTimerAlarmScheduler.MILESTONE_EXHAUSTED && remainingMs <= 1_000L)) {
                freezeAtQuotaLocked(packageName, limitMins, dayKey, nowEpoch)
                return
            }

            val record = repository.getTodayUsageBlocking(packageName)
            val appName = appLabelProvider(packageName)
            if (policy.appTimerConfig.warnAt5Minutes && remainingMs in 60_001L..305_000L && record?.warned5m != true) {
                repository.markWarned5mBlocking(dayKey, packageName, nowEpoch)
                notifyWarningProvider(packageName, appName, 5, dayKey)
            } else if (policy.appTimerConfig.warnAt1Minute && remainingMs <= 65_000L && record?.warned1m != true) {
                repository.markWarned1mBlocking(dayKey, packageName, nowEpoch)
                notifyWarningProvider(packageName, appName, 1, dayKey)
            }

            val refreshed = repository.getTodayUsageBlocking(packageName)
            val (nextMilestone, delay) = AppTimerSessionFlusher.selectNextMilestone(
                remainingMs, policy.appTimerConfig.warnAt5Minutes, policy.appTimerConfig.warnAt1Minute,
                refreshed?.warned5m == true, refreshed?.warned1m == true
            )
            AppTimerAlarmScheduler.scheduleMilestoneAfterDelay(appContext, packageName, dayKey, nextMilestone, delay)
        }
    }

    fun onMidnightResetFired() {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            ensureDayRolloverLocked(nowEpoch, elapsedRealtimeProvider())
            AppTimerSystemActions.scheduleMidnightIfNeeded(
                appContext, policyProvider(), activeTimerFrozenQuery().isNotEmpty(), nowEpoch
            )
        }
    }

    fun onPolicyUpdatedSync(policy: DevicePolicyBundle) {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            ensureDayRolloverLocked(nowEpoch, nowElapsed)

            val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
            val config = policy.appTimerConfig
            AppTimerSystemActions.scheduleMidnightIfNeeded(appContext, policy, activeTimerFrozenQuery().isNotEmpty(), nowEpoch)

            for (frozenPkg in activeTimerFrozenQuery()) {
                val newLimitMins = config.limitMinutesFor(frozenPkg)
                val usedMs = repository.getTodayUsageBlocking(frozenPkg)?.usedMillis ?: 0L
                if (newLimitMins == null || (newLimitMins * 60_000L > usedMs)) {
                    freezeReleaseProvider(frozenPkg)
                }
            }

            if (!config.isEnabled) {
                sessionStore.getActiveSession()?.let { session ->
                    AppTimerAlarmScheduler.cancelMilestoneAlarm(appContext)
                    AppTimerSessionFlusher.flushDelta(repository, sessionStore, session, nowEpoch, nowElapsed, keepSessionOpen = false)
                }
                return
            }

            val usageMap = repository.getUsageForDateBlocking(dayKey)
            for ((pkg, limitMins) in config.dailyLimitsMinutes) {
                if (limitMins <= 0 || immunePackageChecker(pkg)) continue
                val active = sessionStore.getActiveSession()
                val currentUsedMs = if (active?.packageName == pkg && active.dayKey == dayKey) {
                    AppTimerSessionFlusher.flushDelta(repository, sessionStore, active, nowEpoch, nowElapsed, keepSessionOpen = true)
                } else {
                    usageMap[pkg]?.usedMillis ?: 0L
                }
                if (currentUsedMs >= limitMins * 60_000L) {
                    freezeAtQuotaLocked(pkg, limitMins, dayKey, nowEpoch)
                } else if (active?.packageName == pkg) {
                    evaluateOrStartSessionLocked(pkg, limitMins, config.warnAt5Minutes, config.warnAt1Minute, dayKey, nowEpoch, nowElapsed)
                }
            }
        }
    }

    fun onBootOrTimeChanged() {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            val policy = policyProvider()
            AppTimerSessionFlusher.recoverInterruptedSessionIfRebooted(appContext, sessionStore, policy, nowEpoch, nowElapsed) { pkgs, from, to ->
                gapSyncProvider(pkgs, from, to)
            }
            ensureDayRolloverLocked(nowEpoch, nowElapsed)
            onPolicyUpdatedSync(policy)
        }
    }

    fun onPackageRemovedSync(packageName: String) {
        synchronized(stateLock) {
            if (sessionStore.getActiveSession()?.packageName == packageName) {
                AppTimerAlarmScheduler.cancelMilestoneAlarm(appContext)
                sessionStore.clearActiveSessionSync()
            }
            if (lastObservedForegroundPackage == packageName) lastObservedForegroundPackage = null
        }
    }

    fun teardownAll() {
        synchronized(stateLock) {
            AppTimerAlarmScheduler.cancelMilestoneAlarm(appContext)
            AppTimerAlarmScheduler.cancelMidnightResetAlarm(appContext)
            sessionStore.clearActiveSessionSync()
            lastObservedForegroundPackage = null
        }
    }

    private fun resolveTrackedPackage(fgPkg: String, visiblePkgs: Set<String>, limitedKeys: Set<String>): String? {
        if (fgPkg in limitedKeys && !immunePackageChecker(fgPkg)) return fgPkg
        return visiblePkgs.firstOrNull { it in limitedKeys && !immunePackageChecker(it) }
    }

    private fun evaluateOrStartSessionLocked(
        packageName: String,
        limitMins: Int,
        warn5m: Boolean,
        warn1m: Boolean,
        dayKey: String,
        nowEpoch: Long,
        nowElapsed: Long
    ) {
        val existing = repository.getTodayUsageBlocking(packageName)
        val remainingMs = (limitMins * 60_000L) - (existing?.usedMillis ?: 0L)
        if (remainingMs <= 0L) {
            freezeAtQuotaLocked(packageName, limitMins, dayKey, nowEpoch)
            return
        }
        val active = sessionStore.getActiveSession()
        if (active == null || active.packageName != packageName || active.dayKey != dayKey) {
            sessionStore.saveActiveSessionSync(
                AppTimerActiveSessionStore.ActiveTimerSession(
                    packageName, dayKey, nowElapsed, nowEpoch, sessionStore.resolveCurrentBootCount()
                )
            )
        }
        val (milestone, delay) = AppTimerSessionFlusher.selectNextMilestone(
            remainingMs, warn5m, warn1m, existing?.warned5m == true, existing?.warned1m == true
        )
        AppTimerAlarmScheduler.scheduleMilestoneAfterDelay(appContext, packageName, dayKey, milestone, delay)
    }

    private fun ensureDayRolloverLocked(nowEpoch: Long, nowElapsed: Long) {
        val rolled = AppTimerSessionFlusher.performDayRolloverIfNeeded(appContext, repository, sessionStore, nowEpoch, nowElapsed) {
            for (pkg in activeTimerFrozenQuery()) freezeReleaseProvider(pkg)
        }
        if (rolled || sessionStore.getLastTrackedDayKey() != null) {
            AppTimerSystemActions.scheduleMidnightIfNeeded(appContext, policyProvider(), activeTimerFrozenQuery().isNotEmpty(), nowEpoch)
        }
    }

    private fun freezeAtQuotaLocked(packageName: String, limitMins: Int, dayKey: String, nowEpoch: Long) {
        AppTimerSystemActions.freezePackageAtQuota(
            appContext, repository, sessionStore, packageName, limitMins, dayKey, nowEpoch,
            lastObservedForegroundPackage, appLabelProvider, freezeAcquireProvider,
            notifyFrozenProvider, navigateHomeProvider, inventorySyncProvider
        )
    }

    private fun reconcilePendingGapLocked(nowEpoch: Long) {
        val droppedAt = sessionStore.getAccessibilityDroppedAtEpochMs()
        if (droppedAt <= 0L) return
        val policy = policyProvider()
        val limitedKeys = policy.appTimerConfig.dailyLimitsMinutes.keys
        if (limitedKeys.isNotEmpty() && policy.appTimerConfig.isEnabled) {
            val touched = gapSyncProvider(limitedKeys, droppedAt, nowEpoch)
            val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
            for (pkg in touched) {
                val limitMins = policy.appTimerConfig.limitMinutesFor(pkg) ?: continue
                if ((repository.getTodayUsageBlocking(pkg)?.usedMillis ?: 0L) >= limitMins * 60_000L) {
                    freezeAtQuotaLocked(pkg, limitMins, dayKey, nowEpoch)
                }
            }
        }
        sessionStore.setAccessibilityDroppedAtEpochMsSync(0L)
    }

    companion object {
        private const val TAG = "AntiPorn_AppTimerCoord"

        @Volatile
        private var instance: AppTimerCoordinator? = null

        fun getInstance(context: Context): AppTimerCoordinator {
            return instance ?: synchronized(this) {
                instance ?: runCatching {
                    GlobalContext.getOrNull()?.get<AppTimerCoordinator>()
                }.onFailure {
                    Timber.tag(TAG).w(it, "Koin lookup failed; falling back to a local AppTimerCoordinator")
                }.getOrNull() ?: AppTimerCoordinator(context.applicationContext ?: context).also { instance = it }
            }
        }

        fun setInstance(coordinator: AppTimerCoordinator?) {
            instance = coordinator
        }
    }
}
