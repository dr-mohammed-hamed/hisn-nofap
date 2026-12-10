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
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.AppTimerGroup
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
 * Zero-polling Daily App Timer, Shared App Group, and Continuous Session enforcement coordinator.
 */
class AppTimerCoordinator(
    context: Context,
    private val repository: AppTimerRepository = AppTimerRepository.getInstance(context),
    private val sessionStore: AppTimerActiveSessionStore = AppTimerActiveSessionStore(context)
) {
    private val appContext = context.applicationContext ?: context
    private val stateLock = Any()
    private val continuousTracker = ContinuousSessionTracker()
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
    @VisibleForTesting @Volatile internal var sessionFreezeAcquireProvider: (String, String, Int) -> Boolean = { pkg, name, cooldownMins ->
        AppFreezeLeaseManager.acquireFreezeLease(appContext, FreezeLeaseStore.SHIELD_SESSION_LIMIT, pkg, name, cooldownMins) != null
    }
    @VisibleForTesting @Volatile internal var freezeReleaseProvider: (String) -> Boolean = { pkg ->
        AppFreezeLeaseManager.releaseFreezeLease(appContext, FreezeLeaseStore.SHIELD_APP_TIMER, pkg) { released ->
            FreezeLeaseNotificationHelper.postDefaultUnfrozenNotification(appContext, released)
        }
    }
    @VisibleForTesting @Volatile internal var activeTimerFrozenQuery: () -> List<String> = {
        AppFreezeLeaseManager.getAllLeasesForShield(appContext, FreezeLeaseStore.SHIELD_APP_TIMER)
    }
    @VisibleForTesting @Volatile internal var activeSessionFrozenQuery: () -> List<String> = {
        AppFreezeLeaseManager.getAllLeasesForShield(appContext, FreezeLeaseStore.SHIELD_SESSION_LIMIT)
    }
    @VisibleForTesting @Volatile internal var sessionFreezeReleaseProvider: (String) -> Boolean = { pkg ->
        AppFreezeLeaseManager.releaseFreezeLease(appContext, FreezeLeaseStore.SHIELD_SESSION_LIMIT, pkg) { released ->
            FreezeLeaseNotificationHelper.postDefaultUnfrozenNotification(appContext, released)
        }
    }
    @VisibleForTesting @Volatile internal var notifyWarningProvider: (String, String, Int, String) -> Unit = { pkg, name, mins, day ->
        AppTimerNotificationHelper.postWarningNotification(appContext, pkg, name, mins, day)
    }
    @VisibleForTesting @Volatile internal var notifyFrozenProvider: (String, String, Int, String) -> Unit = { pkg, name, mins, day ->
        AppTimerNotificationHelper.postQuotaFrozenNotification(appContext, pkg, name, mins, day, policyProvider().appTimerConfig.customBlockMessage)
    }
    @VisibleForTesting @Volatile internal var notifySessionFrozenProvider: (String, String, Int, String) -> Unit = { pkg, name, cooldownMins, day ->
        AppTimerNotificationHelper.postSessionLimitFrozenNotification(appContext, pkg, name, cooldownMins, day, policyProvider().appTimerConfig.customBlockMessage)
    }
    @VisibleForTesting @Volatile internal var navigateHomeProvider: () -> Unit = { AppTimerSystemActions.launchHomeScreen(appContext) }
    @VisibleForTesting @Volatile internal var inventorySyncProvider: () -> Unit = { AppTimerSystemActions.syncInventorySafely(appContext) }
    @VisibleForTesting @Volatile internal var gapSyncProvider: (Set<String>, Long, Long, String?) -> Set<String> = { pkgs, from, to, initialPkg ->
        AppTimerUsageStatsSyncer.reconcileGapFromSystemIfPermitted(appContext, repository, sessionStore, pkgs, from, to, initialPkg)
    }
    @VisibleForTesting @Volatile internal var usageAccessGrantedChecker: () -> Boolean = {
        AppTimerUsageStatsSyncer.hasUsageStatsPermission(appContext)
    }

    @Volatile private var lastObservedForegroundPackage: String? = null
    @Volatile private var lastObservedVisiblePackages: Set<String> = emptySet()
    @Volatile private var activeMilestoneSignature: AppTimerPolicyEvaluator.MilestoneSignature? = null
    @Volatile private var lastScheduledMidnightEpochMs: Long? = null
    @Volatile private var lastScheduledMidnightActive: Boolean? = null

    fun onForegroundChangedAsync(foregroundPackage: String, visiblePackages: Set<String> = emptySet()) { coordScope.launch { onForegroundChangedSync(foregroundPackage, visiblePackages) } }
    fun onScreenStateChangedAsync(isInteractiveAndUnlocked: Boolean) { coordScope.launch { onScreenStateChangedSync(isInteractiveAndUnlocked) } }
    fun onAccessibilityStateChangedAsync(isActive: Boolean) { coordScope.launch { onAccessibilityStateChangedSync(isActive) } }
    fun onPolicyUpdatedAsync(policy: DevicePolicyBundle) { coordScope.launch { onPolicyUpdatedSync(policy) } }
    fun onPackageRemovedAsync(packageName: String) { coordScope.launch { onPackageRemovedSync(packageName) } }

    fun onForegroundChangedSync(foregroundPackage: String, visiblePackages: Set<String> = emptySet()) {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            ensureDayRolloverLocked(nowEpoch, nowElapsed)
            val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
            val unlocked = interactiveUnlockedChecker()

            val prevFg = lastObservedForegroundPackage
            lastObservedForegroundPackage = foregroundPackage
            lastObservedVisiblePackages = visiblePackages
            if (unlocked && foregroundPackage != prevFg && foregroundPackage.isNotBlank() && !immunePackageChecker(foregroundPackage)) {
                repository.incrementLaunchAndSessionBlocking(dayKey, foregroundPackage, 0L, incrementLaunch = true, updatedEpochMs = nowEpoch)
            }

            val config = policyProvider().appTimerConfig
            val trackedPkg = resolveTrackedPackage(foregroundPackage, visiblePackages, config.trackedPackages())
            val currentSession = sessionStore.getActiveSession()
            if (currentSession != null && currentSession.packageName != trackedPkg) {
                val leftDur = continuousTracker.onLeave(currentSession.packageName, nowElapsed)
                if (leftDur > 0L) {
                    repository.incrementLaunchAndSessionBlocking(dayKey, currentSession.packageName, leftDur, incrementLaunch = false, updatedEpochMs = nowEpoch)
                }
                cancelMilestoneAlarmLocked()
                AppTimerSessionFlusher.flushDelta(repository, sessionStore, currentSession, nowEpoch, nowElapsed, keepSessionOpen = false)
            }

            if (trackedPkg == null || !config.isEnabled || !unlocked) return
            evaluateOrStartSessionLocked(trackedPkg, config, dayKey, nowEpoch, nowElapsed)
        }
    }

    fun onScreenStateChangedSync(isInteractiveAndUnlocked: Boolean) {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            ensureDayRolloverLocked(nowEpoch, nowElapsed)

            if (!isInteractiveAndUnlocked) {
                val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
                sessionStore.getActiveSession()?.let { session ->
                    val dur = continuousTracker.onLeave(session.packageName, nowElapsed)
                    if (dur > 0L) {
                        repository.incrementLaunchAndSessionBlocking(dayKey, session.packageName, dur, incrementLaunch = false, updatedEpochMs = nowEpoch)
                    }
                    cancelMilestoneAlarmLocked()
                    AppTimerSessionFlusher.flushDelta(repository, sessionStore, session, nowEpoch, nowElapsed, keepSessionOpen = false)
                }
                return
            }

            reconcilePendingGapLocked(nowEpoch, nowElapsed)
            val policy = policyProvider()
            val resumePkg = lastObservedForegroundPackage
            if (resumePkg == null && lastObservedVisiblePackages.isEmpty()) return
            if (!policy.appTimerConfig.isEffectivelyActive() || !interactiveUnlockedChecker()) return
            val trackedPkg = resolveTrackedPackage(resumePkg.orEmpty(), lastObservedVisiblePackages, policy.appTimerConfig.trackedPackages()) ?: return
            val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
            evaluateOrStartSessionLocked(trackedPkg, policy.appTimerConfig, dayKey, nowEpoch, nowElapsed)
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
                    continuousTracker.onLeave(session.packageName, nowElapsed)
                    cancelMilestoneAlarmLocked()
                    AppTimerSessionFlusher.flushDelta(repository, sessionStore, session, nowEpoch, nowElapsed, keepSessionOpen = false)
                }
                if (policy.appTimerConfig.isEffectivelyActive()) {
                    sessionStore.setAccessibilityDroppedAtEpochMsSync(nowEpoch)
                    val isCloaked = try { BankingCloakManager.isCloaked(appContext) } catch (_: Exception) { false }
                    if (!isCloaked && !usageAccessGrantedChecker()) AppTimerNotificationHelper.postTrackingPausedNotice(appContext)
                }
            } else {
                reconcilePendingGapLocked(nowEpoch, nowElapsed)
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
            val config = policyProvider().appTimerConfig
            AppTimerGroupMath.handleUnifiedMilestone(
                repository, sessionStore, continuousTracker, config, packageName, dayKey, milestone,
                nowEpoch, nowElapsed, interactiveUnlockedChecker(), appLabelProvider, notifyWarningProvider,
                cancelMilestoneAlarm = { cancelMilestoneAlarmLocked() },
                onPerAppFreeze = { limitMins -> freezeAtQuotaLocked(packageName, limitMins, dayKey, nowEpoch) },
                onGroupFreeze = { group -> freezeGroupAtQuotaLocked(group, dayKey, nowEpoch) },
                onSessionFreeze = { cooldown, dur -> freezeSessionLimitLocked(packageName, cooldown, dayKey, nowEpoch, dur) },
                reschedule = {
                    activeMilestoneSignature = null
                    evaluateOrStartSessionLocked(packageName, config, dayKey, nowEpoch, nowElapsed)
                }
            )
        }
    }

    fun onMidnightResetFired() {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            if (ensureDayRolloverLocked(nowEpoch, nowElapsed)) reEvaluateRolledSessionLocked(nowEpoch, nowElapsed)
            scheduleMidnightIfNeededLocked(policyProvider(), nowEpoch)
        }
    }

    fun onPolicyUpdatedSync(policy: DevicePolicyBundle) {
        synchronized(stateLock) {
            val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
            val nowElapsed = elapsedRealtimeProvider()
            ensureDayRolloverLocked(nowEpoch, nowElapsed)
            activeMilestoneSignature = null

            val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
            scheduleMidnightIfNeededLocked(policy, nowEpoch)
            AppTimerPolicyEvaluator.applyPolicyUpdate(
                repository, sessionStore, policy, dayKey, nowEpoch, nowElapsed,
                lastObservedForegroundPackage, lastObservedVisiblePackages,
                interactiveUnlockedChecker(), immunePackageChecker, activeTimerFrozenQuery, freezeReleaseProvider,
                activeSessionFrozenQuery, sessionFreezeReleaseProvider,
                cancelMilestoneAlarm = { cancelMilestoneAlarmLocked() },
                freezeAtQuota = { pkg, limitMins -> freezeAtQuotaLocked(pkg, limitMins, dayKey, nowEpoch) },
                evaluateOrStartSession = { pkg, _, _, _ ->
                    evaluateOrStartSessionLocked(pkg, policy.appTimerConfig, dayKey, nowEpoch, nowElapsed)
                }
            )
            if (policy.appTimerConfig.isEnabled) {
                for (group in policy.appTimerConfig.appGroups.filter { it.isEnabled }) {
                    if (AppTimerGroupMath.isSpecificGroupExhausted(repository, sessionStore, group, dayKey, nowElapsed)) {
                        freezeGroupAtQuotaLocked(group, dayKey, nowEpoch)
                    }
                }
            }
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
            continuousTracker.clearPackage(packageName)
            if (sessionStore.getActiveSession()?.packageName == packageName) {
                cancelMilestoneAlarmLocked()
                sessionStore.clearActiveSessionSync()
            }
            if (lastObservedForegroundPackage == packageName) lastObservedForegroundPackage = null
            if (packageName in lastObservedVisiblePackages) lastObservedVisiblePackages = lastObservedVisiblePackages - packageName
        }
    }

    fun teardownAll() {
        synchronized(stateLock) {
            cancelMilestoneAlarmLocked()
            AppTimerAlarmScheduler.cancelMidnightResetAlarm(appContext)
            lastScheduledMidnightEpochMs = null
            lastScheduledMidnightActive = null
            sessionStore.clearActiveSessionSync()
            continuousTracker.clearAll()
            lastObservedForegroundPackage = null
            lastObservedVisiblePackages = emptySet()
        }
    }

    private fun resolveTrackedPackage(fgPkg: String, visiblePkgs: Set<String>, limitedKeys: Set<String>): String? =
        AppTimerPolicyEvaluator.resolveTrackedPackage(fgPkg, visiblePkgs, limitedKeys, immunePackageChecker)

    private fun evaluateOrStartSessionLocked(
        packageName: String,
        config: AppTimerConfig,
        dayKey: String,
        nowEpoch: Long,
        nowElapsed: Long
    ) {
        activeMilestoneSignature = AppTimerGroupMath.evaluateUnifiedSession(
            appContext, repository, sessionStore, continuousTracker, config, packageName,
            dayKey, nowEpoch, nowElapsed, activeMilestoneSignature,
            cancelMilestoneAlarm = { cancelMilestoneAlarmLocked() },
            onPerAppFreeze = { limitMins -> freezeAtQuotaLocked(packageName, limitMins, dayKey, nowEpoch) },
            onGroupFreeze = { group -> freezeGroupAtQuotaLocked(group, dayKey, nowEpoch) },
            onSessionFreeze = { cooldown, dur -> freezeSessionLimitLocked(packageName, cooldown, dayKey, nowEpoch, dur) }
        )
    }

    private fun ensureDayRolloverLocked(nowEpoch: Long, nowElapsed: Long): Boolean {
        val rolled = AppTimerSessionFlusher.performDayRolloverIfNeeded(appContext, repository, sessionStore, nowEpoch, nowElapsed) {
            for (pkg in activeTimerFrozenQuery()) freezeReleaseProvider(pkg)
        }
        if (rolled || sessionStore.getLastTrackedDayKey() != null) scheduleMidnightIfNeededLocked(policyProvider(), nowEpoch)
        return rolled
    }

    private fun reEvaluateRolledSessionLocked(nowEpoch: Long, nowElapsed: Long) {
        val active = sessionStore.getActiveSession() ?: return
        val config = policyProvider().appTimerConfig
        if (!config.isEnabled || active.packageName !in config.trackedPackages() ||
            immunePackageChecker(active.packageName) || !interactiveUnlockedChecker()
        ) {
            cancelMilestoneAlarmLocked()
            AppTimerSessionFlusher.flushDelta(repository, sessionStore, active, nowEpoch, nowElapsed, keepSessionOpen = false)
            return
        }
        val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
        activeMilestoneSignature = null
        evaluateOrStartSessionLocked(active.packageName, config, dayKey, nowEpoch, nowElapsed)
    }

    private fun cancelMilestoneAlarmLocked() {
        AppTimerAlarmScheduler.cancelMilestoneAlarm(appContext)
        activeMilestoneSignature = null
    }

    private fun scheduleMidnightIfNeededLocked(policy: DevicePolicyBundle, nowEpoch: Long) {
        val hasFrozen = activeTimerFrozenQuery().isNotEmpty()
        val shouldBeActive = policy.appTimerConfig.isEffectivelyActive() || hasFrozen
        val targetMidnight = if (shouldBeActive) AppTimerDateBoundaryHelper.nextMidnightEpochMs(appContext, nowEpoch) else null
        if (targetMidnight == lastScheduledMidnightEpochMs && shouldBeActive == lastScheduledMidnightActive) return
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

    private fun freezeGroupAtQuotaLocked(group: AppTimerGroup, dayKey: String, nowEpoch: Long) {
        activeMilestoneSignature = null
        AppTimerSystemActions.freezeGroupAtQuota(
            appContext, repository, sessionStore, group, dayKey, nowEpoch,
            lastObservedForegroundPackage, lastObservedVisiblePackages, immunePackageChecker,
            appLabelProvider, freezeAcquireProvider, notifyFrozenProvider, navigateHomeProvider, inventorySyncProvider
        )
    }

    private fun freezeSessionLimitLocked(packageName: String, cooldownMinutes: Int, dayKey: String, nowEpoch: Long, sessionDurationMs: Long) {
        activeMilestoneSignature = null
        AppTimerSystemActions.freezeSessionLimit(
            appContext, repository, sessionStore, continuousTracker, packageName, cooldownMinutes,
            dayKey, nowEpoch, sessionDurationMs, lastObservedForegroundPackage, lastObservedVisiblePackages,
            appLabelProvider, sessionFreezeAcquireProvider, notifySessionFrozenProvider, navigateHomeProvider, inventorySyncProvider
        )
    }

    private fun reconcilePendingGapLocked(nowEpoch: Long, nowElapsed: Long) {
        val dayKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
        AppTimerPolicyEvaluator.reconcilePendingGap(
            repository, sessionStore, policyProvider(), dayKey, nowEpoch, nowElapsed, gapSyncProvider,
            freezeAtQuota = { pkg, limitMins -> freezeAtQuotaLocked(pkg, limitMins, dayKey, nowEpoch) },
            freezeGroupAtQuota = { group -> freezeGroupAtQuotaLocked(group, dayKey, nowEpoch) }
        )
    }

    companion object {
        private const val TAG = "AntiPorn_AppTimerCoord"
        @Volatile private var instance: AppTimerCoordinator? = null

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
