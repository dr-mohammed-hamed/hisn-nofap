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
        AppFreezeLeaseManager.getAllLeasesForShield(appContext, FreezeLeaseStore.SHIELD_APP_TIMER)
    }
    @VisibleForTesting @Volatile internal var notifyWarningProvider: (String, String, Int, String) -> Unit = { pkg, name, mins, day ->
        AppTimerNotificationHelper.postWarningNotification(appContext, pkg, name, mins, day)
    }
    @VisibleForTesting @Volatile internal var notifyFrozenProvider: (String, String, Int, String) -> Unit = { pkg, name, mins, day ->
        AppTimerNotificationHelper.postQuotaFrozenNotification(appContext, pkg, name, mins, day)
    }
    @VisibleForTesting @Volatile internal var navigateHomeProvider: () -> Unit = { AppTimerSystemActions.launchHomeScreen(appContext) }
    @VisibleForTesting @Volatile internal var inventorySyncProvider: () -> Unit = { AppTimerSystemActions.syncInventorySafely(appContext) }
    @VisibleForTesting @Volatile internal var gapSyncProvider: (Set<String>, Long, Long, String?) -> Set<String> = { pkgs, from, to, initialPkg ->
        AppTimerUsageStatsSyncer.reconcileGapFromSystemIfPermitted(appContext, repository, sessionStore, pkgs, from, to, initialPkg)
    }
    @VisibleForTesting @Volatile internal var usageAccessGrantedChecker: () -> Boolean = {
        AppTimerUsageStatsSyncer.hasUsageStatsPermission(appContext)
    }

    @Volatile
    private var lastObservedForegroundPackage: String? = null
    @Volatile
    private var lastObservedVisiblePackages: Set<String> = emptySet()
    @Volatile
    private var activeMilestoneSignature: AppTimerPolicyEvaluator.MilestoneSignature? = null
    @Volatile
    private var lastScheduledMidnightEpochMs: Long? = null
    @Volatile
    private var lastScheduledMidnightActive: Boolean? = null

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
            lastObservedVisiblePackages = visiblePackages
            val policy = policyProvider()
            val config = policy.appTimerConfig
            val trackedPkg = resolveTrackedPackage(foregroundPackage, visiblePackages, config.dailyLimitsMinutes.keys)

            val currentSession = sessionStore.getActiveSession()
            if (currentSession != null && currentSession.packageName != trackedPkg) {
                cancelMilestoneAlarmLocked()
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
                    cancelMilestoneAlarmLocked()
                    AppTimerSessionFlusher.flushDelta(repository, sessionStore, session, nowEpoch, nowElapsed, keepSessionOpen = false)
                }
                return
            }

            reconcilePendingGapLocked(nowEpoch)
            val policy = policyProvider()
            val resumePkg = lastObservedForegroundPackage
            if (resumePkg == null && lastObservedVisiblePackages.isEmpty()) return
            if (!policy.appTimerConfig.isEffectivelyActive() || !interactiveUnlockedChecker()) return
            val trackedPkg = resolveTrackedPackage(
                resumePkg.orEmpty(), lastObservedVisiblePackages, policy.appTimerConfig.dailyLimitsMinutes.keys
            ) ?: return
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
                    cancelMilestoneAlarmLocked()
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
            val rolled = ensureDayRolloverLocked(nowEpoch, nowElapsed)
            activeMilestoneSignature = null

            val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
            if (rolled || dayKey != expectedDayKey) {
                reEvaluateRolledSessionLocked(nowEpoch, nowElapsed)
                return
            }

            val policy = policyProvider()
            val rescheduled = AppTimerPolicyEvaluator.handleAlarmMilestone(
                appContext, repository, sessionStore, policy, packageName, dayKey, milestone,
                nowEpoch, nowElapsed, interactiveUnlockedChecker(), appLabelProvider, notifyWarningProvider,
                cancelMilestoneAlarm = { cancelMilestoneAlarmLocked() },
                freezeAtQuota = { pkg, limitMins -> freezeAtQuotaLocked(pkg, limitMins, dayKey, nowEpoch) }
            )
            if (rescheduled) {
                val active = sessionStore.getActiveSession() ?: return
                val limitMins = policy.appTimerConfig.limitMinutesFor(packageName) ?: return
                val refreshed = repository.getUsageForPackageBlocking(dayKey, packageName)
                activeMilestoneSignature = AppTimerPolicyEvaluator.MilestoneSignature(
                    packageName, dayKey, limitMins,
                    policy.appTimerConfig.warnAt5Minutes, policy.appTimerConfig.warnAt1Minute,
                    refreshed?.warned5m == true, refreshed?.warned1m == true,
                    active.bootCount
                )
            }
        }
    }

    fun onMidnightResetFired() {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            val rolled = ensureDayRolloverLocked(nowEpoch, nowElapsed)
            if (rolled) {
                reEvaluateRolledSessionLocked(nowEpoch, nowElapsed)
            }
            scheduleMidnightIfNeededLocked(policyProvider(), nowEpoch)
        }
    }

    fun onPolicyUpdatedSync(policy: DevicePolicyBundle) {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            ensureDayRolloverLocked(nowEpoch, nowElapsed)

            val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
            scheduleMidnightIfNeededLocked(policy, nowEpoch)
            AppTimerPolicyEvaluator.applyPolicyUpdate(
                repository, sessionStore, policy, dayKey, nowEpoch, nowElapsed,
                lastObservedForegroundPackage, lastObservedVisiblePackages,
                interactiveUnlockedChecker(), immunePackageChecker, activeTimerFrozenQuery, freezeReleaseProvider,
                cancelMilestoneAlarm = { cancelMilestoneAlarmLocked() },
                freezeAtQuota = { pkg, limitMins -> freezeAtQuotaLocked(pkg, limitMins, dayKey, nowEpoch) },
                evaluateOrStartSession = { pkg, limitMins, w5, w1 ->
                    evaluateOrStartSessionLocked(pkg, limitMins, w5, w1, dayKey, nowEpoch, nowElapsed)
                }
            )
        }
    }

    fun onBootOrTimeChanged() {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            val policy = policyProvider()
            activeMilestoneSignature = null
            AppTimerSessionFlusher.recoverInterruptedSessionIfRebooted(appContext, sessionStore, policy, nowEpoch, nowElapsed) { pkgs, from, to, initialPkg ->
                gapSyncProvider(pkgs, from, to, initialPkg)
            }
            ensureDayRolloverLocked(nowEpoch, nowElapsed)
            onPolicyUpdatedSync(policy)
        }
    }

    fun onPackageRemovedSync(packageName: String) {
        synchronized(stateLock) {
            if (sessionStore.getActiveSession()?.packageName == packageName) {
                cancelMilestoneAlarmLocked()
                sessionStore.clearActiveSessionSync()
            }
            if (lastObservedForegroundPackage == packageName) lastObservedForegroundPackage = null
            if (packageName in lastObservedVisiblePackages) {
                lastObservedVisiblePackages = lastObservedVisiblePackages - packageName
            }
        }
    }

    fun teardownAll() {
        synchronized(stateLock) {
            cancelMilestoneAlarmLocked()
            AppTimerAlarmScheduler.cancelMidnightResetAlarm(appContext)
            lastScheduledMidnightEpochMs = null
            lastScheduledMidnightActive = null
            sessionStore.clearActiveSessionSync()
            lastObservedForegroundPackage = null
            lastObservedVisiblePackages = emptySet()
        }
    }

    private fun resolveTrackedPackage(fgPkg: String, visiblePkgs: Set<String>, limitedKeys: Set<String>): String? =
        AppTimerPolicyEvaluator.resolveTrackedPackage(fgPkg, visiblePkgs, limitedKeys, immunePackageChecker)

    private fun evaluateOrStartSessionLocked(
        packageName: String,
        limitMins: Int,
        warn5m: Boolean,
        warn1m: Boolean,
        dayKey: String,
        nowEpoch: Long,
        nowElapsed: Long
    ) {
        activeMilestoneSignature = AppTimerPolicyEvaluator.evaluateOrStartSession(
            appContext, repository, sessionStore, packageName, limitMins, warn5m, warn1m,
            dayKey, nowEpoch, nowElapsed, activeMilestoneSignature
        ) { freezeAtQuotaLocked(packageName, limitMins, dayKey, nowEpoch) }
    }

    private fun ensureDayRolloverLocked(nowEpoch: Long, nowElapsed: Long): Boolean {
        val rolled = AppTimerSessionFlusher.performDayRolloverIfNeeded(appContext, repository, sessionStore, nowEpoch, nowElapsed) {
            for (pkg in activeTimerFrozenQuery()) freezeReleaseProvider(pkg)
        }
        if (rolled || sessionStore.getLastTrackedDayKey() != null) {
            scheduleMidnightIfNeededLocked(policyProvider(), nowEpoch)
        }
        return rolled
    }

    private fun reEvaluateRolledSessionLocked(nowEpoch: Long, nowElapsed: Long) {
        val active = sessionStore.getActiveSession() ?: return
        val policy = policyProvider()
        val config = policy.appTimerConfig
        val limitMins = config.limitMinutesFor(active.packageName)
        if (!config.isEnabled || limitMins == null || limitMins <= 0 ||
            immunePackageChecker(active.packageName) || !interactiveUnlockedChecker()
        ) {
            cancelMilestoneAlarmLocked()
            AppTimerSessionFlusher.flushDelta(repository, sessionStore, active, nowEpoch, nowElapsed, keepSessionOpen = false)
            return
        }
        val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
        activeMilestoneSignature = null
        evaluateOrStartSessionLocked(active.packageName, limitMins, config.warnAt5Minutes, config.warnAt1Minute, dayKey, nowEpoch, nowElapsed)
    }

    private fun cancelMilestoneAlarmLocked() {
        AppTimerAlarmScheduler.cancelMilestoneAlarm(appContext)
        activeMilestoneSignature = null
    }

    private fun scheduleMidnightIfNeededLocked(policy: DevicePolicyBundle, nowEpoch: Long) {
        val hasFrozen = activeTimerFrozenQuery().isNotEmpty()
        val shouldBeActive = policy.appTimerConfig.isEffectivelyActive() || hasFrozen
        val targetMidnight = if (shouldBeActive) {
            AppTimerDateBoundaryHelper.nextMidnightEpochMs(appContext, nowEpoch)
        } else {
            null
        }
        if (targetMidnight == lastScheduledMidnightEpochMs && shouldBeActive == lastScheduledMidnightActive) {
            return
        }
        AppTimerSystemActions.scheduleMidnightIfNeeded(appContext, policy, hasFrozen, nowEpoch)
        lastScheduledMidnightEpochMs = targetMidnight
        lastScheduledMidnightActive = shouldBeActive
    }

    private fun freezeAtQuotaLocked(packageName: String, limitMins: Int, dayKey: String, nowEpoch: Long) {
        activeMilestoneSignature = null
        AppTimerSystemActions.freezePackageAtQuota(
            appContext, repository, sessionStore, packageName, limitMins, dayKey, nowEpoch,
            lastObservedForegroundPackage, lastObservedVisiblePackages,
            appLabelProvider, freezeAcquireProvider, notifyFrozenProvider, navigateHomeProvider, inventorySyncProvider
        )
    }

    private fun reconcilePendingGapLocked(nowEpoch: Long) {
        val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
        AppTimerPolicyEvaluator.reconcilePendingGap(
            repository, sessionStore, policyProvider(), dayKey, nowEpoch, gapSyncProvider
        ) { pkg, limitMins -> freezeAtQuotaLocked(pkg, limitMins, dayKey, nowEpoch) }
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
